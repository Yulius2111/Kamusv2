package app.morphe.extension.youtube.patches.learn;

import android.util.Base64;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.shared.utils.Utils;

/**
 * Mengambil caption Inggris video beserta waktunya, tanpa menggantung pada tampilan caption
 * YouTube. Dipanggil di thread latar belakang.
 *
 * Pengambilan BERLAPIS (lapis berikutnya hanya dicoba kalau lapis sebelumnya gagal):
 *
 *  1. Player API lewat beberapa "client" (ANDROID, IOS, TV, ANDROID_VR). Ambil daftar captionTracks,
 *     lalu unduh baseUrl-nya (json3). Auto-sub per kata, subtitle asli per baris.
 *  2. get_transcript (endpoint yang dipakai panel "Transkrip" YouTube). Tidak butuh PO token.
 *     Hasilnya per baris.
 *  3. get_transcript dengan parameter yang di-scrape dari halaman watch.
 *  4. timedtext langsung (cara lama, hampir pasti kosong tanpa PO token; tinggal cadangan terakhir).
 *
 * Kalau semua gagal, alasan tiap lapis dicatat di {@link #lastFailure} supaya bisa ditampilkan.
 */
public final class LearnCaptions {
    public static final class Cue {
        public final long startMs;
        public final long endMs;
        public final String text;

        Cue(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    /** Hasil mentah. Disusun jadi subtitle oleh {@link LearnSegmenter} sesuai pengaturan. */
    public static final class Transcript {
        /** true = auto-sub kata per kata; false = baris utuh (subtitle asli / terjemahan). */
        public final boolean wordLevel;
        public final List<LearnSegmenter.Word> words;
        public final List<Cue> lines;
        /** true = hasil Layer 2 (auto-sub lewat YouTube asli): disusun oleh {@link LearnLayer2Polisher}. */
        public volatile boolean layer2 = false;

        Transcript(boolean wordLevel, List<LearnSegmenter.Word> words, List<Cue> lines) {
            this.wordLevel = wordLevel;
            this.words = words;
            this.lines = lines;
        }

        boolean isEmpty() {
            return wordLevel ? words.isEmpty() : lines.isEmpty();
        }

        public List<Cue> build(int maxChars, long holdMs) {
            if (layer2) return LearnLayer2Polisher.build(this, maxChars, holdMs);
            List<Cue> base = wordLevel
                    ? LearnSegmenter.fromWords(words, maxChars, holdMs)
                    : LearnSegmenter.fromLines(lines, holdMs);
            return LearnSegmenter.mergeSentences(base, LearnSettings.sentenceCount(), maxChars);
        }
    }

    /** Ringkasan kenapa setiap lapis gagal pada pengambilan terakhir. Untuk toast / log. */
    public static volatile String lastFailure = "";

    private static final int TIMEOUT_MS = 12_000;
    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String TRANSCRIPT_URL = "https://www.youtube.com/youtubei/v1/get_transcript?prettyPrint=false";
    private static final String USER_AGENT_WEB =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36";
    private static final String[] ENGLISH = {"en", "en-US", "en-GB"};

    private LearnCaptions() {}

    // ------------------------------------------------------------ definisi client

    private static final class Client {
        final String label;
        final String name;
        final int id;
        final String version;
        final String userAgent;
        /** Field tambahan untuk objek "client" (sdk, device, os, ...). */
        final String[][] extra;

        Client(String label, String name, int id, String version, String userAgent, String[][] extra) {
            this.label = label;
            this.name = name;
            this.id = id;
            this.version = version;
            this.userAgent = userAgent;
            this.extra = extra;
        }

        JSONObject context() throws Exception {
            JSONObject c = new JSONObject()
                    .put("clientName", name)
                    .put("clientVersion", version)
                    .put("hl", "en")
                    .put("gl", "US");
            for (String[] kv : extra) c.put(kv[0], kv[1]);
            String visitor = visitorId();
            if (visitor != null) c.put("visitorData", visitor);
            return new JSONObject().put("client", c);
        }
    }

    private static final Client ANDROID = new Client("ANDROID", "ANDROID", 3, "20.10.38",
            "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip",
            new String[][]{{"androidSdkVersion", "30"}, {"osName", "Android"}, {"osVersion", "11"}});

    private static final Client IOS = new Client("IOS", "IOS", 5, "20.10.4",
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            new String[][]{{"deviceMake", "Apple"}, {"deviceModel", "iPhone16,2"},
                    {"osName", "iPhone"}, {"osVersion", "18.3.2.22D82"}});

    private static final Client TV = new Client("TV", "TVHTML5", 7, "7.20260707.07.00",
            "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)",
            new String[][]{{"clientPlatform", "GAME_CONSOLE"}, {"deviceMake", "Sony"}, {"deviceModel", "PS4"}});

    private static final Client ANDROID_VR = new Client("ANDROID_VR", "ANDROID_VR", 28, "1.64.34",
            "com.google.android.apps.youtube.vr.pico/1.64.34 (Linux; U; Android 10) gzip",
            new String[][]{{"androidSdkVersion", "29"}, {"osName", "Android"}, {"osVersion", "10"},
                    {"deviceMake", "Pico"}, {"deviceModel", "A8110"}});

    /** Dipakai get_transcript. Versi 20.05.46 sama dengan yang dipakai TranscriptCookiePatch. */
    private static final Client ANDROID_TRANSCRIPT = new Client("ANDROID-T", "ANDROID", 3, "20.05.46",
            "com.google.android.youtube/20.05.46 (Linux; U; Android 11) gzip",
            new String[][]{{"androidSdkVersion", "30"}, {"osName", "Android"}, {"osVersion", "11"}});

    private static final Client WEB_TRANSCRIPT = new Client("WEB-T", "WEB", 1, "2.20250730.01.00",
            USER_AGENT_WEB, new String[0][]);

    private static final Client[] PLAYER_CLIENTS = {ANDROID, IOS, TV, ANDROID_VR};

    /** Client yang terakhir berhasil, dicoba lebih dulu pada video berikutnya. */
    private static volatile Client lastGoodClient = null;

    // ------------------------------------------------------------ alur utama

    /** Kosong kalau video tidak punya caption atau semua lapis gagal. */
    public static Transcript fetch(String videoId) {
        Utils.verifyOffMainThread();
        StringBuilder why = new StringBuilder();
        List<String[]> knownTracks = new ArrayList<>(); // {languageCode, "asr"/""}

        // Lapis 1: player API, beberapa client.
        for (Client c : orderedClients()) {
            try {
                Transcript t = viaPlayer(c, videoId, knownTracks, why);
                if (t != null) {
                    lastGoodClient = c;
                    lastFailure = "";
                    return t;
                }
            } catch (Exception ex) {
                note(why, c.label, ex.getMessage());
                Logger.printDebug(() -> "Learn: player " + c.label + " gagal", ex);
            }
        }

        // Lapis 2: get_transcript dengan parameter buatan sendiri.
        Transcript t = viaGetTranscript(videoId, knownTracks, why);
        if (t != null) {
            lastFailure = "";
            return t;
        }

        // Lapis 3: get_transcript dengan parameter dari halaman watch.
        t = viaWatchPageParams(videoId, why);
        if (t != null) {
            lastFailure = "";
            return t;
        }

        // Lapis 4: timedtext langsung (cara lama).
        t = viaDirectTimedText(videoId, why);
        if (t != null) {
            lastFailure = "";
            return t;
        }

        lastFailure = why.toString();
        Logger.printDebug(() -> "Learn: semua lapis gagal: " + lastFailure);
        return new Transcript(false, new ArrayList<>(), new ArrayList<>());
    }

    private static List<Client> orderedClients() {
        List<Client> list = new ArrayList<>();
        Client good = lastGoodClient;
        if (good != null) list.add(good);
        for (Client c : PLAYER_CLIENTS) if (c != good) list.add(c);
        return list;
    }

    private static void note(StringBuilder why, String layer, @Nullable String reason) {
        if (why.length() > 0) why.append("; ");
        String r = reason == null ? "error" : reason;
        if (r.length() > 40) r = r.substring(0, 40);
        why.append(layer).append(": ").append(r);
    }

    // ------------------------------------------------------------ lapis 1: player API

    private static final class Pick {
        final String url;
        final boolean auto;
        final boolean translated;

        Pick(String url, boolean auto, boolean translated) {
            this.url = url;
            this.auto = auto;
            this.translated = translated;
        }
    }

    @Nullable
    private static Transcript viaPlayer(Client c, String videoId, List<String[]> knownTracks,
                                        StringBuilder why) throws Exception {
        String json = postPlayer(c, videoId);
        JSONObject root = new JSONObject(json);

        JSONObject ps = root.optJSONObject("playabilityStatus");
        String status = ps == null ? "" : ps.optString("status");
        if (!status.isEmpty() && !"OK".equals(status)) {
            note(why, c.label, status);
            return null;
        }

        JSONArray tracks = null;
        JSONObject caps = root.optJSONObject("captions");
        if (caps != null) {
            JSONObject r = caps.optJSONObject("playerCaptionsTracklistRenderer");
            if (r != null) tracks = r.optJSONArray("captionTracks");
        }
        if (tracks == null || tracks.length() == 0) {
            note(why, c.label, "tanpa captionTracks");
            return null;
        }

        String pot = null;
        JSONObject sid = root.optJSONObject("serviceIntegrityDimensions");
        if (sid != null) pot = sid.optString("poToken", null);

        String manual = null, asr = null, any = null;
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.getJSONObject(i);
            String base = t.optString("baseUrl");
            if (base.isEmpty() || base.contains("variant=gemini")) continue;
            String lang = t.optString("languageCode");
            boolean auto = "asr".equals(t.optString("kind")) || t.optString("vssId").startsWith("a.");
            knownTracks.add(new String[]{lang, auto ? "asr" : ""});
            boolean en = lang.startsWith("en");
            if (en && !auto && manual == null) manual = base;
            else if (en && auto && asr == null) asr = base;
            if (any == null) any = base;
        }

        // Urutan: Inggris asli -> auto-sub Inggris -> track lain diterjemahkan ke Inggris.
        List<Pick> picks = new ArrayList<>();
        if (manual != null) picks.add(new Pick(manual, false, false));
        if (asr != null) picks.add(new Pick(asr, true, false));
        if (any != null) picks.add(new Pick(any + "&tlang=en", false, true));
        if (picks.isEmpty()) {
            note(why, c.label, "track kosong");
            return null;
        }

        for (Pick p : picks) {
            try {
                String full = p.url.replaceAll("&fmt=[^&]*", "") + "&fmt=json3";
                if (pot != null && !pot.isEmpty() && !full.contains("&pot=")) full += "&pot=" + pot;
                String body = get(full, c.userAgent);
                if (body.trim().isEmpty()) throw new Exception("body kosong (butuh pot?)");
                Transcript t = parseJson3(body, p.auto && !p.translated);
                if (!t.isEmpty()) return t;
                note(why, c.label, "json3 tanpa isi");
            } catch (Exception ex) {
                note(why, c.label + (p.auto ? "/asr" : "/sub"), ex.getMessage());
                Logger.printDebug(() -> "Learn: unduh track " + c.label + " gagal", ex);
            }
        }
        return null;
    }

    private static String postPlayer(Client c, String videoId) throws Exception {
        JSONObject body = new JSONObject()
                .put("context", c.context())
                .put("videoId", videoId)
                .put("contentCheckOk", true)
                .put("racyCheckOk", true);
        return post(PLAYER_URL, body.toString(), c);
    }

    // ------------------------------------------------------------ lapis 2: get_transcript

    @Nullable
    private static Transcript viaGetTranscript(String videoId, List<String[]> knownTracks, StringBuilder why) {
        // Kandidat bahasa: dari track yang kelihatan di lapis 1 (Inggris saja), lalu tebakan umum.
        List<String[]> cands = new ArrayList<>();
        for (String[] k : knownTracks) if (k[0].startsWith("en")) cands.add(k);
        for (String lang : ENGLISH) {
            cands.add(new String[]{lang, ""});
            cands.add(new String[]{lang, "asr"});
        }

        Client[] clients = {ANDROID_TRANSCRIPT, WEB_TRANSCRIPT};
        String lastErr = null;
        java.util.HashSet<String> done = new java.util.HashSet<>();
        for (String[] cand : cands) {
            if (!done.add(cand[0] + "|" + cand[1])) continue;
            String params;
            try {
                params = buildTranscriptParams(videoId, cand[0], "asr".equals(cand[1]));
            } catch (Exception ex) {
                continue;
            }
            for (Client c : clients) {
                try {
                    Transcript t = requestTranscript(c, params);
                    if (t != null) return t;
                } catch (Exception ex) {
                    lastErr = ex.getMessage();
                    Logger.printDebug(() -> "Learn: get_transcript " + c.label + " gagal", ex);
                }
            }
        }
        note(why, "transkrip", lastErr == null ? "kosong" : lastErr);
        return null;
    }

    /**
     * Susunan protobuf yang sama dengan tombol "Show transcript":
     * inner = {1: "asr" atau "", 2: bahasa, 3: ""}; params = {1: videoId, 2: base64(inner) di-URL-encode}.
     */
    private static String buildTranscriptParams(String videoId, String lang, boolean asr) throws Exception {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        byte[] kind = (asr ? "asr" : "").getBytes(StandardCharsets.UTF_8);
        byte[] l = lang.getBytes(StandardCharsets.UTF_8);
        inner.write(0x0A);
        inner.write(kind.length);
        inner.write(kind);
        inner.write(0x12);
        inner.write(l.length);
        inner.write(l);
        inner.write(0x1A);
        inner.write(0x00);
        String innerB64 = URLEncoder.encode(
                Base64.encodeToString(inner.toByteArray(), Base64.NO_WRAP), "UTF-8");

        byte[] vid = videoId.getBytes(StandardCharsets.UTF_8);
        byte[] in = innerB64.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream outer = new ByteArrayOutputStream();
        outer.write(0x0A);
        outer.write(vid.length);
        outer.write(vid);
        outer.write(0x12);
        outer.write(in.length);
        outer.write(in);
        return Base64.encodeToString(outer.toByteArray(), Base64.NO_WRAP);
    }

    @Nullable
    private static Transcript requestTranscript(Client c, String params) throws Exception {
        JSONObject body = new JSONObject().put("context", c.context()).put("params", params);
        String json = post(TRANSCRIPT_URL, body.toString(), c);
        List<Cue> lines = new ArrayList<>();
        collectSegments(new JSONObject(json), lines);
        if (lines.isEmpty()) return null;
        Collections.sort(lines, new Comparator<Cue>() {
            @Override
            public int compare(Cue a, Cue b) {
                return Long.compare(a.startMs, b.startMs);
            }
        });
        return new Transcript(false, new ArrayList<>(), lines);
    }

    /** Telusuri JSON mencari semua transcriptSegmentRenderer (struktur bisa bergeser antar versi). */
    private static void collectSegments(Object node, List<Cue> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject seg = o.optJSONObject("transcriptSegmentRenderer");
            if (seg != null) {
                long start = seg.optLong("startMs", -1);
                long end = seg.optLong("endMs", start + 2000);
                JSONObject sn = seg.optJSONObject("snippet");
                String text = "";
                if (sn != null) {
                    JSONArray runs = sn.optJSONArray("runs");
                    if (runs != null) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < runs.length(); i++) sb.append(runs.optJSONObject(i) == null
                                ? "" : runs.optJSONObject(i).optString("text", ""));
                        text = sb.toString();
                    } else {
                        text = sn.optString("simpleText", "");
                    }
                }
                text = clean(text);
                if (start >= 0 && !text.isEmpty()) out.add(new Cue(start, end, text));
                return;
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) collectSegments(o.opt(it.next()), out);
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collectSegments(a.opt(i), out);
        }
    }

    // ------------------------------------------------------------ lapis 3: parameter dari halaman watch

    private static final Pattern TRANSCRIPT_PARAMS =
            Pattern.compile("\"getTranscriptEndpoint\"\\s*:\\s*\\{\\s*\"params\"\\s*:\\s*\"([^\"]+)\"");

    @Nullable
    private static Transcript viaWatchPageParams(String videoId, StringBuilder why) {
        try {
            String html = get("https://www.youtube.com/watch?v=" + videoId + "&hl=en&has_verified=1&bpctr=9999999999",
                    USER_AGENT_WEB);
            Matcher m = TRANSCRIPT_PARAMS.matcher(html);
            if (!m.find()) {
                note(why, "watch", "tanpa getTranscriptEndpoint");
                return null;
            }
            String params = m.group(1).replace("\\u003d", "=").replace("%3D", "=");
            for (Client c : new Client[]{WEB_TRANSCRIPT, ANDROID_TRANSCRIPT}) {
                try {
                    Transcript t = requestTranscript(c, params);
                    // Parameter dari halaman = track bawaan video, bisa bukan Inggris. Tolak kalau bukan.
                    if (t != null && looksEnglish(t.lines)) return t;
                    if (t != null) note(why, "watch", "bukan Inggris");
                } catch (Exception ex) {
                    note(why, "watch/" + c.label, ex.getMessage());
                }
            }
        } catch (Exception ex) {
            note(why, "watch", ex.getMessage());
        }
        return null;
    }

    private static boolean looksEnglish(List<Cue> lines) {
        String[] common = {"the", "and", "to", "of", "a", "is", "in", "it", "that", "you", "i", "for"};
        int tokens = 0, hits = 0;
        for (Cue c : lines) {
            for (String w : c.text.toLowerCase(Locale.ROOT).split("\\s+")) {
                tokens++;
                for (String k : common) {
                    if (k.equals(w)) {
                        hits++;
                        break;
                    }
                }
            }
            if (tokens > 400) break;
        }
        return tokens > 0 && hits * 100 / tokens >= 12;
    }

    // ------------------------------------------------------------ lapis 4: timedtext langsung

    @Nullable
    private static Transcript viaDirectTimedText(String videoId, StringBuilder why) {
        String lastErr = null;
        for (String lang : ENGLISH) {
            for (boolean asr : new boolean[]{false, true}) {
                try {
                    String body = get("https://www.youtube.com/api/timedtext?v=" + videoId
                            + "&lang=" + lang + (asr ? "&kind=asr" : "") + "&fmt=json3", USER_AGENT_WEB);
                    if (body.trim().isEmpty()) {
                        lastErr = "body kosong";
                        continue;
                    }
                    Transcript t = parseJson3(body, asr);
                    if (!t.isEmpty()) return t;
                } catch (Exception ex) {
                    lastErr = ex.getMessage();
                }
            }
        }
        note(why, "langsung", lastErr == null ? "kosong" : lastErr);
        return null;
    }

    // ------------------------------------------------------------ HTTP

    @Nullable
    private static String visitorId() {
        try {
            String v = AuthUtils.getRequestHeader().get("X-Goog-Visitor-Id");
            return v == null || v.isEmpty() ? null : v;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String post(String url, String body, Client c) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", c.userAgent);
        conn.setRequestProperty("X-YouTube-Client-Name", String.valueOf(c.id));
        conn.setRequestProperty("X-YouTube-Client-Version", c.version);
        String visitor = visitorId();
        if (visitor != null) conn.setRequestProperty("X-Goog-Visitor-Id", visitor);
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        return read(conn);
    }

    private static String get(String url, String userAgent) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", userAgent);
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        try {
            for (Map.Entry<String, String> h : AuthUtils.getRequestHeader().entrySet()) {
                if (h.getValue() != null && !h.getValue().isEmpty()) conn.setRequestProperty(h.getKey(), h.getValue());
            }
        } catch (Exception ignored) {
        }
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        return read(conn);
    }

    private static String read(HttpURLConnection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ parsing

    private static String clean(String raw) {
        return raw.replace('\n', ' ').replace(">>", "")
                .replaceAll("\\[[^]]*]", "").replaceAll("[♪♫♩]", "")
                .replaceAll("\\s+", " ").trim();
    }

    static Transcript parseJson3(String json, boolean asr) throws Exception {
        JSONArray events = new JSONObject(json).optJSONArray("events");
        List<LearnSegmenter.Word> words = new ArrayList<>();
        List<Cue> lines = new ArrayList<>();
        if (events == null) return new Transcript(asr, words, lines);
        long lastStart = -1;
        String lastText = "";
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            if (e.optInt("aAppend", 0) == 1) continue;
            JSONArray segs = e.optJSONArray("segs");
            if (segs == null) continue;
            long start = e.optLong("tStartMs", -1);
            if (start < 0) continue;
            long dur = e.optLong("dDurationMs", 2000);
            if (asr) {
                for (int j = 0; j < segs.length(); j++) {
                    JSONObject sg = segs.getJSONObject(j);
                    String t = sg.optString("utf8", "").replace('\n', ' ').trim();
                    if (t.isEmpty()) continue;
                    long ws = start + sg.optLong("tOffsetMs", 0);
                    if (ws == lastStart && t.equals(lastText)) continue; // buang duplikat
                    lastStart = ws;
                    lastText = t;
                    words.add(new LearnSegmenter.Word(ws, t));
                }
            } else {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < segs.length(); j++) sb.append(segs.getJSONObject(j).optString("utf8", ""));
                String text = clean(sb.toString());
                if (!text.isEmpty()) lines.add(new Cue(start, start + dur, text));
            }
        }
        if (asr) {
            Collections.sort(words, new Comparator<LearnSegmenter.Word>() {
                @Override
                public int compare(LearnSegmenter.Word a, LearnSegmenter.Word b) {
                    return Long.compare(a.startMs, b.startMs);
                }
            });
        }
        return new Transcript(asr, words, lines);
    }
}
