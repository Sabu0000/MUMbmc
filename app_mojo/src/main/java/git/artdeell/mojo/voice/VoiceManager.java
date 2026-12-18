package git.artdeell.mojo.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VoiceManager {
    private static final String TAG = "MojoVoice";
    private static final int SAMPLE_RATE = 48000;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean isConnected = new AtomicBoolean(false);
    private static final AtomicBoolean isMuted = new AtomicBoolean(true);

    private static volatile AudioRecord audioRecord = null;
    private static volatile AudioTrack audioTrack = null;

    private VoiceManager() {
    }

    public static void connect(
            Context context,
            String host,
            int port,
            String username,
            String password
    ) {
        if (isConnected.getAndSet(true)) return;

        executor.execute(() -> {
            try {
                Log.i(TAG, "Initializing headless voice for " + username + "@" + host + ":" + port);
                // TODO: Attach Mumble TLS/UDP transport here
                initAudioBuffers();
            } catch (Exception e) {
                Log.e(TAG, "Voice connect failed", e);
                disconnect();
            }
        });
    }

    public static void setMuted(boolean muted) {
        isMuted.set(muted);
        try {
            AudioRecord record = audioRecord;
            if (record != null) {
                if (muted) {
                    record.stop();
                } else {
                    record.startRecording();
                }
            }
        } catch (IllegalStateException e) {
            Log.w(TAG, "AudioRecord state change ignored: " + e.getMessage());
        }
    }

    public static boolean isVoiceMuted() {
        return isMuted.get();
    }

    public static boolean isVoiceConnected() {
        return isConnected.get();
    }

    public static void disconnect() {
        if (!isConnected.getAndSet(false)) return;

        executor.execute(() -> {
            try {
                AudioRecord record = audioRecord;
                if (record != null) {
                    record.stop();
                    record.release();
                }
            } catch (Exception ignored) {
            } finally {
                audioRecord = null;
            }

            try {
                AudioTrack track = audioTrack;
                if (track != null) {
                    track.stop();
                    track.release();
                }
            } catch (Exception ignored) {
            } finally {
                audioTrack = null;
            }

            Log.i(TAG, "Voice disconnected and audio buffers released");
        });
    }

    private static void initAudioBuffers() {
        int minRecBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minRecBuf > 0) {
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minRecBuf * 2
            );
        }

        int minPlayBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minPlayBuf > 0) {
            audioTrack = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(minPlayBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            
        }
    }
    private static boolean isMuted = true;

public static void toggleMute() {
    isMuted = !isMuted;
}

public static boolean isMuted() {
    return isMuted;
}
    
}
