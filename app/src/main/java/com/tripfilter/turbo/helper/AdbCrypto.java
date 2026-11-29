package com.vasant.cab;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/** Minimal Ed25519 curve arithmetic used by ADB Wireless Debugging SPAKE2 pairing. */
final class Ed25519 {
    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    static final BigInteger L = BigInteger.ONE.shiftLeft(252).add(
        new BigInteger("27742317777372353535851937790883648493")
    );
    static final BigInteger D = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    static final BigInteger D2 = D.shiftLeft(1).mod(P);
    static final BigInteger SQRT_M1 = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    private static final BigInteger TWO = BigInteger.valueOf(2);
    static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    static final Point B = decode(hex("5866666666666666666666666666666666666666666666666666666666666666"));

    private Ed25519() {}

    static final class Point {
        final BigInteger x, y, z, t;

        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }

        Point add(Point other) {
            BigInteger a = y.subtract(x).multiply(other.y.subtract(other.x)).mod(P);
            BigInteger b = y.add(x).multiply(other.y.add(other.x)).mod(P);
            BigInteger c = t.multiply(D2).multiply(other.t).mod(P);
            BigInteger d = z.multiply(TWO).multiply(other.z).mod(P);
            BigInteger e = b.subtract(a);
            BigInteger f = d.subtract(c);
            BigInteger g = d.add(c);
            BigInteger h = b.add(a);
            return new Point(
                e.multiply(f).mod(P),
                g.multiply(h).mod(P),
                f.multiply(g).mod(P),
                e.multiply(h).mod(P)
            );
        }

        Point negate() {
            return new Point(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P));
        }

        Point mul(BigInteger scalar) {
            if (scalar.signum() < 0) throw new IllegalArgumentException("negative scalar");
            Point acc = IDENTITY;
            for (int bit = scalar.bitLength() - 1; bit >= 0; bit--) {
                acc = acc.add(acc);
                if (scalar.testBit(bit)) acc = acc.add(this);
            }
            return acc;
        }

        byte[] encode() {
            BigInteger zInv = z.modInverse(P);
            BigInteger xAffine = x.multiply(zInv).mod(P);
            byte[] out = le(y.multiply(zInv).mod(P), 32);
            if (xAffine.testBit(0)) out[31] = (byte) (out[31] | 0x80);
            return out;
        }
    }

    static Point point(BigInteger x, BigInteger y) {
        return new Point(x.mod(P), y.mod(P), BigInteger.ONE, x.multiply(y).mod(P));
    }

    static Point decode(byte[] encoded) {
        if (encoded == null || encoded.length != 32) return null;
        byte[] copy = encoded.clone();
        boolean xSign = (copy[31] & 0x80) != 0;
        copy[31] = (byte) (copy[31] & 0x7F);
        BigInteger y = fromLe(copy).mod(P);
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.multiply(v).multiply(v).mod(P);
        BigInteger x = u.multiply(v3).multiply(
            u.multiply(v3.multiply(v3).multiply(v).mod(P)).mod(P)
                .modPow(P.subtract(BigInteger.valueOf(5L)).shiftRight(3), P)
        ).mod(P);
        BigInteger vx2 = v.multiply(x).multiply(x).mod(P);
        if (!vx2.subtract(u).mod(P).equals(BigInteger.ZERO)) {
            if (!vx2.add(u).mod(P).equals(BigInteger.ZERO)) return null;
            x = x.multiply(SQRT_M1).mod(P);
        }
        if (x.testBit(0) != xSign) x = P.subtract(x).mod(P);
        return point(x, y);
    }

    static BigInteger reduce64(byte[] bytes) {
        return fromLe(bytes).mod(L);
    }

    static BigInteger fromLe(byte[] bytes) {
        byte[] be = new byte[bytes.length + 1];
        for (int i = 0; i < bytes.length; i++) {
            be[be.length - 1 - i] = bytes[i];
        }
        return new BigInteger(be);
    }

    static byte[] le(BigInteger value, int length) {
        byte[] be = value.toByteArray();
        byte[] out = new byte[length];
        for (int i = 0; i < length && i < be.length; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    static byte[] hex(String hex) {
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}

/** SPAKE2 key exchange over Ed25519 for Android Wireless Debugging pairing. */
final class Spake2 {
    private static final byte[] CLIENT_NAME = name("adb pair client");
    private static final byte[] SERVER_NAME = name("adb pair server");
    private static final Ed25519.Point M = Ed25519.decode(
        Ed25519.hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
    );
    private static final Ed25519.Point N = Ed25519.decode(
        Ed25519.hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")
    );

    private final boolean alice;
    private boolean done;
    private byte[] myMsg;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger priv;
    private byte[] pwHash;
    private BigInteger pwScalar;

    private Spake2(boolean alice, byte[] myName, byte[] theirName) {
        this.alice = alice;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    static Spake2 client() {
        return new Spake2(true, CLIENT_NAME, SERVER_NAME);
    }

    byte[] generateMsg(byte[] password, byte[] random64) throws Exception {
        if (myMsg != null) throw new IllegalStateException("message already generated");
        if (random64 == null || random64.length != 64) throw new IllegalArgumentException("need 64 random bytes");
        priv = Ed25519.reduce64(random64).shiftLeft(3);
        pwHash = MessageDigest.getInstance("SHA-512").digest(password);
        pwScalar = scalarFromHash(pwHash);
        myMsg = Ed25519.B.mul(priv).add((alice ? M : N).mul(pwScalar)).encode();
        return myMsg.clone();
    }

    private static BigInteger scalarFromHash(byte[] hash) {
        BigInteger r = Ed25519.reduce64(hash);
        BigInteger l = Ed25519.L;
        if (r.testBit(0)) r = r.add(l);
        BigInteger l2 = l.shiftLeft(1);
        if (r.testBit(1)) r = r.add(l2);
        if (r.testBit(2)) r = r.add(l2.shiftLeft(1));
        return r;
    }

    byte[] processMsg(byte[] theirMsg) throws Exception {
        if (myMsg == null) throw new IllegalStateException("generate the message first");
        if (done) throw new IllegalStateException("already processed");
        if (theirMsg == null || theirMsg.length != 32) throw new IllegalArgumentException("their message must be 32 bytes");
        Ed25519.Point point = Ed25519.decode(theirMsg);
        if (point == null) throw new IllegalArgumentException("their message is not a curve point");
        byte[] shared = point.add((alice ? N : M).mul(pwScalar).negate()).mul(priv).encode();
        MessageDigest md = MessageDigest.getInstance("SHA-512");
        if (alice) {
            lp(md, myName);
            lp(md, theirName);
            lp(md, myMsg);
            lp(md, theirMsg);
        } else {
            lp(md, theirName);
            lp(md, myName);
            lp(md, theirMsg);
            lp(md, myMsg);
        }
        lp(md, shared);
        lp(md, pwHash);
        done = true;
        return md.digest();
    }

    private static void lp(MessageDigest md, byte[] data) {
        long len = data.length;
        for (int i = 0; i < 8; i++) {
            md.update((byte) (len & 0xFF));
            len >>>= 8;
        }
        md.update(data);
    }

    private static byte[] name(String text) {
        byte[] out = new byte[text.length() + 1];
        for (int i = 0; i < text.length(); i++) out[i] = (byte) text.charAt(i);
        return out;
    }
}

/** RSA-2048 identity & self-signed X.509 certificate for local ADB TLS sessions. */
final class AdbKeys {
    final X509Certificate cert;
    final byte[] certDer;
    final PrivateKey priv;
    final RSAPublicKey pub;

    private AdbKeys(PrivateKey priv, RSAPublicKey pub, byte[] certDer) throws Exception {
        this.priv = priv;
        this.pub = pub;
        this.certDer = certDer;
        this.cert = (X509Certificate) CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(certDer));
    }

    static AdbKeys generate() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        return new AdbKeys(
            kp.getPrivate(),
            (RSAPublicKey) kp.getPublic(),
            selfSignedCert(kp.getPrivate(), (RSAPublicKey) kp.getPublic(), System.currentTimeMillis())
        );
    }

    static AdbKeys load(byte[] pkcs8, byte[] certBytes) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("RSA");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        if (!(priv instanceof RSAPrivateCrtKey)) throw new IllegalStateException("stored key has no public part");
        RSAPrivateCrtKey crt = (RSAPrivateCrtKey) priv;
        RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(
            new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent())
        );
        if (certBytes != null) {
            try {
                AdbKeys loaded = new AdbKeys(priv, pub, certBytes);
                if (loaded.cert.getPublicKey().equals(pub) ||
                    Arrays.equals(loaded.cert.getPublicKey().getEncoded(), pub.getEncoded())) {
                    return loaded;
                }
            } catch (Exception ignored) {
            }
        }
        return new AdbKeys(priv, pub, selfSignedCert(priv, pub, System.currentTimeMillis()));
    }

    byte[] pkcs8() {
        return priv.getEncoded();
    }

    String adbPublicKey(String name) {
        return Base64.getEncoder().encodeToString(adbKeyStruct(pub)) + " " + name;
    }

    String fingerprint() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(adbKeyStruct(pub));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format(Locale.US, "%02X", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    static byte[] adbKeyStruct(RSAPublicKey key) {
        BigInteger mod = key.getModulus();
        if (mod.bitLength() > 2048) throw new IllegalArgumentException("adb keys are RSA-2048");
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(mod.mod(two32).modInverse(two32));
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(mod);
        byte[] out = new byte[524];
        u32(out, 0, 64L);
        u32(out, 4, n0inv.longValue());
        System.arraycopy(Ed25519.le(mod, 256), 0, out, 8, 256);
        System.arraycopy(Ed25519.le(rr, 256), 0, out, 264, 256);
        u32(out, 520, key.getPublicExponent().longValue());
        return out;
    }

    private static void u32(byte[] dst, int offset, long val) {
        for (int i = 0; i < 4; i++) dst[offset + i] = (byte) (val >>> (i * 8));
    }

    SSLContext sslContext() throws Exception {
        final X509Certificate[] chain = {cert};
        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String keyType, Principal[] issuers) { return new String[]{"adb"}; }
            @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) { return "adb"; }
            @Override public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) { return "adb"; }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return null; }
            @Override public X509Certificate[] getCertificateChain(String alias) { return chain; }
            @Override public PrivateKey getPrivateKey(String alias) { return priv; }
        };
        X509TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] certs, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] certs, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx;
        try {
            ctx = SSLContext.getInstance("TLSv1.3");
        } catch (Exception e) {
            ctx = SSLContext.getInstance("TLS");
        }
        ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
        return ctx;
    }

    static byte[] selfSignedCert(PrivateKey priv, RSAPublicKey pub, long nowMs) throws Exception {
        byte[] alg = seq(oid("1.2.840.113549.1.1.11"), new byte[]{5, 0});
        byte[] dn = seq(rdn("2.5.4.6", "US", true), rdn("2.5.4.10", "Android", false), rdn("2.5.4.3", "Adb", false));
        byte[] validity = seq(time(nowMs - 86400000L), time(nowMs + 315360000000L));
        byte[] spki = pub.getEncoded();
        byte[] tbs = seq(
            tlv(160, new byte[]{2, 1, 2}),
            new byte[]{2, 1, 1},
            alg,
            dn,
            validity,
            dn,
            spki,
            tlv(163, seq(
                seq(oid("2.5.29.19"), new byte[]{1, 1, -1}, tlv(4, seq(new byte[]{1, 1, -1}))),
                seq(oid("2.5.29.15"), new byte[]{1, 1, -1}, tlv(4, new byte[]{3, 2, 1, -122})),
                seq(oid("2.5.29.14"), tlv(4, tlv(4, MessageDigest.getInstance("SHA-1").digest(spkiKeyBits(spki)))))
            ))
        );
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(priv);
        sig.update(tbs);
        byte[] rawSig = sig.sign();
        byte[] bitString = new byte[rawSig.length + 1];
        System.arraycopy(rawSig, 0, bitString, 1, rawSig.length);
        return seq(tbs, alg, tlv(3, bitString));
    }

    private static byte[] spkiKeyBits(byte[] spki) {
        int[] idx = new int[1];
        header(spki, idx);
        int algLen = header(spki, idx);
        idx[0] += algLen;
        int bitLen = header(spki, idx) - 1;
        if (bitLen <= 0 || idx[0] + 1 + bitLen > spki.length) {
            throw new IllegalStateException("Unexpected SPKI key bits length: " + bitLen);
        }
        byte[] bits = new byte[bitLen];
        System.arraycopy(spki, idx[0] + 1, bits, 0, bitLen);
        return bits;
    }

    private static int header(byte[] buf, int[] idx) {
        idx[0] += 1;
        int first = buf[idx[0]++] & 0xFF;
        if (first < 128) return first;
        int count = first & 0x7F;
        int len = 0;
        for (int i = 0; i < count; i++) {
            len = (len << 8) | (buf[idx[0]++] & 0xFF);
        }
        return len;
    }

    private static byte[] rdn(String oidStr, String value, boolean printable) {
        return tlv(49, seq(oid(oidStr), tlv(printable ? 19 : 12, value.getBytes(StandardCharsets.US_ASCII))));
    }

    private static byte[] time(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(23, sdf.format(new Date(ms)).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] oid(String oidStr) {
        String[] parts = oidStr.split("\\.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((Integer.parseInt(parts[0]) * 40) + Integer.parseInt(parts[1]));
        for (int i = 2; i < parts.length; i++) {
            long val = Long.parseLong(parts[i]);
            byte[] tmp = new byte[10];
            int count = 0;
            do {
                tmp[count++] = (byte) (val & 0x7F);
                val >>>= 7;
            } while (val != 0);
            for (int j = count - 1; j >= 0; j--) {
                out.write(tmp[j] | (j > 0 ? 0x80 : 0));
            }
        }
        return tlv(6, out.toByteArray());
    }

    private static byte[] seq(byte[]... items) {
        return tlv(48, cat(items));
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(129);
            out.write(len);
        } else if (len < 65536) {
            out.write(130);
            out.write(len >> 8);
            out.write(len & 0xFF);
        } else {
            out.write(131);
            out.write(len >> 16);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    static byte[] cat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] arr : arrays) out.write(arr, 0, arr.length);
        return out.toByteArray();
    }
}
