package git.artdeell.mojo.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
    private static final int CHANNELS = 1;
    private static final int FRAME_SIZE = 960; // 20 ms at 48 kHz
    private static final int CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO;
    private static final int CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO;
    private static final int AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    // Mumble TCP packet types
    private static final int MSG_VERSION = 0;
    private static final int MSG_UDP_TUNNEL = 1;
    private static final int MSG_AUTHENTICATE = 2;
    private static final int MSG_PING = 3;

    // Mumble Opus voice packet header: type 4 (Opus) << 5 | target 0 (normal talk)
    private static final byte OPUS_HEADER_BYTE = (byte) (4 << 5);

    private static final AtomicBoolean isConnected = new AtomicBoolean(false);
    private static final AtomicBoolean isMuted = new AtomicBoolean(true);

    private static AudioRecord audioRecord;
    private static AudioTrack audioTrack;
    private static Thread captureThread;
    private static Thread networkThread;
    private static Thread pingThread;

    private static SSLSocket sslSocket;
    private static DataOutputStream outStream;
    private static DataInputStream inStream;
    private static final Object sendLock = new Object();

    private static OpusEncoder opusEncoder;
    private static OpusDecoder opusDecoder;
    private static long voiceSequence = 0;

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

    public static void connect(Context context, String host, int port, String username) {
        connect(context, host, port, username, "");
    }

    public static synchronized void connect(Context context, String host, int port, String username, String password) {
        if (isConnected.get()) {
            Log.w(TAG, "Already connected.");
            return;
        }

        try {
            opusEncoder = new OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP);
            opusEncoder.setBitrate(24000);
            opusDecoder = new OpusDecoder(SAMPLE_RATE, CHANNELS);
            voiceSequence = 0;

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
                        .setBufferSizeInBytes(Math.max(minOutBuf * 2, FRAME_SIZE * 4))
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
                        Math.max(minInBuf * 2, FRAME_SIZE * 4)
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

            final String safeUser = (username == null || username.isEmpty()) ? "Player" : username;
            final String safePassword = password == null ? "" : password;
            networkThread = new Thread(() -> openTlsSocket(host, port, safeUser, safePassword), "VoiceNetworkThread");
            networkThread.start();

            if (audioRecord != null) {
                captureThread = new Thread(VoiceManager::captureAndSendLoop, "VoiceCaptureThread");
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

    private static void captureAndSendLoop() {
        short[] pcmBuffer = new short[FRAME_SIZE];
        byte[] opusBuffer = new byte[1275];

        while (isConnected.get() && audioRecord != null) {
            int read = audioRecord.read(pcmBuffer, 0, FRAME_SIZE);
            if (read == FRAME_SIZE && !isMuted.get() && opusEncoder != null && outStream != null) {
                try {
                    int encodedLen = opusEncoder.encode(pcmBuffer, 0, FRAME_SIZE, opusBuffer, 0, opusBuffer.length);
                    if (encodedLen > 0) {
                        byte[] packet = buildOutgoingOpusPacket(opusBuffer, encodedLen);
                        sendPacket(MSG_UDP_TUNNEL, packet);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to encode/send voice packet: " + t.getMessage());
                }
            }
        }
    }

    private static byte[] buildOutgoingOpusPacket(byte[] opusData, int opusLen) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(opusLen + 16);
        // Header: Opus type (4) << 5 | target (0)
        out.write(OPUS_HEADER_BYTE);
        // Sequence number (Mumble varint)
        writeMumbleVarint(out, voiceSequence++);
        // Length of Opus payload (Mumble varint; bit 13 is terminator flag, 0 for continuous)
        writeMumbleVarint(out, opusLen);
        out.write(opusData, 0, opusLen);
        return out.toByteArray();
    }

    private static void handleIncomingVoicePacket(byte[] payload) {
        if (payload == null || payload.length < 4 || opusDecoder == null || audioTrack == null) {
            return;
        }
        try {
            int pos = 0;
            int header = payload[pos++] & 0xFF;
            int type = (header >> 5) & 0x07;
            // Only decode Opus packets (type 4)
            if (type != 4) {
                return;
            }

            // Skip sender session ID varint
            pos = skipMumbleVarint(payload, pos);
            if (pos >= payload.length) return;

            // Skip sequence number varint
            pos = skipMumbleVarint(payload, pos);
            if (pos >= payload.length) return;

            // Read Opus length varint (lower 13 bits = length, bit 13 = terminator)
            long[] lenResult = readMumbleVarint(payload, pos);
            int opusLen = (int) (lenResult[0] & 0x1FFF);
            pos = (int) lenResult[1];

            if (opusLen <= 0 || pos + opusLen > payload.length) {
                return;
            }

            short[] decodedPcm = new short[FRAME_SIZE];
            int decodedSamples = opusDecoder.decode(payload, pos, opusLen, decodedPcm, 0, FRAME_SIZE, false);
            if (decodedSamples > 0) {
                audioTrack.write(decodedPcm, 0, decodedSamples);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to decode incoming voice packet: " + t.getMessage());
        }
    }

    private static void openTlsSocket(String host, int port, String username, String password) {
        try {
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

            sendPacket(MSG_VERSION, buildVersionPayload());
            sendPacket(MSG_AUTHENTICATE, buildAuthenticatePayload(username, password));
            Log.i(TAG, "Mumble handshake sent for user=" + username);

            pingThread = new Thread(() -> {
                while (isConnected.get() && !socket.isClosed()) {
                    try {
                        Thread.sleep(15000);
                        if (isConnected.get() && !socket.isClosed()) {
                            sendPacket(MSG_PING, buildPingPayload());
                        }
                    } catch (InterruptedException e) {
                        break;
                    } catch (Throwable t) {
                        Log.w(TAG, "Ping failed: " + t.getMessage());
                        break;
                    }
                }
            }, "VoicePingThread");
            pingThread.start();

            while (isConnected.get() && !socket.isClosed()) {
                int msgType = inStream.readUnsignedShort();
                int msgLen = inStream.readInt();
                if (msgLen > 0 && msgLen < 1024 * 1024) {
                    byte[] payload = new byte[msgLen];
                    inStream.readFully(payload);
                    if (msgType == MSG_UDP_TUNNEL) {
                        handleIncomingVoicePacket(payload);
                    }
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

    private static void sendPacket(int type, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (outStream != null) {
                outStream.writeShort(type);
                outStream.writeInt(payload.length);
                outStream.write(payload);
                outStream.flush();
            }
        }
    }

    private static byte[] buildVersionPayload() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeTag(out, 1, 0);
        writeProtoVarint(out, (1L << 16) | (4L << 8));
        writeString(out, 2, "MojoLauncher-Voice");
        writeString(out, 3, "Android");
        return out.toByteArray();
    }

    private static byte[] buildAuthenticatePayload(String username, String password) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, 1, username);
        if (password != null && !password.isEmpty()) {
            writeString(out, 2, password);
        }
        writeTag(out, 5, 0);
        writeProtoVarint(out, 1);
        return out.toByteArray();
    }

    private static byte[] buildPingPayload() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeTag(out, 1, 0);
        writeProtoVarint(out, System.currentTimeMillis());
        return out.toByteArray();
    }

    private static void writeTag(ByteArrayOutputStream out, int fieldNumber, int wireType) {
        writeProtoVarint(out, ((long) fieldNumber << 3) | wireType);
    }

    private static void writeString(ByteArrayOutputStream out, int fieldNumber, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeTag(out, fieldNumber, 2);
        writeProtoVarint(out, bytes.length);
        out.write(bytes);
    }

    private static void writeProtoVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7FL) | 0x80L));
            value >>>= 7;
        }
        out.write((int) value);
    }

    // Mumble's custom varint encoding used inside UDPTunnel voice packets
    private static void writeMumbleVarint(ByteArrayOutputStream out, long i) {
        if (i < 0x80) {
            out.write((int) i);
        } else if (i < 0x4000) {
            out.write((int) ((i >> 8) | 0x80));
            out.write((int) (i & 0xFF));
        } else if (i < 0x200000) {
            out.write((int) ((i >> 16) | 0xC0));
            out.write((int) ((i >> 8) & 0xFF));
            out.write((int) (i & 0xFF));
        } else if (i < 0x10000000) {
            out.write((int) ((i >> 24) | 0xE0));
            out.write((int) ((i >> 16) & 0xFF));
            out.write((int) ((i >> 8) & 0xFF));
            out.write((int) (i & 0xFF));
        } else {
            out.write(0xF0);
            out.write((int) ((i >> 24) & 0xFF));
            out.write((int) ((i >> 16) & 0xFF));
            out.write((int) ((i >> 8) & 0xFF));
            out.write((int) (i & 0xFF));
        }
    }

    private static long[] readMumbleVarint(byte[] data, int pos) {
        int v = data[pos++] & 0xFF;
        if ((v & 0x80) == 0) {
            return new long[]{v, pos};
        } else if ((v & 0xC0) == 0x80) {
            long val = ((long) (v & 0x3F) << 8) | (data[pos++] & 0xFF);
            return new long[]{val, pos};
        } else if ((v & 0xE0) == 0xC0) {
            long val = ((long) (v & 0x1F) << 16) | ((data[pos++] & 0xFF) << 8) | (data[pos++] & 0xFF);
            return new long[]{val, pos};
        } else if ((v & 0xF0) == 0xE0) {
            long val = ((long) (v & 0x0F) << 24) | ((data[pos++] & 0xFF) << 16) | ((data[pos++] & 0xFF) << 8) | (data[pos++] & 0xFF);
            return new long[]{val, pos};
        } else {
            long val = ((long) (data[pos++] & 0xFF) << 24) | ((data[pos++] & 0xFF) << 16) | ((data[pos++] & 0xFF) << 8) | (data[pos++] & 0xFF);
            return new long[]{val, pos};
        }
    }

    private static int skipMumbleVarint(byte[] data, int pos) {
        int v = data[pos] & 0xFF;
        if ((v & 0x80) == 0) return pos + 1;
        if ((v & 0xC0) == 0x80) return pos + 2;
        if ((v & 0xE0) == 0xC0) return pos + 3;
        if ((v & 0xF0) == 0xE0) return pos + 4;
        return pos + 5;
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

        if (pingThread != null) {
            pingThread.interrupt();
            pingThread = null;
        }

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

        opusEncoder = null;
        opusDecoder = null;

        Log.i(TAG, "VoiceManager disconnected and audio/network resources released.");
    }
}
