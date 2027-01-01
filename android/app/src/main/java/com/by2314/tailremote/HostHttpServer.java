package com.by2314.tailremote;

import android.content.res.AssetManager;
import android.os.Build;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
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
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 6;
    private static final String SESSION_COOKIE = "tr_session";

    private final AssetManager assets;
    private final OfferHandler offerHandler;
    private final String accessCode;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket serverSocket;
    public static volatile boolean authEnabled = false;
    private final java.util.Map<String, long[]> authFailures = new java.util.HashMap<>();

    public HostHttpServer(AssetManager assets, OfferHandler offerHandler) {
        this.assets = assets;
        this.offerHandler = offerHandler;
        this.accessCode = generateAccessCode();
    }

    public String accessCode() {
        return accessCode;
    }

    private static String generateAccessCode() {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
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
            } catch (Exception ignored) {
            }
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
        List<String> ips = localIps();
        return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
    }

    private static boolean isCellularIface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("wwan")
                || n.startsWith("pdp") || n.startsWith("iwlan") || n.startsWith("clat");
    }

    private static boolean isTunnelIface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith("tun") || n.contains("tailscale") || n.startsWith("wg");
    }

    private static boolean isTailscaleRange(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (Exception e) { return false; }
    }

    private static boolean isLanRange(String ip) {
        if (ip == null) return false;
        if (ip.startsWith("192.168.")) return true;
        if (ip.startsWith("10.")) return true;
        if (ip.startsWith("172.")) {
            try { int second = Integer.parseInt(ip.split("\\.")[1]); return second >= 16 && second <= 31; }
            catch (Exception ignored) { return false; }
        }
        return false;
    }

    private static List<String> collect(boolean tailscaleOnly) {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                String name = ni.getName() == null ? "" : ni.getName();
                if (!ni.isUp() || ni.isLoopback()) continue;
                boolean cell = isCellularIface(name);
                boolean isTun = isTunnelIface(name);
                if (tailscaleOnly && cell && !isTun) continue;
                if (!tailscaleOnly && cell) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.equals("0.0.0.0")) continue;
                    if (tailscaleOnly) {
                        if ((isTailscaleRange(ip) || (isTun && !isLanRange(ip))) && !out.contains(ip)) out.add(ip);
                    } else if (isLanRange(ip) && !isTailscaleRange(ip) && !out.contains(ip)) {
                        out.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static List<String> tailscaleIps() { return collect(true); }

    public static List<String> lanIps() { return collect(false); }

    public static List<String> localIps() {
        List<String> out = new ArrayList<>();
        for (String ip : tailscaleIps()) if (!out.contains(ip)) out.add(ip);
        for (String ip : lanIps()) if (!out.contains(ip)) out.add(ip);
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
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/";
            int contentLength = 0;
            String cookieHeader = "";
            String l;
            while ((l = reader.readLine()) != null && !l.isEmpty()) {
                int colon = l.indexOf(':');
                if (colon <= 0) continue;
                String key = l.substring(0, colon).trim();
                String value = l.substring(colon + 1).trim();
                if (key.equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Integer.parseInt(value); } catch (Exception ignored) {}
                } else if (key.equalsIgnoreCase("Cookie")) {
                    cookieHeader = value;
                }
            }
            byte[] bodyBytes = new byte[0];
            if (contentLength > 0 && contentLength <= 1_000_000) {
                char[] buf = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(buf, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                // ISO-8859-1 reader maps each byte to one char, so this preserves exact UTF-8 bytes.
                bodyBytes = new byte[read];
                for (int i = 0; i < read; i++) bodyBytes[i] = (byte) buf[i];
            }
            String body = new String(bodyBytes, StandardCharsets.UTF_8);
            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }

            if (method.equals("OPTIONS")) {
                send(socket, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), "");
                return;
            }
            if (path.equals("/api/auth") && method.equals("POST")) {
                handleAuth(socket, body);
                return;
            }
            if (path.startsWith("/api/")) {
                if (authEnabled && !isAuthorized(cookieHeader) && !isValidCode(queryParam(query, "code"))) {
                    send(socket, 401, "application/json",
                            "{\"authRequired\":true,\"error\":\"Access code required\"}".getBytes(StandardCharsets.UTF_8), "");
                    return;
                }
                if (path.equals("/api/status") || path.equals("/api/control-state") ||
                        path.equals("/api/displays") || path.startsWith("/api/displays/")) {
                    send(socket, 200, "application/json", statusJson().getBytes(StandardCharsets.UTF_8), "");
                } else if (path.equals("/api/offer") && method.equals("POST")) {
                    try {
                        JSONObject req = new JSONObject(body);
                        String sdp = req.optString("sdp", "");
                        String codec = req.optString("codec", "auto");
                        if (codec.isEmpty() || codec.equalsIgnoreCase("auto")) {
                            codec = req.optString("preferredCodec", "H265");
                        }
                        int mbps = req.optInt("maxBitrateMbps", 12);
                        JSONObject ans = offerHandler.handleOffer(sdp, codec, mbps);
                        send(socket, 200, "application/json", ans.toString().getBytes(StandardCharsets.UTF_8), "");
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? "offer failed" : e.getMessage();
                        send(socket, 500, "application/json",
                                new JSONObject().put("error", msg).toString().getBytes(StandardCharsets.UTF_8), "");
                    }
                } else if (path.startsWith("/api/sessions/") && path.endsWith("/stream") && method.equals("POST")) {
                    try {
                        JSONObject req = new JSONObject(body);
                        Integer mbps = null;
                        if (req.has("maxBitrateMbps") && !req.isNull("maxBitrateMbps")) {
                            mbps = req.optInt("maxBitrateMbps", 12);
                        } else if (req.optBoolean("dataSaver", false)) {
                            mbps = 3;
                        }
                        HostService.applyStreamBitrate(mbps);
                        send(socket, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "");
                    } catch (Exception e) {
                        send(socket, 400, "application/json", "{\"error\":\"bad stream settings\"}".getBytes(StandardCharsets.UTF_8), "");
                    }
                } else {
                    send(socket, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), "");
                }
                return;
            }
            serveAsset(socket, path, isValidCode(queryParam(query, "code")) || isValidCode(queryParam(query, "token")));
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void handleAuth(Socket socket, String body) throws Exception {
        try {
            String token = new JSONObject(body).optString("token", "").trim().toUpperCase(Locale.ROOT);
            String ip = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "unknown";
            if (!checkAuthRateLimit(ip)) {
                send(socket, 429, "application/json",
                        "{\"authRequired\":true,\"code\":\"auth-rate-limited\",\"error\":\"Too many attempts\"}".getBytes(StandardCharsets.UTF_8), "");
                return;
            }
            if (MessageDigest.isEqual(accessCode.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                clearAuthFailures(ip);
                String cookie = "Set-Cookie: " + SESSION_COOKIE + "=" + accessCode
                        + "; HttpOnly; SameSite=Lax; Path=/; Max-Age=86400\r\n";
                send(socket, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), cookie);
            } else {
                recordAuthFailure(ip);
                send(socket, 401, "application/json",
                        "{\"authRequired\":true,\"error\":\"Invalid access code\"}".getBytes(StandardCharsets.UTF_8), "");
            }
        } catch (Exception e) {
            send(socket, 400, "application/json",
                    "{\"error\":\"Invalid auth request\"}".getBytes(StandardCharsets.UTF_8), "");
        }
    }

    private synchronized boolean checkAuthRateLimit(String ip) {
        long[] rec = authFailures.get(ip);
        if (rec == null) return true;
        long now = System.currentTimeMillis();
        if (now - rec[0] > 60_000L) { authFailures.remove(ip); return true; }
        return rec[1] < 20L;
    }

    private synchronized void recordAuthFailure(String ip) {
        long now = System.currentTimeMillis();
        long[] rec = authFailures.get(ip);
        if (rec == null || now - rec[0] > 60_000L) authFailures.put(ip, new long[]{now, 1});
        else rec[1]++;
    }

    private synchronized void clearAuthFailures(String ip) {
        authFailures.remove(ip);
    }

    private boolean isValidCode(String code) {
        if (code == null || code.isEmpty()) return false;
        return MessageDigest.isEqual(accessCode.getBytes(StandardCharsets.UTF_8),
                code.trim().toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static String queryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try { return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"); }
                catch (Exception e) { return pair.substring(eq + 1); }
            }
        }
        return null;
    }

    private boolean isAuthorized(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isEmpty()) return false;
        for (String part : cookieHeader.split(";")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && kv[0].trim().equals(SESSION_COOKIE)) {
                return MessageDigest.isEqual(accessCode.getBytes(StandardCharsets.UTF_8),
                        kv[1].trim().getBytes(StandardCharsets.UTF_8));
            }
        }
        return false;
    }

    private String statusJson() throws Exception {
        int w = HostService.streamWidth();
        int h = HostService.streamHeight();
        boolean hevc = ScreenEncoder.isHevcSupported();
        JSONObject d = new JSONObject();
        d.put("id", "screen").put("name", "Android Screen").put("width", w).put("height", h)
          .put("pixelWidth", w).put("pixelHeight", h).put("primary", true).put("isVirtual", false);
        org.json.JSONArray displays = new org.json.JSONArray().put(d);
        JSONObject root = new JSONObject();
        root.put("name", Build.MODEL).put("platform", "android").put("deviceType", "phone")
            .put("screenRecording", HostService.isCapturing())
            .put("accessibility", TouchService.instance != null)
            .put("stylus", false).put("sameDevice", false).put("localSettings", true)
            .put("sessionLocked", false).put("connections", 0)
            .put("codecs", hevc ? new org.json.JSONArray().put("H265").put("H264")
                                 : new org.json.JSONArray().put("H264"))
            .put("displays", displays)
            .put("update", new JSONObject().put("current", "1.0").put("state", "idle"));
        return root.toString();
    }

    private void serveAsset(Socket socket, String path, boolean cookieOk) throws Exception {
        String rel = path.equals("/") ? "index.html" : path.substring(1);
        if (rel.contains("..") || rel.startsWith("/")) { send(socket, 403, "text/plain", new byte[0], ""); return; }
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
            String extra = cookieOk ? ("Set-Cookie: " + SESSION_COOKIE + "=" + accessCode + "; HttpOnly; SameSite=Lax; Path=/; Max-Age=86400\r\n") : "";
            send(socket, 200, mime(rel), data, extra);
        } catch (Exception e) {
            send(socket, 404, "application/json", "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8), "");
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

    private static void send(Socket socket, int code, String type, byte[] body, String extraHeaders) throws Exception {
        String status = code == 200 ? "OK" : code == 401 ? "Unauthorized" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : "Error";
        String headers = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n"
                + extraHeaders + "\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }
}