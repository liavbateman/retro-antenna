package com.liav.zapper;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** "Add from your phone": a tiny web server on the home network while the app is open (port 8794).
 *  The TV shows a QR code of http://<tv>:8794/?k=<key>; the phone page (assets/phone.html) sends links and videos.
 *  Every request needs the key, so nobody else on the network can add things.
 *    GET  /            the phone page             GET /s        its texts in the app's language
 *    GET  /sources     what's been added           POST /add     {url, name} → the page loads it (onPhoneAdd)
 *    POST /remove?id=  takes a source away         POST /upload?name=&folder=  the raw video → the TV's own storage */
final class PhoneServer {
    interface Host {
        void add(JSONObject o);
        void remove(String id);
        void uploaded(String name);
        void uploading(String name, int percent);
        InputStream page() throws Exception;
        File uploadDir();
        void changed();
    }

    static final int PORT = 8794;
    final String key;
    volatile String sources = "[]", strings = "{}";
    private final Host host;
    private ServerSocket server;

    PhoneServer(Host host, String key) { this.host = host; this.key = key; }

    void start() {
        new Thread(() -> {
            try {
                server = new ServerSocket(PORT);
                while (!server.isClosed()) {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "phone").start();
                }
            } catch (Exception e) { Log.w("RetroAntenna", "phone server: " + e); }
        }, "phone-server").start();
    }

    void stop() { try { if (server != null) server.close(); } catch (Exception ignored) {} }

    /** the TV's address on the home network (Wi-Fi or cable), "" when it has none */
    static String ip() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(8000);
            sock.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 65536);
            OutputStream out = sock.getOutputStream();
            // phone browsers often try https first: answer that at once (by closing), so they fall back to http right
            // away instead of waiting for a time-out — that was the slow / sometimes-blank page after scanning
            in.mark(1);
            int b0 = in.read();
            if (b0 < 'A' || b0 > 'Z') return;
            in.reset();
            String head = readHead(in);
            if (head == null) return;
            sock.setSoTimeout(30000);
            String[] first = head.split("\r\n", 2)[0].split(" ");
            if (first.length < 2) return;
            String method = first[0], target = first[1];
            Map<String, String> h = new HashMap<>();
            for (String line : head.split("\r\n")) { int c = line.indexOf(':'); if (c > 0) h.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim()); }
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            Map<String, String> qs = query(q < 0 ? "" : target.substring(q + 1));
            long len = 0;
            try { len = Long.parseLong(h.getOrDefault("content-length", "0")); } catch (Exception ignored) {}
            if (!key.equals(qs.get("k"))) { reply(out, 403, "text/plain", "Scan the code on the TV again".getBytes("UTF-8")); return; }
            if ("GET".equals(method) && "/".equals(path)) {
                try (InputStream p = host.page()) { reply(out, 200, "text/html; charset=utf-8", readAll(p, 1 << 20)); }
            } else if ("GET".equals(method) && "/s".equals(path)) {
                reply(out, 200, "application/json; charset=utf-8", strings.getBytes("UTF-8"));
            } else if ("GET".equals(method) && "/sources".equals(path)) {
                reply(out, 200, "application/json; charset=utf-8", sources.getBytes("UTF-8"));
            } else if ("POST".equals(method) && "/add".equals(path) && len < 65536) {
                // re-serialized: only a real JSON object reaches the page
                JSONObject o = new JSONObject(new String(readN(in, (int) len), "UTF-8"));
                host.add(new JSONObject().put("url", o.optString("url").trim()).put("name", o.optString("name").trim()));
                reply(out, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
            } else if ("POST".equals(method) && "/remove".equals(path)) {
                host.remove(qs.getOrDefault("id", ""));
                reply(out, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
            } else if ("GET".equals(method) && "/files".equals(path)) {
                reply(out, 200, "application/json; charset=utf-8", files(host.uploadDir()).toString().getBytes("UTF-8"));
            } else if ("POST".equals(method) && ("/delete".equals(path) || "/move".equals(path))) {
                File f = inside(host.uploadDir(), qs.get("path"));
                if (f == null || !f.isFile()) { reply(out, 404, "text/plain", "Not found".getBytes("UTF-8")); return; }
                File parent = f.getParentFile();
                boolean ok;
                if ("/delete".equals(path)) ok = f.delete();
                else {
                    String cat = clean(qs.get("cat"));
                    File dir = cat.isEmpty() ? host.uploadDir() : new File(host.uploadDir(), cat);
                    dir.mkdirs();
                    ok = f.renameTo(new File(dir, f.getName()));
                }
                // an emptied category folder goes too
                if (ok && !parent.equals(host.uploadDir())) { String[] left = parent.list(); if (left != null && left.length == 0) parent.delete(); }
                host.changed();
                reply(out, ok ? 200 : 400, "application/json", ("{\"ok\":" + ok + "}").getBytes("UTF-8"));
            } else if ("POST".equals(method) && "/upload".equals(path) && len > 0) {
                String name = clean(qs.get("name")), folder = clean(qs.containsKey("cat") ? qs.get("cat") : qs.get("folder"));
                if (name.isEmpty() || !MainActivity.VIDEO.matcher(name).matches()) { reply(out, 400, "text/plain", "Not a video file".getBytes("UTF-8")); return; }
                File dir = folder.isEmpty() ? host.uploadDir() : new File(host.uploadDir(), folder);
                dir.mkdirs();
                File part = new File(dir, name + ".part"), done = new File(dir, name);
                long got = 0; int shown = -1;
                byte[] b = new byte[1 << 16];
                try (FileOutputStream f = new FileOutputStream(part)) {
                    while (got < len) {
                        int n = in.read(b, 0, (int) Math.min(b.length, len - got));
                        if (n < 0) break;
                        f.write(b, 0, n);
                        got += n;
                        int pct = (int) (got * 100 / len);
                        if (pct / 10 != shown) { shown = pct / 10; host.uploading(name, pct); }
                    }
                }
                if (got < len) { part.delete(); reply(out, 400, "text/plain", "Upload cut off".getBytes("UTF-8")); return; }
                done.delete();
                part.renameTo(done);
                host.uploaded(name);
                reply(out, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
            } else {
                reply(out, 404, "text/plain", "Not found".getBytes("UTF-8"));
            }
            finish(sock);
        } catch (Exception e) { Log.w("RetroAntenna", "phone request: " + e); }
    }

    /** videos sent from the phone: [{path, cat, name, size}] (cat "" = no category) */
    static org.json.JSONArray files(File root) {
        org.json.JSONArray a = new org.json.JSONArray();
        File[] top = root == null ? null : root.listFiles();
        if (top == null) return a;
        java.util.Arrays.sort(top);
        try {
            for (File f : top) {
                if (f.isFile() && MainActivity.VIDEO.matcher(f.getName()).matches()) a.put(new JSONObject().put("path", f.getName()).put("cat", "").put("name", f.getName()).put("size", f.length()));
                else if (f.isDirectory()) {
                    File[] in = f.listFiles();
                    if (in == null) continue;
                    java.util.Arrays.sort(in);
                    for (File g : in) if (g.isFile() && MainActivity.VIDEO.matcher(g.getName()).matches())
                        a.put(new JSONObject().put("path", f.getName() + "/" + g.getName()).put("cat", f.getName()).put("name", g.getName()).put("size", g.length()));
                }
            }
        } catch (Exception ignored) {}
        return a;
    }
    /** a path the phone names, only if it's inside the uploads folder */
    static File inside(File root, String rel) {
        try {
            if (rel == null || rel.isEmpty()) return null;
            File r = root.getCanonicalFile(), f = new File(r, rel).getCanonicalFile();
            return f.getPath().startsWith(r.getPath() + File.separator) ? f : null;
        } catch (Exception e) { return null; }
    }

    /** a file / folder name from the phone: no path tricks, no hidden files */
    private static String clean(String v) {
        if (v == null) return "";
        v = v.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        while (v.startsWith(".")) v = v.substring(1);
        return v.length() > 120 ? v.substring(0, 120) : v;
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int m = 0;
        for (int c; (c = in.read()) >= 0; ) {
            b.write(c);
            m = (c == '\r' || c == '\n') ? m + 1 : 0;
            if (m == 4) return b.toString("ISO-8859-1");
            if (b.size() > 16384) return null;
        }
        return null;
    }

    private static byte[] readN(InputStream in, int n) throws Exception {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) { int r = in.read(b, got, n - got); if (r < 0) break; got += r; }
        return b;
    }

    private static byte[] readAll(InputStream in, int max) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0 && b.size() < max; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static Map<String, String> query(String q) {
        Map<String, String> m = new HashMap<>();
        for (String p : q.split("&")) {
            int e = p.indexOf('=');
            if (e <= 0) continue;
            try { m.put(java.net.URLDecoder.decode(p.substring(0, e), "UTF-8"), java.net.URLDecoder.decode(p.substring(e + 1), "UTF-8")); } catch (Exception ignored) {}
        }
        return m;
    }

    private static void reply(OutputStream out, int code, String type, byte[] body) throws Exception {
        String status = code == 200 ? "OK" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : "Bad Request";
        out.write(("HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
        out.write(body);
        out.flush();
    }
    /** the reply is sent: end it gracefully (a hard close can cut the page off on some phones) */
    private static void finish(Socket s) { try { s.shutdownOutput(); } catch (Exception ignored) {} }
}
