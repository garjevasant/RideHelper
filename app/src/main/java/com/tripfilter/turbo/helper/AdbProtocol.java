package com.vasant.cab;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

/** Android Wireless Debugging TLS pairing client (SPAKE2 + AES-128-GCM). */
final class AdbPairing {
    private static final String EXPORT_LABEL = "adb-label\u0000";
    private static final int PEER_INFO_SIZE = 8192;
    private static final byte[] HKDF_INFO = ascii("adb pairing_auth aes-128-gcm key");

    private AdbPairing() {}

    static final class WrongCode extends Exception {
        WrongCode(String msg) { super(msg); }
    }

    interface Log {
        void step(String msg);
    }

    static String pair(String host, int port, String code, AdbKeys keys, String clientName, Log log) throws Exception {
        if (code == null || !code.matches("[0-9]{6}")) {
            throw new IllegalArgumentException("the pairing code has 6 digits");
        }
        Socket raw = new Socket();
        SSLSocket ssl = null;
        try {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setTcpNoDelay(true);
            raw.setSoTimeout(15000);
            if (log != null) log.step("pairing port " + port + " reached");

            ssl = (SSLSocket) keys.sslContext().getSocketFactory().createSocket(raw, host, port, true);
            ssl.setUseClientMode(true);
            ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
            ssl.startHandshake();
            if (log != null) log.step("TLS " + ssl.getSession().getProtocol() + " ok");

            byte[] password = AdbKeys.cat(ascii(code), exportKeyingMaterial(ssl, EXPORT_LABEL, 64));
            Spake2 spake = Spake2.client();
            byte[] rng = new byte[64];
            new SecureRandom().nextBytes(rng);
            byte[] ourMsg = spake.generateMsg(password, rng);

            OutputStream out = ssl.getOutputStream();
            DataInputStream in = new DataInputStream(ssl.getInputStream());
            out.write(AdbKeys.cat(header(0, ourMsg.length), ourMsg));
            out.flush();

            byte[] shared = spake.processMsg(readPacket(in, 0, "the phone's SPAKE2 message"));
            if (log != null) log.step("SPAKE2 messages exchanged");

            GcmPair gcm = new GcmPair(hkdf(shared, HKDF_INFO, 16));
            byte[] peerInfo = new byte[PEER_INFO_SIZE];
            peerInfo[0] = 0;
            byte[] pubBytes = ascii(keys.adbPublicKey(clientName));
            System.arraycopy(pubBytes, 0, peerInfo, 1, Math.min(pubBytes.length, PEER_INFO_SIZE - 2));
            byte[] enc = gcm.encrypt(peerInfo);
            out.write(AdbKeys.cat(header(1, enc.length), enc));
            out.flush();

            byte[] encryptedReply;
            try {
                encryptedReply = readPacket(in, 1, "the phone's answer");
            } catch (IOException e) {
                throw new WrongCode("the phone closed the connection: wrong or expired code (" + e.getClass().getSimpleName() + ")");
            }
            byte[] dec;
            try {
                dec = gcm.decrypt(encryptedReply);
            } catch (Exception e) {
                throw new WrongCode("could not decrypt phone answer: wrong pairing code");
            }
            if (dec.length != PEER_INFO_SIZE) {
                throw new IOException("unexpected peer info length " + dec.length);
            }
            int end = 1;
            while (end < dec.length && dec[end] != 0) end++;
            String peerId = new String(dec, 1, end - 1, StandardCharsets.UTF_8);
            if (log != null) log.step("paired, phone id " + peerId);
            return peerId;
        } finally {
            try {
                if (ssl != null) ssl.close();
                else raw.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static byte[] exportKeyingMaterial(SSLSocket socket, String label, int length) throws Exception {
        try {
            byte[] res = (byte[]) Class.forName("android.net.ssl.SSLSockets")
                .getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, Integer.TYPE)
                .invoke(null, socket, label, null, length);
            return check(res, length);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
        } catch (Throwable ignored) {
        }
        for (Class<?> cls = socket.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            try {
                Method m = cls.getDeclaredMethod("exportKeyingMaterial", String.class, byte[].class, Integer.TYPE);
                m.setAccessible(true);
                return check((byte[]) m.invoke(socket, label, null, length), length);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
            }
        }
        try {
            byte[] res = (byte[]) Class.forName("com.android.org.conscrypt.Conscrypt")
                .getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, Integer.TYPE)
                .invoke(null, socket, label, null, length);
            return check(res, length);
        } catch (Throwable t) {
            throw new Exception("TLS key export unavailable (" + t.getClass().getSimpleName() + ")");
        }
    }

    private static byte[] check(byte[] out, int len) throws Exception {
        if (out == null || out.length != len) {
            throw new Exception("TLS key export returned " + (out == null ? "null" : out.length + " bytes"));
        }
        return out;
    }

    private static byte[] header(int type, int len) {
        return new byte[]{1, (byte) type, (byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
    }

    private static byte[] readPacket(DataInputStream in, int expectedType, String label) throws IOException {
        byte[] hdr = new byte[6];
        in.readFully(hdr);
        int len = ((hdr[2] & 0xFF) << 24) | ((hdr[3] & 0xFF) << 16) | ((hdr[4] & 0xFF) << 8) | (hdr[5] & 0xFF);
        if (hdr[0] != 1) throw new IOException(label + ": unknown version " + (hdr[0] & 0xFF));
        if (hdr[1] != expectedType) throw new IOException(label + ": unexpected type " + (hdr[1] & 0xFF));
        if (len <= 0 || len > 16448) throw new IOException(label + ": bad size " + len);
        byte[] body = new byte[len];
        in.readFully(body);
        return body;
    }

    private static byte[] hkdf(byte[] ikm, byte[] info, int outLen) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        byte[] out = new byte[outLen];
        byte[] prev = new byte[0];
        int pos = 0;
        int counter = 1;
        while (pos < outLen) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(prev);
            mac.update(info);
            mac.update((byte) counter++);
            prev = mac.doFinal();
            int n = Math.min(prev.length, outLen - pos);
            System.arraycopy(prev, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    private static final class GcmPair {
        private final SecretKeySpec key;
        private long enc;
        private long dec;

        GcmPair(byte[] keyBytes) {
            this.key = new SecretKeySpec(keyBytes, "AES");
        }

        private static byte[] nonce(long seq) {
            byte[] iv = new byte[12];
            for (int i = 0; i < 8; i++) iv[i] = (byte) (seq >>> (i * 8));
            return iv;
        }

        byte[] encrypt(byte[] data) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce(enc++)));
            return c.doFinal(data);
        }

        byte[] decrypt(byte[] data) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce(dec++)));
            return c.doFinal(data);
        }
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}

/** Minimal ADB-over-TLS client for launching and maintaining the local TapDaemon shell helper. */
final class AdbConnection implements Closeable {
    static final int A_AUTH = 0x48545541;
    static final int A_CLSE = 0x45534C43;
    static final int A_CNXN = 0x4E584E43;
    static final int A_OKAY = 0x59414B4F;
    static final int A_OPEN = 0x4E45504F;
    static final int A_STLS = 0x534C5453;
    static final int A_STLS_VERSION = 0x01000000;
    static final int A_VERSION = 0x01000001;
    static final int A_WRTE = 0x45545257;
    static final int MAX_PAYLOAD = 1048576;

    private DataInputStream in;
    private OutputStream out;
    private Socket raw;
    private Socket sock;
    boolean tls;
    private int nextId = 1;
    private int maxData = 4096;

    interface Lines {
        void line(String line);
        void closed(String reason);
    }

    static final class NotTrusted extends IOException {
        NotTrusted(String msg) { super(msg); }
    }

    static final class Packet {
        final int cmd, arg0, arg1;
        final byte[] data;

        Packet(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data == null ? new byte[0] : data;
        }
    }

    private AdbConnection() {}

    static AdbConnection open(String host, int port, AdbKeys keys, int timeoutMs) throws IOException {
        AdbConnection conn = new AdbConnection();
        conn.raw = new Socket();
        try {
            conn.raw.connect(new InetSocketAddress(host, port), timeoutMs);
            conn.raw.setTcpNoDelay(true);
            conn.raw.setSoTimeout(timeoutMs);
            conn.sock = conn.raw;
            conn.in = new DataInputStream(conn.raw.getInputStream());
            conn.out = conn.raw.getOutputStream();
            conn.send(A_CNXN, A_VERSION, MAX_PAYLOAD, AdbPairing.ascii("host::\u0000"));
            Packet pkt = conn.read();
            if (pkt.cmd == A_STLS) {
                conn.send(A_STLS, A_STLS_VERSION, 0, null);
                try {
                    SSLSocket ssl = (SSLSocket) keys.sslContext().getSocketFactory()
                        .createSocket(conn.raw, host, port, true);
                    ssl.setUseClientMode(true);
                    ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
                    ssl.startHandshake();
                    conn.sock = ssl;
                    conn.tls = true;
                    conn.in = new DataInputStream(ssl.getInputStream());
                    conn.out = ssl.getOutputStream();
                    try {
                        pkt = conn.read();
                    } catch (SSLException e) {
                        throw new NotTrusted("key not trusted (" + e.getMessage() + ")");
                    } catch (EOFException e) {
                        throw new NotTrusted("connection closed after TLS: key not paired");
                    }
                } catch (NotTrusted e) {
                    throw e;
                } catch (SSLHandshakeException e) {
                    String msg = String.valueOf(e.getMessage()).toLowerCase(Locale.US);
                    if (msg.contains("certificate") || msg.contains("alert")) {
                        throw new NotTrusted("TLS refused (" + e.getMessage() + ")");
                    }
                    throw new IOException("TLS failed: " + e.getMessage(), e);
                } catch (Exception e) {
                    throw new IOException("TLS could not start: " + e.getMessage(), e);
                }
            }
            if (pkt.cmd == A_AUTH) {
                throw new IOException("port asks for USB auth rather than Wireless Debugging TLS");
            }
            if (pkt.cmd != A_CNXN) {
                throw new IOException("unexpected ADB response " + name(pkt.cmd));
            }
            conn.maxData = Math.max(4096, Math.min(MAX_PAYLOAD, pkt.arg1));
            return conn;
        } catch (IOException e) {
            conn.close();
            throw e;
        }
    }

    String exec(String cmd, int timeoutMs) throws IOException {
        if (cmd.indexOf(0) >= 0) throw new IOException("bad command");
        int localId = nextId++;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int oldTimeout = sock.getSoTimeout();
        sock.setSoTimeout(timeoutMs);
        try {
            send(A_OPEN, localId, 0, AdbPairing.ascii("exec:" + cmd + "\u0000"));
            int remoteId = 0;
            while (true) {
                Packet p = read();
                if (p.arg1 == localId || p.cmd == A_CNXN) {
                    if (p.cmd == A_OKAY) {
                        remoteId = p.arg0;
                    } else if (p.cmd == A_WRTE) {
                        buf.write(p.data, 0, p.data.length);
                        if (remoteId == 0) remoteId = p.arg0;
                        send(A_OKAY, localId, remoteId, null);
                        if (buf.size() > 262144) break;
                    } else if (p.cmd == A_CLSE) {
                        break;
                    }
                }
            }
            if (remoteId == 0 && buf.size() == 0) {
                throw new IOException("command refused by device");
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { sock.setSoTimeout(oldTimeout); } catch (Exception ignored) {}
        }
    }

    void stream(String cmd, final Lines lines) throws IOException {
        if (cmd.indexOf(0) >= 0) throw new IOException("bad command");
        final int localId = nextId++;
        sock.setSoTimeout(0);
        send(A_OPEN, localId, 0, AdbPairing.ascii("exec:" + cmd + "\u0000"));
        Thread t = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            String reason = "command ended";
            int remoteId = 0;
            try {
                while (true) {
                    Packet p = read();
                    if (p.arg1 == localId) {
                        if (p.cmd == A_OKAY) {
                            remoteId = p.arg0;
                        } else if (p.cmd == A_WRTE) {
                            if (remoteId == 0) remoteId = p.arg0;
                            send(A_OKAY, localId, remoteId, null);
                            sb.append(new String(p.data, StandardCharsets.UTF_8));
                            int nl;
                            while ((nl = sb.indexOf("\n")) >= 0) {
                                String line = sb.substring(0, nl).trim();
                                sb.delete(0, nl + 1);
                                if (!line.isEmpty()) lines.line(line);
                            }
                            if (sb.length() > 8192) sb.setLength(0);
                        } else if (p.cmd == A_CLSE) {
                            break;
                        }
                    }
                }
            } catch (Throwable th) {
                reason = "closed (" + th.getClass().getSimpleName() + ")";
            }
            String rem = sb.toString().trim();
            if (!rem.isEmpty()) lines.line(rem);
            lines.closed(reason);
        }, "tf-adb-stream");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        if (len > maxData && cmd != A_CNXN) throw new IOException("payload too large");
        long sum = 0;
        for (int i = 0; i < len; i++) sum += (data[i] & 0xFFL);
        byte[] pkt = new byte[24];
        le(pkt, 0, cmd);
        le(pkt, 4, arg0);
        le(pkt, 8, arg1);
        le(pkt, 12, len);
        le(pkt, 16, (int) sum);
        le(pkt, 20, ~cmd);
        if (len != 0) pkt = AdbKeys.cat(pkt, data);
        out.write(pkt);
        out.flush();
    }

    private Packet read() throws IOException {
        byte[] hdr = new byte[24];
        in.readFully(hdr);
        int cmd = le(hdr, 0);
        int arg0 = le(hdr, 4);
        int arg1 = le(hdr, 8);
        int len = le(hdr, 12);
        if (le(hdr, 20) != ~cmd) throw new IOException("bad adb packet magic");
        if (len < 0 || len > MAX_PAYLOAD) throw new IOException("bad adb packet size " + len);
        byte[] data = new byte[len];
        in.readFully(data);
        return new Packet(cmd, arg0, arg1, data);
    }

    static boolean looksLikeAdb(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            byte[] cnxn = AdbPairing.ascii("host::\u0000");
            long sum = 0;
            for (byte b : cnxn) sum += (b & 0xFFL);
            byte[] hdr = new byte[24];
            le(hdr, 0, A_CNXN);
            le(hdr, 4, A_VERSION);
            le(hdr, 8, MAX_PAYLOAD);
            le(hdr, 12, cnxn.length);
            le(hdr, 16, (int) sum);
            le(hdr, 20, ~A_CNXN);
            s.getOutputStream().write(AdbKeys.cat(hdr, cnxn));
            byte[] rep = new byte[24];
            new DataInputStream(s.getInputStream()).readFully(rep);
            int cmd = le(rep, 0);
            return le(rep, 20) == ~cmd && (cmd == A_STLS || cmd == A_AUTH || cmd == A_CNXN);
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static void le(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }

    private static int le(byte[] b, int o) {
        return ((b[o + 3] & 0xFF) << 24) | ((b[o + 2] & 0xFF) << 16) |
               ((b[o + 1] & 0xFF) << 8) | (b[o] & 0xFF);
    }

    private static String name(int cmd) {
        return "0x" + Integer.toHexString(cmd);
    }

    @Override
    public void close() {
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        try { if (raw != null) raw.close(); } catch (Exception ignored) {}
    }
}
