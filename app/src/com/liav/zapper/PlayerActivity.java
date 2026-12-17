package com.liav.zapper;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Full-screen ExoPlayer. Live: ▲▼ / CH± change channel, digits jump to a channel number, OK / ◀ = channel list, ▶ = options.
 *  Movies/episodes: OK = pause, ◀▶ = seek, ▼ = options (audio, subtitles, picture size). */
public class PlayerActivity extends Activity {
    static JSONObject queue;   // set by MainActivity before starting
    static String result;      // JSON handed back to the page: {u, index, pos, dur}

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private DefaultMediaSourceFactory mediaSources;
    private androidx.media3.exoplayer.hls.HlsMediaSource.Factory hlsSources;
    private JSONArray list;
    private JSONArray allList, favList;          // live only: the two lists (see onCreate)
    private String view = "all", allName = "All channels", guideView = "all";
    private boolean favChanged;
    private int index;
    private boolean live;
    private String ua;
    private int retries;
    private boolean triedHls;

    private FrameLayout videoBox;
    private SurfaceView surface;
    private TextView subs, msg, title, line1, line2, clock, timeText, keys, desc;
    private ImageView logo;
    private ProgressBar spinner, progress;
    private LinearLayout osd;
    private int aspect;        // 0 fit, 1 fill (crop), 2 stretch
    private VideoSize vsize = VideoSize.UNKNOWN;
    private String digits = "";
    private long seekTarget = -1;

    // ---------- archive (catch-up) ----------
    // The server answers "?utc=T" with a ~20s live-like window that starts at T and moves on in real time. Playing at
    // its start edge falls out of it at the first hiccup, so we stay in the middle: ask for T - ARC_LEAD and start
    // ARC_LEAD into the window (~12s still ahead). A ±30s jump = a new link (the window is too short to seek in).
    private static final long ARC_LEAD = 9_000;
    private JSONObject arc;          // {tpl, start, end, t, days} while watching the archive, else null
    private long arcBase;            // the moment (ms) the current link was asked for
    private long arcTarget = -1;     // pending jump target while ◀▶ presses add up
    private long pausedAt = -1;
    private int arcSkips;            // holes skipped in a row (reset by the next picture)
    private long arcLast;            // last known playing moment

    /** A 404/410 anywhere in the cause chain: that piece is gone, retrying it won't help. */
    private static boolean goneFor(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                int code = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) c).responseCode;
                return code == 404 || code == 410;
            }
        }
        return false;
    }

    /** Where in real time the picture is now (from the playlist's PROGRAM-DATE-TIME). */
    private long arcNow() {
        if (arcTarget >= 0) return arcTarget;
        if (pausedAt > 0) return pausedAt;
        androidx.media3.common.Timeline tl = player.getCurrentTimeline();
        if (!tl.isEmpty()) {
            androidx.media3.common.Timeline.Window w = tl.getWindow(player.getCurrentMediaItemIndex(), new androidx.media3.common.Timeline.Window());
            if (w.windowStartTimeMs != C.TIME_UNSET && player.getPlaybackState() != Player.STATE_IDLE) return arcLast = w.windowStartTimeMs + player.getCurrentPosition();
        }
        return Math.max(arcLast, arcBase + ARC_LEAD);   // after an error: the last moment we knew
    }

    private String arcUrl(long t) {
        long now = System.currentTimeMillis(), end = arc.optLong("end");
        java.util.Calendar c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
        c.setTimeInMillis(t);
        return arc.optString("tpl")
                .replace("{utc}", String.valueOf(t / 1000)).replace("{lutc}", String.valueOf(now / 1000))
                .replace("{duration}", String.valueOf(end > t ? (end - t) / 1000 : 7200))
                .replace("{Y}", String.valueOf(c.get(java.util.Calendar.YEAR))).replace("{m}", pad(c.get(java.util.Calendar.MONTH) + 1))
                .replace("{d}", pad(c.get(java.util.Calendar.DAY_OF_MONTH))).replace("{H}", pad(c.get(java.util.Calendar.HOUR_OF_DAY)))
                .replace("{M}", pad(c.get(java.util.Calendar.MINUTE))).replace("{S}", pad(c.get(java.util.Calendar.SECOND)));
    }
    private static String pad(int v) { return v < 10 ? "0" + v : String.valueOf(v); }

    /** Play the archive from moment t (clamped to what the server keeps; close to now = back to live). */
    private void arcOpen(long t) {
        long now = System.currentTimeMillis(), oldest = now - arc.optLong("days", 7) * 86400_000L + 120_000;
        if (t > now - 25_000) { goLive(); return; }
        t = Math.max(t, oldest);
        Log.d("RetroAntenna", "archive at " + HMS.format(t) + " (" + (now - t) / 60000 + " min ago)");
        arcBase = t - ARC_LEAD;
        arcLast = t;
        pausedAt = -1;
        retries = 0;
        prepare(0, false);
    }

    /** ◀▶: presses add up for 0.7s, then one jump (holding the key repeats every few events). */
    private void arcSeek(KeyEvent e, long ms) {
        if (e.getRepeatCount() > 0 && e.getRepeatCount() % 3 != 0) return;
        long t = arcNow() + ms, now = System.currentTimeMillis();
        arcTarget = Math.min(t, now - 20_000);
        if (t > now - 25_000) arcTarget = now;              // past the end = live
        showOsd(osdMs);
        ui.removeCallbacks(arcJump);
        ui.postDelayed(arcJump, 700);
    }
    private final Runnable arcJump = () -> {
        long t = arcTarget;
        arcTarget = -1;
        if (arc != null && t > 0) arcOpen(t);
    };

    private void goLive() {
        arc = null;
        arcTarget = -1;
        pausedAt = -1;
        retries = 0;
        prepare(0, false);
        player.play();
        say(T("● Live"), 1200);
        showOsd(osdMs);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (queue == null) { finish(); return; }
        list = queue.optJSONArray("list");
        // live: the list you came from + favorites; the side list (OK) switches between them with ◀ ▶
        JSONObject views = queue.optJSONObject("views");
        if (views != null) {
            allList = views.optJSONArray("all");
            favList = views.optJSONArray("fav");
            if (favList == null) favList = new JSONArray();
            view = queue.optString("view", "all");
            allName = queue.optString("allName", "All channels");
            list = "fav".equals(view) ? favList : allList;
        }
        index = queue.optInt("index");
        live = queue.optBoolean("live");
        ua = queue.optString("ua", "");
        aspect = getSharedPreferences("player", 0).getInt("aspect", 0);
        // the viewer's own settings (Settings → Display & remote in the page)
        JSONObject pr = queue.optJSONObject("prefs");
        if (pr != null) {
            osdMs = pr.optLong("osd", 5) * 1000;
            listMs = pr.optLong("list", 10) * 1000;
            upNext = "next".equals(pr.optString("up"));
            browseKeys = !"zap".equals(pr.optString("updown"));
            vodStep = pr.optLong("step", 10) * 1000;
            textScale = (float) pr.optDouble("text", 1);
            hints = pr.optBoolean("hints", true);
            zapFx = pr.optBoolean("zapFx", true);
            buffer = pr.optString("buffer", "balanced");
            skipIntro = pr.optString("skipIntro", "button");
            // language: the page sends the translations the player needs (key = the English text)
            JSONObject s = pr.optJSONObject("str");
            if (s != null) str = s;
            String lang = pr.optString("lang", "en");
            locale = new Locale("he".equals(lang) ? "iw" : lang);
            rtl = java.util.Arrays.asList("he", "ar", "fa", "ur").contains(lang);   // right-to-left languages mirror the player
            dirMark = rtl ? "‏" : "‎";
            try { accent = Color.parseColor(pr.optString("accent", "#3a74ff")); } catch (Exception ignored) {}
            audioLang = pr.optString("audioLang", "auto");
            subLang = pr.optString("subLang", "off");
            if ("12".equals(pr.optString("clock"))) { HM = new SimpleDateFormat("h:mm a", Locale.ENGLISH); HMS = new SimpleDateFormat("h:mm:ss a", Locale.ENGLISH); }
        }
        buildViews();

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(ua.isEmpty() ? Net.DEFAULT_UA : ua)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000).setReadTimeoutMs(20000);
        DefaultExtractorsFactory ex = new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
                .setConstantBitrateSeekingEnabled(true);
        DefaultRenderersFactory rf = new DefaultRenderersFactory(this).setEnableDecoderFallback(true);
        // DefaultDataSource: http(s) through `http`, plus file:// for series copied onto the TV (the library)
        mediaSources = new DefaultMediaSourceFactory(new androidx.media3.datasource.DefaultDataSource.Factory(this, http), ex);
        // IPTV encoders often send no IDR frames (only I-slices / recovery points): without this flag ExoPlayer waits
        // for a "keyframe" forever and the channel never starts
        hlsSources = new androidx.media3.exoplayer.hls.HlsMediaSource.Factory(http)
                .setExtractorFactory(new androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES, true))
                .setAllowChunklessPreparation(true)
                // a 404 / 410 segment is gone for good (deleted from a live window, or a hole in the archive): fail at once
                // instead of retrying it for ~8s, so failed() can jump past it
                .setLoadErrorHandlingPolicy(new androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
                    @Override public long getRetryDelayMsFor(androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo info) {
                        if (goneFor(info.exception)) return C.TIME_UNSET;
                        return super.getRetryDelayMsFor(info);
                    }
                });
        player = new ExoPlayer.Builder(this, rf).setLoadControl(loadControl()).build();
        // Settings → Player: preferred audio language, subtitles on in a chosen language
        androidx.media3.common.TrackSelectionParameters.Builder tp = player.getTrackSelectionParameters().buildUpon();
        if (!"auto".equals(audioLang)) tp.setPreferredAudioLanguage(audioLang);
        if (!"off".equals(subLang)) tp.setPreferredTextLanguage(subLang).setSelectUndeterminedTextLanguage(false);
        player.setTrackSelectionParameters(tp.build());
        player.setVideoSurfaceView(surface);
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {

            @Override public void onLoadError(EventTime t, androidx.media3.exoplayer.source.LoadEventInfo l, androidx.media3.exoplayer.source.MediaLoadData d, java.io.IOException e, boolean c) {
                Log.w("RetroAntenna", "load error " + l.uri + " " + e);
            }
            @Override public void onPlaybackStateChanged(EventTime t, int s) { Log.d("RetroAntenna", "state " + s + " pos=" + player.getCurrentPosition() + " buf=" + player.getBufferedPosition() + " offset=" + player.getCurrentLiveOffset()); }
            @Override public void onRenderedFirstFrame(EventTime t, Object o, long ms) { arcSkips = 0; Log.d("RetroAntenna", "first frame" + (arc != null ? " at " + HMS.format(arcNow()) : "")); }
            @Override public void onDroppedVideoFrames(EventTime t, int n, long ms) { Log.d("RetroAntenna", "dropped " + n); }
            @Override public void onAudioSinkError(EventTime t, Exception e) { Log.w("RetroAntenna", "audio sink " + e); }
            @Override public void onAudioUnderrun(EventTime t, int s, long a, long b) { Log.d("RetroAntenna", "audio underrun"); }
            @Override public void onVideoInputFormatChanged(EventTime t, androidx.media3.common.Format f, androidx.media3.exoplayer.DecoderReuseEvaluation r) { Log.d("RetroAntenna", "video " + f.width + "x" + f.height + " " + f.codecs + (r == null ? "" : " reuse=" + r.result)); }
            @Override public void onAudioInputFormatChanged(EventTime t, androidx.media3.common.Format f, androidx.media3.exoplayer.DecoderReuseEvaluation r) { Log.d("RetroAntenna", "audio " + f.sampleMimeType + " " + f.channelCount + "ch"); }
        });
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int s) {
                spinner.setVisibility(s == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
                if (s == Player.STATE_READY) { retries = 0; msg.setVisibility(View.GONE); card.setVisibility(View.GONE); }
                if (s == Player.STATE_ENDED && !live) { markSeen(); if (hasNext()) open(index + 1, 0); else finish(); }
            }
            @Override public void onIsPlayingChanged(boolean p) { if (!live) { if (!p) showOsd(0); else hideOsdSoon(); } }
            @Override public void onVideoSizeChanged(VideoSize v) { vsize = v; layoutVideo(); }
            @Override public void onCues(CueGroup g) {
                StringBuilder sb = new StringBuilder();
                for (Cue c : g.cues) if (c.text != null) { if (sb.length() > 0) sb.append('\n'); sb.append(c.text); }
                subs.setText(sb);
                subs.setVisibility(sb.length() > 0 ? View.VISIBLE : View.GONE);
            }
            @Override public void onPlayerError(PlaybackException e) { failed(e); }
        });
        open(index, queue.optLong("start"));
        ui.post(tick);
    }

    // ---------- playback ----------
    private JSONObject item() { return list.optJSONObject(index); }

    // settings (see onCreate) and channel memory
    private long osdMs = 5000, listMs = 10000, vodStep = 10000;
    private boolean upNext, hints = true;
    private float textScale = 1f;
    private String buffer = "balanced", audioLang = "auto", subLang = "off";
    private boolean zapFx = true;      // Settings → Player → Channel change effect
    private ZapFx fx;
    private TestCard card;
    private TextView bigNum;
    private int accent = 0xFF3A74FF;   // Settings → Display → App icon & colour
    private JSONObject str = new JSONObject();
    private Locale locale = Locale.ENGLISH;
    private boolean rtl;
    private String dirMark = "‎";   // LRM / RLM: a programme line starts on the reading side

    /** the text in the viewer's language; {n} / {t} / {time} are filled with the values in order */
    private String T(String key, Object... v) {
        String r = str.optString(key, key);
        for (Object o : v) r = r.replaceFirst("\\{[a-z]+\\}", java.util.regex.Matcher.quoteReplacement(String.valueOf(o)));
        return r;
    }
    private int playingIndex = -1, prevIndex = -1;   // ◀ goes back to prevIndex
    private boolean backEaten;

    private void open(int i, long startMs) {
        Log.d("RetroAntenna", "playing: " + list.optJSONObject(i).optString("n"));
        ui.removeCallbacks(doZap);
        if (live && zapFx && arc == null && list.optJSONObject(i).optJSONObject("arc") == null && playingIndex >= 0 && playingIndex != i) zapEffect(i);
        if (playingIndex >= 0 && playingIndex != i) prevIndex = playingIndex;
        playingIndex = i;
        index = i;
        if (pill != null) hidePill();
        retries = 0;
        triedHls = false;
        arc = list.optJSONObject(i).optJSONObject("arc");
        card.setVisibility(View.GONE);
        arcTarget = -1;
        pausedAt = -1;
        if (arc != null) arcOpen(arc.optLong("start")); else prepare(startMs, false);
        showOsd(osdMs);
    }

    // ---------- channel change effect: a quick dip to black, and the channel number small in the corner ----------
    private final Runnable hideBigNum = () -> bigNum.animate().alpha(0f).setDuration(300).withEndAction(() -> bigNum.setVisibility(View.GONE)).start();
    private void zapEffect(int i) {
        fx.burst();
        bigNum.animate().cancel();
        bigNum.setText(String.valueOf(num(list.optJSONObject(i), i)));
        bigNum.setAlpha(1f);
        bigNum.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideBigNum);
        ui.postDelayed(hideBigNum, 1100);
    }
    /** "no signal": classic colour bars, dimmed so the message on top stays easy to read */
    static final class TestCard extends View {
        private static final int[] TOP = { 0xFFC0C0C0, 0xFFC0C000, 0xFF00C0C0, 0xFF00C000, 0xFFC000C0, 0xFFC00000, 0xFF0000C0 };
        private static final int[] MID = { 0xFF0000C0, 0xFF131313, 0xFFC000C0, 0xFF131313, 0xFF00C0C0, 0xFF131313, 0xFFC0C0C0 };
        private final android.graphics.Paint p = new android.graphics.Paint();
        TestCard(android.content.Context c) { super(c); }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), h = getHeight(), bw = w / 7f;
            for (int i = 0; i < 7; i++) {
                p.setColor(TOP[i]); cv.drawRect(i * bw, 0, (i + 1) * bw, h * 0.67f, p);
                p.setColor(MID[i]); cv.drawRect(i * bw, h * 0.67f, (i + 1) * bw, h * 0.75f, p);
            }
            int[] low = { 0xFF00214C, 0xFFFFFFFF, 0xFF32006A, 0xFF131313, 0xFF090909, 0xFF131313, 0xFF1D1D1D };
            float[] lw = { 1.25f, 1.25f, 1.25f, 1.25f, 0.67f, 0.67f, 0.66f };
            float x = 0;
            for (int i = 0; i < low.length; i++) { p.setColor(low[i]); cv.drawRect(x, h * 0.75f, x + bw * lw[i], h, p); x += bw * lw[i]; }
            p.setColor(0xB3000000); cv.drawRect(0, 0, w, h, p);
        }
    }

    /** a short dip to black between channels (~0.3 s), so the switch reads as one smooth move */
    static final class ZapFx extends View {
        ZapFx(android.content.Context c) { super(c); setBackgroundColor(Color.BLACK); }
        void burst() {
            animate().cancel();
            setAlpha(1f);
            setVisibility(VISIBLE);
            animate().alpha(0f).setStartDelay(80).setDuration(260).withEndAction(() -> setVisibility(GONE)).start();
        }
    }

    private void prepare(long startMs, boolean asHls) {
        JSONObject it = item();
        String u = arc != null ? arcUrl(arcBase) : it.optString("u");
        MediaItem.Builder mi = new MediaItem.Builder().setUri(Uri.parse(u));
        String low = u.toLowerCase(Locale.ROOT);
        if (asHls || low.contains(".m3u8") || low.contains("/hls/") || low.contains("type=m3u8")) mi.setMimeType(MimeTypes.APPLICATION_M3U8);
        else if (low.contains(".mpd")) mi.setMimeType(MimeTypes.APPLICATION_MPD);
        // many IPTV servers keep only ~4 segments and delete older ones at once: ExoPlayer's default (3 segments behind
        // live) starts on the oldest one, which is gone by the time it's fetched (404). Stay closer to the live edge.
        // archive: no "catch up with live" speed changes (its clock is hours behind on purpose)
        if (arc != null) mi.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build());
        // 13s, not 8s (v7.6): af-stream cuts ~5.3s segments and keeps 4 (~21s). A segment only appears once it's whole, then
        // the playlist reload + download (~1-2s) — 8s behind the edge left ~0.3s in the buffer and stalled every 6-12s.
        // 13s = ~1.5 segments of room ahead and ~8s from the oldest one. No speeding up to catch the edge (it drained the buffer);
        // slowing down a little to rebuild it is fine.
        else if (live) mi.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(13000).setMinOffsetMs(9000)
                .setMinPlaybackSpeed(0.97f).setMaxPlaybackSpeed(1f).build());
        MediaItem m = mi.build();
        boolean hls = MimeTypes.APPLICATION_M3U8.equals(m.localConfiguration.mimeType);
        // archive: start ARC_LEAD into the window = exactly the moment asked for, with the rest of the window ahead
        long start = arc != null ? ARC_LEAD : startMs > 0 ? startMs : C.TIME_UNSET;
        player.setMediaSource((hls ? hlsSources : mediaSources).createMediaSource(m), start);
        player.prepare();
        player.play();
    }

    private void failed(PlaybackException e) {
        Log.w("RetroAntenna", "playback error " + e.getErrorCodeName() + " on " + item().optString("u"), e);
        // an url without an extension may still be HLS: try that once
        if (!triedHls && e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) { triedHls = true; prepare(0, true); return; }
        // archive: a missing piece (404) is a hole on the server — skip ~one segment ahead instead of retrying it
        if (arc != null && goneFor(e)) {
            if (++arcSkips <= 6) {
                long t = arcNow() + 5500;
                Log.d("RetroAntenna", "archive hole, skipping to " + HMS.format(t));
                if (arcSkips > 1) say(T("Skipping a missing part…"), 1500);
                int keep = arcSkips;
                arcOpen(t);
                arcSkips = keep;
                return;
            }
            arcSkips = 0;
            spinner.setVisibility(View.GONE);
            say(T("This part of the archive is missing on the server\n◀ ▶ to move, ▼ for live"), 0);
            showOsd(0);
            return;
        }
        // live: a missing segment / dropped connection just means "start again at the live edge" — quietly, a few times
        int max = live ? 12 : 4;
        if (retries < max) {
            retries++;
            if (retries > 2) say(T("Reconnecting… ({n})", retries - 2), 0);
            final int at = index;
            final long pos = live ? 0 : player.getCurrentPosition();
            // archive: carry on from the moment we were at, with a fresh link
            final long arcAt = arc != null ? arcNow() : 0;
            long delay = live ? (retries <= 2 ? 200 : 1500) : 1500L * retries;
            ui.postDelayed(() -> {
                if (at != index || player == null) return;
                if (arc != null) { int r = retries; arcOpen(arcAt); retries = r; } else prepare(pos, triedHls);
            }, delay);
            return;
        }
        spinner.setVisibility(View.GONE);
        // "no signal": a soft test card behind the message, and what to press next
        card.setVisibility(View.VISIBLE);
        say(T("No signal") + "\n" + T(live ? "▲▼ another channel  ·  ◀ the previous one" : "Back returns to the list")
            + "\n" + e.getErrorCodeName().replace("ERROR_CODE_", "").replace('_', ' ').toLowerCase(Locale.ROOT), 0);
    }

    /** ▲▼: the info bar jumps to the next channel at once, but the channel itself opens only when the presses stop
     *  (0.45s) — five quick presses go five channels on without loading the four in between. */
    private void zap(int delta) {
        int n = list.length();
        if (n < 2) return;
        if (arc != null) { arc = null; arcTarget = -1; pausedAt = -1; }   // zapping leaves the archive
        index = ((index + delta) % n + n) % n;
        showOsd(osdMs);
        ui.removeCallbacks(doZap);
        ui.postDelayed(doZap, 450);
    }
    private final Runnable doZap = () -> { if (index != playingIndex) open(index, 0); };

    /** 0: back to the channel watched before this one (pressing it again comes back). */
    private void recall() {
        if (prevIndex < 0 || prevIndex >= list.length()) { say(T("No previous channel yet"), 1500); return; }
        open(prevIndex, 0);
    }

    private int rowH() { return dp(52 * textScale); }

    // ---------- browse (▲▼ while watching): look at other channels and other times without leaving this one ----------
    // ▲▼ channel, ◀▶ earlier / later programme on it, OK watch (a past programme plays from the archive), Back close.
    private boolean browseKeys = true, browsing;
    private int browseIdx, browsePos;
    private List<Epg.P> browseProgs = new ArrayList<>();
    private long browseFrom;              // where the past starts for this channel (its archive depth)

    private void browse(int delta) {
        int n = list.length();
        if (n == 0) return;
        if (!browsing) { browsing = true; browseIdx = index; }
        browseIdle();
        browseIdx = ((browseIdx + delta) % n + n) % n;
        loadBrowse();
    }

    private void loadBrowse() {
        final int at = browseIdx;
        JSONObject it = list.optJSONObject(at);
        browseProgs = new ArrayList<>();
        browsePos = 0;
        final String id = it.optString("e"), sid = it.optString("s");
        final boolean hasArc = !it.optString("tpl").isEmpty();
        browseFrom = System.currentTimeMillis() - it.optInt("days", 0) * 86400_000L;
        renderBrowse();
        new Thread(() -> {
            List<Epg.P> l = new ArrayList<>();
            if (hasArc) for (Epg.P p : Epg.past(id, browseFrom)) if (p.e <= System.currentTimeMillis()) l.add(p);
            l.addAll(Epg.get(id, sid, 8));   // the one on now, then what's next
            ui.post(() -> {
                if (!browsing || at != browseIdx) return;
                browseProgs = l;
                long now = System.currentTimeMillis();
                browsePos = 0;
                for (int i = 0; i < l.size(); i++) if (l.get(i).s <= now && l.get(i).e > now) { browsePos = i; break; } else if (l.get(i).s > now) { browsePos = i; break; }
                renderBrowse();
            });
        }).start();
    }

    private Epg.P browseSel() { return browsePos >= 0 && browsePos < browseProgs.size() ? browseProgs.get(browsePos) : null; }

    private void renderBrowse() {
        JSONObject it = list.optJSONObject(browseIdx);
        osd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideOsd);
        String l = it.optString("l");
        if (!l.equals(loadedLogo)) { loadedLogo = l; Bitmap c = l.isEmpty() ? null : logos.get(l); logo.setImageBitmap(c); if (c == null && !l.isEmpty()) fetchLogo(l); }
        logo.setVisibility(l.isEmpty() ? View.GONE : View.VISIBLE);
        boolean here = browseIdx == playingIndex;
        // ★ = a favorite, ◀◀ = has an archive (the same marks as the side list)
        title.setText(num(it, browseIdx) + "  " + (isFav(it.optString("u")) ? "★ " : "") + it.optString("n")
            + (it.optString("tpl").isEmpty() ? "" : "  ◀◀") + (here ? "   ·  " + T("watching now") : ""));
        long now = System.currentTimeMillis();
        clock.setText(HM.format(now));
        Epg.P p = browseSel();
        if (p == null) {
            line1.setText(browseProgs.isEmpty() ? "" : "");
            line2.setText(T("No programme guide for this channel"));
            desc.setVisibility(View.GONE);
            progress.setVisibility(View.INVISIBLE);
            timeText.setText("");
        } else {
            boolean past = p.e <= now, onNow = p.s <= now && !past;
            String day = new SimpleDateFormat("EEE d/M", locale).format(p.s);
            boolean today = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(p.s).equals(new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(now));
            line1.setText(dirMark + (today ? "" : day + "   ") + HM.format(p.s) + "–" + HM.format(p.e) + "   " + p.t);
            // on now: how long is left and what comes next, without pressing ▶
            String extra = "";
            if (onNow) {
                extra = "  ·  " + T("{t} left", ago(p.e - now));
                Epg.P nx = browsePos + 1 < browseProgs.size() ? browseProgs.get(browsePos + 1) : null;
                if (nx != null && nx.t != null && !nx.t.isEmpty()) extra += "  ·  " + T("Next: {time} {title}", HM.format(nx.s), nx.t);
            }
            line2.setText(onNow ? (here ? T("On now") : T("On now  ·  OK to watch")) + extra
                    : past ? (it.optString("tpl").isEmpty() ? T("Earlier  ·  no archive on this channel") : T("Earlier  ·  OK plays it from the archive"))
                    : T("Later  ·  starts in {t}", ago(p.s - now)));
            line2.setTextColor(past ? 0xFF8FB4FF : onNow ? 0xFF44D19A : 0xFFB8C4DA);
            String d = p.d == null ? "" : p.d.trim();
            desc.setText(d);
            desc.setVisibility(d.isEmpty() ? View.GONE : View.VISIBLE);
            progress.setVisibility(onNow ? View.VISIBLE : View.INVISIBLE);
            if (onNow) progress.setProgress((int) (1000 * (now - p.s) / Math.max(1, p.e - p.s)));
            timeText.setText((browsePos + 1) + " / " + browseProgs.size());
        }
        keys.setVisibility(hints ? View.VISIBLE : View.GONE);
        keys.setText(T("▲▼  channels      ◀ ▶  earlier / later      OK  watch      Back  close"));
    }

    private String ago(long ms) {
        long m = Math.max(1, ms / 60000);
        return m < 60 ? T("{n} min", m) : m < 1440 ? T("{n} h", m / 60) + (m % 60 > 0 ? " " + T("{n} min", m % 60) : "") : T("{n} days", m / 1440);
    }

    /** browsing closes by itself when no button is pressed for a while */
    private void browseIdle() { ui.removeCallbacks(endBrowse); ui.postDelayed(endBrowse, Math.max(osdMs, 10_000)); }

    private boolean browseKey(KeyEvent e) {
        browseIdle();
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: browse(upNext ? 1 : -1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: browse(upNext ? -1 : 1); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: if (browsePos > 0) { browsePos--; renderBrowse(); } return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: if (browsePos < browseProgs.size() - 1) { browsePos++; renderBrowse(); } return true;
            // (a held OK that opened the bar must not also pick from it)
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: if (e.getRepeatCount() == 0) browseOk(); return true;
            case KeyEvent.KEYCODE_BACK: endBrowse.run(); backEaten = true; return true;
            case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_PAGE_UP: endBrowse.run(); zap(1); return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_PAGE_DOWN: endBrowse.run(); zap(-1); return true;
        }
        return true;
    }

    private void browseOk() {
        Epg.P p = browseSel();
        long now = System.currentTimeMillis();
        JSONObject it = list.optJSONObject(browseIdx);
        if (p != null && p.s > now) { say(T("Starts at {time}", HM.format(p.s)), 1500); return; }
        if (p != null && p.e <= now) {
            if (it.optString("tpl").isEmpty()) { say(T("No archive on this channel"), 1500); return; }
            int i = browseIdx;
            endBrowse.run();
            playArchive(i, p);
            return;
        }
        int i = browseIdx;
        endBrowse.run();
        if (i != playingIndex) open(i, 0); else showOsd(osdMs);
    }

    /** Play a past programme of channel i from the archive (from the browse bar). */
    private void playArchive(int i, Epg.P p) {
        JSONObject it = list.optJSONObject(i);
        ui.removeCallbacks(doZap);
        if (playingIndex >= 0 && playingIndex != i) prevIndex = playingIndex;
        playingIndex = i;
        index = i;
        retries = 0;
        triedHls = false;
        try {
            arc = new JSONObject().put("tpl", it.optString("tpl")).put("start", p.s).put("end", p.e).put("t", p.t == null ? "" : p.t).put("days", it.optInt("days", 7));
        } catch (Exception ignored) { return; }
        arcTarget = -1;
        pausedAt = -1;
        arcOpen(p.s);
        showOsd(osdMs);
    }

    private final Runnable endBrowse = () -> {
        if (!browsing) return;
        browsing = false;
        desc.setVisibility(View.GONE);
        line2.setTextColor(0xFFB8C4DA);
        ui.removeCallbacks(this.endBrowse);
        osd.setVisibility(View.GONE);
        loadedLogo = "";   // the info bar shows the playing channel again next time
    };

    /** Settings → Player → Stream: how much video to have before starting / after a stop. */
    private androidx.media3.exoplayer.LoadControl loadControl() {
        androidx.media3.exoplayer.DefaultLoadControl.Builder b = new androidx.media3.exoplayer.DefaultLoadControl.Builder();
        if ("fast".equals(buffer)) b.setBufferDurationsMs(8_000, 30_000, 1_000, 2_000);
        else if ("stable".equals(buffer)) b.setBufferDurationsMs(50_000, 90_000, 5_000, 10_000);
        return b.build();   // balanced = ExoPlayer's defaults (2.5s to start, 5s after a stop)
    }

    // ---------- keys ----------
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        // side list: OK acts on release; held (the remote repeats while held) = that channel's archive / programmes
        if (guide.getVisibility() == View.VISIBLE && isOk(e.getKeyCode())) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (e.getRepeatCount() == 0) { okLong = false; okInGuide = true; }
                else if (!okInGuide) return true;   // still holding the OK that opened the list
                else if (!okLong) { okLong = true; guideArchive(); }
            } else if (e.getAction() == KeyEvent.ACTION_UP) {
                if (okInGuide && !okLong) guideKey(e);
                okInGuide = false;
            }
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN) {
            if (backEaten && e.getKeyCode() == KeyEvent.KEYCODE_BACK) { backEaten = false; return true; }
            return super.dispatchKeyEvent(e);
        }
        int k = e.getKeyCode();
        if (guide.getVisibility() == View.VISIBLE) return guideKey(e);   // (digits there move the selection, see guideJump)
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9 && live) { typeDigit(k - KeyEvent.KEYCODE_0); return true; }
        if (browsing) return browseKey(e);
        if (arc != null) switch (k) {
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_MEDIA_REWIND: arcSeek(e, -30_000); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: arcSeek(e, 30_000); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE:
                togglePause(); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: goLive(); return true;
            case KeyEvent.KEYCODE_DPAD_UP: showOsd(osdMs); return true;
        }
        // series: OK on "Skip intro" / the next-episode countdown; Back cancels the countdown (keep watching the credits)
        if (!live && pill.getVisibility() == View.VISIBLE) {
            if (isOk(k)) { pillOk(); return true; }
            if (k == KeyEvent.KEYCODE_BACK && pillMode == PILL_NEXT) { nextCancelled = index; hidePill(); backEaten = true; return true; }
        }
        // Back closes what's on screen first (info bar), and only then leaves the player
        if (k == KeyEvent.KEYCODE_BACK && osd.getVisibility() == View.VISIBLE && (player == null || player.isPlaying())) {
            ui.removeCallbacks(hideOsd); osd.setVisibility(View.GONE); backEaten = true; return true;
        }
        // live: one job per button — OK the channel bar (on this channel), ◀ the side list (hold OK there: archive), 0 previous channel, ▶ info (again: options)
        switch (k) {
            case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_PAGE_UP: zap(1); return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_PAGE_DOWN: zap(-1); return true;
            case KeyEvent.KEYCODE_DPAD_UP: if (live) { if (browseKeys) browse(upNext ? 1 : -1); else zap(upNext ? 1 : -1); } else showOsd(osdMs); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (live) { if (browseKeys) browse(upNext ? -1 : 1); else zap(upNext ? -1 : 1); } else options(); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (live) { if (e.getRepeatCount() == 0) showGuide(); } else seekBy(e.getRepeatCount() > 3 ? -6 * vodStep : -vodStep); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (live) { if (osd.getVisibility() == View.VISIBLE) options(); else showOsd(osdMs); }
                else seekBy(e.getRepeatCount() > 3 ? 6 * vodStep : vodStep);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (live) { if (e.getRepeatCount() == 0) browse(0); } else togglePause();
                return true;
            case KeyEvent.KEYCODE_LAST_CHANNEL: recall(); return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE:
                togglePause(); return true;
            case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_INFO: case KeyEvent.KEYCODE_CAPTIONS: case KeyEvent.KEYCODE_SETTINGS:
                options(); return true;
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------- channel list over the video (live): OK opens it, ▲▼ choose, OK switches, ◀ / Back close ----------
    private LinearLayout guide;
    private android.widget.ListView guideList;
    private int guideSel;
    private final java.util.Map<Integer, Epg.P> guideNow = new java.util.HashMap<>();
    private final java.util.Set<Integer> guideAsked = new java.util.HashSet<>();

    private void buildGuide(FrameLayout root) {
        guide = new LinearLayout(this);
        guide.setOrientation(LinearLayout.VERTICAL);
        guide.setPadding(dp(18), dp(18), dp(18), dp(12));
        guide.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[] { 0xF20B1220, 0xE60B1220, 0x000B1220 }));
        // two views at the top: the list you came from / favorites (◀ ▶ switch)
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), 0, 0, dp(6));
        headAll = tv(15, Color.WHITE, true);
        headFav = tv(15, Color.WHITE, true);
        for (TextView t : new TextView[] { headAll, headFav }) {
            t.setPadding(dp(14), dp(6), dp(14), dp(6));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
            p.rightMargin = dp(6);
            head.addView(t, p);
        }
        guide.addView(head);
        guideHint = tv(12, 0xFF8D9AB3, false);
        guideHint.setPadding(dp(8), 0, 0, dp(8));
        guide.addView(guideHint);
        guideEmpty = tv(15, 0xFFB8C4DA, false);
        guideEmpty.setText(T("No favorite channels yet.\n\nWhile watching: ▶ ▶ → ★ Add to favorites"));
        guideEmpty.setPadding(dp(12), dp(20), dp(12), 0);
        guideEmpty.setVisibility(View.GONE);
        guide.addView(guideEmpty);
        guideList = new android.widget.ListView(this);
        guideList.setDivider(null);
        guideList.setSelector(new android.graphics.drawable.ColorDrawable(0));
        guideList.setFocusable(false);
        guideList.setVerticalScrollBarEnabled(false);
        guideList.setAdapter(new android.widget.BaseAdapter() {
            @Override public int getCount() { return gl().length(); }
            @Override public Object getItem(int i) { return gl().optJSONObject(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, android.view.ViewGroup parent) {
                LinearLayout row = (LinearLayout) v;
                if (row == null) {
                    row = new LinearLayout(PlayerActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), 0, dp(10), 0);
                    row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, rowH()));
                    TextView num = tv(14, 0xFF8D9AB3, false);
                    num.setGravity(Gravity.END);
                    row.addView(num, new LinearLayout.LayoutParams(dp(30), -2));
                    ImageView lg = new ImageView(PlayerActivity.this);
                    lg.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    GradientDrawable lb = new GradientDrawable();
                    lb.setColor(0xFF0D1626); lb.setCornerRadius(dp(5));
                    lg.setBackground(lb);
                    lg.setPadding(dp(3), dp(3), dp(3), dp(3));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(38));
                    lp.leftMargin = dp(10);
                    row.addView(lg, lp);
                    LinearLayout col = new LinearLayout(PlayerActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);
                    col.setPadding(dp(12), 0, 0, 0);
                    TextView name = tv(17, Color.WHITE, true); name.setSingleLine(true);
                    // programme lines read left to right like the names, even when the title is Hebrew
                    TextView now = tv(13, 0xFFFFC266, false); now.setSingleLine(true); now.setTextDirection(View.TEXT_DIRECTION_LTR);
                    ProgressBar pb = new ProgressBar(PlayerActivity.this, null, android.R.attr.progressBarStyleHorizontal);
                    pb.setMax(1000);
                    LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(220), dp(3));
                    pp.topMargin = dp(3);
                    col.addView(name); col.addView(now); col.addView(pb, pp);
                    row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
                }
                JSONObject it = gl().optJSONObject(i);
                boolean sel = i == guideSel, playing = it.optString("u").equals(playingUrl());
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(8));
                bg.setColor(sel ? accent : playing ? 0xFF1D2C4D : 0);
                row.setBackground(bg);
                ((TextView) row.getChildAt(0)).setText(String.valueOf(num(it, i)));
                ImageView lg = (ImageView) row.getChildAt(1);
                String logoUrl = it.optString("l");
                Bitmap bmp = logoUrl.isEmpty() ? null : logos.get(logoUrl);
                lg.setImageBitmap(bmp);
                if (bmp == null && !logoUrl.isEmpty()) fetchLogo(logoUrl);
                LinearLayout col = (LinearLayout) row.getChildAt(2);
                // ◀◀ = this channel has an archive (hold OK on it)
                ((TextView) col.getChildAt(0)).setText((playing ? "▶ " : "") + it.optString("n") + (it.optString("tpl").isEmpty() ? "" : "  ◀◀"));
                Epg.P p = guideNow.get(i);
                long now = System.currentTimeMillis();
                TextView nowText = (TextView) col.getChildAt(1);
                nowText.setText(p == null ? "" : "‎" + HM.format(p.s) + "   " + p.t + (p.e > now ? "   ·  " + T("{t} left", ago(p.e - now)) : ""));   // LRM: the line starts on the left
                nowText.setTextColor(sel ? 0xFFDFE7FF : 0xFFFFC266);
                ProgressBar pb = (ProgressBar) col.getChildAt(2);
                pb.setVisibility(p == null ? View.INVISIBLE : View.VISIBLE);
                if (p != null) pb.setProgress((int) (1000 * (now - p.s) / Math.max(1, p.e - p.s)));
                pb.setProgressTintList(android.content.res.ColorStateList.valueOf(sel ? Color.WHITE : 0xFFFFC266));
                pb.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(sel ? 0x66FFFFFF : 0x33FFFFFF));
                if (!guideAsked.contains(i)) askNow(i);
                return row;
            }
        });
        guide.addView(guideList, new LinearLayout.LayoutParams(-1, 0, 1));
        guide.setVisibility(View.GONE);
        root.addView(guide, new FrameLayout.LayoutParams(dp(460), -1, Gravity.LEFT));   // left in every language: ◀ opens it (its rows still read right to left in Hebrew)
    }

    /** the current programme for a row, fetched once per opening of the list */
    private void askNow(int i) {
        guideAsked.add(i);
        JSONObject it = gl().optJSONObject(i);
        final String id = it.optString("e"), sid = it.optString("s");
        new Thread(() -> {
            List<Epg.P> r = Epg.get(id, sid, 1);
            long now = System.currentTimeMillis();
            Epg.P p = !r.isEmpty() && r.get(0).s <= now ? r.get(0) : null;
            ui.post(() -> { if (p != null) guideNow.put(i, p); refreshGuide(); });
        }).start();
    }

    private void refreshGuide() {
        if (guide.getVisibility() == View.VISIBLE) ((android.widget.BaseAdapter) guideList.getAdapter()).notifyDataSetChanged();
    }

    /** channel logos, shared by the list and the info bar; kept for the life of the app */
    private static final android.util.LruCache<String, Bitmap> logos = new android.util.LruCache<>(300);
    private final java.util.Set<String> logoLoading = new java.util.HashSet<>();

    private void fetchLogo(String url) {
        if (!logoLoading.add(url)) return;
        new Thread(() -> {
            try {
                HttpURLConnection c = Net.open(url, ua);
                try (InputStream in = c.getInputStream()) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    if (b != null) ui.post(() -> { logos.put(url, b); refreshGuide(); if (url.equals(loadedLogo)) logo.setImageBitmap(b); });
                } finally { c.disconnect(); }
            } catch (Exception ignored) {}
        }).start();
    }

    private TextView headAll, headFav, guideHint, guideEmpty;
    private boolean okLong, okInGuide;
    private static boolean isOk(int k) { return k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER; }

    /** the list the side panel shows (all / favorites); outside live TV just the one list */
    private JSONArray gl() { return allList == null ? list : "fav".equals(guideView) ? favList : allList; }
    private String playingUrl() { JSONObject it = playingIndex >= 0 && playingIndex < list.length() ? list.optJSONObject(playingIndex) : item(); return it == null ? "" : it.optString("u"); }
    private static int indexOfUrl(JSONArray a, String u) { for (int i = 0; a != null && i < a.length(); i++) if (u.equals(a.optJSONObject(i).optString("u"))) return i; return -1; }

    private void updateGuideHead() {
        boolean two = allList != null;
        headFav.setVisibility(two ? View.VISIBLE : View.GONE);
        headAll.setText(two ? allName : T("Channels"));
        headFav.setText("★  " + T("Favorites") + (favList != null && favList.length() > 0 ? "  " + favList.length() : ""));
        for (TextView t : new TextView[] { headAll, headFav }) {
            boolean on = (t == headFav) == "fav".equals(guideView);
            GradientDrawable b = new GradientDrawable();
            b.setCornerRadius(dp(999));
            b.setColor(on ? accent : 0x22FFFFFF);
            t.setBackground(b);
            t.setTextColor(on ? Color.WHITE : 0xFF8D9AB3);
        }
        guideHint.setText(two ? T("◀ ▶  switch list      OK  watch      hold OK  programmes and archive      Back  close") : T("OK  watch      hold OK  programmes and archive      Back  close"));
        guideEmpty.setVisibility(gl().length() == 0 ? View.VISIBLE : View.GONE);
    }

    private void showGuide() {
        okInGuide = false;
        osd.setVisibility(View.GONE);
        guideView = view;
        guideSel = Math.max(0, indexOfUrl(gl(), playingUrl()));
        guideNow.clear(); guideAsked.clear();
        guide.setVisibility(View.VISIBLE);
        updateGuideHead();
        ((android.widget.BaseAdapter) guideList.getAdapter()).notifyDataSetChanged();
        guideList.setSelectionFromTop(guideSel, rowH() * 4);
        guideIdle();
    }
    private void hideGuide() { guide.setVisibility(View.GONE); ui.removeCallbacks(closeGuide); }
    private final Runnable closeGuide = this::hideGuide;
    private void guideIdle() { ui.removeCallbacks(closeGuide); if (listMs > 0) ui.postDelayed(closeGuide, listMs); }

    /** the side panel shows the other list (the channel playing stays selected if it's in it) */
    private void flipGuide() {
        if (allList == null) return;
        guideView = "fav".equals(guideView) ? "all" : "fav";
        guideSel = Math.max(0, indexOfUrl(gl(), playingUrl()));
        guideNow.clear(); guideAsked.clear();
        updateGuideHead();
        ((android.widget.BaseAdapter) guideList.getAdapter()).notifyDataSetChanged();
        guideList.setSelectionFromTop(guideSel, rowH() * 4);
    }

    /** zapping (▲▼, CH±) now goes through list `v` — the one a channel was picked from */
    private void switchList(String v) {
        if (allList == null || v.equals(view)) return;
        String cur = playingUrl();
        view = v;
        list = "fav".equals(v) ? favList : allList;
        prevIndex = -1;
        playingIndex = indexOfUrl(list, cur);
        index = Math.max(0, playingIndex);
    }

    // digits in the side list: the selection jumps to that channel number (nothing switches until OK)
    private String guideDigits = "";
    private final Runnable guideJump = () -> {
        int want = 0;
        try { want = Integer.parseInt(guideDigits); } catch (Exception ignored) {}
        guideDigits = "";
        JSONArray l = gl();
        for (int i = 0; i < l.length(); i++) if (num(l.optJSONObject(i), i) == want) {
            guideSel = i;
            ((android.widget.BaseAdapter) guideList.getAdapter()).notifyDataSetChanged();
            guideList.setSelectionFromTop(i, rowH() * 4);
            msg.setVisibility(View.GONE);
            return;
        }
        say(T("No channel {n}", want), 1200);
    };

    private boolean guideKey(KeyEvent e) {
        int k0 = e.getKeyCode();
        if (k0 >= KeyEvent.KEYCODE_0 && k0 <= KeyEvent.KEYCODE_9) {
            guideDigits += (k0 - KeyEvent.KEYCODE_0);
            say(guideDigits, 0);
            ui.removeCallbacks(guideJump);
            ui.postDelayed(guideJump, guideDigits.length() >= 4 ? 0 : 900);
            guideIdle();
            return true;
        }
        int n = gl().length(), step = 0;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: step = -1; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: step = 1; break;
            case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_PAGE_UP: step = -8; break;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_PAGE_DOWN: step = 8; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT: if (e.getRepeatCount() == 0) flipGuide(); guideIdle(); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: {
                if (n == 0) return true;
                String u = gl().optJSONObject(guideSel).optString("u");
                hideGuide();
                switchList(guideView);
                int i = indexOfUrl(list, u);
                if (i >= 0 && !u.equals(playingUrl())) open(i, 0); else showOsd(osdMs);
                return true;
            }
            case KeyEvent.KEYCODE_BACK: hideGuide(); backEaten = true; return true;
            default: return true;
        }
        if (n == 0) return true;
        guideSel = Math.max(0, Math.min(n - 1, guideSel + step));
        ((android.widget.BaseAdapter) guideList.getAdapter()).notifyDataSetChanged();
        int first = guideList.getFirstVisiblePosition(), last = guideList.getLastVisiblePosition();
        if (guideSel <= first || guideSel >= last) guideList.setSelectionFromTop(guideSel, guideSel <= first ? rowH() : guideList.getHeight() - rowH() * 2);
        guideIdle();
        return true;
    }

    // ---------- a channel's programmes by day (long OK in the side list): earlier = archive, later = info ----------
    private void guideArchive() {
        if (gl().length() == 0) return;
        final JSONObject it = gl().optJSONObject(guideSel);
        final String view0 = guideView;
        hideGuide();
        final boolean hasArc = !it.optString("tpl").isEmpty();
        final long now = System.currentTimeMillis(), from = now - it.optInt("days", 0) * 86400_000L;
        final String id = it.optString("e"), sid = it.optString("s");
        new Thread(() -> {
            List<Epg.P> l = new ArrayList<>();
            if (hasArc) l.addAll(Epg.past(id, from));
            java.util.Set<Long> seen = new java.util.HashSet<>();
            for (Epg.P p : l) seen.add(p.s);
            for (Epg.P p : Epg.get(id, sid, 60)) if (seen.add(p.s)) l.add(p);
            java.util.Collections.sort(l, (a, b) -> Long.compare(a.s, b.s));
            ui.post(() -> {
                if (l.isEmpty() && !hasArc) { say(T("No programme guide for this channel"), 1800); return; }
                archiveDialog(it, view0, l, hasArc, from);
            });
        }).start();
    }

    private void archiveDialog(JSONObject it, String fromView, List<Epg.P> progs, boolean hasArc, long from) {
        android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF5111A2E); bg.setCornerRadius(dp(18)); bg.setStroke(dp(1), 0x22FFFFFF);
        box.setBackground(bg);
        TextView head = tv(20, Color.WHITE, true);
        head.setText("◀◀  " + it.optString("n"));
        head.setPadding(dp(8), 0, dp(8), dp(8));
        box.addView(head);

        // days: as far back as the archive goes … today … as far ahead as the guide goes
        long now = System.currentTimeMillis();
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(now); c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0); c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0);
        final long today = c.getTimeInMillis();
        List<Long> days = new ArrayList<>();
        int back = (int) Math.ceil((today - from) / 86400_000.0);
        long lastStart = progs.isEmpty() ? now : progs.get(progs.size() - 1).s;
        for (int i = -back; ; i++) {
            java.util.Calendar dc = (java.util.Calendar) c.clone();
            dc.add(java.util.Calendar.DAY_OF_MONTH, i);
            if (dc.getTimeInMillis() > Math.max(lastStart, today)) break;
            days.add(dc.getTimeInMillis());
        }
        LinearLayout chips = new LinearLayout(this);
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(chips);
        box.addView(hs);
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(rows);
        box.addView(sv, new LinearLayout.LayoutParams(-1, dp(300 * textScale)));
        TextView hint = tv(12, 0xFF8D9AB3, false);
        hint.setText(hasArc ? T("◀ ▶ day      OK  earlier = from the archive · on now = from its start      Back  close") : T("This channel has no archive — programme guide only"));
        hint.setPadding(dp(8), dp(10), 0, 0);
        box.addView(hint);

        final List<TextView> chipViews = new ArrayList<>();
        final Runnable[] fill = new Runnable[1];
        final int[] dayIdx = { Math.max(0, days.indexOf(today)) };
        SimpleDateFormat dn = new SimpleDateFormat("EEE d/M", locale);
        for (int i = 0; i < days.size(); i++) {
            long t = days.get(i);
            TextView chip = tv(14, Color.WHITE, true);
            chip.setText(t == today ? T("Today") : t == today - 86400_000L ? T("Yesterday") : t == today + 86400_000L ? T("Tomorrow") : dn.format(t));
            chip.setPadding(dp(14), dp(7), dp(14), dp(7));
            chip.setFocusable(true);
            final int di = i;
            chip.setOnClickListener(v -> { dayIdx[0] = di; fill[0].run(); });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
            p.rightMargin = dp(6); p.bottomMargin = dp(8);
            chips.addView(chip, p);
            chipViews.add(chip);
        }
        fill[0] = () -> {
            for (int i = 0; i < chipViews.size(); i++) {
                // the chosen day is blue; the one the cursor is on gets a white ring
                android.graphics.drawable.StateListDrawable st = new android.graphics.drawable.StateListDrawable();
                GradientDrawable f = pill(i == dayIdx[0] ? accent : 0x33FFFFFF);
                f.setStroke(dp(2), Color.WHITE);
                st.addState(new int[] { android.R.attr.state_focused }, f);
                st.addState(new int[] {}, pill(i == dayIdx[0] ? accent : 0x22FFFFFF));
                chipViews.get(i).setBackground(st);
            }
            rows.removeAllViews();
            long d0 = days.get(dayIdx[0]), d1 = d0 + 86400_000L, t = System.currentTimeMillis();
            View focusRow = null;
            for (Epg.P p : progs) {
                if (p.s >= d1 || p.e <= Math.max(d0, from)) continue;
                boolean later = p.s > t, onNow = p.s <= t && p.e > t;
                TextView r = tv(16, later ? 0xFF8D9AB3 : Color.WHITE, onNow);
                r.setText(dirMark + HM.format(p.s) + "    " + p.t + (onNow ? "      · " + T("on now") + (hasArc ? ", " + T("from the start") : "") : later ? "      · " + T("later") : ""));
                r.setSingleLine(true);
                r.setEllipsize(android.text.TextUtils.TruncateAt.END);
                r.setPadding(dp(12), dp(9), dp(12), dp(9));
                r.setFocusable(true);
                r.setBackground(focusBg());
                r.setOnClickListener(v -> {
                    long n2 = System.currentTimeMillis();
                    if (p.s > n2) { say(T("Starts at {time}", HM.format(p.s)), 1500); return; }
                    if (!hasArc) { say(T("No archive on this channel"), 1500); return; }
                    d.dismiss();
                    switchList(fromView);
                    int i = indexOfUrl(list, it.optString("u"));
                    if (i >= 0) playArchive(i, p);
                });
                rows.addView(r, new LinearLayout.LayoutParams(-1, -2));
                if (onNow || focusRow == null && !later) focusRow = r;
                if (onNow) focusRow = r;
            }
            if (rows.getChildCount() == 0) {
                TextView empty = tv(15, 0xFFB8C4DA, false);
                empty.setText(T("No programmes on this day"));
                empty.setPadding(dp(12), dp(16), dp(12), dp(16));
                rows.addView(empty);
                chipViews.get(dayIdx[0]).requestFocus();
            } else {
                View f = focusRow != null ? focusRow : rows.getChildAt(0);
                f.requestFocus();
                sv.post(() -> sv.smoothScrollTo(0, Math.max(0, f.getTop() - dp(100))));
            }
        };
        // ◀ ▶ anywhere in the list changes the day
        d.setOnKeyListener((dlg, code, ev) -> {
            if (ev.getAction() != KeyEvent.ACTION_DOWN) return false;
            if ((code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) && rows.hasFocus()) {
                int nd = dayIdx[0] + (code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                if (nd >= 0 && nd < days.size()) { dayIdx[0] = nd; fill[0].run(); }
                return true;
            }
            return false;
        });
        d.setContentView(box);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            d.getWindow().setLayout(dp(620 * textScale), -2);
        }
        d.show();
        fill[0].run();
    }

    private GradientDrawable pill(int color) { GradientDrawable b = new GradientDrawable(); b.setColor(color); b.setCornerRadius(dp(999)); return b; }

    /** row background: blue when focused, clear otherwise */
    private android.graphics.drawable.StateListDrawable focusBg() {
        android.graphics.drawable.StateListDrawable st = new android.graphics.drawable.StateListDrawable();
        GradientDrawable f = new GradientDrawable();
        f.setColor(accent); f.setCornerRadius(dp(10));
        st.addState(new int[] { android.R.attr.state_focused }, f);
        st.addState(new int[] {}, new android.graphics.drawable.ColorDrawable(0));
        return st;
    }

    // ---------- favorites from the player (▶ ▶ → ★) ----------
    private boolean isFav(String u) { return favList != null && indexOfUrl(favList, u) >= 0; }

    private void toggleFav() {
        if (favList == null) return;
        JSONObject it = list.optJSONObject(playingIndex >= 0 ? playingIndex : index);
        String u = it.optString("u");
        int at = indexOfUrl(favList, u);
        JSONArray next = new JSONArray();
        for (int i = 0; i < favList.length(); i++) if (i != at) next.put(favList.optJSONObject(i));
        if (at < 0) next.put(it);
        favChanged = true;
        boolean wasFavView = "fav".equals(view);
        if (wasFavView && at >= 0 && indexOfUrl(allList, u) >= 0) {
            // removed the channel you're watching from the list you're zapping through: carry on in all channels
            favList = next;
            view = "fav";
            switchList("all");
        } else {
            favList = next;
            if (wasFavView) { list = favList; playingIndex = indexOfUrl(list, u); index = Math.max(0, playingIndex); }
        }
        say(at < 0 ? T("★ Added to favorites") : T("Removed from favorites"), 1500);
        showOsd(osdMs);
    }

    private void togglePause() {
        if (arc != null) {
            // the archive window keeps moving while paused: resume with a fresh link from where we stopped
            if (player.isPlaying()) { pausedAt = arcNow(); player.pause(); showOsd(0); }
            else { long t = pausedAt; pausedAt = -1; if (t > 0) arcOpen(t); player.play(); showOsd(osdMs); }
            return;
        }
        if (player.isPlaying()) player.pause(); else player.play();
        showOsd(player.isPlaying() ? osdMs : 0);
    }

    /** Repeated presses add up before the actual seek, so holding ▶ skips quickly. */
    private void seekBy(long ms) {
        long dur = player.getDuration();
        if (seekTarget < 0) seekTarget = player.getCurrentPosition();
        seekTarget = Math.max(0, seekTarget + ms);
        if (dur != C.TIME_UNSET) seekTarget = Math.min(seekTarget, dur - 2000);
        showOsd(osdMs);
        ui.removeCallbacks(doSeek);
        ui.postDelayed(doSeek, 600);
    }
    private final Runnable doSeek = () -> { if (seekTarget >= 0) player.seekTo(seekTarget); seekTarget = -1; };

    private void typeDigit(int d) {
        endBrowse.run();
        // 0 on its own = back to the previous channel (like a cable box's "recall")
        if (d == 0 && digits.isEmpty()) { recall(); return; }
        digits += d;
        say(digits, 0);
        ui.removeCallbacks(jump);
        ui.postDelayed(jump, digits.length() >= 4 ? 0 : 1600);
    }
    private final Runnable jump = () -> {
        int n = 0;
        try { n = Integer.parseInt(digits); } catch (Exception ignored) {}
        digits = "";
        msg.setVisibility(View.GONE);
        // the channel numbers the app shows ("My order", hidden channels left out); old lists: the position
        JSONArray l = allList != null ? allList : list;
        int at = -1;
        for (int i = 0; i < l.length() && at < 0; i++) if (l.optJSONObject(i).optInt("num", -1) == n) at = i;
        if (at < 0 && n >= 1 && n <= l.length() && l.length() > 0 && l.optJSONObject(0).optInt("num", -1) < 0) at = n - 1;
        if (at < 0) { say(T("No channel {n}", n), 1500); return; }
        if (l != list) switchList("all");
        open(at, 0);
    };
    /** a channel's number as the app shows it */
    private static int num(JSONObject it, int i) { return it == null ? i + 1 : it.optInt("num", i + 1); }

    // ---------- options: audio / subtitles / picture size — a panel in the app's own look ----------
    private static final class Opt {
        final String section, label; final boolean on; final Runnable act;
        Opt(String section, String label, boolean on, Runnable act) { this.section = section; this.label = label; this.on = on; this.act = act; }
    }

    private void options() {
        List<Opt> opts = new ArrayList<>();
        Tracks tracks = player.getCurrentTracks();
        for (int type : new int[] { C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT }) {
            String section = type == C.TRACK_TYPE_AUDIO ? T("AUDIO") : T("SUBTITLES");
            int count = 0;
            boolean anyOn = false;
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != type) continue;
                for (int t = 0; t < g.length; t++) {
                    if (!g.isTrackSupported(t)) continue;
                    boolean on = g.isTrackSelected(t);
                    anyOn |= on;
                    final Tracks.Group gg = g; final int tt = t;
                    opts.add(new Opt(section, describe(g.getTrackFormat(t), ++count), on, () -> player.setTrackSelectionParameters(
                            player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(type, false)
                                    .setOverrideForType(new TrackSelectionOverride(gg.getMediaTrackGroup(), tt)).build())));
                }
            }
            // "off" only when there are subtitles to turn off
            if (type == C.TRACK_TYPE_TEXT && count > 0) opts.add(new Opt(section, T("Off"), !anyOn, () -> player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build())));
        }
        String[] names = { T("Fit the screen"), T("Fill the screen (crop)"), T("Stretch") };
        for (int a = 0; a < 3; a++) {
            final int aa = a;
            opts.add(new Opt(T("PICTURE"), names[a], aspect == a, () -> {
                aspect = aa;
                getSharedPreferences("player", 0).edit().putInt("aspect", aspect).apply();
                layoutVideo();
            }));
        }
        if (live && favList != null && arc == null) { final boolean f = isFav(playingUrl()); opts.add(new Opt(T("CHANNEL"), f ? "★  " + T("Remove from favorites") : "☆  " + T("Add to favorites"), false, this::toggleFav)); }
        if (live) opts.add(new Opt(T("STREAM"), arc != null ? T("Back to live") : T("Reload this channel"), false, () -> { if (arc != null) goLive(); else open(index, 0); }));

        android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(16), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2111A2C); bg.setCornerRadius(dp(16)); bg.setStroke(dp(1), 0xFF22304D);
        box.setBackground(bg);
        TextView head = tv(20, Color.WHITE, true);
        head.setText(item().optString("n"));
        head.setPadding(dp(10), 0, dp(10), dp(6));
        box.addView(head);
        String last = "";
        View first = null;
        for (Opt o : opts) {
            if (!o.section.equals(last)) {
                last = o.section;
                TextView s = tv(12, 0xFF8D9AB3, true);
                s.setText(o.section);
                if (!rtl) s.setLetterSpacing(0.1f);   // (Hebrew has no capitals; spaced letters only break it up)
                s.setPadding(dp(10), dp(10), dp(10), dp(4));
                box.addView(s);
            }
            TextView r = tv(17, Color.WHITE, false);
            r.setText((o.on ? "●  " : "○  ") + o.label);
            r.setPadding(dp(12), dp(9), dp(12), dp(9));
            r.setFocusable(true);
            android.graphics.drawable.StateListDrawable st = new android.graphics.drawable.StateListDrawable();
            GradientDrawable f = new GradientDrawable();
            f.setColor(accent); f.setCornerRadius(dp(10));
            st.addState(new int[] { android.R.attr.state_focused }, f);
            st.addState(new int[] {}, new android.graphics.drawable.ColorDrawable(0));
            r.setBackground(st);
            r.setOnClickListener(v -> { d.dismiss(); o.act.run(); });
            box.addView(r, new LinearLayout.LayoutParams(-1, -2));
            if (first == null) first = r;   // focus starts on the first choice
        }
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        d.setContentView(sv);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            d.getWindow().setLayout(dp(480 * textScale), -2);
        }
        d.show();
        if (first != null) first.requestFocus();
    }

    /** "English · 5.1", "Track 2 · Stereo" … */
    private String describe(Format f, int n) {
        StringBuilder s = new StringBuilder();
        if (f.label != null && !f.label.isEmpty()) s.append(f.label);
        else if (f.language != null && !f.language.equals("und")) s.append(new Locale(f.language).getDisplayLanguage(locale));
        else s.append(T("Track {n}", n));
        if (f.channelCount == 1) s.append(" · ").append(T("Mono"));
        else if (f.channelCount == 2) s.append(" · ").append(T("Stereo"));
        else if (f.channelCount == 6) s.append(" · 5.1");
        else if (f.channelCount == 8) s.append(" · 7.1");
        if (f.sampleMimeType != null && (f.sampleMimeType.contains("ac3") || f.sampleMimeType.contains("eac3"))) s.append(" · Dolby");
        return s.toString();
    }


    // ---------- screen ----------
    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView tv(float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size * textScale);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setShadowLayer(4, 0, 1, 0xCC000000);
        return t;
    }

    private void buildViews() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        videoBox = new FrameLayout(this);
        surface = new SurfaceView(this);
        videoBox.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        root.addView(videoBox, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        card = new TestCard(this);
        card.setVisibility(View.GONE);
        root.addView(card, new FrameLayout.LayoutParams(-1, -1));
        fx = new ZapFx(this);
        fx.setVisibility(View.GONE);
        root.addView(fx, new FrameLayout.LayoutParams(-1, -1));
        // the retro channel number, top corner, while switching
        bigNum = tv(22, Color.WHITE, true);
        bigNum.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable nb = new GradientDrawable();
        nb.setColor(0x99000000);
        nb.setCornerRadius(dp(10));
        bigNum.setBackground(nb);
        bigNum.setVisibility(View.GONE);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        bp.topMargin = dp(24); bp.setMarginEnd(dp(28));
        root.addView(bigNum, bp);

        subs = tv(24, Color.WHITE, false);
        subs.setGravity(Gravity.CENTER);
        subs.setShadowLayer(6, 0, 0, Color.BLACK);
        subs.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sp.bottomMargin = dp(36);
        root.addView(subs, sp);

        spinner = new ProgressBar(this);
        root.addView(spinner, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));

        msg = tv(26, Color.WHITE, true);
        msg.setGravity(Gravity.CENTER);
        msg.setPadding(dp(24), dp(14), dp(24), dp(14));
        GradientDrawable mb = new GradientDrawable();
        mb.setColor(0xCC0B1220);
        mb.setCornerRadius(dp(12));
        msg.setBackground(mb);
        msg.setVisibility(View.GONE);
        root.addView(msg, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        // bottom info bar
        osd = new LinearLayout(this);
        osd.setOrientation(LinearLayout.HORIZONTAL);
        osd.setGravity(Gravity.CENTER_VERTICAL);
        osd.setPadding(dp(40), dp(28), dp(40), dp(24));
        osd.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] { 0xF00B1220, 0xC00B1220, 0x000B1220 }));
        logo = new ImageView(this);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), dp(64));
        lp.rightMargin = dp(20);
        osd.addView(logo, lp);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        title = tv(22, Color.WHITE, true);
        title.setSingleLine(true);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        clock = tv(18, 0xFFB8C4DA, false);
        top.addView(clock);
        col.addView(top);
        line1 = tv(16, 0xFFFFC266, false);
        line1.setSingleLine(true);
        col.addView(line1);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFFFFC266));
        progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x33FFFFFF));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, dp(6));
        pp.topMargin = dp(6); pp.bottomMargin = dp(4);
        col.addView(progress, pp);
        LinearLayout bottom = new LinearLayout(this);
        line2 = tv(14, 0xFFB8C4DA, false);
        line2.setSingleLine(true);
        line2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bottom.addView(line2, new LinearLayout.LayoutParams(0, -2, 1));
        timeText = tv(14, 0xFFB8C4DA, false);
        desc = tv(13, 0xFFC3CCE0, false);
        desc.setMaxLines(2);
        desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        desc.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        desc.setVisibility(View.GONE);
        col.addView(desc);
        keys = tv(13, 0xFF8D9AB3, false);
        col.addView(bottom);
        keys = tv(13, 0xFF8D9AB3, false);
        keys.setPadding(0, dp(6), 0, 0);
        col.addView(keys);
        osd.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
        osd.setVisibility(View.GONE);
        root.addView(osd, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        buildPill(root);
        buildGuide(root);
        if (rtl) root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        setContentView(root);
        root.addOnLayoutChangeListener((v, l, t, r, bo, ol, ot, or, ob) -> layoutVideo());
    }

    private void layoutVideo() {
        View root = (View) videoBox.getParent();
        int W = root.getWidth(), H = root.getHeight();
        if (W == 0 || H == 0) return;
        int w = W, h = H;
        if (vsize.width > 0 && vsize.height > 0 && aspect != 2) {
            float va = vsize.width * vsize.pixelWidthHeightRatio / vsize.height, sa = (float) W / H;
            boolean wider = va > sa;
            if ((aspect == 0) == wider) h = Math.round(W / va); else w = Math.round(H * va);
        }
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) videoBox.getLayoutParams();
        if (p.width != w || p.height != h) { p.width = w; p.height = h; p.gravity = Gravity.CENTER; videoBox.setLayoutParams(p); }
    }

    private void say(String text, long ms) {
        msg.setText(text);
        msg.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideMsg);
        if (ms > 0) ui.postDelayed(hideMsg, ms);
    }
    private final Runnable hideMsg = () -> msg.setVisibility(View.GONE);

    private String loadedLogo = "";
    private List<Epg.P> epg = new ArrayList<>();
    private int epgFor = -1;

    private void showOsd(long ms) {
        JSONObject it = item();
        title.setText((live && "fav".equals(view) && allList != null ? "★ " : "") + (live ? num(it, index) + "  " : "") + it.optString("n"));
        osd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideOsd);
        if (ms > 0) ui.postDelayed(hideOsd, ms);
        String l = it.optString("l");
        if (!l.equals(loadedLogo)) { loadedLogo = l; Bitmap c = l.isEmpty() ? null : logos.get(l); logo.setImageBitmap(c); if (c == null && !l.isEmpty()) fetchLogo(l); }
        logo.setVisibility(l.isEmpty() ? View.GONE : View.VISIBLE);
        if (live && epgFor != index) {
            epgFor = index;
            epg = new ArrayList<>();
            final int at = index;
            final String id = it.optString("e"), sid = it.optString("s");
            new Thread(() -> { List<Epg.P> r = Epg.get(id, sid, 2); ui.post(() -> { if (at == index) { epg = r; updateOsd(); } }); }).start();
        }
        updateOsd();
    }
    private void hideOsdSoon() { ui.removeCallbacks(hideOsd); ui.postDelayed(hideOsd, 2500); }
    private final Runnable hideOsd = () -> { if ((live && arc == null) || player == null || player.isPlaying()) osd.setVisibility(View.GONE); };

    private SimpleDateFormat HM = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private SimpleDateFormat HMS = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private void updateOsd() {
        if (browsing) { renderBrowse(); return; }
        long now = System.currentTimeMillis();
        clock.setText(HM.format(now));
        keys.setVisibility(hints ? View.VISIBLE : View.GONE);
        if (arc != null) {
            long t = pausedAt > 0 ? pausedAt : arcNow();
            Epg.P p = Epg.at(item().optString("e"), t);
            String name = p != null ? p.t : arc.optString("t");
            title.setText("⏪  " + item().optString("n") + (name.isEmpty() ? "" : "  ·  " + name));
            line1.setText((pausedAt > 0 ? "❚❚  " + T("Paused") + "   " : "") + (p != null ? HM.format(p.s) + "–" + HM.format(p.e) : T("Archive")));
            line2.setText("");
            keys.setText(T("◀ ▶  30 sec      OK  pause      ▼  back to live      Back  exit"));
            progress.setVisibility(p != null ? View.VISIBLE : View.INVISIBLE);
            if (p != null) progress.setProgress((int) (1000 * (t - p.s) / Math.max(1, p.e - p.s)));
            long behind = Math.max(0, now - t) / 60000;
            timeText.setText(HMS.format(t) + "   −" + (behind >= 60 ? T("{n} h", behind / 60) + " " + T("{n} min", behind % 60) : T("{n} min", behind)));
            return;
        }
        if (live) {
            Epg.P cur = epg.size() > 0 && epg.get(0).s <= now ? epg.get(0) : null;
            Epg.P next = cur != null ? (epg.size() > 1 ? epg.get(1) : null) : (epg.size() > 0 ? epg.get(0) : null);
            line1.setText(cur != null ? HM.format(cur.s) + "–" + HM.format(cur.e) + "   " + cur.t : (epg.isEmpty() ? "" : T("No programme info now")));
            line2.setText(next != null ? T("Next") + "  " + HM.format(next.s) + "   " + next.t : "");
            keys.setText(T(browseKeys ? "OK ▲▼  browse channels      CH±  switch      ◀  channel list and archive      0  previous channel      ▶  audio / subtitles" : "▲▼  channel      OK  browse channels      ◀  channel list and archive      0  previous channel      ▶  audio / subtitles"));
            progress.setVisibility(cur != null ? View.VISIBLE : View.INVISIBLE);
            if (cur != null) progress.setProgress((int) (1000 * (now - cur.s) / Math.max(1, cur.e - cur.s)));
            timeText.setText(cur != null ? "+" + T("{n} min", Math.max(0, (cur.e - now) / 60000)) : "");
        } else {
            long pos = seekTarget >= 0 ? seekTarget : player.getCurrentPosition(), dur = player.getDuration();
            line1.setText(player.isPlaying() ? "" : "❚❚  " + T("Paused"));
            line2.setText("");
            keys.setText(T("◀ ▶  {n} sec      OK  pause      ▼  audio / subtitles      Back  exit", vodStep / 1000));
            progress.setVisibility(View.VISIBLE);
            progress.setProgress(dur > 0 ? (int) (1000 * pos / dur) : 0);
            timeText.setText(fmt(pos) + " / " + (dur > 0 ? fmt(dur) : "--:--"));
        }
    }

    private static String fmt(long ms) {
        long s = ms / 1000, h = s / 3600, m = s / 60 % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s % 60) : String.format(Locale.ROOT, "%d:%02d", m, s % 60);
    }

    // ---------- series: skip the opening song, count down to the next episode at the credits, remember what was watched ----------
    // Each episode may carry in:[start, end] (the opening song) and cr (end credits start), in seconds — found by
    // tools/library-markers.js. Episodes seen to the credits / the end go back to the page as `seen`.
    private static final int PILL_INTRO = 1, PILL_NEXT = 2, NEXT_SECS = 10;
    private TextView pill;
    private int pillMode, nextLeft, nextCancelled = -1, introDone = -1;
    private String skipIntro = "button";   // Settings → Player → Opening song: button / auto / off
    private final java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();

    private boolean hasNext() { return index + 1 < list.length() && queue.optBoolean("autoNext"); }
    private void markSeen() { String u = item().optString("u"); if (!u.isEmpty()) seen.add(u); }

    private void buildPill(FrameLayout root) {
        pill = tv(20, Color.WHITE, true);
        pill.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xE60B1220);
        g.setStroke(dp(2), accent);
        g.setCornerRadius(dp(26));
        pill.setBackground(g);
        pill.setVisibility(View.GONE);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        p.bottomMargin = dp(150); p.setMarginEnd(dp(48));
        root.addView(pill, p);
    }
    private void showPill(int mode, String text) {
        pillMode = mode;
        pill.setText(text);
        if (pill.getVisibility() != View.VISIBLE) { pill.setAlpha(0f); pill.setVisibility(View.VISIBLE); pill.animate().alpha(1f).setDuration(200).start(); }
    }
    private void hidePill() { pillMode = 0; pill.setVisibility(View.GONE); ui.removeCallbacks(nextTick); }
    private void pillOk() {
        if (pillMode == PILL_INTRO) skipIntroNow();
        else if (pillMode == PILL_NEXT) playNext();
    }
    private void skipIntroNow() {
        JSONArray in = item().optJSONArray("in");
        introDone = index;
        hidePill();
        if (in != null && player != null) { player.seekTo(in.optLong(1) * 1000); player.play(); }
    }
    private void playNext() { hidePill(); markSeen(); open(index + 1, 0); }
    private final Runnable nextTick = new Runnable() {
        @Override public void run() {
            if (pillMode != PILL_NEXT) return;
            if (--nextLeft <= 0) { playNext(); return; }
            showPill(PILL_NEXT, T("Next episode in {n}", nextLeft) + "   ·   " + T("OK  now") + "   ·   " + T("Back  stay"));
            ui.postDelayed(this, 1000);
        }
    };
    /** every half second while a series episode plays */
    private void checkMarkers() {
        if (live || arc != null || player == null || list == null) return;
        JSONObject it = item();
        long pos = player.getCurrentPosition();
        JSONArray in = it.optJSONArray("in");
        boolean inIntro = in != null && introDone != index && !"off".equals(skipIntro)
                && pos >= in.optLong(0) * 1000 && pos < in.optLong(1) * 1000 - 3000;
        if (inIntro && "auto".equals(skipIntro)) { skipIntroNow(); say(T("Intro skipped"), 1500); return; }
        if (inIntro && pillMode != PILL_NEXT) showPill(PILL_INTRO, "⏭  " + T("Skip intro") + "   ·   OK");
        else if (!inIntro && pillMode == PILL_INTRO) hidePill();
        long cr = it.optLong("cr") * 1000, dur = player.getDuration();
        // watched: the credits started (or the last minute, when the credits aren't known)
        if ((cr > 0 && pos >= cr) || (cr <= 0 && dur > 0 && pos >= dur - 60_000)) markSeen();
        if (cr > 0 && pos >= cr && hasNext() && nextCancelled != index && pillMode != PILL_NEXT && player.isPlaying()) {
            nextLeft = NEXT_SECS + 1;
            pillMode = PILL_NEXT;
            ui.removeCallbacks(nextTick);
            nextTick.run();
        } else if (pillMode == PILL_NEXT && cr > 0 && pos < cr - 2000) hidePill();   // jumped back before the credits
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (arc != null && player != null && player.getPlaybackState() == Player.STATE_READY) arcNow();
            checkMarkers();
            if (osd.getVisibility() == View.VISIBLE) updateOsd();
            ui.postDelayed(this, 500);
        }
    };

    // ---------- lifecycle ----------
    private boolean stopped;

    @Override protected void onStop() {
        super.onStop();
        stopped = true;
        if (player != null) { if (arc != null && pausedAt < 0) pausedAt = arcNow(); player.pause(); }
    }

    @Override protected void onStart() {
        super.onStart();
        if (player == null || !stopped) return;
        if (arc != null) { long t = pausedAt; pausedAt = -1; arcOpen(t > 0 ? t : arcNow()); }
        else if (live) { player.seekToDefaultPosition(); player.prepare(); player.play(); }
    }

    @Override public void finish() {
        if (player != null) {
            try {
                JSONObject r = new JSONObject();
                r.put("u", playingUrl());
                if (favChanged) { JSONArray us = new JSONArray(); for (int i = 0; i < favList.length(); i++) us.put(favList.optJSONObject(i).optString("u")); r.put("favs", us); }
                r.put("index", index);
                if (!seen.isEmpty()) r.put("seen", new JSONArray(seen));
                r.put("pos", player.getCurrentPosition());
                r.put("dur", player.getDuration() == C.TIME_UNSET ? 0 : player.getDuration());
                result = r.toString();
            } catch (Exception ignored) {}
        }
        super.finish();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (player != null) { player.release(); player = null; }
    }
}
