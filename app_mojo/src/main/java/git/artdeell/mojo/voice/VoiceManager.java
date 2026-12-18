package git.artdeell.mojo.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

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
    private static Thread networkThread;

    private static SSLSocket sslSocket;
    private static DataOutputStream outStream;
    private static DataInputStream inStream;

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

    // Overload so older calls without password still compile
    public static void connect(Context context, String host, int port, String username) {
        connect(context, host, port, username, "");
    }

    public static synchronized void connect(Context context, String host, int port, String username, String password) {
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
            Log.i(TAG, "VoiceManager starting TLS connection to " + host + ":" + port + " as " + username);

            // Background thread for Mumble TLS socket connection
            final String safePassword = password == null ? "" : password;
            networkThread = new Thread(() -> openTlsSocket(host, port, username, safePassword), "VoiceNetworkThread");
            networkThread.start();

            if (audioRecord != null) {
                final int bufferSize = Math.max(minInBuf, 1920);
                captureThread = new Thread(() -> {
                    byte[] buffer = new byte[bufferSize];
                    while (isConnected.get() && audioRecord != null) {
                        int read = audioRecord.read(buffer, 0, buffer.length);
                        if (read > 0 && !isMuted.get()) {
                            // Opus-encoded Mumble UDP/TCP voice packet hook goes here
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

    private static void openTlsSocket(String host, int port, String username, String password) {
        try {
            // Trust self-signed certs used by default mumble-server installations
            TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }
            };

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustAllCerts, new SecureRandom());

            SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket();
            socket.connect(new InetSocketAddress(host, port), 8000);
            socket.startHandshake();

            sslSocket = socket;
            outStream = new DataOutputStream(socket.getOutputStream());
            inStream = new DataInputStream(socket.getInputStream());

            Log.i(TAG, "TLS handshake succeeded with Mumble server " + host + ":" + port
                    + " (user=" + username + ", hasPassword=" + (!password.isEmpty()) + ")");

            // Keep connection alive reading Mumble control packets until disconnected
            while (isConnected.get() && !socket.isClosed()) {
                int msgType = inStream.readUnsignedShort();
                int msgLen = inStream.readInt();
                if (msgLen > 0 && msgLen < 1024 * 1024) {
                    byte[] payload = new byte[msgLen];
                    inStream.readFully(payload);
                    Log.d(TAG, "Received Mumble packet type=" + msgType + " len=" + msgLen);
                }
            }
        } catch (Throwable t) {
            if (isConnected.get()) {
                Log.e(TAG, "Mumble TLS connection error: " + t.getMessage(), t);
            }
        } finally {
            closeSocketQuietly();
        }
    }

    private static void closeSocketQuietly() {
        if (inStream != null) {
            try { inStream.close(); } catch (Throwable ignored) {}
            inStream = null;
        }
        if (outStream != null) {
            try { outStream.close(); } catch (Throwable ignored) {}
            outStream = null;
        }
        if (sslSocket != null) {
            try { sslSocket.close(); } catch (Throwable ignored) {}
            sslSocket = null;
        }
    }

    public static synchronized void disconnect() {
        isConnected.set(false);
        isMuted.set(true);

        closeSocketQuietly();

        if (networkThread != null) {
            networkThread.interrupt();
            networkThread = null;
        }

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

        Log.i(TAG, "VoiceManager disconnected and audio/network resources released.");
    }
}
