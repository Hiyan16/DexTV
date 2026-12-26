package com.tejas.tvhome;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone page: a tiny HTTP server on the home network (port 8765).
 * A phone pairs once with the 6-digit PIN shown on the TV and gets a cookie; then it can use the
 * remote (media keys, typing into search, opening apps), edit the watchlist, upload a wallpaper
 * and read diagnostics. Only clients on the local network are answered.
 * Plain Java (no Android classes) so it can be tested on any JVM.
 */
final class LanPage {
    static final int PORT = 8765;
    static final String[] SERVICES = {"Netflix", "JioHotstar", "Prime Video", "YouTube", "Zee5", "SonyLIV", "Other"};
    private static final int MAX_HEADER = 8192, MAX_BODY = 4096, MAX_UPLOAD = 15 * 1024 * 1024;
    private static final int MAX_TRIES = 5;
    private static final long LOCK_MS = 5 * 60 * 1000, MAX_LOCK_MS = 60 * 60 * 1000;
    static final int PIN_LEN = 6;

    interface Store {
        /** Each item: {id, title, service}. */
        List<String[]> items();

        boolean add(String title, String service, String poster);

        void remove(String id);

        String pin();

        Set<String> tokens();

        void addToken(String token);

        /** Diagnostics text for the TV. */
        String diag();

        /** Media and navigation keys: toggle, next, prev, home. */
        void remote(String cmd);

        /** Puts text into TV Home's search and opens it. */
        void typeSearch(String text);

        /** Launchable apps: {pkg, label}. */
        List<String[]> apps();

        boolean openApp(String pkg);

        /** "title - artist" of what's playing, or "". */
        String nowPlaying();

        /** Saves an uploaded photo as the wallpaper; returns null or an error message. */
        String saveWallpaper(byte[] image);

        void clearWallpaper();
    }

    private final Store store;
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean running;
    private ServerSocket ss;
    private ExecutorService pool;
    private int failures = 0, lockouts = 0;
    private long lockUntil = 0;

    LanPage(Store store) {
        this.store = store;
    }

    boolean isRunning() {
        return running;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        pool = Executors.newFixedThreadPool(2);
        Thread t = new Thread(this::acceptLoop, "watchlist-page");
        t.setDaemon(true);
        t.start();
    }

    synchronized void stop() {
        running = false;
        try {
            if (ss != null) ss.close();
        } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
    }

    private void acceptLoop() {
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT), 8);
            while (running) {
                final Socket s = ss.accept();
                if (!isLocal(s.getInetAddress())) {
                    closeQuietly(s);
                    continue;
                }
                try {
                    pool.execute(() -> handle(s));
                } catch (Exception e) {
                    closeQuietly(s);
                }
            }
        } catch (IOException e) {
            running = false;
        }
    }

    /** Home-network clients only: private IPv4 ranges, link-local, loopback and IPv6 ULA (fc00::/7). */
    static boolean isLocal(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 16 && (b[0] & 0xfe) == 0xfc) return true;
        // IPv4-mapped IPv6 (::ffff:a.b.c.d)
        if (b.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (b[i] != 0) mapped = false;
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return isLocal(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (Exception e) {
                    return false;
                }
            }
        }
        return false;
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) { }
    }

    // ------------------------------------------------------------------ request handling

    void handle(Socket s) {
        try {
            s.setSoTimeout(8000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            Request r = Request.read(in, this);
            if (r == null) {
                send(out, 400, "text/plain", "Bad request", null, null);
                return;
            }
            route(r, out);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            closeQuietly(s);
        }
    }

    void route(Request r, OutputStream out) throws IOException {
        boolean auth = authed(r.headers);
        String path = r.path.contains("?") ? r.path.substring(0, r.path.indexOf('?')) : r.path;
        String q = r.path.contains("?") ? r.path.substring(r.path.indexOf('?') + 1) : "";
        if (r.method.equals("POST") && path.equals("/pair")) {
            pair(r, out);
            return;
        }
        if (!auth) {
            if (r.method.equals("GET") && (path.equals("/") || path.equals("/remote") || path.equals("/diag")
                    || path.equals("/wallpaper"))) {
                send(out, 200, "text/html", pinPage(null), null, null);
            } else if (r.method.equals("POST")) {
                redirect(out, "/", null);
            } else {
                send(out, 404, "text/plain", "Not found", null, null);
            }
            return;
        }
        if (r.method.equals("GET")) {
            switch (path) {
                case "/":
                    String msg = q.contains("added=1") ? "Added. It is on the TV now."
                            : q.contains("err=1") ? "Could not add: type a title (list holds up to 100)." : null;
                    send(out, 200, "text/html", listPage(msg), null, null);
                    return;
                case "/remote":
                    send(out, 200, "text/html", remotePage(q.contains("ok=1") ? "Sent to the TV." : null), null, null);
                    return;
                case "/diag":
                    send(out, 200, "text/html", diagPage(), null, null);
                    return;
                case "/wallpaper":
                    String wm = q.contains("ok=1") ? "Wallpaper set. It is on the TV now."
                            : q.contains("cleared=1") ? "Back to the built-in wallpaper."
                            : q.contains("err=") ? "Could not use that photo. Try a JPEG or PNG under 15 MB." : null;
                    send(out, 200, "text/html", wallPage(wm), null, null);
                    return;
                default:
                    send(out, 404, "text/plain", "Not found", null, null);
                    return;
            }
        }
        if (!r.method.equals("POST")) {
            send(out, 404, "text/plain", "Not found", null, null);
            return;
        }
        switch (path) {
            case "/add": {
                Map<String, String> f = r.form();
                boolean ok = store.add(nz(f.get("title")), nz(f.get("service")), nz(f.get("poster")));
                redirect(out, ok ? "/?added=1" : "/?err=1", null);
                return;
            }
            case "/remove":
                store.remove(nz(r.form().get("id")));
                redirect(out, "/", null);
                return;
            case "/key": {
                String k = nz(r.form().get("k"));
                if (k.equals("toggle") || k.equals("next") || k.equals("prev") || k.equals("home")) store.remote(k);
                redirect(out, "/remote?ok=1", null);
                return;
            }
            case "/type": {
                String t = nz(r.form().get("text")).trim();
                if (t.length() > 100) t = t.substring(0, 100);
                if (!t.isEmpty()) store.typeSearch(t);
                redirect(out, "/remote?ok=1", null);
                return;
            }
            case "/open": {
                String pkg = nz(r.form().get("pkg"));
                store.openApp(pkg);
                redirect(out, "/remote?ok=1", null);
                return;
            }
            case "/wallpaper": {
                byte[] img = multipartFile(r);
                String err = img == null ? "nofile" : store.saveWallpaper(img);
                redirect(out, err == null ? "/wallpaper?ok=1" : "/wallpaper?err=1", null);
                return;
            }
            case "/wallpaper/clear":
                store.clearWallpaper();
                redirect(out, "/wallpaper?cleared=1", null);
                return;
            default:
                send(out, 404, "text/plain", "Not found", null, null);
        }
    }

    private void pair(Request r, OutputStream out) throws IOException {
        Map<String, String> f = r.form();
        String msg;
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (now < lockUntil) {
                msg = "Too many wrong PINs. Try again later.";
            } else if (store.pin().length() == PIN_LEN && constEq(store.pin(), nz(f.get("pin")))) {
                failures = 0;
                lockouts = 0;
                byte[] b = new byte[16];
                rnd.nextBytes(b);
                StringBuilder t = new StringBuilder();
                for (byte x : b) t.append(String.format(Locale.ROOT, "%02x", x & 0xff));
                store.addToken(t.toString());
                redirect(out, "/remote", "wl=" + t + "; Path=/; Max-Age=31536000; HttpOnly; SameSite=Strict");
                return;
            } else {
                failures++;
                if (failures >= MAX_TRIES) {
                    failures = 0;
                    // 5 min, then 10, 20, 40, capped at 1 h.
                    lockUntil = now + Math.min(MAX_LOCK_MS, LOCK_MS << Math.min(lockouts, 4));
                    lockouts++;
                }
                msg = "Wrong PIN. It is shown on the TV in TV Home Settings, Phone page.";
            }
        }
        send(out, 200, "text/html", pinPage(msg), null, null);
    }

    private static boolean constEq(String a, String b) {
        if (a.length() != b.length()) return false;
        int d = 0;
        for (int i = 0; i < a.length(); i++) d |= a.charAt(i) ^ b.charAt(i);
        return d == 0;
    }

    /** Body size allowed for a request, decided from its headers before the body is read. */
    int maxBody(String method, String path, Map<String, String> headers) {
        if (method.equals("POST") && path.equals("/wallpaper") && authed(headers)) return MAX_UPLOAD;
        return MAX_BODY;
    }

    /** The first file part of a multipart/form-data body, or null. */
    static byte[] multipartFile(Request r) {
        String ct = r.headers.get("content-type");
        if (ct == null || !ct.startsWith("multipart/form-data")) return null;
        int bi = ct.indexOf("boundary=");
        if (bi < 0) return null;
        String boundary = ct.substring(bi + 9).trim();
        if (boundary.startsWith("\"")) boundary = boundary.substring(1, boundary.length() - 1);
        byte[] delim = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = r.body;
        int pos = 0;
        while (pos < body.length) {
            int hEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
            if (hEnd < 0) return null;
            String head = new String(body, pos, hEnd - pos, StandardCharsets.ISO_8859_1);
            int dataStart = hEnd + 4;
            int dataEnd = indexOf(body, delim, dataStart);
            if (dataEnd < 0) return null;
            if (head.contains("filename=") && dataEnd > dataStart) {
                byte[] out = new byte[dataEnd - dataStart];
                System.arraycopy(body, dataStart, out, 0, out.length);
                return out;
            }
            pos = dataEnd + delim.length + 2;
        }
        return null;
    }

    static int indexOf(byte[] h, byte[] n, int from) {
        outer:
        for (int i = Math.max(from, 0); i <= h.length - n.length; i++) {
            for (int j = 0; j < n.length; j++) if (h[i + j] != n[j]) continue outer;
            return i;
        }
        return -1;
    }

    private boolean authed(Map<String, String> headers) {
        String c = headers.get("cookie");
        if (c == null) return false;
        Set<String> tokens = store.tokens();
        for (String part : c.split(";")) {
            String p = part.trim();
            if (p.startsWith("wl=") && p.length() == 35 && tokens.contains(p.substring(3))) return true;
        }
        return false;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ------------------------------------------------------------------ responses

    private static void redirect(OutputStream out, String to, String cookie) throws IOException {
        send(out, 303, "text/plain", "", to, cookie);
    }

    private static void send(OutputStream out, int code, String type, String body, String location, String cookie)
            throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : code == 303 ? "See Other" : code == 404 ? "Not Found" : "Bad Request";
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        h.append("Content-Type: ").append(type).append("; charset=utf-8\r\n");
        h.append("Content-Length: ").append(b.length).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("X-Content-Type-Options: nosniff\r\n");
        h.append("Referrer-Policy: no-referrer\r\n");
        h.append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'\r\n");
        if (location != null) h.append("Location: ").append(location).append("\r\n");
        if (cookie != null) h.append("Set-Cookie: ").append(cookie).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(b);
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&#39;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    private static final String HEAD = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'><title>TV Home</title><style>"
            + "body{margin:0;font:16px -apple-system,Roboto,Segoe UI,sans-serif;background:#0b0c10;color:#f5f5f7}"
            + ".w{max-width:520px;margin:0 auto;padding:22px 18px 40px}h1{font-size:22px;margin:4px 0 2px}"
            + ".sub{color:#9a9aa6;font-size:13px;margin-bottom:18px}.card{background:#17181f;border:1px solid #262833;"
            + "border-radius:14px;padding:16px;margin-bottom:16px}label{display:block;font-size:13px;color:#9a9aa6;margin:10px 0 6px}"
            + "input,select{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #2e3040;"
            + "background:#0f1016;color:#f5f5f7;font-size:16px}button{width:100%;margin-top:14px;padding:13px;border:0;"
            + "border-radius:10px;background:#f5f5f7;color:#111;font-weight:600;font-size:16px}"
            + ".it{display:flex;align-items:center;gap:10px;padding:10px 0;border-top:1px solid #262833}"
            + ".it:first-child{border-top:0}.t{flex:1;min-width:0}.t b{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
            + ".t span{font-size:12px;color:#9a9aa6}.it form{margin:0}.it button{width:auto;margin:0;padding:8px 12px;"
            + "background:#2a2c38;color:#f5f5f7;font-weight:500;font-size:13px}.msg{padding:10px 12px;border-radius:10px;"
            + "background:#1d2a1f;color:#8fe39a;margin-bottom:14px;font-size:14px}.err{background:#2d1a1a;color:#ff8a80}"
            + ".empty{color:#9a9aa6;font-size:14px}.nav{display:flex;gap:6px;margin:0 0 16px;flex-wrap:wrap}"
            + ".nav a{flex:1;text-align:center;padding:9px 4px;border-radius:10px;background:#17181f;color:#c8c8d0;"
            + "text-decoration:none;font-size:14px;border:1px solid #262833}.nav a.on{background:#f5f5f7;color:#111;font-weight:600}"
            + ".keys{display:grid;grid-template-columns:1fr 1fr 1fr;gap:10px}.keys button{margin:0;font-size:22px;padding:16px 0}"
            + ".keys .wide{grid-column:span 3;font-size:16px;background:#2a2c38;color:#f5f5f7}"
            + ".apps{display:grid;grid-template-columns:1fr 1fr;gap:8px}.apps button{margin:0;background:#2a2c38;color:#f5f5f7;"
            + "font-weight:500;font-size:14px;padding:12px 6px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}"
            + "pre{white-space:pre-wrap;word-break:break-word;font-size:12px;line-height:1.45;color:#d8d8e0;margin:0}"
            + ".np{font-size:14px;color:#c8c8d0;margin:0 0 12px}</style></head><body><div class='w'>";

    private static String nav(String on) {
        String[][] tabs = {{"/remote", "Remote"}, {"/", "Watchlist"}, {"/wallpaper", "Wallpaper"}, {"/diag", "Diagnostics"}};
        StringBuilder b = new StringBuilder("<div class='nav'>");
        for (String[] t : tabs) {
            b.append("<a href='").append(t[0]).append("'").append(t[0].equals(on) ? " class='on'" : "").append(">")
                    .append(t[1]).append("</a>");
        }
        return b.append("</div>").toString();
    }

    String remotePage(String msg) {
        StringBuilder b = new StringBuilder(HEAD);
        b.append("<h1>TV Remote</h1>").append(nav("/remote"));
        if (msg != null) b.append("<div class='msg'>").append(esc(msg)).append("</div>");
        String np = store.nowPlaying();
        b.append("<div class='card'>");
        if (!np.isEmpty()) b.append("<div class='np'>Playing: <b>").append(esc(np)).append("</b></div>");
        b.append("<div class='keys'>");
        String[][] keys = {{"prev", "&#9198;"}, {"toggle", "&#9199;"}, {"next", "&#9197;"}};
        for (String[] k : keys) {
            b.append("<form method='post' action='/key'><input type='hidden' name='k' value='").append(k[0])
                    .append("'><button aria-label='").append(k[0]).append("'>").append(k[1]).append("</button></form>");
        }
        b.append("<form method='post' action='/key' class='wide'><input type='hidden' name='k' value='home'>")
                .append("<button class='wide'>Home</button></form></div></div>");
        b.append("<div class='card'><form method='post' action='/type'><label>Search on the TV</label>")
                .append("<input name='text' maxlength='100' placeholder='Type here, it opens TV Home search' required>")
                .append("<button>Search</button></form></div>");
        b.append("<div class='card'><label>Open an app</label><div class='apps'>");
        for (String[] a : store.apps()) {
            b.append("<form method='post' action='/open'><input type='hidden' name='pkg' value='").append(esc(a[0]))
                    .append("'><button>").append(esc(a[1])).append("</button></form>");
        }
        b.append("</div></div></div></body></html>");
        return b.toString();
    }

    String diagPage() {
        return HEAD + "<h1>Diagnostics</h1>" + nav("/diag")
                + "<div class='sub'>Copy this and send it to whoever is fixing TV Home. It holds no passwords.</div>"
                + "<div class='card'><pre>" + esc(store.diag()) + "</pre></div></div></body></html>";
    }

    String wallPage(String msg) {
        return HEAD + "<h1>Wallpaper</h1>" + nav("/wallpaper")
                + "<div class='sub'>Pick a photo. The TV resizes it to 1920 \u00d7 1080 and uses it behind the Stage layout.</div>"
                + (msg == null ? "" : "<div class='msg" + (msg.startsWith("Could") ? " err" : "") + "'>" + esc(msg) + "</div>")
                + "<div class='card'><form method='post' action='/wallpaper' enctype='multipart/form-data'>"
                + "<input type='file' name='photo' accept='image/jpeg,image/png,image/webp' required>"
                + "<button>Set as wallpaper</button></form>"
                + "<form method='post' action='/wallpaper/clear'><button style='background:#2a2c38;color:#f5f5f7'>"
                + "Use the built-in wallpaper</button></form></div></div></body></html>";
    }

    String pinPage(String msg) {
        return HEAD + "<h1>TV Home</h1><div class='sub'>Enter the 6-digit PIN shown on the TV: TV Home Settings, Phone page.</div>"
                + (msg == null ? "" : "<div class='msg err'>" + esc(msg) + "</div>")
                + "<div class='card'><form method='post' action='/pair'><label>PIN</label>"
                + "<input name='pin' inputmode='numeric' pattern='[0-9]{6}' maxlength='6' autocomplete='off' autofocus required>"
                + "<button>Pair this phone</button></form></div></div></body></html>";
    }

    String listPage(String msg) {
        StringBuilder b = new StringBuilder(HEAD);
        b.append("<h1>TV Watchlist</h1>").append(nav("/")).append("<div class='sub'>Titles appear on the TV's Home screen. OK on one opens Google TV search for it.</div>");
        if (msg != null) b.append("<div class='msg").append(msg.startsWith("Could") ? " err" : "").append("'>").append(esc(msg)).append("</div>");
        b.append("<div class='card'><form method='post' action='/add'>")
                .append("<label>Title</label><input name='title' maxlength='120' placeholder='e.g. Panchayat' required>")
                .append("<label>Service</label><select name='service'>");
        for (String s : SERVICES) b.append("<option>").append(esc(s)).append("</option>");
        b.append("</select><label>Poster image link (optional, https)</label>")
                .append("<input name='poster' maxlength='500' inputmode='url' placeholder='https://...'>")
                .append("<button>Add to watchlist</button></form></div><div class='card'>");
        List<String[]> items = store.items();
        if (items.isEmpty()) b.append("<div class='empty'>Nothing yet. Add the first title above.</div>");
        for (String[] it : items) {
            b.append("<div class='it'><div class='t'><b>").append(esc(it[1])).append("</b><span>").append(esc(it[2]))
                    .append("</span></div><form method='post' action='/remove'><input type='hidden' name='id' value='")
                    .append(esc(it[0])).append("'><button>Remove</button></form></div>");
        }
        b.append("</div></div></body></html>");
        return b.toString();
    }

    // ------------------------------------------------------------------ parsing

    static final class Request {
        String method, path;
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];

        static Request read(InputStream in, LanPage page) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int c = in.read();
                if (c < 0) return null;
                head.write(c);
                if (head.size() > MAX_HEADER) return null;
                if ((state == 0 || state == 2) && c == '\r') state++;
                else if ((state == 1 || state == 3) && c == '\n') state++;
                else state = c == '\r' ? 1 : 0;
            }
            String[] lines = new String(head.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length < 3) return null;
            Request r = new Request();
            r.method = first[0];
            r.path = first[1];
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':');
                if (k > 0) r.headers.put(lines[i].substring(0, k).trim().toLowerCase(Locale.ROOT), lines[i].substring(k + 1).trim());
            }
            String cl = r.headers.get("content-length");
            if (cl != null) {
                int n;
                try {
                    n = Integer.parseInt(cl.trim());
                } catch (NumberFormatException e) {
                    return null;
                }
                String p = r.path.contains("?") ? r.path.substring(0, r.path.indexOf('?')) : r.path;
                if (n < 0 || n > page.maxBody(r.method, p, r.headers)) return null;
                byte[] b = new byte[n];
                int off = 0;
                while (off < n) {
                    int k = in.read(b, off, n - off);
                    if (k < 0) return null;
                    off += k;
                }
                r.body = b;
            }
            return r;
        }

        Map<String, String> form() {
            Map<String, String> m = new HashMap<>();
            String s = new String(body, StandardCharsets.US_ASCII);
            for (String pair : s.split("&")) {
                int k = pair.indexOf('=');
                if (k <= 0) continue;
                try {
                    m.put(URLDecoder.decode(pair.substring(0, k), "UTF-8"), URLDecoder.decode(pair.substring(k + 1), "UTF-8"));
                } catch (Exception ignored) { }
            }
            return m;
        }
    }

    /** The TV's address on the home network (first site-local IPv4), or "" if none. */
    static String localIp() {
        try {
            String fallback = "";
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String n = ni.getName();
                        if (n.startsWith("wlan") || n.startsWith("eth")) return a.getHostAddress();
                        if (fallback.isEmpty()) fallback = a.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return "";
        }
    }
}
