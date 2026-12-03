package com.magcubic.patternprojector;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP server for the bundled Pattern Projector static export plus a LAN upload
 * endpoint. Binds to 0.0.0.0 so a computer on the same Wi-Fi can POST an SVG/PDF
 * which is then handed to the activity to display immediately.
 *
 * The WebView itself loads the app from http://127.0.0.1:<port>/en/calibrate/,
 * keeping Next.js absolute paths and secure-context APIs working.
 */
public class AssetServer {
    private static final String ROOT = "www";
    private static final int PREFERRED_PORT = 8765;
    private static final long MAX_UPLOAD = 64L * 1024 * 1024;

    public interface OnUpload {
        void onUpload(String urlPath);
    }

    public interface OnAction {
        void onAction(String action, String payload);
    }

    private final AssetManager assets;
    private final File uploadDir;
    private OnUpload onUpload;
    private OnAction onAction;

    private ServerSocket server;
    private Thread acceptThread;
    private int port;
    private volatile String restoreJson = "{}";

    public AssetServer(AssetManager assets, File uploadDir) {
        this.assets = assets;
        this.uploadDir = uploadDir;
        if (!uploadDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            uploadDir.mkdirs();
        }
    }

    public void setOnUpload(OnUpload cb) {
        this.onUpload = cb;
    }

    public void setOnAction(OnAction cb) {
        this.onAction = cb;
    }

    /** JSON snapshot of the app's localStorage, embedded into served HTML to restore it. */
    public void setRestoreJson(String json) {
        if (json != null && !json.isEmpty()) {
            this.restoreJson = json;
        }
    }

    public int getPort() {
        return port;
    }

    public int start() throws IOException {
        // The port is part of the WebView storage origin, so it MUST stay
        // constant across restarts/updates for calibration (localStorage) to
        // persist. Never fall back to an ephemeral port.
        IOException last = null;
        for (int attempt = 0; attempt < 25 && server == null; attempt++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(PREFERRED_PORT));
                server = ss;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ignored) {
                }
            }
        }
        if (server == null) {
            throw new IOException("port " + PREFERRED_PORT + " unavailable", last);
        }
        port = server.getLocalPort();
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (server != null && !server.isClosed()) {
                    try {
                        final Socket socket = server.accept();
                        Thread t = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(socket);
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        break;
                    }
                }
            }
        });
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    public void stop() {
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException ignored) {
        }
        server = null;
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null) {
                return;
            }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";

            Map<String, String> headers = new HashMap<>();
            String header;
            while ((header = readLine(in)) != null && !header.isEmpty()) {
                int c = header.indexOf(':');
                if (c > 0) {
                    headers.put(header.substring(0, c).trim().toLowerCase(Locale.US),
                            header.substring(c + 1).trim());
                }
            }

            int q = target.indexOf('?');
            String rawPath = q >= 0 ? target.substring(0, q) : target;
            String query = q >= 0 ? target.substring(q + 1) : "";
            String path = URLDecoder.decode(rawPath, "UTF-8");
            String host = headers.get("host");

            if ("POST".equalsIgnoreCase(method) && path.equals("/api/upload")) {
                handleUpload(in, out, query, headers);
                return;
            }

            if ("POST".equalsIgnoreCase(method) && path.equals("/api/set-calibration")) {
                long len = 0;
                String cl = headers.get("content-length");
                if (cl != null) {
                    try {
                        len = Long.parseLong(cl.trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
                byte[] body = readBody(in, (int) Math.min(len, 1 << 20));
                if (onAction != null && body != null) {
                    onAction.onAction("set-calibration", new String(body, "UTF-8"));
                }
                sendText(out, 200, "application/json", "{\"ok\":true}");
                return;
            }

            if (path.equals("/api/show-autocal")) {
                if (onAction != null) {
                    onAction.onAction("show-autocal", query);
                }
                sendText(out, 200, "text/plain; charset=utf-8", "ok");
                return;
            }

            if (path.equals("/autocal")) {
                boolean off = "1".equals(queryParam(query, "off"));
                boolean white = "1".equals(queryParam(query, "white"));
                sendText(out, 200, "text/html; charset=utf-8",
                        autoCalPage(!off, queryParam(query, "p"), white));
                return;
            }

            if (path.equals("/upload") || path.equals("/upload/")) {
                sendText(out, 200, "text/html; charset=utf-8", uploadPage());
                return;
            }

            if (path.startsWith("/uploads/")) {
                serveUpload(out, method, path.substring("/uploads/".length()));
                return;
            }

            if (path.equals("/camera") || path.equals("/camera/")) {
                sendText(out, 200, "text/html; charset=utf-8", cameraPage());
                return;
            }

            if (path.equals("/api/state")) {
                // Read-only: returns the mirrored localStorage snapshot (calibration, settings).
                send(out, method, 200, "application/json", restoreJson.getBytes("UTF-8"));
                return;
            }

            if (path.equals("/api/snapshot") || path.equals("/snapshot")) {
                int exposure = 30;   // default (auto exposure blows out on this sensor)
                int rotate = 90;     // default 90 degrees counter-clockwise
                String ex = queryParam(query, "exposure");
                if (ex != null && !ex.isEmpty()) {
                    if (ex.equalsIgnoreCase("auto")) {
                        exposure = -1;
                    } else {
                        try {
                            exposure = Integer.parseInt(ex);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                String rt = queryParam(query, "rotate");
                if (rt != null && !rt.isEmpty()) {
                    try {
                        rotate = Integer.parseInt(rt);
                    } catch (NumberFormatException ignored) {
                    }
                }
                byte[] jpg = CameraBridge.captureJpeg(90, exposure, rotate);
                if (jpg == null) {
                    sendText(out, 503, "text/plain; charset=utf-8", "camera capture failed\n");
                } else {
                    send(out, method, 200, "image/jpeg", jpg);
                }
                return;
            }

            // A browser on the LAN hitting "/" gets the upload UI; the app's own
            // loopback origin still gets the normal landing page.
            boolean loopback = host == null
                    || host.startsWith("127.0.0.1")
                    || host.startsWith("localhost")
                    || host.startsWith("[::1]");
            if (path.equals("/") && !loopback) {
                sendText(out, 200, "text/html; charset=utf-8", uploadPage());
                return;
            }

            boolean rsc = query.contains("_rsc=");
            String asset = resolve(path, rsc);
            if (asset == null) {
                asset = rsc ? ROOT + "/en/calibrate/index.txt" : ROOT + "/en/calibrate/index.html";
            }
            byte[] body = readAsset(asset);
            if (asset.toLowerCase(Locale.US).endsWith(".html")) {
                body = injectBootstrap(body);
            }
            send(out, method, 200, mimeType(asset), body);
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---- upload handling -------------------------------------------------

    private void handleUpload(InputStream in, OutputStream out, String query,
                              Map<String, String> headers) throws IOException {
        String name = queryParam(query, "name");
        if (name == null || name.trim().isEmpty()) {
            String ct = headers.get("content-type");
            name = ct != null && ct.contains("svg") ? "upload.svg"
                    : ct != null && ct.contains("pdf") ? "upload.pdf" : "upload.bin";
        }
        name = sanitize(name);

        long len = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                len = Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (len < 0 || len > MAX_UPLOAD) {
            sendText(out, 413, "application/json",
                    "{\"ok\":false,\"error\":\"too large\"}");
            return;
        }

        byte[] body = readBody(in, (int) len);
        if (body == null) {
            sendText(out, 400, "application/json",
                    "{\"ok\":false,\"error\":\"no body\"}");
            return;
        }

        String stored = System.currentTimeMillis() + "-" + name;
        File file = new File(uploadDir, stored);
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(body);
        } finally {
            fos.close();
        }

        String urlPath = "/uploads/" + stored;
        sendText(out, 200, "application/json",
                "{\"ok\":true,\"path\":\"" + urlPath.replace("\"", "\\\"") + "\"}");

        OnUpload cb = onUpload;
        if (cb != null) {
            cb.onUpload(urlPath);
        }
    }

    private void serveUpload(OutputStream out, String method, String name) throws IOException {
        String clean = URLDecoder.decode(name, "UTF-8");
        if (clean.contains("/") || clean.contains("..")) {
            sendText(out, 400, "text/plain", "bad name");
            return;
        }
        File file = new File(uploadDir, clean);
        if (!file.isFile()) {
            sendText(out, 404, "text/plain", "not found");
            return;
        }
        byte[] data = readFile(file);
        send(out, method, 200, mimeType(clean), data);
    }

    private static String sanitize(String name) {
        String s = name.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^\\.+", "");
        if (s.isEmpty()) {
            s = "upload";
        }
        if (s.length() > 120) {
            s = s.substring(s.length() - 120);
        }
        return s;
    }

    private static String queryParam(String query, String key) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    // ---- static asset serving -------------------------------------------

    private String resolve(String path, boolean rsc) {
        if (path.equals("/") || path.equals("/index.html")) {
            path = "/en/index.html";
            return assetExists(ROOT + path) ? ROOT + path : null;
        }
        if (path.equals("/calibrate") || path.equals("/calibrate/")) {
            path = "/en/calibrate/";
        }

        String base = ROOT + path;
        if (rsc) {
            if (path.endsWith("/")) {
                String p = base + "index.txt";
                return assetExists(p) ? p : null;
            }
            String p = base + ".txt";
            return assetExists(p) ? p : null;
        }
        if (path.endsWith("/")) {
            String p = base + "index.html";
            return assetExists(p) ? p : null;
        }
        if (assetExists(base)) {
            return base;
        }
        String asDir = base + "/index.html";
        if (assetExists(asDir)) {
            return asDir;
        }
        String asHtml = base + ".html";
        if (assetExists(asHtml)) {
            return asHtml;
        }
        return null;
    }

    private boolean assetExists(String p) {
        InputStream is = null;
        try {
            is = assets.open(p);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private byte[] readAsset(String p) throws IOException {
        InputStream is = assets.open(p);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, is.available()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            is.close();
        }
    }

    private static byte[] readFile(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024, f.length()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            fis.close();
        }
    }

    private static byte[] readBody(InputStream in, int len) throws IOException {
        if (len <= 0) {
            return new byte[0];
        }
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) {
                break;
            }
            off += n;
        }
        if (off == len) {
            return buf;
        }
        byte[] trimmed = new byte[off];
        System.arraycopy(buf, 0, trimmed, 0, off);
        return trimmed;
    }

    // ---- response helpers ------------------------------------------------

    private static void send(OutputStream out, String method, int code, String mime, byte[] body)
            throws IOException {
        String reason = code == 200 ? "OK" : code == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("US-ASCII"));
        if (!"HEAD".equalsIgnoreCase(method)) {
            out.write(body);
        }
        out.flush();
    }

    private static void sendText(OutputStream out, int code, String mime, String text)
            throws IOException {
        send(out, "GET", code, mime, text.getBytes("UTF-8"));
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                bos.write(c);
            }
        }
        if (c == -1 && bos.size() == 0) {
            return null;
        }
        return bos.toString("UTF-8");
    }

    private static String mimeType(String p) {
        String s = p.toLowerCase(Locale.US);
        if (s.endsWith(".html")) return "text/html; charset=utf-8";
        if (s.endsWith(".js") || s.endsWith(".mjs")) return "application/javascript";
        if (s.endsWith(".css")) return "text/css; charset=utf-8";
        if (s.endsWith(".json")) return "application/json";
        if (s.endsWith(".txt")) return "text/x-component";
        if (s.endsWith(".webmanifest")) return "application/manifest+json";
        if (s.endsWith(".png")) return "image/png";
        if (s.endsWith(".jpg") || s.endsWith(".jpeg")) return "image/jpeg";
        if (s.endsWith(".gif")) return "image/gif";
        if (s.endsWith(".svg")) return "image/svg+xml";
        if (s.endsWith(".ico")) return "image/x-icon";
        if (s.endsWith(".woff2")) return "font/woff2";
        if (s.endsWith(".woff")) return "font/woff";
        if (s.endsWith(".pdf")) return "application/pdf";
        if (s.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    /**
     * Injects a bootstrap script that restores the calibration snapshot (kept in
     * native SharedPreferences) into localStorage before the app's JS runs. This
     * makes calibration survive app restarts, APK updates, and even a change of
     * the WebView storage origin. The activity mirrors localStorage back into
     * SharedPreferences by polling, so no JS bridge is required.
     */
    private byte[] injectBootstrap(byte[] html) {
        try {
            String s = new String(html, "UTF-8");
            int head = s.indexOf("<head");
            int insertAt;
            if (head >= 0) {
                int gt = s.indexOf('>', head);
                insertAt = gt >= 0 ? gt + 1 : head;
            } else {
                insertAt = 0;
            }
            if (restoreJson != null && restoreJson.length() > 2) {
                android.util.Log.i("PatternProjector", "inject restore: " + restoreJson.length() + " bytes");
            }
            String quoted = org.json.JSONObject.quote(restoreJson);
            String script = "<script>(function(){try{var raw=" + quoted + ";"
                    + "if(raw&&raw!=='{}'){var o=JSON.parse(raw);"
                    + "for(var k in o){try{localStorage.setItem(k,o[k]);}catch(e){}}}"
                    + "}catch(e){}})();</script>";
            String out = s.substring(0, insertAt) + script + s.substring(insertAt);
            return out.getBytes("UTF-8");
        } catch (Exception e) {
            return html;
        }
    }

    /**
     * Minimal auto-calibration pattern: black background + 4 bright markers at
     * known CSS positions (the viewport is 960x540 CSS / DPR 2). The camera sees
     * these markers (screen->camera) and the mat's dark 12x12 square (mat->camera).
     */
    private static String autoCalPage(boolean markers, String pParam, boolean white) {
        String body = "";
        if (markers) {
            double[] vals = parsePoints(pParam);
            StringBuilder sb = new StringBuilder();
            if (vals != null) {
                for (int i = 0; i + 1 < vals.length; i += 2) {
                    sb.append("<div class=\"m\" style=\"left:")
                            .append(String.format(Locale.US, "%.1f", vals[i] - 25))
                            .append("px;top:")
                            .append(String.format(Locale.US, "%.1f", vals[i + 1] - 25))
                            .append("px\"></div>");
                }
            } else {
                sb.append("<div class=\"m\" style=\"left:295px;top:155px\"></div>");
                sb.append("<div class=\"m\" style=\"left:615px;top:155px\"></div>");
                sb.append("<div class=\"m\" style=\"left:615px;top:335px\"></div>");
                sb.append("<div class=\"m\" style=\"left:295px;top:335px\"></div>");
            }
            body = sb.toString();
        }
        String bg = white ? "#ffffff" : "#000000";
        return "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no\">"
                + "<style>html,body{margin:0;padding:0;background:" + bg + ";overflow:hidden;width:100%;height:100%}"
                + ".m{position:absolute;width:50px;height:50px;border-radius:50%;background:#ffffff}"
                + "</style></head><body>" + body + "</body></html>";
    }

    /** "x1,y1,x2,y2,x3,y3,x4,y4" -> 8 doubles, or null. */
    private static double[] parsePoints(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        String[] parts = s.split(",");
        if (parts.length != 8) {
            return null;
        }
        double[] v = new double[8];
        try {
            for (int i = 0; i < 8; i++) {
                v[i] = Double.parseDouble(parts[i].trim());
            }
        } catch (Exception e) {
            return null;
        }
        return v;
    }

    private static String cameraPage() {
        return "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Projector camera</title><style>"
                + "body{margin:0;font-family:system-ui,sans-serif;background:#111;color:#eee;text-align:center}"
                + ".bar{padding:12px}img{max-width:100%;border-radius:8px}"
                + "input{width:70px;background:#222;color:#eee;border:1px solid #444;border-radius:6px;padding:4px}"
                + "select{background:#222;color:#eee;border:1px solid #444;border-radius:6px;padding:5px}"
                + "button{background:#7c3aed;color:#fff;border:0;border-radius:8px;padding:6px 12px;cursor:pointer}"
                + "</style></head><body>"
                + "<div class=\"bar\"><b>Projector camera</b> &nbsp; "
                + "exposure <input id=\"e\" type=\"number\" value=\"30\"> "
                + "rotation <select id=\"r\">"
                + "<option value=\"0\">0</option>"
                + "<option value=\"90\" selected>90&#176; CCW</option>"
                + "<option value=\"180\">180&#176;</option>"
                + "<option value=\"270\">90&#176; CW</option>"
                + "</select> "
                + "<button onclick=\"snap()\">Snapshot</button></div>"
                + "<img id=\"img\" alt=\"snapshot\">"
                + "<script>function snap(){var e=document.getElementById('e').value;"
                + "var r=document.getElementById('r').value;"
                + "document.getElementById('img').src='/api/snapshot?t='+Date.now()"
                + "+(e!==''?('&exposure='+e):'')+'&rotate='+r;}snap();</script>"
                + "</body></html>";
    }

    private static String uploadPage() {
        return "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Send to Pattern Projector</title>"
                + "<style>"
                + "body{margin:0;font-family:system-ui,sans-serif;background:#111;color:#eee;"
                + "display:flex;min-height:100vh;align-items:center;justify-content:center}"
                + ".wrap{width:min(680px,92vw)}h1{font-weight:600;margin:0 0 6px}"
                + "p{color:#aaa;margin:0 0 22px}"
                + "#drop{border:2px dashed #555;border-radius:16px;padding:48px 24px;text-align:center;"
                + "transition:.15s;cursor:pointer}"
                + "#drop.over{border-color:#a855f7;background:#1b1327}"
                + "#drop b{color:#c084fc}"
                + "input{display:none}"
                + "#status{margin-top:18px;min-height:1.4em;color:#7dd3fc}"
                + "</style></head><body><div class=\"wrap\">"
                + "<h1>Send a pattern</h1>"
                + "<p>Drop an <b>SVG</b> or <b>PDF</b>, or click to choose one. "
                + "It will start projecting immediately.</p>"
                + "<div id=\"drop\">Drop SVG / PDF here<br><span style=\"color:#777\">or click to browse</span>"
                + "<input id=\"f\" type=\"file\" accept=\".svg,.pdf,image/svg+xml,application/pdf\"></div>"
                + "<div id=\"status\"></div></div>"
                + "<script>"
                + "var drop=document.getElementById('drop'),f=document.getElementById('f'),st=document.getElementById('status');"
                + "function send(file){st.textContent='Sending '+file.name+'…';"
                + "fetch('/api/upload?name='+encodeURIComponent(file.name),{method:'POST',"
                + "headers:{'Content-Type':file.type||'application/octet-stream'},body:file})"
                + ".then(function(r){return r.json().then(function(j){return {ok:r.ok,j:j}});})"
                + ".then(function(x){if(x.ok&&x.j.ok){st.textContent='✓ '+file.name+' sent — now projecting.';}"
                + "else{st.textContent='Failed: '+(x.j.error||'error');}})"
                + ".catch(function(e){st.textContent='Failed: '+e;});}"
                + "f.addEventListener('change',function(){if(f.files[0])send(f.files[0]);});"
                + "drop.addEventListener('click',function(){f.click();});"
                + "['dragenter','dragover'].forEach(function(e){drop.addEventListener(e,function(ev){ev.preventDefault();drop.classList.add('over');});});"
                + "['dragleave','drop'].forEach(function(e){drop.addEventListener(e,function(ev){ev.preventDefault();drop.classList.remove('over');});});"
                + "drop.addEventListener('drop',function(ev){if(ev.dataTransfer.files[0])send(ev.dataTransfer.files[0]);});"
                + "</script></body></html>";
    }
}
