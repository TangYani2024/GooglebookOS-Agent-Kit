package org.gbos.pilot;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Zero-dependency HTTP/1.1 JSON server strictly bound to 127.0.0.1.
 */
public final class PilotHttpServer {
    private static final String TAG = "AgentPilotHttp";

    private final PilotAccessibilityService service;
    private final int port;
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService pool;

    public PilotHttpServer(PilotAccessibilityService service, int port) {
        this.service = service;
        this.port = port;
    }

    public void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
        running = true;
        pool = Executors.newFixedThreadPool(4);
        acceptThread = new Thread(this::acceptLoop, "AgentPilot-Accept");
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        if (pool != null) pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setSoTimeout(65000);
                pool.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            InputStream rawIn = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readAsciiLine(rawIn);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, errJson("bad_request_line"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String fullPath = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readAsciiLine(rawIn)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            int contentLen = 0;
            if (headers.containsKey("content-length")) {
                try {
                    contentLen = Integer.parseInt(headers.get("content-length"));
                } catch (NumberFormatException ignored) {
                }
            }
            if (contentLen > 4 * 1024 * 1024) {
                writeJson(out, 413, errJson("body_too_large"));
                return;
            }

            String bodyStr = "";
            if (contentLen > 0) {
                byte[] buf = readExact(rawIn, contentLen);
                bodyStr = new String(buf, StandardCharsets.UTF_8);
            }

            String path = fullPath;
            Map<String, String> query = new HashMap<>();
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                parseQuery(fullPath.substring(qIdx + 1), query);
            }

            JSONObject resp;
            int status = 200;
            try {
                resp = route(method, path, query, bodyStr);
            } catch (Throwable t) {
                Log.e(TAG, "Route error on " + method + " " + path, t);
                status = 500;
                resp = errJson(t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            writeJson(out, status, resp);
        } catch (Throwable t) {
            Log.w(TAG, "Client handler error: " + t.getMessage());
        }
    }

    private JSONObject route(String method, String path, Map<String, String> q, String bodyStr) throws Exception {
        JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);

        if ("GET".equals(method) && ("/health".equals(path) || "/".equals(path))) {
            return service.handleHealth();
        }
        if ("GET".equals(method) && "/windows".equals(path)) {
            int displayId = (int) parseLong(q.get("display"), -1L);
            return service.handleWindows(displayId);
        }
        if ("GET".equals(method) && "/events".equals(path)) {
            long since = parseLong(q.get("since"), 0L);
            int limit = (int) parseLong(q.get("limit"), 30L);
            return service.handleEvents(since, Math.max(1, Math.min(80, limit)));
        }
        if ("GET".equals(method) && "/tree".equals(path)) {
            String pkg = q.getOrDefault("pkg", "");
            int winId = (int) parseLong(q.get("win"), -1L);
            int displayId = (int) parseLong(q.get("display"), -1L);
            boolean includeAll = "1".equals(q.get("all")) || "true".equalsIgnoreCase(q.get("all"));
            boolean interactiveOnly = "1".equals(q.get("interactive")) || "true".equalsIgnoreCase(q.get("interactive"));
            boolean includeSystem = "1".equals(q.get("system")) || "true".equalsIgnoreCase(q.get("system"));
            int maxNodes = (int) parseLong(q.get("max"), 600L);
            return service.handleTree(pkg, winId, displayId, includeAll, interactiveOnly, includeSystem, Math.max(20, Math.min(2000, maxNodes)));
        }
        if ("POST".equals(method) && "/act".equals(path)) {
            return service.handleAct(body);
        }
        if ("POST".equals(method) && "/type".equals(path)) {
            return service.handleType(body);
        }
        if ("GET".equals(method) && "/clipboard".equals(path)) {
            return service.handleClipboardGet();
        }
        if ("POST".equals(method) && "/clipboard".equals(path)) {
            return service.handleClipboardSet(body);
        }
        if ("POST".equals(method) && "/gesture".equals(path)) {
            return service.handleGesture(body);
        }
        if ("POST".equals(method) && "/global".equals(path)) {
            return service.handleGlobal(body);
        }
        if ("POST".equals(method) && "/wait".equals(path)) {
            return service.handleWait(body);
        }
        return errJson("not_found:" + method + " " + path);
    }

    private static JSONObject errJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static void writeJson(OutputStream out, int status, JSONObject obj) throws IOException {
        byte[] payload = obj.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : (status == 400 ? "Bad Request" : "Error");
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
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

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return buf;
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        if (qs == null || qs.isEmpty()) return;
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq >= 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    out.put(k, v);
                } else if (!pair.isEmpty()) {
                    out.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static long parseLong(String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
