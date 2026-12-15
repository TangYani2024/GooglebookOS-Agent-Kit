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
            if (contentLen > 0 && contentLen < 1024 * 1024) {
                byte[] buf = new byte[contentLen];
                int off = 0;
                while (off < contentLen) {
                    int n = in.read(buf, off, contentLen - off);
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
                o.put("running", running);
                o.put("displayId", displayId);
                o.put("name", DISPLAY_NAME);
                o.put("width", width);
                o.put("height", height);
                o.put("dpi", dpi);
                o.put("decor", withDecor);
                o.put("port", port);
                o.put("pid", Process.myPid());
                o.put("frameCount", frameCount.get());
                o.put("lastFrameTs", lastFrameTs.get());
                writeBytes(out, 200, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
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
