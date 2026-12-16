package org.gbos.pilot.workspace;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lean, decoration-free, zero-focus-steal Android 17 Virtual Workspace host for Agent Pilot.
 * - No StatusBar, no Taskbar, no Secondary Launcher (pure full-bleed app surface by default)
 * - OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED (never steals focus/cursor from Display #0)
 * - Zero-CPU cached frame encoding keyed by frameCount
 * - Loopback-only HTTP server on 127.0.0.1:7691
 */
public final class PilotWorkspaceDaemon {

    // Android 17 DisplayManager.VIRTUAL_DISPLAY_FLAG_*
    private static final int FLAG_PUBLIC = 1;
    private static final int FLAG_OWN_CONTENT_ONLY = 8;
    private static final int FLAG_SUPPORTS_TOUCH = 64;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 256;
    private static final int FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 512;
    private static final int FLAG_TRUSTED = 1024;
    private static final int FLAG_OWN_DISPLAY_GROUP = 2048;
    private static final int FLAG_ALWAYS_UNLOCKED = 4096;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 8192;
    private static final int FLAG_OWN_FOCUS = 16384;
    private static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 65536;

    private static final int DEFAULT_PORT = 7691;
    private static final String DISPLAY_NAME = "AgentWorkspace";

    private int width = 1600;
    private int height = 1000;
    private int dpi = 200;
    private int port = DEFAULT_PORT;
    private boolean withDecor = false;

    private volatile boolean running = true;
    private volatile int displayId = -1;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread imageThread;
    private Handler imageHandler;

    private final Object frameLock = new Object();
    private Bitmap latestBitmap = null;
    private final AtomicLong frameCount = new AtomicLong(0);
    private final AtomicLong lastFrameTs = new AtomicLong(0);

    // Cached encoded bytes keyed by frameCount (zero CPU re-encode when idle!)
    private long cachedPngFrame = -1;
    private byte[] cachedPngBytes = null;
    private long cachedJpgFrame = -1;
    private byte[] cachedJpgBytes = null;

    private ServerSocket serverSocket;
    private ExecutorService httpPool;

    // Lazy-initialized Android 17 InputManagerGlobal for direct stylus/mouse/modifier injection
    private volatile Object inputManagerObj;
    private volatile Method injectInputMethod;
    private volatile Method setDisplayIdMethod;
    private final Object inputLock = new Object();

    public static void main(String[] args) throws Exception {
        PilotWorkspaceDaemon daemon = new PilotWorkspaceDaemon();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--width":
                    if (i + 1 < args.length) daemon.width = Integer.parseInt(args[++i]);
                    break;
                case "--height":
                    if (i + 1 < args.length) daemon.height = Integer.parseInt(args[++i]);
                    break;
                case "--dpi":
                    if (i + 1 < args.length) daemon.dpi = Integer.parseInt(args[++i]);
                    break;
                case "--port":
                    if (i + 1 < args.length) daemon.port = Integer.parseInt(args[++i]);
                    break;
                case "--decor":
                    daemon.withDecor = true;
                    break;
                default:
                    break;
            }
        }
        daemon.run();
    }

    private void run() throws Exception {
        Looper.prepareMainLooper();

        imageThread = new HandlerThread("AgentWorkspace-Frames");
        imageThread.start();
        imageHandler = new Handler(imageThread.getLooper());

        createHeadlessDisplay();

        Runtime.getRuntime().addShutdownHook(new Thread(this::cleanup));

        startHttpServer();
        System.out.println("READY displayId=" + displayId + " size=" + width + "x" + height + " dpi=" + dpi + " decor=" + withDecor + " port=" + port);
        System.out.flush();

        Looper.loop();
    }

    private void createHeadlessDisplay() throws Exception {
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(this::onImageAvailable, imageHandler);

        int flags = FLAG_PUBLIC
                | FLAG_OWN_CONTENT_ONLY
                | FLAG_SUPPORTS_TOUCH
                | FLAG_DESTROY_CONTENT_ON_REMOVAL
                | FLAG_TRUSTED
                | FLAG_OWN_DISPLAY_GROUP
                | FLAG_ALWAYS_UNLOCKED
                | FLAG_TOUCH_FEEDBACK_DISABLED
                | FLAG_OWN_FOCUS
                | FLAG_STEAL_TOP_FOCUS_DISABLED;
        if (withDecor) {
            flags |= FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
        }

        Class<?> builderCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Constructor<?> ctor = builderCls.getConstructor(String.class, int.class, int.class, int.class);
        Object builder = ctor.newInstance(DISPLAY_NAME, width, height, dpi);
        builderCls.getMethod("setFlags", int.class).invoke(builder, flags);
        builderCls.getMethod("setSurface", android.view.Surface.class).invoke(builder, imageReader.getSurface());
        try {
            builderCls.getMethod("setHomeSupported", boolean.class).invoke(builder, withDecor);
        } catch (Throwable ignored) {
        }
        try {
            builderCls.getMethod("setIgnoreActivitySizeRestrictions", boolean.class).invoke(builder, true);
        } catch (Throwable ignored) {
        }
        try {
            builderCls.getMethod("setUniqueId", String.class).invoke(builder, "gbos:workspace:1");
        } catch (Throwable ignored) {
        }
        VirtualDisplayConfig config = (VirtualDisplayConfig) builderCls.getMethod("build").invoke(builder);

        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = atCls.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

        Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = dmgCls.getMethod("getInstance").invoke(null);
        Method createMethod = dmgCls.getMethod(
                "createVirtualDisplay",
                Context.class,
                Class.forName("android.media.projection.MediaProjection"),
                VirtualDisplayConfig.class,
                VirtualDisplay.Callback.class,
                Executor.class
        );

        Executor exec = Runnable::run;
        virtualDisplay = (VirtualDisplay) createMethod.invoke(dmg, sysCtx, null, config, null, exec);
        if (virtualDisplay == null || virtualDisplay.getDisplay() == null) {
            throw new IllegalStateException("createVirtualDisplay returned null");
        }
        displayId = virtualDisplay.getDisplay().getDisplayId();
    }

    private void onImageAvailable(ImageReader reader) {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return;
            int w = img.getWidth();
            int h = img.getHeight();
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;

            Bitmap raw = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            raw.copyPixelsFromBuffer(buf);
            Bitmap cropped = (rowPadding == 0) ? raw : Bitmap.createBitmap(raw, 0, 0, w, h);
            if (cropped != raw) raw.recycle();

            synchronized (frameLock) {
                if (latestBitmap != null && !latestBitmap.isRecycled()) {
                    latestBitmap.recycle();
                }
                latestBitmap = cropped;
            }
            frameCount.incrementAndGet();
            lastFrameTs.set(System.currentTimeMillis());
        } catch (Throwable ignored) {
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private byte[] encodeFrame(boolean isPng) {
        long curFrame = frameCount.get();
        synchronized (frameLock) {
            if (isPng && cachedPngFrame == curFrame && cachedPngBytes != null) {
                return cachedPngBytes;
            }
            if (!isPng && cachedJpgFrame == curFrame && cachedJpgBytes != null) {
                return cachedJpgBytes;
            }
        }

        Bitmap copy = null;
        synchronized (frameLock) {
            if (latestBitmap != null && !latestBitmap.isRecycled()) {
                copy = latestBitmap.copy(Bitmap.Config.ARGB_8888, false);
            }
        }
        if (copy == null) {
            copy = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            copy.eraseColor(0xFF10131A);
        }
        byte[] bytes;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(96 * 1024);
            copy.compress(isPng ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, isPng ? 100 : 78, bos);
            bytes = bos.toByteArray();
        } finally {
            copy.recycle();
        }
        synchronized (frameLock) {
            if (isPng) {
                cachedPngFrame = curFrame;
                cachedPngBytes = bytes;
            } else {
                cachedJpgFrame = curFrame;
                cachedJpgBytes = bytes;
            }
        }
        return bytes;
    }

    private void startHttpServer() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
        httpPool = Executors.newFixedThreadPool(4);
        Thread acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket s = serverSocket.accept();
                    s.setSoTimeout(15000);
                    httpPool.execute(() -> handleClient(s));
                } catch (IOException e) {
                    if (running) System.err.println("accept err: " + e.getMessage());
                }
            }
        }, "AgentWorkspace-Http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String reqLine = readAsciiLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String fullPath = parts[1];

            int contentLen = 0;
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0 && "content-length".equalsIgnoreCase(line.substring(0, c).trim())) {
                    try { contentLen = Integer.parseInt(line.substring(c + 1).trim()); } catch (Exception ignored) {}
                }
            }
            byte[] reqBody = null;
            if (contentLen > 0 && contentLen < 1024 * 1024) {
                reqBody = new byte[contentLen];
                int off = 0;
                while (off < contentLen) {
                    int n = in.read(reqBody, off, contentLen - off);
                    if (n < 0) break;
                    off += n;
                }
            }

            String path = fullPath;
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) path = fullPath.substring(0, qIdx);

            if ("GET".equals(method) && ("/status".equals(path) || "/health".equals(path))) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("version", "2.2");
                o.put("running", running);
                o.put("displayId", displayId);
                o.put("name", DISPLAY_NAME);
                o.put("width", width);
                o.put("height", height);
                o.put("dpi", dpi);
                o.put("decor", withDecor);
                o.put("port", port);
                o.put("pid", Process.myPid());
                o.put("inputInjection", true);
                o.put("frameCount", frameCount.get());
                o.put("lastFrameTs", lastFrameTs.get());
                writeBytes(out, 200, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("POST".equals(method) && "/input".equals(path)) {
                String rawJson = (reqBody != null) ? new String(reqBody, StandardCharsets.UTF_8) : "{}";
                JSONObject body = new JSONObject(rawJson.isEmpty() ? "{}" : rawJson);
                JSONObject res = handleInputInjection(body);
                writeBytes(out, res.optBoolean("ok", false) ? 200 : 400,
                        "application/json; charset=utf-8",
                        res.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("GET".equals(method) && "/frame.png".equals(path)) {
                writeBytes(out, 200, "image/png", encodeFrame(true));
                return;
            }
            if ("GET".equals(method) && "/frame.jpg".equals(path)) {
                writeBytes(out, 200, "image/jpeg", encodeFrame(false));
                return;
            }
            if ("GET".equals(method) && ("/view".equals(path) || "/".equals(path))) {
                writeBytes(out, 200, "text/html; charset=utf-8", buildViewerHtml().getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("POST".equals(method) && "/stop".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("stopping", true);
                o.put("displayId", displayId);
                writeBytes(out, 200, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
                new Thread(() -> {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                    cleanup();
                    System.exit(0);
                }).start();
                return;
            }

            writeBytes(out, 404, "application/json", "{\"ok\":false,\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    // ---------------- Direct Stylus & Desktop Mouse Input Injection ----------------

    private void ensureInputManager() throws Exception {
        if (inputManagerObj != null && injectInputMethod != null && setDisplayIdMethod != null) return;
        synchronized (inputLock) {
            if (inputManagerObj != null) return;
            Object im;
            try {
                Class<?> img = Class.forName("android.hardware.input.InputManagerGlobal");
                im = img.getMethod("getInstance").invoke(null);
            } catch (Throwable t) {
                Class<?> imc = Class.forName("android.hardware.input.InputManager");
                im = imc.getMethod("getInstance").invoke(null);
            }
            injectInputMethod = im.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            setDisplayIdMethod = MotionEvent.class.getMethod("setDisplayId", int.class);
            inputManagerObj = im;
        }
    }

    private boolean injectMotion(MotionEvent ev, int targetDisplayId) throws Exception {
        try {
            setDisplayIdMethod.invoke(ev, targetDisplayId);
            return (Boolean) injectInputMethod.invoke(inputManagerObj, ev, 0);
        } finally {
            ev.recycle();
        }
    }

    private static int parseMetaState(String meta) {
        if (meta == null || meta.trim().isEmpty()) return 0;
        int state = 0;
        for (String tok : meta.toLowerCase(Locale.ROOT).split("[+,|\\s]+")) {
            switch (tok.trim()) {
                case "ctrl":
                case "control":
                    state |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                    break;
                case "shift":
                    state |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
                    break;
                case "alt":
                    state |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
                    break;
                case "meta":
                case "win":
                case "super":
                    state |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
                    break;
                default:
                    break;
            }
        }
        return state;
    }

    private static int parseMouseButton(String btn) {
        if (btn == null) return MotionEvent.BUTTON_PRIMARY;
        switch (btn.trim().toLowerCase(Locale.ROOT)) {
            case "right":
            case "secondary":
                return MotionEvent.BUTTON_SECONDARY;
            case "middle":
            case "tertiary":
                return MotionEvent.BUTTON_TERTIARY;
            case "back":
                return MotionEvent.BUTTON_BACK;
            case "forward":
                return MotionEvent.BUTTON_FORWARD;
            default:
                return MotionEvent.BUTTON_PRIMARY;
        }
    }

    private static MotionEvent buildStylusEvent(long downTime, long eventTime, int action,
            float x, float y, float pressure, float tilt, float orientation, int metaState) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_STYLUS;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = pressure;
        coords[0].size = 0.18f + pressure * 0.62f;
        coords[0].setAxisValue(MotionEvent.AXIS_TILT, tilt);
        coords[0].setAxisValue(MotionEvent.AXIS_ORIENTATION, orientation);

        return MotionEvent.obtain(
                downTime, eventTime, action, 1, props, coords,
                metaState, 0, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_STYLUS, 0
        );
    }

    private static MotionEvent buildMouseEvent(long downTime, long eventTime, int action,
            float x, float y, int buttonState, int actionButton, int metaState,
            float vscroll, float hscroll) throws Exception {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (buttonState != 0) ? 1.0f : 0.0f;
        coords[0].size = 1.0f;
        if (vscroll != 0f) coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        if (hscroll != 0f) coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);

        MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action, 1, props, coords,
                metaState, buttonState, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0
        );
        if (actionButton != 0) {
            try {
                MotionEvent.class.getMethod("setActionButton", int.class).invoke(ev, actionButton);
            } catch (Throwable ignored) {
            }
        }
        return ev;
    }

    private static List<float[]> samplePath(float[][] pts, boolean smooth, int targetSteps) {
        List<float[]> out = new ArrayList<>();
        int n = pts.length;
        if (n == 0) return out;
        if (n == 1) {
            out.add(pts[0]);
            return out;
        }
        if (!smooth || n == 2) {
            double total = 0;
            double[] segLen = new double[n - 1];
            for (int i = 0; i < n - 1; i++) {
                segLen[i] = Math.hypot(pts[i + 1][0] - pts[i][0], pts[i + 1][1] - pts[i][1]);
                total += segLen[i];
            }
            if (total < 1e-3) total = 1.0;
            for (int i = 0; i < n - 1; i++) {
                int segSteps = Math.max(1, (int) Math.round(targetSteps * (segLen[i] / total)));
                int end = (i == n - 2) ? segSteps : segSteps - 1;
                for (int k = 0; k <= end; k++) {
                    float u = k / (float) segSteps;
                    out.add(new float[]{
                            pts[i][0] + (pts[i + 1][0] - pts[i][0]) * u,
                            pts[i][1] + (pts[i + 1][1] - pts[i][1]) * u,
                            pts[i][2] + (pts[i + 1][2] - pts[i][2]) * u,
                            pts[i][3] + (pts[i + 1][3] - pts[i][3]) * u
                    });
                }
            }
            return out;
        }

        // Midpoint quadratic bezier smoothing
        float[] cur = pts[0];
        int perCurve = Math.max(3, targetSteps / Math.max(1, n - 1));
        for (int i = 1; i < n - 1; i++) {
            float[] ctrl = pts[i];
            float[] mid = new float[]{
                    (ctrl[0] + pts[i + 1][0]) * 0.5f,
                    (ctrl[1] + pts[i + 1][1]) * 0.5f,
                    (ctrl[2] + pts[i + 1][2]) * 0.5f,
                    (ctrl[3] + pts[i + 1][3]) * 0.5f
            };
            for (int k = 0; k < perCurve; k++) {
                float u = k / (float) perCurve;
                float inv = 1f - u;
                out.add(new float[]{
                        inv * inv * cur[0] + 2f * inv * u * ctrl[0] + u * u * mid[0],
                        inv * inv * cur[1] + 2f * inv * u * ctrl[1] + u * u * mid[1],
                        inv * inv * cur[2] + 2f * inv * u * ctrl[2] + u * u * mid[2],
                        inv * inv * cur[3] + 2f * inv * u * ctrl[3] + u * u * mid[3]
                });
            }
            cur = mid;
        }
        float[] last = pts[n - 1];
        for (int k = 0; k <= perCurve; k++) {
            float u = k / (float) perCurve;
            out.add(new float[]{
                    cur[0] + (last[0] - cur[0]) * u,
                    cur[1] + (last[1] - cur[1]) * u,
                    cur[2] + (last[2] - cur[2]) * u,
                    cur[3] + (last[3] - cur[3]) * u
            });
        }
        return out;
    }

    private JSONObject handleInputInjection(JSONObject body) throws Exception {
        ensureInputManager();
        String kind = body.optString("kind", "").toLowerCase(Locale.ROOT);
        int targetDisplay = body.has("displayId") ? body.optInt("displayId", displayId) : displayId;
        int meta = parseMetaState(body.optString("meta", ""));
        JSONObject res = new JSONObject();
        res.put("kind", kind);
        res.put("displayId", targetDisplay);

        synchronized (inputLock) {
            if ("stylus_hover".equals(kind)) {
                float x = (float) body.getDouble("x");
                float y = (float) body.getDouble("y");
                float tilt = (float) body.optDouble("tilt", 0.35);
                float orient = (float) body.optDouble("orientation", 0.35);
                long now = SystemClock.uptimeMillis();
                boolean ok = injectMotion(buildStylusEvent(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0f, tilt, orient, meta), targetDisplay);
                res.put("ok", ok);
                return res;
            }

            if ("stylus_tap".equals(kind)) {
                float x = (float) body.getDouble("x");
                float y = (float) body.getDouble("y");
                float pressure = (float) Math.max(0.05, Math.min(1.0, body.optDouble("pressure", 0.75)));
                float tilt = (float) body.optDouble("tilt", 0.35);
                float orient = (float) body.optDouble("orientation", 0.35);
                int dur = Math.max(15, body.optInt("durationMs", 45));
                long down = SystemClock.uptimeMillis();
                boolean ok = injectMotion(buildStylusEvent(down, down, MotionEvent.ACTION_DOWN, x, y, pressure, tilt, orient, meta), targetDisplay);
                Thread.sleep(dur);
                ok = ok && injectMotion(buildStylusEvent(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, pressure, tilt, orient, meta), targetDisplay);
                res.put("ok", ok);
                return res;
            }

            if ("stylus_stroke".equals(kind)) {
                JSONArray arr = body.optJSONArray("points");
                if (arr == null || arr.length() < 2) {
                    res.put("ok", false);
                    res.put("error", "stylus_stroke_requires_at_least_2_points");
                    return res;
                }
                float defP = (float) Math.max(0.05, Math.min(1.0, body.optDouble("pressure", 0.75)));
                float defTilt = (float) body.optDouble("tilt", 0.35);
                float orient = (float) body.optDouble("orientation", 0.35);
                boolean smooth = body.optBoolean("smooth", true);
                boolean taper = body.optBoolean("taper", false);
                boolean hoverBefore = body.optBoolean("hoverBefore", true);

                float[][] rawPts = new float[arr.length()][4];
                double totalLen = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray p = arr.getJSONArray(i);
                    rawPts[i][0] = (float) p.getDouble(0);
                    rawPts[i][1] = (float) p.getDouble(1);
                    rawPts[i][2] = (p.length() >= 3) ? (float) Math.max(0.05, Math.min(1.0, p.getDouble(2))) : defP;
                    rawPts[i][3] = (p.length() >= 4) ? (float) p.getDouble(3) : defTilt;
                    if (i > 0) totalLen += Math.hypot(rawPts[i][0] - rawPts[i - 1][0], rawPts[i][1] - rawPts[i - 1][1]);
                }
                int dur = body.optInt("durationMs", 0);
                if (dur <= 0) dur = (int) Math.max(120, Math.min(2400, totalLen * 0.65 + 80));
                int steps = Math.max(10, Math.min(180, dur / 8));
                List<float[]> samples = samplePath(rawPts, smooth, steps);

                boolean ok = true;
                if (hoverBefore) {
                    long ht = SystemClock.uptimeMillis();
                    ok = injectMotion(buildStylusEvent(ht, ht, MotionEvent.ACTION_HOVER_MOVE, samples.get(0)[0], samples.get(0)[1], 0f, samples.get(0)[3], orient, meta), targetDisplay);
                    Thread.sleep(10);
                }
                long down = SystemClock.uptimeMillis();
                int totalSamples = samples.size();
                long sleepMs = Math.max(4, dur / Math.max(1, totalSamples - 1));
                for (int i = 0; i < totalSamples; i++) {
                    float[] pt = samples.get(i);
                    float pr = pt[2];
                    if (taper && totalSamples > 4) {
                        float u = i / (float) (totalSamples - 1);
                        float env = (float) Math.sin(u * Math.PI);
                        pr = Math.max(0.08f, Math.min(1.0f, pt[2] * (0.18f + 0.82f * env)));
                    }
                    int action = (i == 0) ? MotionEvent.ACTION_DOWN
                            : (i == totalSamples - 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE);
                    ok = ok && injectMotion(buildStylusEvent(down, SystemClock.uptimeMillis(), action, pt[0], pt[1], pr, pt[3], orient, meta), targetDisplay);
                    if (i < totalSamples - 1) Thread.sleep(sleepMs);
                }
                res.put("ok", ok);
                res.put("samples", totalSamples);
                return res;
            }

            if ("mouse_move".equals(kind)) {
                float x = (float) body.getDouble("x");
                float y = (float) body.getDouble("y");
                long now = SystemClock.uptimeMillis();
                boolean ok = injectMotion(buildMouseEvent(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0, meta, 0f, 0f), targetDisplay);
                res.put("ok", ok);
                return res;
            }

            if ("mouse_click".equals(kind)) {
                float x = (float) body.getDouble("x");
                float y = (float) body.getDouble("y");
                int btn = parseMouseButton(body.optString("button", "left"));
                int clicks = Math.max(1, Math.min(3, body.optInt("clicks", 1)));
                boolean ok = true;
                for (int c = 0; c < clicks; c++) {
                    long down = SystemClock.uptimeMillis();
                    ok = ok && injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0, meta, 0f, 0f), targetDisplay);
                    ok = ok && injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_DOWN, x, y, btn, 0, meta, 0f, 0f), targetDisplay);
                    ok = ok && injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_BUTTON_PRESS, x, y, btn, btn, meta, 0f, 0f), targetDisplay);
                    Thread.sleep(35);
                    long up = SystemClock.uptimeMillis();
                    ok = ok && injectMotion(buildMouseEvent(down, up, MotionEvent.ACTION_BUTTON_RELEASE, x, y, 0, btn, meta, 0f, 0f), targetDisplay);
                    ok = ok && injectMotion(buildMouseEvent(down, up, MotionEvent.ACTION_UP, x, y, 0, 0, meta, 0f, 0f), targetDisplay);
                    if (c + 1 < clicks) Thread.sleep(65);
                }
                res.put("ok", ok);
                return res;
            }

            if ("mouse_drag".equals(kind)) {
                float x1 = (float) body.getDouble("x1");
                float y1 = (float) body.getDouble("y1");
                float x2 = (float) body.getDouble("x2");
                float y2 = (float) body.getDouble("y2");
                int btn = parseMouseButton(body.optString("button", "left"));
                int dur = Math.max(60, body.optInt("durationMs", 280));
                int steps = Math.max(8, Math.min(120, dur / 10));
                long sleepMs = Math.max(5, dur / steps);

                long down = SystemClock.uptimeMillis();
                boolean ok = injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_HOVER_MOVE, x1, y1, 0, 0, meta, 0f, 0f), targetDisplay);
                ok = ok && injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_DOWN, x1, y1, btn, 0, meta, 0f, 0f), targetDisplay);
                ok = ok && injectMotion(buildMouseEvent(down, down, MotionEvent.ACTION_BUTTON_PRESS, x1, y1, btn, btn, meta, 0f, 0f), targetDisplay);
                for (int i = 1; i <= steps; i++) {
                    float u = i / (float) steps;
                    float cx = x1 + (x2 - x1) * u;
                    float cy = y1 + (y2 - y1) * u;
                    Thread.sleep(sleepMs);
                    ok = ok && injectMotion(buildMouseEvent(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, btn, 0, meta, 0f, 0f), targetDisplay);
                }
                long up = SystemClock.uptimeMillis();
                ok = ok && injectMotion(buildMouseEvent(down, up, MotionEvent.ACTION_BUTTON_RELEASE, x2, y2, 0, btn, meta, 0f, 0f), targetDisplay);
                ok = ok && injectMotion(buildMouseEvent(down, up, MotionEvent.ACTION_UP, x2, y2, 0, 0, meta, 0f, 0f), targetDisplay);
                res.put("ok", ok);
                return res;
            }

            if ("mouse_scroll".equals(kind)) {
                float x = (float) body.getDouble("x");
                float y = (float) body.getDouble("y");
                float vscroll = (float) body.optDouble("vscroll", 0.0);
                float hscroll = (float) body.optDouble("hscroll", 0.0);
                long now = SystemClock.uptimeMillis();
                boolean ok = injectMotion(buildMouseEvent(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0, meta, 0f, 0f), targetDisplay);
                ok = ok && injectMotion(buildMouseEvent(now, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, x, y, 0, 0, meta, vscroll, hscroll), targetDisplay);
                res.put("ok", ok);
                return res;
            }
        }

        res.put("ok", false);
        res.put("error", "unknown_input_kind:" + kind);
        return res;
    }

    private String buildViewerHtml() {
        return "<!doctype html><html><head><meta charset='utf-8'><title>Agent 后台工作区</title>"
                + "<style>*{box-sizing:border-box}body{margin:0;background:#0d1016;color:#d8dee9;font-family:system-ui,sans-serif;display:flex;flex-direction:column;height:100vh;overflow:hidden}"
                + ".bar{height:28px;padding:0 10px;background:#141923;border-bottom:1px solid #252d3d;display:flex;align-items:center;justify-content:space-between;font-size:12px}"
                + ".dot{display:inline-block;width:7px;height:7px;border-radius:50%;background:#3fb950;margin-right:6px}"
                + ".stage{flex:1;display:flex;align-items:center;justify-content:center;padding:4px;min-height:0}"
                + "img{max-width:100%;max-height:100%;border-radius:6px;background:#10131a}</style></head><body>"
                + "<div class='bar'><div><span class='dot'></span>Agent 后台工作区 · " + width + "×" + height + "</div>"
                + "<div id='m' style='opacity:.7'>就绪</div></div>"
                + "<div class='stage'><img id='s' src='http://127.0.0.1:" + port + "/frame.jpg?f=0'/></div>"
                + "<script>const s=document.getElementById('s'),m=document.getElementById('m');let last=-1;"
                + "async function poll(){try{const r=await fetch('http://127.0.0.1:" + port + "/status');"
                + "const d=await r.json();if(d.frameCount!==last){last=d.frameCount;s.src='http://127.0.0.1:" + port + "/frame.jpg?f='+last;}"
                + "m.textContent=d.frameCount>0?('活跃 · '+d.frameCount+' 帧'):'空闲待命';setTimeout(poll,300);"
                + "}catch(e){m.textContent='工作区已休眠';setTimeout(poll,1500);}}poll();</script></body></html>";
    }

    private synchronized void cleanup() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Throwable ignored) {}
        if (httpPool != null) httpPool.shutdownNow();
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        virtualDisplay = null;
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        imageReader = null;
        if (imageThread != null) imageThread.quitSafely();
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (b == -1 && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void writeBytes(OutputStream out, int status, String contentType, byte[] data) throws IOException {
        String header = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Err") + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }
}
