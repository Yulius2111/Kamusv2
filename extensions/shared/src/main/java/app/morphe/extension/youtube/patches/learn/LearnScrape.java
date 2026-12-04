package app.morphe.extension.youtube.patches.learn;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.shared.utils.Utils;

/**
 * LAYER 2 - auto-sub lewat YouTube asli di latar belakang (cara dari program SubGrab).
 *
 * Dipakai kalau subtitle bawaan (layer 1) tidak ada. Membuka halaman m.youtube.com video yang sama di
 * WebView tersembunyi (bisu), meminta player halaman itu memuat "English (auto-generated)", lalu
 * menangkap jawaban timedtext yang diunduh player sendiri (lengkap dengan token miliknya).
 * YouTube yang sedang diputar tidak diganggu. Fokus hanya bahasa Inggris.
 *
 * Semua dipanggil di thread utama. Kemajuan dibaca dari {@link #status} (tampil di pengaturan).
 */
public final class LearnScrape {
    public interface Callback {
        /** Thread utama. {@code transcript} null kalau gagal atau dibatalkan. */
        void onResult(String videoId, @Nullable LearnCaptions.Transcript transcript);
    }

    /** Kemajuan terakhir, untuk ditampilkan di pengaturan. */
    public static volatile String status = "Layer 2: belum dipakai";

    private static final int MAX_TICKS = 40;
    private static final long FIRST_POLL_MS = 2000;
    private static final long POLL_MS = 1500;

    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static WebView web;
    private static String videoId;
    private static Callback callback;
    private static int tick;
    private static int job;
    private static volatile String runningId;

    private LearnScrape() {}

    public static boolean isRunningFor(String id) {
        return id != null && id.equals(runningId);
    }

    /** Mulai mengambil subtitle video ini. Tidak berbuat apa-apa kalau sudah berjalan untuk video yang sama. */
    public static void start(final String id, final Callback cb) {
        if (id == null || id.isEmpty()) return;
        if (id.equals(runningId)) return;
        final Activity a = Utils.getActivity();
        if (a == null) {
            status = "Layer 2: gagal, tidak ada layar aktif";
            cb.onResult(id, null);
            return;
        }
        try {
            stop(true);
            videoId = id;
            callback = cb;
            tick = 0;
            runningId = id;
            final int myJob = ++job;
            status = "Layer 2: membuka YouTube di latar belakang...";
            web = create(a);
            web.loadUrl("https://m.youtube.com/watch?v=" + id);
            UI.postDelayed(() -> poll(myJob), FIRST_POLL_MS);
        } catch (Exception ex) {
            Logger.printException(() -> "Layer 2 gagal dimulai", ex);
            fail("Layer 2: gagal dimulai (" + ex.getMessage() + ")");
        }
    }

    /** Hentikan dan bersihkan (misalnya ganti video). Tidak memanggil callback. */
    public static void cancel() {
        if (runningId != null) status = "Layer 2: dibatalkan";
        stop(false);
    }

    // ------------------------------------------------------------ WebView

    private static int dp(Activity a, int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                a.getResources().getDisplayMetrics()));
    }

    private static WebView create(Activity a) {
        final WebView w = new WebView(a);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(s.getUserAgentString().replace("; wv", ""));
        w.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String url, Bitmap icon) {
                v.evaluateJavascript(HOOK, null);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !"https".equals(r.getUrl().getScheme());
            }
        });
        // Player halaman butuh WebView yang terpasang dan berukuran wajar supaya benar-benar berjalan.
        // Dipasang di tepi kiri, hampir seluruhnya di luar layar, hampir transparan, dan bisu.
        int width = dp(a, 240), height = dp(a, 135);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (LearnSettings.scrapeShowWindow()) {
            lp.topMargin = dp(a, 56);
        } else {
            w.setTranslationX(-(width - 2));
            w.setAlpha(0.01f);
            w.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        ((ViewGroup) a.getWindow().getDecorView()).addView(w, lp);
        return w;
    }

    private static void stop(boolean silent) {
        job++;
        runningId = null;
        callback = null;
        final WebView w = web;
        web = null;
        if (w == null) return;
        try {
            w.stopLoading();
            w.loadUrl("about:blank");
        } catch (Exception ignored) {
        }
        UI.postDelayed(() -> {
            try {
                if (w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
                w.destroy();
            } catch (Exception ignored) {
            }
        }, 400);
    }

    private static void fail(String message) {
        status = message;
        final Callback cb = callback;
        final String id = videoId;
        stop(false);
        if (cb != null) cb.onResult(id, null);
    }

    // ------------------------------------------------------------ polling

    private static void poll(final int myJob) {
        final WebView w = web;
        if (myJob != job || w == null) return;
        final String call = STEP + "(" + JSONObject.quote(videoId) + "," + tick + ")";
        w.evaluateJavascript(HOOK, null);
        w.evaluateJavascript(call, value -> {
            if (myJob != job) return;
            boolean ad = false;
            try {
                JSONObject o = new JSONObject(value);
                String raw = o.isNull("raw") ? "" : o.optString("raw");
                JSONArray lines = o.optJSONArray("lines");
                if (!raw.isEmpty() || (lines != null && lines.length() > 0)) {
                    finish(myJob, raw, lines, o.optString("source"));
                    return;
                }
                if (o.has("fatal")) {
                    fail("Layer 2: " + o.optString("fatal"));
                    return;
                }
                ad = o.optBoolean("ad");
                status = "Layer 2: " + o.optString("status", "memuat...") + progress();
            } catch (Exception e) {
                status = "Layer 2: memuat..." + progress();
            }
            if (!ad) tick++;
            if (tick > MAX_TICKS) {
                fail("Layer 2: gagal, subtitle tidak ada atau YouTube menolak");
                return;
            }
            UI.postDelayed(() -> poll(myJob), POLL_MS);
        });
    }

    private static String progress() {
        return " [" + Math.min(tick, MAX_TICKS) + "/" + MAX_TICKS + "]";
    }

    private static void finish(final int myJob, final String raw, @Nullable final JSONArray lines,
                               final String source) {
        status = "Layer 2: subtitle ditemukan, memproses...";
        final String id = videoId;
        final List<long[]> lineTimes = new ArrayList<>();
        final List<String> lineTexts = new ArrayList<>();
        if (raw.isEmpty() && lines != null) {
            for (int i = 0; i < lines.length(); i++) {
                JSONArray l = lines.optJSONArray(i);
                if (l == null) continue;
                lineTimes.add(new long[]{l.optLong(0)});
                lineTexts.add(l.optString(1));
            }
        }
        Utils.runOnBackgroundThread(() -> {
            LearnCaptions.Transcript t = null;
            String error = null;
            try {
                t = raw.isEmpty() ? fromLines(lineTimes, lineTexts) : parseRaw(raw);
            } catch (Exception ex) {
                error = ex.getMessage();
                Logger.printDebug(() -> "Layer 2: parse gagal", ex);
            }
            if (t != null) t.layer2 = true;
            final LearnCaptions.Transcript result = t;
            final String err = error;
            Utils.runOnMainThread(() -> {
                if (myJob != job) return;
                if (result == null || result.isEmpty()) {
                    fail("Layer 2: subtitle kosong atau tidak terbaca" + (err == null ? "" : " (" + err + ")"));
                    return;
                }
                int count = result.wordLevel ? result.words.size() : result.lines.size();
                status = "Layer 2: selesai, " + count + (result.wordLevel ? " kata" : " baris")
                        + " (" + source + ")";
                final Callback cb = callback;
                stop(false);
                if (cb != null) cb.onResult(id, result);
            });
        });
    }

    // ------------------------------------------------------------ parsing

    private static final Pattern XML_ITEM =
            Pattern.compile("<(text|p)\\s([^>]*)>([\\s\\S]*?)</\\1>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_START = Pattern.compile("(?:^|\\s)(start|t)=\"([\\d.]+)\"");
    private static final Pattern ATTR_DUR = Pattern.compile("(?:^|\\s)(dur|d)=\"([\\d.]+)\"");
    private static final Pattern TAG = Pattern.compile("<[^>]+>");
    private static final Pattern NUMERIC = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);");

    /** json3 (kata per kata) atau XML (baris). */
    static LearnCaptions.Transcript parseRaw(String raw) throws Exception {
        String t = raw.trim();
        if (t.startsWith("{")) return LearnCaptions.parseJson3(t, true);
        return parseXml(t);
    }

    private static final Pattern XML_WORD =
            Pattern.compile("<s(?:\\s([^>]*))?>([\\s\\S]*?)</s>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_T = Pattern.compile("(?:^|\\s)t=\"(\\d+)\"");
    private static final Pattern ATTR_APPEND = Pattern.compile("(?:^|\\s)a=\"1\"");

    /** srv3 auto-sub: tiap kata punya waktu sendiri di dalam &lt;s t="..."&gt;. Kembalikan null kalau bukan. */
    private static List<LearnSegmenter.Word> parseSrv3Words(String xml) {
        List<LearnSegmenter.Word> words = new ArrayList<>();
        Matcher m = XML_ITEM.matcher(xml);
        while (m.find()) {
            String attrs = m.group(2);
            String body = m.group(3);
            if (!body.contains("<s")) continue;
            if (ATTR_APPEND.matcher(attrs).find()) continue;
            Matcher st = ATTR_START.matcher(attrs);
            if (!st.find() || !st.group(1).equals("t")) return null; // bukan format ms
            long pStart = (long) Double.parseDouble(st.group(2));
            int firstS = body.indexOf("<s");
            String lead = decode(decode(body.substring(0, firstS))).replaceAll("\\s+", " ").trim();
            if (!lead.isEmpty()) words.add(new LearnSegmenter.Word(pStart, lead));
            Matcher sm = XML_WORD.matcher(body);
            while (sm.find()) {
                String w = decode(decode(sm.group(2))).replaceAll("\\s+", " ").trim();
                if (w.isEmpty()) continue;
                long off = 0;
                if (sm.group(1) != null) {
                    Matcher tm = ATTR_T.matcher(sm.group(1));
                    if (tm.find()) off = Long.parseLong(tm.group(1));
                }
                words.add(new LearnSegmenter.Word(pStart + off, w));
            }
        }
        return words.isEmpty() ? null : words;
    }

    static LearnCaptions.Transcript parseXml(String xml) {
        List<LearnSegmenter.Word> srv3 = parseSrv3Words(xml);
        if (srv3 != null) {
            return new LearnCaptions.Transcript(true, srv3, new ArrayList<LearnCaptions.Cue>());
        }
        List<LearnCaptions.Cue> lines = new ArrayList<>();
        Matcher m = XML_ITEM.matcher(xml);
        while (m.find()) {
            Matcher st = ATTR_START.matcher(m.group(2));
            if (!st.find()) continue;
            boolean seconds = st.group(1).equals("start");
            long start = seconds ? Math.round(Double.parseDouble(st.group(2)) * 1000) : (long) Double.parseDouble(st.group(2));
            long dur = 2000;
            Matcher du = ATTR_DUR.matcher(m.group(2));
            if (du.find()) {
                double d = Double.parseDouble(du.group(2));
                dur = du.group(1).equals("dur") ? Math.round(d * 1000) : (long) d;
            }
            String text = decode(decode(m.group(3))).replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) lines.add(new LearnCaptions.Cue(start, start + Math.max(500, dur), text));
        }
        return new LearnCaptions.Transcript(false, new ArrayList<LearnSegmenter.Word>(), lines);
    }

    /** Baris [mulai, teks] tanpa durasi (panel transkrip): akhir = awal baris berikutnya, paling lama 6 dtk. */
    static LearnCaptions.Transcript fromLines(List<long[]> times, List<String> texts) {
        List<LearnCaptions.Cue> lines = new ArrayList<>();
        for (int i = 0; i < times.size(); i++) {
            String text = texts.get(i) == null ? "" : texts.get(i).trim();
            if (text.isEmpty()) continue;
            long start = times.get(i)[0];
            long end = i + 1 < times.size() ? Math.min(times.get(i + 1)[0], start + 6000) : start + 4000;
            lines.add(new LearnCaptions.Cue(start, Math.max(end, start + 500), text));
        }
        return new LearnCaptions.Transcript(false, new ArrayList<LearnSegmenter.Word>(), lines);
    }

    static String decode(String raw) {
        String s = TAG.matcher(raw).replaceAll("")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
        Matcher m = NUMERIC.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String token = m.group(1);
            String rep = m.group(0);
            try {
                int cp = token.startsWith("x") || token.startsWith("X")
                        ? Integer.parseInt(token.substring(1), 16) : Integer.parseInt(token);
                rep = new String(Character.toChars(cp));
            } catch (Exception ignored) {
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ------------------------------------------------------------ skrip halaman (dari SubGrab)

    private static final String HOOK = "(function () {\n"
            + "  if (location.protocol !== 'https:' || !/(^|\\.)youtube\\.com$/.test(location.hostname)) return;\n"
            + "  if (window.__sgHook) return;\n"
            + "  window.__sgHook = true;\n"
            + "  window.__sgCaps = [];\n"
            + "  // Video milik halaman ini hanya untuk mengambil subtitle: selalu bisu.\n"
            + "  try {\n"
            + "    var play = HTMLMediaElement.prototype.play;\n"
            + "    HTMLMediaElement.prototype.play = function () {\n"
            + "      try { this.muted = true; this.volume = 0; } catch (e) {}\n"
            + "      return play.apply(this, arguments);\n"
            + "    };\n"
            + "  } catch (e) {}\n"
            + "  function keep(url, text) {\n"
            + "    try {\n"
            + "      var u = new URL(url, location.href);\n"
            + "      if (u.pathname !== '/api/timedtext' || u.searchParams.get('tlang') || !text) return;\n"
            + "      window.__sgCaps.push({ v: u.searchParams.get('v'), lang: u.searchParams.get('lang'), kind: u.searchParams.get('kind'), text: text });\n"
            + "    } catch (e) {}\n"
            + "  }\n"
            + "  var f = window.fetch;\n"
            + "  window.fetch = function (input) {\n"
            + "    var url = typeof input === 'string' ? input : (input && (input.url || input.href));\n"
            + "    var p = f.apply(this, arguments);\n"
            + "    if (url && String(url).indexOf('timedtext') >= 0) {\n"
            + "      p.then(function (r) { r.clone().text().then(function (t) { keep(url, t); }); }).catch(function () {});\n"
            + "    }\n"
            + "    return p;\n"
            + "  };\n"
            + "  var open = XMLHttpRequest.prototype.open;\n"
            + "  XMLHttpRequest.prototype.open = function (m, url) {\n"
            + "    if (String(url).indexOf('timedtext') >= 0) {\n"
            + "      this.addEventListener('load', function () {\n"
            + "        try {\n"
            + "          if (this.responseType === '' || this.responseType === 'text') keep(url, this.responseText);\n"
            + "          else if (this.responseType === 'json') keep(url, JSON.stringify(this.response));\n"
            + "          else if (this.responseType === 'arraybuffer') keep(url, new TextDecoder().decode(this.response));\n"
            + "        } catch (e) {}\n"
            + "      });\n"
            + "    }\n"
            + "    return open.apply(this, arguments);\n"
            + "  };\n"
            + "})();\n";

    private static final String STEP = "(function (videoId, tick) {\n"
            + "  if (location.protocol !== 'https:' || !/(^|\\.)youtube\\.com$/.test(location.hostname))\n"
            + "    return { status: 'Menunggu halaman YouTube...' };\n"
            + "\n"
            + "  function decode(s) {\n"
            + "    return s.replace(/<[^>]+>/g, '').replace(/&amp;/g, '&').replace(/&lt;/g, '<')\n"
            + "      .replace(/&gt;/g, '>').replace(/&quot;/g, '\"')\n"
            + "      .replace(/&#(\\d+);/g, function (_, n) { return String.fromCharCode(+n); });\n"
            + "  }\n"
            + "  function clean(s) { return s.replace(/\\s+/g, ' ').trim(); }\n"
            + "  function parse(text) {\n"
            + "    var out = [], m;\n"
            + "    if (text.trim().charAt(0) === '{') {\n"
            + "      (JSON.parse(text).events || []).forEach(function (e) {\n"
            + "        var t = clean((e.segs || []).map(function (s) { return s.utf8 || ''; }).join(''));\n"
            + "        if (t) out.push([e.tStartMs || 0, t]);\n"
            + "      });\n"
            + "    } else {\n"
            + "      var re = /<(text|p)\\s([^>]*)>([\\s\\S]*?)<\\/\\1>/g;\n"
            + "      while ((m = re.exec(text))) {\n"
            + "        var a = /(?:^|\\s)(start|t)=\"([\\d.]+)\"/.exec(m[2]);\n"
            + "        var t = clean(decode(decode(m[3])));\n"
            + "        if (a && t) out.push([a[1] === 'start' ? Math.round(a[2] * 1000) : +a[2], t]);\n"
            + "      }\n"
            + "    }\n"
            + "    return out;\n"
            + "  }\n"
            + "  function done(lines, source, raw) { return { lines: raw ? [] : lines, raw: raw || null, source: source, title: document.title }; }\n"
            + "\n"
            + "  var player = document.getElementById('movie_player');\n"
            + "  if (player && player.classList.contains('ad-showing'))\n"
            + "    return { status: 'Iklan sedang diputar, tunggu...', ad: true };\n"
            + "\n"
            + "  var video = document.querySelector('video');\n"
            + "  if (video) { video.muted = true; if (video.paused) video.play().catch(function () {}); }\n"
            + "\n"
            + "  var response = null;\n"
            + "  try { response = player.getPlayerResponse(); } catch (e) {}\n"
            + "  if (!response || !response.videoDetails || response.videoDetails.videoId !== videoId)\n"
            + "    return { status: 'Memuat video...' };\n"
            + "\n"
            + "  var tracks = [];\n"
            + "  try { tracks = response.captions.playerCaptionsTracklistRenderer.captionTracks || []; } catch (e) {}\n"
            + "\n"
            + "  function english(lang) { return String(lang).split('-')[0] === 'en'; }\n"
            + "  var track = tracks.filter(function (t) { return t.kind === 'asr' && english(t.languageCode); })[0];\n"
            + "  if (!track) {\n"
            + "    if (tick >= 6) return { fatal: 'Video ini tidak punya subtitle English (auto-generated).' };\n"
            + "    return { status: 'Mencari English (auto-generated)...' };\n"
            + "  }\n"
            + "\n"
            + "  var caps = (window.__sgCaps || []).filter(function (c) {\n"
            + "    return c.v === videoId && c.kind === 'asr' && english(c.lang);\n"
            + "  });\n"
            + "  for (var i = caps.length - 1; i >= 0; i--) {\n"
            + "    try { var lines = parse(caps[i].text); if (lines.length) return done(lines, 'English auto-generated', caps[i].text); } catch (e) {}\n"
            + "  }\n"
            + "\n"
            + "  {\n"
            + "    // 1) minta player YouTube memuat subtitle, hasilnya ditangkap hook.js\n"
            + "    if (tick % 5 === 1) {\n"
            + "      try {\n"
            + "        player.loadModule('captions');\n"
            + "        player.setOption('captions', 'track', {});\n"
            + "        player.setOption('captions', 'track', { languageCode: track.languageCode, kind: track.kind || '' });\n"
            + "      } catch (e) {}\n"
            + "    }\n"
            + "    // 2) cadangan: unduh langsung alamat track\n"
            + "    if (tick === 6) {\n"
            + "      var url = new URL(track.baseUrl, location.href);\n"
            + "      url.searchParams.set('fmt', 'json3');\n"
            + "      if (/(^|\\.)youtube\\.com$/.test(url.hostname)) {\n"
            + "        fetch(url.href, { credentials: 'include' }).then(function (r) { return r.text(); }).catch(function () {});\n"
            + "      }\n"
            + "    }\n"
            + "  }\n"
            + "\n"
            + "  // 3) cadangan terakhir: buka panel transkrip dan baca teksnya\n"
            + "  if (tick >= 10 && tracks.length === 1) {\n"
            + "    var rows = document.querySelectorAll(\n"
            + "      'ytm-transcript-segment-renderer, ytd-transcript-segment-renderer, transcript-segment-view-model');\n"
            + "    var found = [];\n"
            + "    rows.forEach(function (row) {\n"
            + "      var m = /^\\s*((?:\\d+:)?\\d{1,2}:\\d{2})([\\s\\S]*)$/.exec(row.innerText || row.textContent || '');\n"
            + "      if (!m) return;\n"
            + "      var sec = m[1].split(':').reduce(function (n, p) { return n * 60 + +p; }, 0);\n"
            + "      var t = clean(m[2]);\n"
            + "      if (t) found.push([sec * 1000, t]);\n"
            + "    });\n"
            + "    if (found.length) return done(found, 'panel transkrip');\n"
            + "    if (tick % 3 === 1) {\n"
            + "      var more = document.querySelector(\n"
            + "        'ytm-slim-video-metadata-section-renderer button, .slim-video-information-content, #expand');\n"
            + "      if (more) more.click();\n"
            + "    } else {\n"
            + "      var btn = Array.prototype.filter.call(document.querySelectorAll('button'), function (b) {\n"
            + "        return /transcript|transkrip/i.test((b.getAttribute('aria-label') || '') + ' ' + b.textContent);\n"
            + "      })[0];\n"
            + "      if (btn) btn.click();\n"
            + "    }\n"
            + "  }\n"
            + "  return { status: 'Mengambil English (auto-generated)...' };\n"
            + "})\n";
}
