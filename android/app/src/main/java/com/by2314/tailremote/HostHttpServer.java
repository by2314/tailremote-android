package com.by2314.tailremote;

import android.content.res.AssetManager;
import android.os.Build;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class HostHttpServer {
    public interface OfferHandler {
        JSONObject handleOffer(String sdp, String codec, int maxBitrateMbps) throws Exception;
    }

    private static final int PORT = 8080;
    private final AssetManager assets;
    private final OfferHandler offerHandler;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket serverSocket;

    public HostHttpServer(AssetManager assets, OfferHandler offerHandler) {
        this.assets = assets;
        this.offerHandler = offerHandler;
    }

    public void start() {
        running = true;
        Thread t = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                while (running) {
                    Socket s = serverSocket.accept();
                    pool.execute(() -> handle(s));
                }
            } catch (Exception ignored) {}
        }, "tr-http-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
    }

    public static String localIp() {
        try {
            List<String> ips = localIps();
            return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
        } catch (Exception e) { return "127.0.0.1"; }
    }

    private static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(15_000);
            InputStream in = socket.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
            String line = reader.readLine();
            if (line == null) { socket.close(); return; }
            String[] parts = line.split(" ");
            String method = parts[0];
            String path = parts.length > 1 ? parts[1] : "/";
            int contentLength = 0;
            String l;
            while ((l = reader.readLine()) != null && !l.isEmpty()) {
                int colon = l.indexOf(':');
                if (colon > 0 && l.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Integer.parseInt(l.substring(colon + 1).trim()); } catch (Exception ignored) {}
                }
            }
            String body = "";
            if (contentLength > 0 && contentLength < 16_000_000) {
                char[] buf = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(buf, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read);
            }
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            if (method.equals("OPTIONS")) {
                send(socket, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/api/status") || path.equals("/api/control-state")) {
                send(socket, 200, "application/json", statusJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/api/displays") || path.startsWith("/api/displays/")) {
                send(socket, 200, "application/json", statusJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/api/offer") && method.equals("POST")) {
                try {
                    JSONObject req = new JSONObject(body);
                    String sdp = req.optString("sdp", "");
                    String codec = req.optString("codec", "H264");
                    int mbps = req.optInt("maxBitrateMbps", 12);
                    JSONObject ans = offerHandler.handleOffer(sdp, codec, mbps);
                    send(socket, 200, "application/json", ans.toString().getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? "offer failed" : e.getMessage().replace("\"", "'");
                    send(socket, 500, "application/json", ("{\"error\":\"" + msg + "\"}").getBytes(StandardCharsets.UTF_8));
                }
            } else if (path.startsWith("/api/")) {
                send(socket, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            } else {
                serveAsset(socket, path);
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private String statusJson() throws Exception {
        int w = 1280, h = 720;
        JSONObject d = new JSONObject();
        d.put("id", "screen").put("name", "Android Screen").put("width", w).put("height", h)
          .put("pixelWidth", w).put("pixelHeight", h).put("primary", true).put("isVirtual", false);
        org.json.JSONArray displays = new org.json.JSONArray().put(d);
        JSONObject root = new JSONObject();
        root.put("name", Build.MODEL).put("platform", "android").put("deviceType", "phone")
            .put("screenRecording", true).put("accessibility", TouchService.instance != null)
            .put("stylus", false).put("sameDevice", false).put("localSettings", true)
            .put("sessionLocked", false).put("connections", 0)
            .put("codecs", new org.json.JSONArray().put("H264"))
            .put("displays", displays)
            .put("update", new JSONObject().put("current", "1.0").put("state", "idle"));
        return root.toString();
    }

    private void serveAsset(Socket socket, String path) throws Exception {
        String rel = path.equals("/") ? "index.html" : path.substring(1);
        if (rel.contains("..")) { send(socket, 403, "text/plain", new byte[0]); return; }
        if (rel.equals("viewer.webmanifest")) rel = "viewer.webmanifest";
        try (InputStream in = assets.open("viewer/" + rel)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            byte[] data = bos.toByteArray();
            String lower = rel.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".html")) {
                String html = new String(data, StandardCharsets.UTF_8)
                        .replace("</head>", "<script>window.__TAILREMOTE_I18N_BASE__='/i18n';</script></head>");
                data = html.getBytes(StandardCharsets.UTF_8);
            }
            send(socket, 200, mime(rel), data);
        } catch (Exception e) {
            send(socket, 404, "application/json", "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String mime(String p) {
        String l = p.toLowerCase(Locale.ROOT);
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "text/javascript; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".json") || l.endsWith(".webmanifest")) return "application/json; charset=utf-8";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private static void send(Socket socket, int code, String type, byte[] body) throws Exception {
        String status = code == 200 ? "OK" : code == 404 ? "Not Found" : "Error";
        String headers = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + body.length
                + "\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Content-Type\r\nAccess-Control-Allow-Methods: GET,POST,OPTIONS\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }
}
