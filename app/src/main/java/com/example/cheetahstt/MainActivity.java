package com.example.cheetahstt;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ai.picovoice.android.voiceprocessor.VoiceProcessor;
import ai.picovoice.android.voiceprocessor.VoiceProcessorException;
import ai.picovoice.cheetah.Cheetah;
import ai.picovoice.cheetah.CheetahException;
import ai.picovoice.cheetah.CheetahTranscript;

public class MainActivity extends AppCompatActivity {

    private static final int RECORD_AUDIO_REQUEST_CODE = 1001;
    private static final String MODEL_FILENAME = "cheetah_params.pv";

    private final Object cheetahLock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final StringBuilder liveBuffer = new StringBuilder();
    private final StringBuilder finalBuffer = new StringBuilder();

    private Cheetah cheetah;
    private VoiceProcessor voiceProcessor;
    private volatile boolean isRecording = false;

    private TextView statusText;
    private TextView liveTranscriptText;
    private TextView finalTranscriptText;
    private Button startButton;
    private Button stopButton;
    private Button clearButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        liveTranscriptText = findViewById(R.id.liveTranscriptText);
        finalTranscriptText = findViewById(R.id.finalTranscriptText);
        startButton = findViewById(R.id.startButton);
        stopButton = findViewById(R.id.stopButton);
        clearButton = findViewById(R.id.clearButton);

        voiceProcessor = VoiceProcessor.getInstance();
        setupAudioListeners();

        startButton.setOnClickListener(v -> handleStartClicked());
        stopButton.setOnClickListener(v -> stopRecording());
        clearButton.setOnClickListener(v -> clearTranscripts());

        initCheetah();
    }

    private void initCheetah() {
        final String accessKey = BuildConfig.PICOVOICE_ACCESS_KEY;
        if (accessKey == null || accessKey.trim().isEmpty() || accessKey.contains("PASTE_YOUR_ACCESS_KEY")) {
            statusText.setText("Error: Set PICOVOICE_ACCESS_KEY in local.properties and rebuild.");
            return;
        }

        executor.execute(() -> {
            try {
                Cheetah engine = new Cheetah.Builder()
                        .setAccessKey(accessKey)
                        .setModelPath(MODEL_FILENAME)
                        .setEndpointDuration(1.0f)
                        .setEnableAutomaticPunctuation(true)
                        .build(getApplicationContext());

                synchronized (cheetahLock) {
                    cheetah = engine;
                }

                runOnUiThread(() -> {
                    statusText.setText("Ready (on-device STT initialized)");
                    startButton.setEnabled(true);
                });
            } catch (CheetahException e) {
                runOnUiThread(() -> statusText.setText("Init error: " + e.getMessage()));
            }
        });
    }

    private void setupAudioListeners() {
        voiceProcessor.addFrameListener(frame -> {
            if (!isRecording) {
                return;
            }
            synchronized (cheetahLock) {
                if (cheetah == null || !isRecording) {
                    return;
                }
                try {
                    CheetahTranscript partial = cheetah.process(frame);
                    if (!partial.getTranscript().isEmpty()) {
                        liveBuffer.append(partial.getTranscript());
                    }

                    if (partial.getIsEndpoint()) {
                        CheetahTranscript flushed = cheetah.flush();
                        if (!flushed.getTranscript().isEmpty()) {
                            liveBuffer.append(flushed.getTranscript());
                        }
                        commitLiveToFinalLocked();
                    }

                    final String liveText = liveBuffer.toString();
                    final String finalText = finalBuffer.toString();
                    runOnUiThread(() -> {
                        liveTranscriptText.setText(liveText);
                        finalTranscriptText.setText(finalText);
                    });
                } catch (CheetahException e) {
                    runOnUiThread(() -> statusText.setText("Process error: " + e.getMessage()));
                }
            }
        });

        voiceProcessor.addErrorListener(error ->
                runOnUiThread(() -> statusText.setText("Audio error: " + error.getMessage())));
    }

    private void handleStartClicked() {
        if (voiceProcessor.hasRecordAudioPermission(this)) {
            startRecording();
        } else {
            ActivityCompat.requestPermissions(
                    this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    RECORD_AUDIO_REQUEST_CODE
            );
        }
    }

    private void startRecording() {
        synchronized (cheetahLock) {
            if (cheetah == null || isRecording) {
                return;
            }
            try {
                isRecording = true;
                voiceProcessor.start(cheetah.getFrameLength(), cheetah.getSampleRate());
                runOnUiThread(() -> {
                    statusText.setText("Listening locally...");
                    startButton.setEnabled(false);
                    stopButton.setEnabled(true);
                });
            } catch (VoiceProcessorException e) {
                isRecording = false;
                runOnUiThread(() -> statusText.setText("Start error: " + e.getMessage()));
            }
        }
    }

    private void stopRecording() {
        if (!isRecording) {
            return;
        }
        isRecording = false;
        stopButton.setEnabled(false);

        executor.execute(() -> {
            try {
                if (voiceProcessor.getIsRecording()) {
                    voiceProcessor.stop();
                }
            } catch (VoiceProcessorException e) {
                runOnUiThread(() -> statusText.setText("Stop error: " + e.getMessage()));
            }

            synchronized (cheetahLock) {
                if (cheetah != null) {
                    try {
                        CheetahTranscript flushed = cheetah.flush();
                        if (!flushed.getTranscript().isEmpty()) {
                            liveBuffer.append(flushed.getTranscript());
                        }
                        commitLiveToFinalLocked();
                    } catch (CheetahException e) {
                        runOnUiThread(() -> statusText.setText("Flush error: " + e.getMessage()));
                    }
                }
                final String finalText = finalBuffer.toString();
                runOnUiThread(() -> {
                    liveTranscriptText.setText("");
                    finalTranscriptText.setText(finalText);
                    statusText.setText("Stopped");
                    startButton.setEnabled(cheetah != null);
                });
            }
        });
    }

    private void commitLiveToFinalLocked() {
        String utterance = liveBuffer.toString().trim();
        if (!utterance.isEmpty()) {
            if (finalBuffer.length() > 0) {
                finalBuffer.append("\n");
            }
            finalBuffer.append(utterance);
        }
        liveBuffer.setLength(0);
    }

    private void clearTranscripts() {
        synchronized (cheetahLock) {
            liveBuffer.setLength(0);
            finalBuffer.setLength(0);
        }
        liveTranscriptText.setText("");
        finalTranscriptText.setText("");
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[] permissions,
            @NonNull int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == RECORD_AUDIO_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startRecording();
            } else {
                statusText.setText("Microphone permission denied.");
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        isRecording = false;
        try {
            if (voiceProcessor.getIsRecording()) {
                voiceProcessor.stop();
            }
        } catch (VoiceProcessorException ignored) {
        }
        voiceProcessor.clearFrameListeners();
        voiceProcessor.clearErrorListeners();

        synchronized (cheetahLock) {
            if (cheetah != null) {
                cheetah.delete();
                cheetah = null;
            }
        }
        executor.shutdownNow();
    }
}