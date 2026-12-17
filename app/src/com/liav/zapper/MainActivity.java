package com.liav.zapper;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Map;

/** The whole browsing UI is HTML (assets/index.html, also previewable on a PC — see README). This activity hosts it at
 *  https://app.zapper/ and answers two kinds of requests natively, so the page needs no CORS:
 *  /proxy?u=<url>&ua=<agent>  — downloads a playlist / Xtream API call
 *  /epg?ids=<id>,…&sids=<id>,… — programme guide for those channels (see Epg)  */
public class MainActivity extends Activity {
    static final String ORIGIN = "https://app.zapper";
    static final String[] ICONS = { "antenna_coral", "antenna_sky", "antenna_mint", "antenna_grape", "antenna_sun", "antenna_rose", "antenna_night", "smile_coral", "smile_sky", "smile_mint", "smile_grape", "smile_sun", "smile_rose", "smile_night", "signal_coral", "signal_sky", "signal_mint", "signal_grape", "signal_sun", "signal_rose", "signal_night", "wink_coral", "wink_sky", "wink_mint", "wink_grape", "wink_sun", "wink_rose", "wink_night", "bars_coral", "bars_sky", "bars_mint", "bars_grape", "bars_sun", "bars_rose", "bars_night" };
    private WebView web;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Epg.dir = getCacheDir();
        WebView.setWebContentsDebuggingEnabled((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0); // debug builds only: lets the PC inspect / script the screen (tools/cdp.ps1)
        web = new WebView(this);
        web.setBackgroundColor(0xFF0B1220);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); // channel logos are often plain http
        s.setMediaPlaybackRequiresUserGesture(false);
        // the page sizes itself (text-size setting scales a fixed canvas): the WebView must never zoom or re-fit it
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setTextZoom(100);
        web.setInitialScale(0);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!"app.zapper".equals(u.getHost())) return null;
                try {
                    switch (u.getPath()) {
                        case "/proxy": return proxy(u.getQueryParameter("u"), u.getQueryParameter("ua"));
                        case "/epg": return epg(u.getQueryParameter("ids"), u.getQueryParameter("sids"), u.getQueryParameter("max"), u.getQueryParameter("past"));
                        default: return u.getPath().startsWith("/lib/") ? libFile(u.getPath().substring(5)) : asset(u.getPath());
                    }
                } catch (Exception e) {
                    return text(502, "text/plain", String.valueOf(e.getMessage()));
                }
            }
        });
        web.loadUrl(ORIGIN + "/index.html");
        setContentView(web);
        web.requestFocus();
        startPhone();
    }

    // ---------- "Add from your phone" (PhoneServer): links and videos from a phone on the home network ----------
    private PhoneServer phone;
    private void startPhone() {
        android.content.SharedPreferences sp = getSharedPreferences("phone", MODE_PRIVATE);
        String key = sp.getString("key", "");
        if (key.isEmpty()) {
            String abc = "abcdefghjkmnpqrstuvwxyz23456789";
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder k = new StringBuilder();
            for (int i = 0; i < 6; i++) k.append(abc.charAt(r.nextInt(abc.length())));
            key = k.toString();
            sp.edit().putString("key", key).apply();
        }
        phone = new PhoneServer(new PhoneServer.Host() {
            public void add(JSONObject o) { js("window.onPhoneAdd && onPhoneAdd(" + o + ")"); }
            public void remove(String id) { js("window.onPhoneRemove && onPhoneRemove(" + JSONObject.quote(id) + ")"); }
            public void uploading(String name, int pct) { js("window.onPhoneUpload && onPhoneUpload(" + JSONObject.quote(name) + "," + pct + ",false)"); }
            public void uploaded(String name) { js("window.onPhoneUpload && onPhoneUpload(" + JSONObject.quote(name) + ",100,true)"); }
            public InputStream page() throws Exception { return getAssets().open("phone.html"); }
            public java.io.File uploadDir() { return MainActivity.this.uploadDir(); }
            public void changed() { js("window.loadLibrary && loadLibrary()"); }
        }, key);
        phone.start();
    }
    private void js(String code) { runOnUiThread(() -> web.evaluateJavascript(code, null)); }
    /** videos sent from the phone: the app's own storage (no permission needed), scanned like the TV's folders */
    java.io.File uploadDir() { return getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES); }

    @Override protected void onDestroy() {
        if (phone != null) phone.stop();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        js("window.loadLibrary && loadLibrary()");   // allowed: the TV's folders / USB join the Content tab
    }

    @Override protected void onResume() {
        super.onResume();
        String r = PlayerActivity.result;
        PlayerActivity.result = null;
        if (r != null) web.evaluateJavascript("window.onPlayerClosed && window.onPlayerClosed(" + r + ")", null);
    }

    /** Back closes whatever is open in the page first; only then leaves the app. */
    @Override public void onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false", v -> { if (!"true".equals(v)) finish(); });
    }

    private WebResourceResponse asset(String path) throws Exception {
        if (path == null || path.equals("/")) path = "/index.html";
        String ext = path.substring(path.lastIndexOf('.') + 1);
        String mime = ext.equals("html") ? "text/html" : ext.equals("js") ? "application/javascript" : ext.equals("css") ? "text/css"
                : ext.equals("svg") ? "image/svg+xml" : ext.equals("png") ? "image/png" : "application/octet-stream";
        return new WebResourceResponse(mime, "utf-8", getAssets().open(path.substring(1)));
    }

    private WebResourceResponse proxy(String url, String ua) throws Exception {
        HttpURLConnection c = Net.open(url, ua);
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) in = new ByteArrayInputStream(new byte[0]);
        String type = c.getContentType() == null ? "text/plain" : c.getContentType().split(";")[0].trim();
        WebResourceResponse r = new WebResourceResponse(type, "utf-8", in);
        r.setStatusCodeAndReasonPhrase(code, code < 400 ? "OK" : "Error");
        r.setResponseHeaders(cors());
        return r;
    }

    private WebResourceResponse epg(String ids, String sids, String max, String past) throws Exception {
        String[] a = ids == null ? new String[0] : ids.split(",", -1), b = sids == null ? new String[0] : sids.split(",", -1);
        int n = Math.max(a.length, b.length), m = max == null ? 4 : Integer.parseInt(max);
        JSONObject out = new JSONObject();
        for (int i = 0; i < n; i++) {
            String id = i < a.length ? Uri.decode(a[i]) : "", sid = i < b.length ? b[i] : "";
            out.put(id + "|" + sid, Epg.json(past != null ? Epg.past(id, Long.parseLong(past)) : Epg.get(id, sid, m)));
        }
        out.put("_status", Epg.status);
        return text(200, "application/json", out.toString());
    }

    // ---------- library: series copied onto this TV ----------
    // /sdcard/Movies/RetroAntenna/<series>/<episode videos>, + optional thumbs/cover.jpg and thumbs/<video name>.jpg
    // (copied with adb — see README "Library"). Reading it needs READ_MEDIA_VIDEO / _IMAGES (Android 13+) or
    // READ_EXTERNAL_STORAGE, granted with `adb shell pm grant` — the app never asks on screen.
    static final java.util.regex.Pattern VIDEO = java.util.regex.Pattern.compile("(?i).*\\.(mp4|m4v|mkv|avi|mov|ts|webm)$");
    private java.io.File libDir() { return new java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES), "RetroAntenna"); }

    /** {series:[{name, cover, files:[{name, u, l}]}]} — the same shape the PC's library server gives (tools/library-server.js) */
    private String library() throws Exception {
        JSONArray series = new JSONArray();
        java.io.File[] dirs = libDir().listFiles();
        if (dirs != null) for (java.io.File d : dirs) {
            java.io.File[] fs = d.isDirectory() ? d.listFiles() : null;
            if (fs == null) continue;
            String base = ORIGIN + "/lib/" + Uri.encode(d.getName()) + "/thumbs/";
            // markers.json (tools/library-markers.js): {"<file>": {intro:[s,e], credits:s}}
            JSONObject marks = new JSONObject();
            // Android 13+ lets the app read only videos / pictures from Movies, so the TV copy lives in the app's own
            // files: files/markers/<series>.json (put there with adb run-as — README "Library")
            java.io.File mf = new java.io.File(getFilesDir(), "markers/" + d.getName() + ".json");
            if (!mf.isFile()) mf = new java.io.File(d, "markers.json");
            if (mf.isFile()) try (InputStream in = new java.io.FileInputStream(mf)) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) bo.write(b, 0, n);
                marks = new JSONObject(bo.toString("UTF-8"));
            } catch (Exception ignored) {}
            JSONArray files = new JSONArray();
            for (java.io.File f : fs) {
                if (!f.isFile() || !VIDEO.matcher(f.getName()).matches()) continue;
                String thumb = f.getName().replaceFirst("\\.[^.]+$", "") + ".jpg";
                JSONObject o = new JSONObject().put("name", f.getName()).put("u", Uri.fromFile(f).toString())
                        .put("l", new java.io.File(d, "thumbs/" + thumb).isFile() ? base + Uri.encode(thumb) : "");
                if (marks.has(f.getName())) o.put("m", marks.optJSONObject(f.getName()));
                files.put(o);
            }
            if (files.length() == 0) continue;
            series.put(new JSONObject().put("name", d.getName()).put("files", files)
                    .put("cover", new java.io.File(d, "thumbs/cover.jpg").isFile() ? base + "cover.jpg" : ""));
        }
        // the rest of the TV and any USB drive: a folder of videos = a series ("Season 2" folders inside = its seasons),
        // videos on their own = movies. Phone uploads land in uploadDir() and are found the same way.
        JSONArray movies = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // sent from the phone: each video on its own, with its category (= its folder; "" = none) — the page groups them
        JSONArray ups = PhoneServer.files(uploadDir());
        for (int i = 0; i < ups.length(); i++) {
            JSONObject f = ups.getJSONObject(i);
            movies.put(new JSONObject().put("name", f.getString("name")).put("cat", f.getString("cat")).put("up", f.getString("path"))
                    .put("u", Uri.fromFile(new java.io.File(uploadDir(), f.getString("path"))).toString()));
        }
        for (java.io.File root : scanRoots()) scanRoot(root, series, movies, seen);
        return new JSONObject().put("series", series).put("movies", movies).toString();
    }

    /** where videos are looked for: phone uploads, Movies, Download, and every removable drive (USB) */
    private java.util.List<java.io.File> scanRoots() {
        java.util.List<java.io.File> r = new java.util.ArrayList<>();
        r.add(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES));
        r.add(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS));
        try {
            android.os.storage.StorageManager sm = (android.os.storage.StorageManager) getSystemService(STORAGE_SERVICE);
            for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
                if (!v.isRemovable()) continue;
                java.io.File d = android.os.Build.VERSION.SDK_INT >= 30 ? v.getDirectory() : null;
                if (d == null && v.getUuid() != null) d = new java.io.File("/storage/" + v.getUuid());
                if (d != null) r.add(d);
            }
        } catch (Exception ignored) {}
        return r;
    }

    private void scanRoot(java.io.File root, JSONArray series, JSONArray movies, java.util.Set<String> seen) {
        java.io.File[] items = root == null ? null : root.listFiles();
        if (items == null) return;
        java.util.Arrays.sort(items);
        int folders = 0;
        for (java.io.File f : items) {
            String n = f.getName();
            if (n.startsWith(".") || n.equals("Android") || n.equals("RetroAntenna") || n.equals("LOST.DIR")) continue;
            try {
                if (f.isFile() && VIDEO.matcher(n).matches()) {
                    if (seen.add(f.getPath())) movies.put(new JSONObject().put("name", n).put("u", Uri.fromFile(f).toString()));
                } else if (f.isDirectory() && folders++ < 300) {
                    JSONArray files = new JSONArray();
                    addVideos(f, "", files, 0);
                    if (files.length() > 0 && seen.add(f.getPath())) series.put(new JSONObject().put("name", n).put("files", files).put("cover", ""));
                }
            } catch (Exception ignored) {}
        }
    }

    /** videos in a series folder and its season folders (one level down; the folder name goes in front, for "Season 2") */
    private void addVideos(java.io.File dir, String prefix, JSONArray out, int depth) throws Exception {
        java.io.File[] fs = dir.listFiles();
        if (fs == null) return;
        java.util.Arrays.sort(fs);
        for (java.io.File f : fs) {
            if (f.getName().startsWith(".")) continue;
            if (f.isFile() && VIDEO.matcher(f.getName()).matches()) out.put(new JSONObject().put("name", prefix + f.getName()).put("u", Uri.fromFile(f).toString()).put("l", ""));
            else if (f.isDirectory() && depth == 0) addVideos(f, f.getName() + " ", out, 1);
        }
    }

    /** pictures from the library folder for the page (it can't read file:// itself) */
    private WebResourceResponse libFile(String rel) throws Exception {
        java.io.File root = libDir().getCanonicalFile(), f = new java.io.File(root, Uri.decode(rel)).getCanonicalFile();
        if (!f.getPath().startsWith(root.getPath() + "/") || !f.isFile()) return text(404, "text/plain", "");
        WebResourceResponse r = new WebResourceResponse(f.getName().endsWith(".png") ? "image/png" : "image/jpeg", null, new java.io.FileInputStream(f));
        r.setResponseHeaders(cors());
        return r;
    }

    private static Map<String, String> cors() {
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "no-store");
        return h;
    }

    private static WebResourceResponse text(int code, String mime, String body) {
        WebResourceResponse r = new WebResourceResponse(mime, "utf-8", new ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        r.setStatusCodeAndReasonPhrase(code, code < 400 ? "OK" : "Error");
        r.setResponseHeaders(cors());
        return r;
    }

    /** What the page can call. */
    private class Bridge {
        /** the address the TV's QR code shows: http://<tv>:8794/?k=<key>, "" without a home network */
        @JavascriptInterface public String phoneAddress() {
            String ip = PhoneServer.ip();
            return ip.isEmpty() || phone == null ? "" : "http://" + ip + ":" + PhoneServer.PORT + "/?k=" + phone.key;
        }
        /** the phone page's texts in the app's language, and the list of added sources (it shows them) */
        @JavascriptInterface public void phoneInfo(String strings, String sources) {
            if (phone == null) return;
            if (strings != null) phone.strings = strings;
            if (sources != null) phone.sources = sources;
        }
        /** reading the TV's Movies / Downloads / USB needs the videos permission (Android asks once on screen) */
        /** videos sent from the phone (Settings → Content lists them, with Delete) */
        @JavascriptInterface public String uploads() { return PhoneServer.files(uploadDir()).toString(); }
        @JavascriptInterface public boolean deleteUpload(String rel) {
            java.io.File f = PhoneServer.inside(uploadDir(), rel);
            if (f == null || !f.isFile()) return false;
            java.io.File parent = f.getParentFile();
            boolean ok = f.delete();
            if (ok && !parent.equals(uploadDir())) { String[] left = parent.list(); if (left != null && left.length == 0) parent.delete(); }
            return ok;
        }
        @JavascriptInterface public boolean mediaAccess() {
            String p = android.os.Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_VIDEO" : "android.permission.READ_EXTERNAL_STORAGE";
            return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
        }
        @JavascriptInterface public void askMedia() {
            String p = android.os.Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_VIDEO" : "android.permission.READ_EXTERNAL_STORAGE";
            runOnUiThread(() -> requestPermissions(new String[] { p }, 7));
        }
        /** The active playlist (for the EPG): {type:"m3u"|"xtream", server, user, pass, epg, ua} */
        @JavascriptInterface public void setSource(String json) {
            try { Epg.setSource(new JSONObject(json)); } catch (Exception ignored) {}
        }

        @JavascriptInterface public void reloadEpg() { Epg.reload(); }

        /** Settings → Display → App icon: exactly one Icon_* alias is enabled; the home screen shows its icon / banner.
         *  (The launcher can take a few seconds to notice; the app keeps running.) */
        @JavascriptInterface public void setIcon(String name) {
            PackageManager pm = getPackageManager();
            for (String n : ICONS) {
                pm.setComponentEnabledSetting(new ComponentName(MainActivity.this, getPackageName() + ".Icon_" + n),
                        n.equals(name) ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            }
        }

        @JavascriptInterface public String getIcon() {
            PackageManager pm = getPackageManager();
            for (String n : ICONS) {
                int s = pm.getComponentEnabledSetting(new ComponentName(MainActivity.this, getPackageName() + ".Icon_" + n));
                if (s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return n;
            }
            return "antenna_coral";   // the manifest default
        }

        /** Settings → Clear saved data: the parsed guide files go; the guide downloads again. */
        @JavascriptInterface public void clearCache() {
            java.io.File[] fs = getCacheDir().listFiles();
            if (fs != null) for (java.io.File f : fs) if (f.getName().startsWith("epg")) f.delete();
            Epg.reload();
        }

        @JavascriptInterface public String epgStatus() { return Epg.status; }

        /** series copied onto this TV (see library()) */
        @JavascriptInterface public String library() {
            try { return MainActivity.this.library(); } catch (Exception e) { return "{\"series\":[]}"; }
        }

        /** {list:[{n,u,l,e,s,t}], index, start (ms), ua, live} — opens the full-screen player. */
        @JavascriptInterface public void play(String json) {
            try {
                JSONObject o = new JSONObject(json);
                PlayerActivity.queue = o;
                startActivity(new Intent(MainActivity.this, PlayerActivity.class));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public boolean isTv() { return true; }

        @JavascriptInterface public String version() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
        }
    }

}
