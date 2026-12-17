package com.liav.zapper;

import android.util.Base64;
import android.util.Log;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

import java.util.zip.GZIPInputStream;

/** Programme guide for the active playlist. XMLTV (any playlist with an EPG url) is downloaded once and kept in memory
 *  (only programmes from 3h ago to 2 days ahead). Xtream channels missing from XMLTV are asked from the server (get_short_epg). */
final class Epg {
    static final class P { long s, e; String t, d; }

    private static JSONObject src = new JSONObject();           // {type, server, user, pass, epg, ua}
    private static Map<String, List<P>> xml = new HashMap<>();
    private static String xmlUrl = "";
    static volatile String status = "";                          // shown in settings: "loading…", "1234 channels", "error: …"
    private static final Map<String, Object[]> shortCache = new HashMap<>(); // stream id -> {time, List<P>}

    static synchronized void setSource(JSONObject s) {
        src = s;
        String url = s.optString("epg", "");
        if (url.equals(xmlUrl)) return;
        xmlUrl = url;
        xml = new HashMap<>();
        synchronized (shortCache) { shortCache.clear(); }
        if (url.isEmpty()) { status = ""; return; }
        status = "loading…";
        final String ua = s.optString("ua", "");
        // only the playlist's own channels are kept (a provider EPG often covers thousands of channels)
        final Set<String> ids = new HashSet<>();
        JSONArray a = s.optJSONArray("ids");
        for (int i = 0; a != null && i < a.length(); i++) ids.add(a.optString(i).toLowerCase());
        final long age = s.optLong("epgAge", 6 * 3600_000L);   // Settings → "Refresh the programme guide" (0 = every start)
        // background priority: parsing a 20 MB guide must not steal the CPU from scrolling the lists
        new Thread(() -> { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); load(url, ua, ids, age); }, "epg").start();
    }

    static File dir;                                             // set by MainActivity: where the parsed guide is kept
    private static File cacheFile(String url) { return new File(dir, "epg3-" + Integer.toHexString(url.hashCode()) + ".bin"); }

    /** The parsed guide is kept in a compact binary file, so reopening the app shows it at once instead of downloading
     *  and parsing a 100MB+ XMLTV again. Any age is returned: an old guide still shows while a new one downloads. */
    private static Map<String, List<P>> fromCache(String url, Set<String> ids) {
        File f = cacheFile(url);
        if (dir == null || !f.exists()) return null;
        try (java.io.DataInputStream in = new java.io.DataInputStream(new BufferedInputStream(new java.io.FileInputStream(f), 1 << 16))) {
            if (in.readInt() != 3) return null;
            Map<String, List<P>> map = new HashMap<>();
            long old = System.currentTimeMillis() - 8 * 86400_000L;
            for (int n = in.readInt(); n > 0; n--) {
                String k = in.readUTF();
                int m = in.readInt();
                List<P> l = new ArrayList<>(m);
                for (int i = 0; i < m; i++) {
                    P p = new P(); p.s = in.readLong(); p.e = in.readLong(); p.t = in.readUTF(); p.d = in.readUTF();
                    if (p.e > old) l.add(p);
                }
                if (ids.isEmpty() || ids.contains(k)) map.put(k, l);
            }
            return map.isEmpty() ? null : map;
        } catch (Throwable e) { Log.w("RetroAntenna", "epg cache unreadable", e); return null; }
    }

    private static void toCache(String url, Map<String, List<P>> map) {
        if (dir == null) return;
        File tmp = new File(dir, cacheFile(url).getName() + ".tmp");
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp), 1 << 16))) {
            out.writeInt(3);
            out.writeInt(map.size());
            for (Map.Entry<String, List<P>> en : map.entrySet()) {
                out.writeUTF(en.getKey());
                out.writeInt(en.getValue().size());
                for (P p : en.getValue()) { out.writeLong(p.s); out.writeLong(p.e); out.writeUTF(cut(p.t)); out.writeUTF(cut(p.d)); }
            }
        } catch (Throwable e) { Log.w("RetroAntenna", "epg cache", e); tmp.delete(); return; }
        // written whole first, then swapped in: a half-written file never replaces a good one
        tmp.renameTo(cacheFile(url));
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (f.getName().startsWith("epg2-")) f.delete();
    }
    private static String cut(String v) { return v == null ? "" : v.length() > 2000 ? v.substring(0, 2000) : v; }

    static synchronized void reload() {
        String u = xmlUrl;
        if (dir != null && !u.isEmpty()) cacheFile(u).delete();
        xmlUrl = "";
        try { setSource(new JSONObject(src.toString()).put("epg", u)); } catch (Exception ignored) {}
    }

    private static void load(String url, String ua, Set<String> ids, long age) {
        long t0 = System.currentTimeMillis();
        Map<String, List<P>> cached = fromCache(url, ids);
        if (cached != null) {
            synchronized (Epg.class) { if (url.equals(xmlUrl)) { xml = cached; status = cached.size() + " channels"; } }
            File f = cacheFile(url);
            Log.i("RetroAntenna", "epg from cache: " + cached.size() + " channels in " + (System.currentTimeMillis() - t0) + "ms");
            // still fresh (Settings → "Refresh the programme guide"): done. Otherwise the saved one stays on screen while a new one downloads
            if (age > 0 && System.currentTimeMillis() - f.lastModified() <= age) return;
        }
        Map<String, List<P>> map = new HashMap<>();
        HttpURLConnection c = null;
        t0 = System.currentTimeMillis();
        try {
            c = Net.open(url, ua);
            if (c.getResponseCode() >= 400) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = new BufferedInputStream(c.getInputStream(), 65536);
            in.mark(2);
            int b1 = in.read(), b2 = in.read();
            in.reset();
            if (b1 == 0x1f && b2 == 0x8b) in = new BufferedInputStream(new GZIPInputStream(in, 65536), 65536);
            // keep a week back for the archive (only when the guide is limited to the playlist's own channels)
            long now = System.currentTimeMillis(), from = now - (ids.isEmpty() ? 3 * 3600_000L : 8 * 86400_000L), to = now + 48 * 3600_000L;
            XmlPullParser x = Xml.newPullParser();
            x.setInput(in, null);
            P cur = null;
            String ch = null, tag = null;
            for (int ev = x.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = x.next()) {
                if (ev == XmlPullParser.START_TAG) {
                    tag = x.getName();
                    if ("programme".equals(tag)) {
                        ch = x.getAttributeValue(null, "channel");
                        cur = null;
                        if (ch != null && (ids.isEmpty() || ids.contains(ch.toLowerCase()))) {
                            long s = time(x.getAttributeValue(null, "start")), e = time(x.getAttributeValue(null, "stop"));
                            if (e > from && s < to) { cur = new P(); cur.s = s; cur.e = e; }
                        }
                    }
                } else if (ev == XmlPullParser.TEXT && cur != null) {
                    if ("title".equals(tag) && cur.t == null) cur.t = x.getText().trim();
                    else if ("desc".equals(tag) && cur.d == null) {
                        String d = x.getText().trim();
                        cur.d = d.length() > 400 ? d.substring(0, 400) + "…" : d;
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("programme".equals(x.getName()) && cur != null) {
                        String k = ch.toLowerCase();
                        List<P> l = map.get(k);
                        if (l == null) map.put(k, l = new ArrayList<>());
                        l.add(cur);
                        cur = null;
                    }
                    tag = null;
                }
            }
            for (List<P> l : map.values()) Collections.sort(l, (a, b) -> Long.compare(a.s, b.s));
            synchronized (Epg.class) { if (url.equals(xmlUrl)) { xml = map; status = map.size() + " channels"; } }
            Log.i("RetroAntenna", "epg loaded: " + map.size() + " channels in " + (System.currentTimeMillis() - t0) + "ms");
            toCache(url, map);
        } catch (Throwable t) {
            Log.w("RetroAntenna", "epg failed", t);
            // a failed download never wipes a guide that's already showing
            synchronized (Epg.class) { if (url.equals(xmlUrl)) { if (cached == null) xml = map; status = (cached != null ? cached.size() + " channels · " : "") + "error: " + t.getMessage(); } }
        } finally { if (c != null) c.disconnect(); }
    }

    /** XMLTV time: "20261008183000 +0300" (no offset = UTC). */
    static long time(String v) {
        if (v == null || v.length() < 12) return 0;
        // days since 1970 from the civil date (no Calendar: this runs for every programme of a huge file)
        int y = num(v, 0, 4), m = num(v, 4, 6), d = num(v, 6, 8);
        y -= m <= 2 ? 1 : 0;
        int era = y / 400, yoe = y - era * 400, doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1, doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        long days = era * 146097L + doe - 719468;
        long t = ((days * 24 + num(v, 8, 10)) * 60 + num(v, 10, 12)) * 60_000L + (v.length() >= 14 ? num(v, 12, 14) * 1000L : 0);
        int sp = v.indexOf(' ');
        if (sp > 0 && v.length() >= sp + 6) {
            int sign = v.charAt(sp + 1) == '-' ? -1 : 1;
            t -= sign * (num(v, sp + 2, sp + 4) * 3600_000L + num(v, sp + 4, sp + 6) * 60_000L);
        }
        return t;
    }
    private static int num(String s, int a, int b) { try { return Integer.parseInt(s.substring(a, b)); } catch (Exception e) { return 0; } }

    /** The current programme and the ones after it for a channel's EPG id; may hit the network (Xtream). */
    static List<P> get(String id, String sid, int max) {
        List<P> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        List<P> l = null;
        JSONObject s;
        synchronized (Epg.class) { if (id != null && !id.isEmpty()) l = xml.get(id.toLowerCase()); s = src; }
        if (l == null && "xtream".equals(s.optString("type")) && sid != null && sid.matches("\\d+")) l = xtream(s, sid);
        if (l != null) for (P p : l) { if (p.e > now) { out.add(p); if (out.size() >= max) break; } }
        return out;
    }

    /** Programmes that already started, from `fromMs` on (the archive picker). XMLTV only. */
    static List<P> past(String id, long fromMs) {
        List<P> out = new ArrayList<>();
        List<P> l;
        synchronized (Epg.class) { l = id == null || id.isEmpty() ? null : xml.get(id.toLowerCase()); }
        long now = System.currentTimeMillis();
        if (l != null) for (P p : l) if (p.s < now && p.e > fromMs) out.add(p);
        return out;
    }

    /** The programme on at a given moment (archive playback), or null. */
    static P at(String id, long t) {
        List<P> l;
        synchronized (Epg.class) { l = id == null || id.isEmpty() ? null : xml.get(id.toLowerCase()); }
        if (l != null) for (P p : l) if (p.s <= t && p.e > t) return p;
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<P> xtream(JSONObject s, String sid) {
        synchronized (shortCache) {
            Object[] hit = shortCache.get(sid);
            if (hit != null && System.currentTimeMillis() - (long) hit[0] < 15 * 60_000L) return (List<P>) hit[1];
        }
        List<P> l = new ArrayList<>();
        try {
            String url = s.getString("server") + "/player_api.php?username=" + enc(s.getString("user")) + "&password=" + enc(s.getString("pass"))
                    + "&action=get_short_epg&stream_id=" + sid + "&limit=8";
            JSONArray a = new JSONObject(Net.text(url, s.optString("ua"))).optJSONArray("epg_listings");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                P p = new P();
                p.s = o.optLong("start_timestamp") * 1000;
                p.e = o.optLong("stop_timestamp") * 1000;
                p.t = b64(o.optString("title"));
                p.d = b64(o.optString("description"));
                if (p.s > 0) l.add(p);
            }
        } catch (Exception ignored) {}
        synchronized (shortCache) { shortCache.put(sid, new Object[] { System.currentTimeMillis(), l }); }
        return l;
    }

    private static String b64(String v) {
        try { return new String(Base64.decode(v, Base64.DEFAULT), "UTF-8"); } catch (Exception e) { return v; }
    }
    static String enc(String v) { try { return java.net.URLEncoder.encode(v, "UTF-8"); } catch (Exception e) { return v; } }

    static JSONArray json(List<P> l) {
        JSONArray a = new JSONArray();
        for (P p : l) a.put(new JSONArray().put(p.s).put(p.e).put(p.t == null ? "" : p.t).put(p.d == null ? "" : p.d));
        return a;
    }

    private Epg() {}
}
