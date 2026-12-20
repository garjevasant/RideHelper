package com.vasant.cab;

import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared protocol helpers for TripFilter's local ADB shell TapDaemon. */
final class HelperProto {
    static final String LOG = "/data/local/tmp/tf_helper.log";
    static final String NICE_PREFIX = "tripfilter_";
    static final int PORT_MIN = 41000;
    static final int PORT_MAX = 48999;
    static final int VERSION = 4;
    private static final String[] SETTINGS = {
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale",
        "adb_wifi_enabled",
        "adb_enabled",
        "adb_allowed_connection_time",
        "development_settings_enabled",
        "mobile_data_always_active",
        "wifi_scan_throttle_enabled",
        "cached_apps_freezer"
    };
    private static final String[] SYSTEM_SETTINGS = {
        "min_refresh_rate",
        "peak_refresh_rate",
        "user_refresh_rate"
    };

    private HelperProto() {}

    static boolean settingAllowed(String key, String value) {
        if (key == null || value == null) return false;
        if ("cached_apps_freezer".equals(key)) {
            return "disabled".equals(value) || "enabled".equals(value) || "device_default".equals(value);
        }
        if (!value.matches("[0-9]{1,4}(\\.[0-9]{1,3})?")) return false;
        for (String allowed : SETTINGS) {
            if (allowed.equals(key)) return true;
        }
        return false;
    }

    static boolean systemSettingAllowed(String key, String value) {
        if (key == null || value == null || !value.matches("[0-9]{1,4}(\\.[0-9]{1,3})?")) return false;
        for (String allowed : SYSTEM_SETTINGS) {
            if (allowed.equals(key)) return true;
        }
        return false;
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 15, 16));
            sb.append(Character.forDigit(b & 15, 16));
        }
        return sb.toString();
    }

    static byte[] unhex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) return null;
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static byte[] random(int len) {
        byte[] out = new byte[len];
        new SecureRandom().nextBytes(out);
        return out;
    }

    static byte[] hmac(byte[] key, byte[] msg) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] k = key.length > 64 ? md.digest(key) : key;
            byte[] block = new byte[64];
            System.arraycopy(k, 0, block, 0, k.length);
            byte[] ipad = new byte[64];
            byte[] opad = new byte[64];
            for (int i = 0; i < 64; i++) {
                ipad[i] = (byte) (block[i] ^ 0x36);
                opad[i] = (byte) (block[i] ^ 0x5C);
            }
            md.reset();
            md.update(ipad);
            md.update(msg);
            byte[] inner = md.digest();
            md.reset();
            md.update(opad);
            md.update(inner);
            return md.digest();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) diff |= (a[i] ^ b[i]);
        return diff == 0;
    }

    static String answer(byte[] token, String challengeHex) {
        byte[] challenge = unhex(challengeHex);
        return challenge == null ? "" : hex(hmac(token, challenge));
    }

    static String startCommand(String apkPath, String mainClass, int port, int uid, String tokenHex) {
        if (!safe(apkPath, mainClass, port, uid, tokenHex)) return null;
        return "N=" + NICE_PREFIX + "; pkill -f \"${N}helper\" 2>/dev/null; sleep 0.3; " +
            "S=; command -v setsid >/dev/null 2>&1 && S=setsid; " +
            "H=; command -v nohup >/dev/null 2>&1 && H=nohup; trap '' HUP; cd /; " +
            "export CLASSPATH='" + apkPath + "'; " +
            "$H $S app_process /system/bin --nice-name=${N}helper " + mainClass + " serve " + port + " " + uid + " " + tokenHex +
            " > " + LOG + " 2>&1 < /dev/null & P=$!; i=0; " +
            "while [ $i -lt 40 ]; do grep -q READY " + LOG + " 2>/dev/null && break; kill -0 $P 2>/dev/null || break; sleep 0.15; i=$((i+1)); done; " +
            "if grep -q READY " + LOG + " 2>/dev/null; then W=ready; elif kill -0 $P 2>/dev/null; then W=starting; else W=gone; fi; " +
            "echo \"TF_STARTED $P $W: $(head -c 300 " + LOG + " 2>/dev/null | tr '\\n' '|')\"";
    }

    static String foregroundCommand(String apkPath, String mainClass, int port, int uid, String tokenHex) {
        if (!safe(apkPath, mainClass, port, uid, tokenHex)) return null;
        return "N=" + NICE_PREFIX + "; pkill -f \"${N}helper\" 2>/dev/null; sleep 0.3; trap '' HUP; cd /; " +
            "export CLASSPATH='" + apkPath + "'; echo TF_FG_START; " +
            "exec app_process /system/bin --nice-name=${N}helper " + mainClass + " serve " + port + " " + uid + " " + tokenHex + " 2>&1";
    }

    private static boolean safe(String apk, String cls, int port, int uid, String token) {
        return apk != null && apk.matches("[A-Za-z0-9_./~=+\\-]+") &&
               cls != null && cls.matches("[A-Za-z0-9_.$]+") &&
               port >= 1024 && port <= 65535 &&
               uid >= 1000 &&
               token != null && token.matches("[0-9a-f]{64}");
    }

    static String[] parseCode(String raw) {
        if (raw == null) return null;
        String sanitized = raw.replaceAll("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b", " ");
        String[] parts = sanitized.trim().replaceAll("[^0-9 :]", " ").replace(':', ' ').trim().split("\\s+");
        String code = "";
        String port = "";
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (p.matches("[0-9]{6}") && code.isEmpty()) {
                code = p;
                continue;
            }
            if (p.matches("[0-9]{4,5}") && port.isEmpty()) {
                int pNum = Integer.parseInt(p);
                if (pNum >= 1024 && pNum <= 65535) {
                    port = p;
                    continue;
                }
            }
            if (code.length() < 6 && code.length() + p.length() <= 6) {
                code += p;
                continue;
            }
            return null;
        }
        if (code.length() != 6) return null;
        return new String[]{code, port};
    }
}

/**
 * Shell-privileged input daemon started via Wireless Debugging app_process.
 * Injects real touchscreen MotionEvents through IInputManager so driver apps
 * (Ola / Uber) do not drop Accessibility-flagged synthetic clicks.
 */
public final class TapDaemon {
    private static Method inject;
    private static Object inputManager;
    private static volatile long realUntil;
    private static int refused;
    private static int heroSkips;
    private static byte[] token;
    private static String path = "";
    private static int reported = 0;
    private static final AtomicInteger THREAD_ID = new AtomicInteger();
    private static final ThreadFactory URGENT_FACTORY = runnable -> {
        Thread thread = new Thread(() -> {
            urgent();
            runnable.run();
        }, "tf-tap-" + THREAD_ID.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    };
    private static final ScheduledExecutorService UP = Executors.newScheduledThreadPool(2, URGENT_FACTORY);
    private static final ExecutorService HERO = Executors.newSingleThreadExecutor(URGENT_FACTORY);
    private static final ExecutorService SETTINGS_EXEC = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "tf-settings");
        thread.setDaemon(true);
        return thread;
    });
    private static int heroReported = 0;
    private static final AtomicBoolean HERO_BUSY = new AtomicBoolean();
    private static final Object CMD = new Object();
    private static final CopyOnWriteArrayList<OutputStream> CLIENTS = new CopyOnWriteArrayList<>();
    private static int devId = Integer.MIN_VALUE;
    private static int heroFails = 0;
    private static long heroOffUntil = 0;

    public static void main(String[] args) throws Exception {
        if (args.length >= 4 && "serve".equals(args[0])) {
            serve(args);
            return;
        }
        if (!setup()) {
            say("ERR setup");
            return;
        }
        warmUp();
        say("READY via " + path);
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = br.readLine()) != null) {
            handle(line.trim(), null);
        }
        UP.shutdownNow();
    }

    private static void serve(String[] args) {
        int port;
        try {
            port = Integer.parseInt(args[1]);
            token = HelperProto.unhex(args[3]);
        } catch (Throwable t) {
            port = 0;
        }
        if (port <= 0 || token == null || token.length != 32) {
            say("ERR bad arguments");
            System.exit(2);
            return;
        }
        try {
            Class.forName("android.system.Os").getMethod("setsid").invoke(null);
        } catch (Throwable ignored) {}

        say("START pid " + Process.myPid() + " uid " + Process.myUid() + " version " + HelperProto.VERSION);
        if (!setup()) {
            say("ERR setup: shell touch injection unavailable");
        }
        warmUp();

        ServerSocket server = null;
        for (int attempt = 0; attempt < 25 && server == null; attempt++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
                server = s;
            } catch (Throwable t) {
                if (attempt == 0) say("WARN port " + port + " busy, retrying");
                try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
            }
        }
        if (server == null) {
            say("ERR port " + port + " stays busy");
            System.exit(3);
            return;
        }

        say("READY via " + path + " on 127.0.0.1:" + port);
        while (true) {
            try {
                final Socket client = server.accept();
                Thread t = new Thread(() -> handleClient(client), "tf-client");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                try { Thread.sleep(50L); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void handleClient(Socket socket) {
        urgent();
        OutputStream out = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(4000);
            out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            byte[] challenge = HelperProto.random(16);
            send(out, "TF " + HelperProto.VERSION + " " + HelperProto.hex(challenge));
            String auth = in.readLine();
            if (auth != null && auth.startsWith("A ") &&
                HelperProto.same(HelperProto.unhex(auth.substring(2).trim()), HelperProto.hmac(token, challenge))) {
                socket.setSoTimeout(0);
                send(out, "OK " + HelperProto.VERSION + " " + Process.myPid() + " " + (inject != null ? path : "none"));
                CLIENTS.add(out);
                String cmd;
                while ((cmd = in.readLine()) != null) {
                    handle(cmd.trim(), out);
                }
            } else if (refused++ < 5) {
                say("WARN unauthorized connection refused");
            }
        } catch (Throwable ignored) {
        } finally {
            if (out != null) CLIENTS.remove(out);
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static void send(OutputStream out, String line) throws IOException {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (out) {
            out.write(bytes);
            out.flush();
        }
    }

    private static void handle(String cmd, OutputStream out) {
        if (cmd.isEmpty()) return;
        synchronized (CMD) {
            try {
                String[] parts = cmd.split(" ");
                if ("H".equals(parts[0])) {
                    final float x = Float.parseFloat(parts[1]);
                    final float y = Float.parseFloat(parts[2]);
                    long liftWaitMs = realUntil - SystemClock.uptimeMillis();
                    if (liftWaitMs > 120L) {
                        if (heroSkips++ < 5) say("WARN fast tap skipped: a held finger remains down for " + liftWaitMs + " ms");
                        return;
                    }
                    if (liftWaitMs > 0L) Thread.sleep(liftWaitMs);
                    if (HERO_BUSY.compareAndSet(false, true)) {
                        try {
                            HERO.execute(() -> {
                                try {
                                    heroTap(x, y);
                                } finally {
                                    HERO_BUSY.set(false);
                                }
                            });
                        } catch (Throwable t) {
                            HERO_BUSY.set(false);
                            throw t;
                        }
                    }
                    return;
                }
                if ("T".equals(parts[0])) {
                    long hold = Math.max(10L, Math.min(400L, Long.parseLong(parts[3])));
                    touch(Float.parseFloat(parts[1]), Float.parseFloat(parts[2]), hold);
                    return;
                }
                if ("P".equals(parts[0])) {
                    answer(out, "PONG " + HelperProto.VERSION);
                    return;
                }
                if ("G".equals(parts[0]) && parts.length == 3) {
                    final String sKey = parts[1];
                    final String sVal = parts[2];
                    SETTINGS_EXEC.execute(() -> {
                        int rc = -1;
                        if (HelperProto.settingAllowed(sKey, sVal)) {
                            try {
                                String[] cmdArgs = new String[]{"settings", "put", "global", sKey, sVal};
                                rc = Runtime.getRuntime().exec(cmdArgs).waitFor();
                            } catch (Throwable t) {
                                say("ERR settings " + t);
                            }
                        }
                        answer(out, "G " + rc);
                    });
                    return;
                }
                if ("Y".equals(parts[0]) && parts.length == 3) {
                    final String sKey = parts[1];
                    final String sVal = parts[2];
                    SETTINGS_EXEC.execute(() -> {
                        int rc = -1;
                        if (HelperProto.systemSettingAllowed(sKey, sVal)) {
                            try {
                                rc = Runtime.getRuntime().exec(
                                    new String[]{"settings", "put", "system", sKey, sVal}
                                ).waitFor();
                            } catch (Throwable t) {
                                say("ERR sys settings " + t);
                            }
                        }
                        answer(out, "Y " + rc);
                    });
                    return;
                }
                if ("Q".equals(parts[0])) {
                    say("STOP requested");
                    answer(out, "BYE");
                    UP.shutdownNow();
                    System.exit(0);
                }
            } catch (Throwable t) {
                say("ERR " + t);
            }
        }
    }

    private static void answer(OutputStream out, String line) {
        if (out == null) {
            System.out.println(line);
            System.out.flush();
        } else {
            try { send(out, line); } catch (Throwable ignored) {}
        }
    }

    private static void say(String line) {
        synchronized (System.out) {
            System.out.println(line);
            System.out.flush();
        }
        for (OutputStream out : CLIENTS) {
            try { send(out, line); } catch (Throwable ignored) { CLIENTS.remove(out); }
        }
    }

    private static boolean setup() {
        try {
            Object svc = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "input");
            inputManager = Class.forName("android.hardware.input.IInputManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, (IBinder) svc);
            inject = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, Integer.TYPE);
            path = "IInputManager";
            return true;
        } catch (Throwable t1) {
            try {
                Class<?> cls = Class.forName("android.hardware.input.InputManager");
                inputManager = cls.getMethod("getInstance").invoke(null);
                inject = cls.getMethod("injectInputEvent", InputEvent.class, Integer.TYPE);
                path = "InputManager";
                return true;
            } catch (Throwable t2) {
                say("ERR setup: " + t2);
                return false;
            }
        }
    }

    private static void warmUp() {
        long started = SystemClock.uptimeMillis();
        try {
            touchDevice();
            for (int i = 0; i < 3; i++) {
                MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                pp.id = 0;
                pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
                MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                pc.x = 1.0f;
                pc.y = 1.0f;
                pc.pressure = 1.0f;
                pc.size = 1.0f;
                long now = SystemClock.uptimeMillis();
                MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_DOWN, 1,
                    new MotionEvent.PointerProperties[]{pp},
                    new MotionEvent.PointerCoords[]{pc},
                    0, 0, 1.0f, 1.0f, touchDevice(), 0, InputDevice.SOURCE_TOUCHSCREEN, 0
                ).recycle();
            }
            if (inject != null) inject.setAccessible(true);
        } catch (Throwable t) {
            say("WARN touch warm-up: " + t);
        }
        say("OK ready for first touch in " + (SystemClock.uptimeMillis() - started) + " ms");
    }

    private static void urgent() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Throwable ignored) {}
    }

    private static void touch(final float x, final float y, final long holdMs) {
        long deadline = SystemClock.uptimeMillis() + 40L;
        while (HERO_BUSY.get() && SystemClock.uptimeMillis() < deadline) {
            try { Thread.sleep(1L); } catch (InterruptedException ignored) {}
        }
        long liftWaitMs = realUntil - SystemClock.uptimeMillis();
        if (liftWaitMs > 0L && liftWaitMs <= 410L) {
            try { Thread.sleep(liftWaitMs); } catch (InterruptedException ignored) {}
        }
        realUntil = SystemClock.uptimeMillis() + holdMs + 2L;
        final long downTime = SystemClock.uptimeMillis();
        final boolean downOk = sendMotion(MotionEvent.ACTION_DOWN, x, y, downTime, downTime);
        UP.schedule(() -> {
            boolean upOk = sendMotion(MotionEvent.ACTION_UP, x, y, downTime, SystemClock.uptimeMillis());
            if (downOk && upOk) {
                if (reported++ < 3) {
                    say("OK touch injected at " + ((int) x) + "," + ((int) y) + " hold " + holdMs + " ms");
                }
            } else {
                say("ERR inject refused (down=" + downOk + ", up=" + upOk + "), falling back to input tap");
                shellTap(x, y);
            }
        }, holdMs, TimeUnit.MILLISECONDS);
    }

    private static int touchDevice() {
        if (devId != Integer.MIN_VALUE) return devId;
        devId = 0;
        try {
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice dev = InputDevice.getDevice(id);
                if (dev != null &&
                    (dev.getSources() & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN &&
                    !dev.isVirtual()) {
                    devId = id;
                    break;
                }
            }
        } catch (Throwable ignored) {}
        say("touch device id " + devId);
        return devId;
    }

    private static boolean sendMotion(int action, float x, float y, long downTime, long eventTime) {
        MotionEvent ev = null;
        try {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = x;
            pc.y = y;
            pc.pressure = action == MotionEvent.ACTION_UP ? 0.0f : 1.0f;
            pc.size = 0.05f;
            pc.touchMajor = 28.0f;
            pc.touchMinor = 24.0f;
            pc.toolMajor = 28.0f;
            pc.toolMinor = 24.0f;
            ev = MotionEvent.obtain(
                downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                0, 0, 1.0f, 1.0f, touchDevice(), 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            Object res = inject.invoke(inputManager, ev, 0);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            say("ERR inject " + t);
            return false;
        } finally {
            if (ev != null) ev.recycle();
        }
    }

    private static void heroTap(float x, float y) {
        long now = SystemClock.uptimeMillis();
        if (now < heroOffUntil) {
            HERO_BUSY.set(false);
            touch(x, y, 20L);
            return;
        }
        boolean down = sendHero(MotionEvent.ACTION_DOWN, x, y, now, now, 1);
        long upTime = Math.max(now + 2L, SystemClock.uptimeMillis());
        boolean up = down && sendHero(MotionEvent.ACTION_UP, x, y, now, upTime, 1);
        if (down && !up) {
            up = sendHero(MotionEvent.ACTION_UP, x, y, now, Math.max(now + 2L, SystemClock.uptimeMillis()), 0);
            if (!up) sendHero(MotionEvent.ACTION_CANCEL, x, y, now, Math.max(now + 2L, SystemClock.uptimeMillis()), 0);
        }
        if (down && up) {
            heroFails = 0;
            if (heroReported++ < 3) say("OK fast tap injected at " + ((int) x) + "," + ((int) y));
            return;
        }
        heroFails++;
        if (heroFails >= 2) {
            heroOffUntil = SystemClock.uptimeMillis() + 60_000L;
            say("ERR inject fast tap refused twice (down=" + down + ", up=" + up + "); using normal touch for 60 s");
            heroFails = 0;
        } else {
            say("ERR inject fast tap refused (down=" + down + ", up=" + up + "); using normal touch fallback");
        }
        HERO_BUSY.set(false);
        touch(x, y, 20L);
    }

    private static boolean sendHero(int action, float x, float y, long downTime, long eventTime, int mode) {
        MotionEvent ev = null;
        try {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = x;
            pc.y = y;
            pc.pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0.0f : 1.0f;
            pc.size = 0.05f;
            pc.touchMajor = 28.0f;
            pc.touchMinor = 24.0f;
            pc.toolMajor = 28.0f;
            pc.toolMinor = 24.0f;
            ev = MotionEvent.obtain(
                downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                0, 0, 1.0f, 1.0f, touchDevice(), 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            Object res = inject.invoke(inputManager, ev, mode);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            say("ERR inject fast-tap exception: " + t.getClass().getSimpleName());
            return false;
        } finally {
            if (ev != null) ev.recycle();
        }
    }

    private static void shellTap(final float x, final float y) {
        new Thread(() -> {
            try {
                Runtime.getRuntime().exec(
                    new String[]{"input", "tap", String.valueOf((int) x), String.valueOf((int) y)}
                ).waitFor();
            } catch (Throwable t) {
                say("ERR input tap " + t);
            }
        }).start();
    }
}
