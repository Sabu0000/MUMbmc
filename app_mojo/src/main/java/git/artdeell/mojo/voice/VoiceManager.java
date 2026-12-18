package git.artdeell.mojo.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

public final class VoiceManager {
    private static final String TAG = "VoiceManager";

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO;
    private static final int CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO;
    private static final int AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private static final AtomicBoolean isConnected = new AtomicBoolean(false);
    private static final AtomicBoolean isMuted = new AtomicBoolean(true);

    private static AudioRecord audioRecord;
    private static AudioTrack audioTrack;
    private static Thread captureThread;

    private VoiceManager() {
        // Prevent instantiation
    }

    public static void setMuted(boolean muted) {
        isMuted.set(muted);
        Log.i(TAG, "Voice mic muted: " + muted);
    }

    public static void toggleMute() {
        boolean next = !isMuted.get();
        isMuted.set(next);
        Log.i(TAG, "Voice mic toggled. Muted: " + next);
    }

    public static boolean isMuted() {
        return isMuted.get();
    }

    public static boolean isConnected() {
        return isConnected.get();
    }

    public static synchronized void connect(Context context, String host, int port, String username) {
        if (isConnected.get()) {
            Log.w(TAG, "Already connected.");
            return;
        }

        try {
            int minOutBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_OUT, AUDIO_ENCODING);
            if (minOutBuf > 0) {
                audioTrack = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AUDIO_ENCODING)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(CHANNEL_OUT)
                                .build())
                        .setBufferSizeInBytes(minOutBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                audioTrack.play();
            }

            int minInBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, AUDIO_ENCODING);
            if (minInBuf > 0) {
                audioRecord = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE,
                        CHANNEL_IN,
                        AUDIO_ENCODING,
                        minInBuf * 2
                );

                if (audioRecord.getState() == AudioRecord.STATE_INITIALIZED) {
                    audioRecord.startRecording();
                } else {
                    Log.w(TAG, "AudioRecord failed to initialize (check RECORD_AUDIO permission).");
                    audioRecord.release();
                    audioRecord = null;
                }
            }

            isConnected.set(true);
            Log.i(TAG, "VoiceManager initialized for " + host + ":" + port + " as " + username);

            if (audioRecord != null) {
                final int bufferSize = Math.max(minInBuf, 1920);
                captureThread = new Thread(() -> {
                    byte[] buffer = new byte[bufferSize];
                    while (isConnected.get() && audioRecord != null) {
                        int read = audioRecord.read(buffer, 0, buffer.length);
                        if (read > 0 && !isMuted.get()) {
                            // Encoded voice packet transmission hook goes here
                        }
                    }
                }, "VoiceCaptureThread");
                captureThread.start();
            }
        } catch (SecurityException se) {
            Log.e(TAG, "Missing RECORD_AUDIO permission", se);
            disconnect();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize VoiceManager", t);
            disconnect();
        }
    }

    public static synchronized void disconnect() {
        isConnected.set(false);
        isMuted.set(true);

        if (captureThread != null) {
            try {
                captureThread.interrupt();
                captureThread.join(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            captureThread = null;
        }

        if (audioRecord != null) {
            try {
                if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop();
                }
            } catch (IllegalStateException ignored) {
            }
            try {
                audioRecord.release();
            } catch (Throwable ignored) {
            }
            audioRecord = null;
        }

        if (audioTrack != null) {
            try {
                audioTrack.stop();
            } catch (IllegalStateException ignored) {
            }
            try {
                audioTrack.release();
            } catch (Throwable ignored) {
            }
            audioTrack = null;
        }

        Log.i(TAG, "VoiceManager disconnected and audio resources released.");
    }
}
