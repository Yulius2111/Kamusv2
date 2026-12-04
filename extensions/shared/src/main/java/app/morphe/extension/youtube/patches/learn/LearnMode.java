package app.morphe.extension.youtube.patches.learn;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.CharacterStyle;
import android.text.style.ClickableSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.shared.utils.Utils;
import app.morphe.extension.youtube.shared.VideoInformation;

/**
 * Mode belajar KlikTube di dalam YouTube.
 *
 * - Layar potret: mode selalu OFF (caption YouTube normal).
 * - Layar landscape/fullscreen: mode otomatis ON, caption YouTube tidak dinyalakan otomatis,
 *   subtitle KlikTube (selalu Inggris) tampil dan tiap katanya bisa diketuk.
 * - Tombol ":" bisa mematikan/menyalakan manual selama orientasi belum berubah.
 */
@SuppressWarnings("unused")
public final class LearnMode {
    private static final String PREFS = "morphe_learn_mode";
    private static final String KEY_HINT_SHOWN = "hintShown";
    private static final Pattern WORD = Pattern.compile("[A-Za-z]+(?:['\u2019][A-Za-z]+)*");
    private static final int TICK_MS = 120;
    /** Subtitle muncul sedikit lebih awal. */
    private static final long SHIFT_MS = 200;
    // Satu kali fetch sekarang sudah mencoba 4 lapis sendiri, jadi cukup 2 percobaan.
    private static final int MAX_ATTEMPTS = 2;
    private static final long RETRY_GAP_MS = 3000;
    private static final int GREEN = Color.parseColor("#4DB88A");
    private static final String SAMPLE = "You're out of your league.";

    private static final Handler UI = new Handler(Looper.getMainLooper());

    // ---- status mode
    private static volatile boolean enabled = false;
    private static Boolean lastLandscape = null;
    private static Runnable stateListener = null;
    private static boolean ticking = false;
    private static boolean controlsVisible = false;

    // ---- subtitle
    private static String loadedVideoId = null;
    private static volatile LearnCaptions.Transcript transcript = null;
    private static volatile List<LearnCaptions.Cue> cues = null;
    private static boolean fetching = false;
    private static int attempts = 0;
    private static long lastAttemptAt = 0;
    private static boolean notFoundShown = false;
    private static boolean userRefresh = false;
    /** Video yang sudah dicoba lewat Layer 2 (scrape), supaya tidak diulang terus. */
    private static String scrapeTriedFor = null;
    /**
     * Subtitle yang sudah didapat disimpan per video. Kalau id video sempat berkedip/berganti sesaat,
     * subtitle tidak hilang dan Layer 2 tidak diulang dari nol.
     */
    private static final java.util.LinkedHashMap<String, LearnCaptions.Transcript> CACHE =
            new java.util.LinkedHashMap<String, LearnCaptions.Transcript>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, LearnCaptions.Transcript> e) {
                    return size() > 6;
                }
            };

    // Estimasi waktu: VideoInformation.getVideoTime() hanya diperbarui sekitar 1x/detik.
    private static long lastReportedTime = -1;
    private static long lastReportedAt = 0;

    // ---- tampilan
    private static FrameLayout overlay;
    private static CaptionText captionView;
    private static Bubble bubble;
    private static TextView seekBack;
    private static TextView seekForward;
    private static boolean popupOpen = false;
    private static boolean settingsOpen = false;
    private static String shownText = "";
    private static int selStart = -1, selEnd = -1;

    private LearnMode() {}

    // ------------------------------------------------------------ status mode

    private static SharedPreferences prefs() {
        return Utils.getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Juga dipanggil dari hook caption YouTube: mode ON = caption bawaan YouTube tidak dinyalakan otomatis. */
    public static boolean isEnabled() {
        try {
            syncOrientation();
        } catch (Exception ignored) {
        }
        return enabled;
    }

    private static boolean isLandscape() {
        Activity a = Utils.getActivity();
        return a != null
                && a.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Potret = OFF, landscape = ON (otomatis tiap orientasi berubah). */
    private static void syncOrientation() {
        Activity a = Utils.getActivity();
        if (a == null) return;
        boolean land = a.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (lastLandscape == null || lastLandscape != land) {
            lastLandscape = land;
            enabled = land;
            if (land) LearnDictionary.loadAsync();
            notifyState();
            if (!land) UI.post(LearnMode::onTurnedOff);
        }
    }

    private static void notifyState() {
        Runnable l = stateListener;
        if (l != null) UI.post(l);
    }

    public static void setStateListener(Runnable listener) {
        stateListener = listener;
    }

    private static void onTurnedOff() {
        clearSelection();
        closePopup(true);
        hideCaption();
        updateSeekButtons();
    }

    /** @return status baru. */
    public static boolean toggle() {
        boolean on = !enabled;
        enabled = on;
        if (on) {
            LearnDictionary.loadAsync();
            if (!prefs().getBoolean(KEY_HINT_SHOWN, false)) {
                prefs().edit().putBoolean(KEY_HINT_SHOWN, true).apply();
                Toast.makeText(Utils.getContext(),
                        "Mode belajar ON. Tahan tombol : untuk pengaturan.", Toast.LENGTH_LONG).show();
            }
        } else {
            onTurnedOff();
        }
        notifyState();
        return on;
    }

    /** Dipanggil sekali saat tombol dibuat (pemutar siap). */
    public static void onPlayerReady() {
        syncOrientation();
        startTicking();
    }

    /** Dari hook tampil/sembunyi kontrol pemutar: tombol seek ikut muncul bersama kontrol. */
    public static void onControlsVisibility(boolean visible) {
        controlsVisible = visible;
        UI.post(LearnMode::updateSeekButtons);
    }

    // ------------------------------------------------------------ pengaturan

    /** Dialog pengaturan terbuka: tahan caption supaya perubahan langsung terlihat. */
    static void setSettingsOpen(boolean open) {
        settingsOpen = open;
        if (open) {
            if (shownText.isEmpty()) showCaption(SAMPLE);
            else applyStyle();
        } else {
            clearSelection();
            hideCaption();
        }
    }

    /** Terapkan font, latar, garis tepi, bayangan, posisi, dan tombol seek terbaru. */
    static void applyStyle() {
        if (captionView == null) return;
        Context c = captionView.getContext();
        captionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, LearnSettings.fontSp());
        captionView.setBackground(null); // latar digambar per baris oleh CaptionText
        int pad = Math.round(LearnSettings.outlinePx() + LearnSettings.shadowPx());
        captionView.setPadding(dp(c, 10) + pad, dp(c, 3) + pad, dp(c, 10) + pad, dp(c, 3) + pad);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) captionView.getLayoutParams();
        if (LearnSettings.captionMiddle()) {
            lp.gravity = Gravity.CENTER;
            lp.bottomMargin = 0;
        } else {
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = dp(c, LearnSettings.bottomDp());
        }
        captionView.setLayoutParams(lp);
        updateSeekLabels();
        renderCaption();
        captionView.invalidate();
    }

    /** Subtitle dimuat ulang dari awal (tombol Refresh di pengaturan). */
    public static void refreshCaptions() {
        loadedVideoId = null;
        transcript = null;
        cues = null;
        attempts = 0;
        lastAttemptAt = 0;
        notFoundShown = false;
        userRefresh = true;
        scrapeTriedFor = null;
        CACHE.clear();
        LearnScrape.cancel();
        Toast.makeText(Utils.getContext(), "Memuat ulang subtitle\u2026", Toast.LENGTH_SHORT).show();
    }

    /** Langsung ambil lewat Layer 2 (tombol "Scrape ulang" di pengaturan), tanpa menunggu layer 1. */
    public static void scrapeNow() {
        String id = VideoInformation.getVideoId();
        if (id == null || id.isEmpty()) {
            Toast.makeText(Utils.getContext(), "Tidak ada video yang sedang diputar.", Toast.LENGTH_SHORT).show();
            return;
        }
        LearnScrape.cancel();
        CACHE.remove(id);
        loadedVideoId = id;
        transcript = null;
        cues = null;
        fetching = false;
        attempts = MAX_ATTEMPTS; // lewati layer 1
        notFoundShown = false;
        userRefresh = false;
        scrapeTriedFor = id;
        LearnScrape.start(id, LearnMode::onScrapeResult);
    }

    /** Hasil Layer 2 (thread utama). */
    private static void onScrapeResult(String videoId, LearnCaptions.Transcript t) {
        if (!videoId.equals(loadedVideoId)) return;
        if (t != null && !t.isEmpty()) {
            t.layer2 = true;
            transcript = t;
            CACHE.put(videoId, t);
            rebuildCues(() -> {
                List<LearnCaptions.Cue> c = cues;
                Toast.makeText(Utils.getContext(),
                        "Subtitle dimuat lewat Layer 2: " + (c == null ? 0 : c.size()) + " baris"
                                + (LearnSettings.layer2Mode() == LearnSettings.L2_ENGINE ? " (engine)" : " (normal)"),
                        Toast.LENGTH_SHORT).show();
            });
        }
        // Kalau gagal: ensureTranscript menampilkan pesan "tidak ditemukan" pada tick berikutnya.
    }

    /** Susun ulang subtitle dari data mentah (setelah pengaturan panjang/tahan diubah). */
    public static void rebuildCues() {
        rebuildCues(null);
    }

    private static int buildGeneration = 0;

    /**
     * Susun di thread latar belakang (mesin Clean-Auto-Subs bisa makan waktu pada video panjang), lalu pasang
     * hasilnya di thread utama. {@code done} dipanggil setelah subtitle terpasang.
     */
    public static void rebuildCues(final Runnable done) {
        final LearnCaptions.Transcript t = transcript;
        if (t == null) return;
        final int gen = ++buildGeneration;
        final int maxChars = LearnSettings.maxChars();
        final long holdMs = LearnSettings.holdMs();
        Utils.runOnBackgroundThread(() -> {
            List<LearnCaptions.Cue> built = null;
            try {
                built = t.build(maxChars, holdMs);
            } catch (Throwable ex) {
                Logger.printException(() -> "Susun subtitle gagal", ex);
            }
            final List<LearnCaptions.Cue> result = built;
            UI.post(() -> {
                if (gen != buildGeneration || t != transcript || result == null) return;
                cues = result;
                if (done != null) done.run();
            });
        });
    }

    /** ID video yang sedang diputar (untuk tombol Download di pengaturan). */
    public static String currentVideoId() {
        return VideoInformation.getVideoId();
    }

    // ------------------------------------------------------------ ticker

    private static void startTicking() {
        if (ticking) return;
        ticking = true;
        UI.post(new Runnable() {
            @Override
            public void run() {
                try {
                    tick();
                } catch (Exception ex) {
                    Logger.printException(() -> "Learn tick gagal", ex);
                }
                UI.postDelayed(this, TICK_MS);
            }
        });
    }

    private static void tick() {
        syncOrientation();
        if (!enabled || !isLandscape()) {
            if (!shownText.isEmpty() || (bubble != null && bubble.getVisibility() == View.VISIBLE)) hideCaption();
            updateSeekButtons();
            return;
        }
        if (popupOpen || settingsOpen) return; // subtitle sedang ditahan

        String id = VideoInformation.getVideoId();
        if (id != null && !id.isEmpty()) ensureTranscript(id);

        List<LearnCaptions.Cue> list = cues;
        if (list == null || list.isEmpty()) {
            hideCaption();
            updateSeekButtons();
            return;
        }

        long t = estimateTimeMs();
        if (t < 0) return;
        t += SHIFT_MS;

        String text = "";
        for (LearnCaptions.Cue c : list) {
            if (t >= c.startMs && t <= c.endMs) {
                text = c.text;
                break;
            }
            if (c.startMs > t) break;
        }
        if (text.isEmpty()) {
            hideCaption();
        } else if (!text.equals(shownText)) {
            showCaption(text);
        } else if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            // Pastikan overlay tetap paling atas (YouTube bisa menambah tampilan di atasnya).
            ViewGroup p = (ViewGroup) overlay.getParent();
            if (p.indexOfChild(overlay) != p.getChildCount() - 1) overlay.bringToFront();
        }
        updateSeekButtons();
    }

    // ------------------------------------------------------------ ambil subtitle (dengan coba ulang)

    private static void ensureTranscript(String id) {
        if (!id.equals(loadedVideoId)) {
            loadedVideoId = id;
            LearnCaptions.Transcript cached = CACHE.get(id);
            transcript = cached;
            cues = null;
            attempts = 0;
            lastAttemptAt = 0;
            notFoundShown = false;
            lastReportedTime = -1;
            scrapeTriedFor = cached != null ? id : null;
            LearnScrape.cancel();
            hideCaption();
            if (cached != null) rebuildCues();
        }
        LearnCaptions.Transcript t = transcript;
        if (t != null && !t.isEmpty()) return;
        if (fetching) return;
        long now = SystemClock.uptimeMillis();
        if (attempts >= MAX_ATTEMPTS) {
            // Layer 1 gagal: Layer 2 = ambil auto-sub lewat YouTube asli di latar belakang.
            if (LearnSettings.scrapeEnabled()) {
                if (!id.equals(scrapeTriedFor)) {
                    scrapeTriedFor = id;
                    LearnScrape.start(id, LearnMode::onScrapeResult);
                }
                if (LearnScrape.isRunningFor(id)) return; // tunggu hasilnya, video tetap diputar
            }
            if (!notFoundShown) {
                notFoundShown = true;
                String why = LearnCaptions.lastFailure;
                String l2 = LearnSettings.scrapeEnabled() ? LearnScrape.status : "Layer 2 OFF";
                Toast.makeText(Utils.getContext(),
                        "Subtitle Inggris tidak ditemukan. Coba Refresh subtitle atau Scrape ulang di pengaturan."
                                + "\n[" + l2 + "]"
                                + (why == null || why.isEmpty() ? "" : "\n[" + why + "]"),
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (now - lastAttemptAt < RETRY_GAP_MS) return;
        fetching = true;
        attempts++;
        lastAttemptAt = now;
        final String fetchId = id;
        Utils.runOnBackgroundThread(() -> {
            LearnCaptions.Transcript result;
            try {
                result = LearnCaptions.fetch(fetchId);
            } catch (Exception ex) {
                Logger.printException(() -> "Ambil subtitle gagal", ex);
                result = null;
            }
            final LearnCaptions.Transcript fr = result;
            UI.post(() -> {
                fetching = false;
                if (!fetchId.equals(loadedVideoId)) return;
                if (fr != null && !fr.isEmpty()) {
                    transcript = fr;
                    CACHE.put(fetchId, fr);
                    final boolean toast = userRefresh;
                    userRefresh = false;
                    rebuildCues(toast ? () -> {
                        List<LearnCaptions.Cue> c = cues;
                        Toast.makeText(Utils.getContext(),
                                "Subtitle dimuat: " + (c == null ? 0 : c.size()) + " baris",
                                Toast.LENGTH_SHORT).show();
                    } : null);
                } else if (userRefresh && attempts >= MAX_ATTEMPTS) {
                    userRefresh = false;
                }
            });
        });
    }

    private static long estimateTimeMs() {
        long reported = VideoInformation.getVideoTime();
        if (reported < 0) return -1;
        long now = SystemClock.uptimeMillis();
        if (reported != lastReportedTime) {
            lastReportedTime = reported;
            lastReportedAt = now;
        }
        long elapsed = Math.min(1000, now - lastReportedAt);
        boolean playing;
        try {
            playing = VideoInformation.isPlayerPlaying();
        } catch (Exception ex) {
            playing = true;
        }
        float speed = VideoInformation.getPlaybackSpeed();
        return reported + (playing ? (long) (elapsed * (speed > 0 ? speed : 1f)) : 0);
    }

    // ------------------------------------------------------------ overlay

    private static void ensureOverlay() {
        Activity a = Utils.getActivity();
        if (a == null) return;
        if (overlay != null && overlay.getParent() != null && overlay.getContext() == a) return;

        overlay = new FrameLayout(a);

        captionView = new CaptionText(a);
        captionView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        captionView.setGravity(Gravity.CENTER);
        captionView.setMovementMethod(LinkMovementMethod.getInstance());
        captionView.setHighlightColor(Color.TRANSPARENT);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cp.leftMargin = cp.rightMargin = dp(a, 64);
        overlay.addView(captionView, cp);

        bubble = new Bubble(a);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        bubble.setGravity(Gravity.CENTER);
        bubble.setMaxWidth(dp(a, 380));
        bubble.setVisibility(View.GONE);
        overlay.addView(bubble, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        seekBack = seekButton(a, -1);
        overlay.addView(seekBack, seekParams(a, Gravity.START | Gravity.CENTER_VERTICAL));
        seekForward = seekButton(a, +1);
        overlay.addView(seekForward, seekParams(a, Gravity.END | Gravity.CENTER_VERTICAL));

        // Sentuhan yang tidak kena kata/gelembung: kalau popup terbuka -> tutup & lanjut putar.
        // Kalau tidak, dilewatkan (return false) ke pemutar YouTube.
        overlay.setOnTouchListener((v, e) -> {
            if (popupOpen && e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                closePopup(true);
                return true;
            }
            return false;
        });

        ViewGroup content = a.findViewById(android.R.id.content);
        content.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyStyle();
    }

    private static FrameLayout.LayoutParams seekParams(Context c, int gravity) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, gravity);
        lp.leftMargin = lp.rightMargin = dp(c, 28);
        return lp;
    }

    private static TextView seekButton(Context c, final int dir) {
        TextView b = new TextView(c);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#99000000"));
        bg.setCornerRadius(dp(c, 22));
        b.setBackground(bg);
        b.setVisibility(View.GONE);
        b.setOnClickListener(v -> {
            VideoInformation.seekToRelative(dir * LearnSettings.seekMs());
            lastReportedTime = -1;
        });
        return b;
    }

    private static String seekText() {
        return String.valueOf(LearnSettings.seekHalfSec() / 2f).replace('.', ',');
    }

    private static void updateSeekLabels() {
        if (seekBack == null || seekForward == null) return;
        seekBack.setText("\u00AB " + seekText() + " dtk");
        seekForward.setText(seekText() + " dtk \u00BB");
    }

    private static void updateSeekButtons() {
        if (seekBack == null || seekForward == null) return;
        boolean show = enabled && isLandscape() && (controlsVisible || settingsOpen);
        int vis = show ? View.VISIBLE : View.GONE;
        seekBack.setVisibility(vis);
        seekForward.setVisibility(vis);
    }

    private static void showCaption(String text) {
        ensureOverlay();
        if (captionView == null) return;
        shownText = text;
        clearSelection();
        applyStyle();
        captionView.setVisibility(View.VISIBLE);
        if (overlay.getParent() instanceof ViewGroup) {
            ViewGroup p = (ViewGroup) overlay.getParent();
            if (p.indexOfChild(overlay) != p.getChildCount() - 1) overlay.bringToFront();
        }
    }

    private static void hideCaption() {
        shownText = "";
        if (captionView != null) captionView.setVisibility(View.GONE);
        if (bubble != null) bubble.setVisibility(View.GONE);
    }

    private static void clearSelection() {
        selStart = selEnd = -1;
    }

    /** Susun ulang teks: gaya dasar + kata terpilih hijau + span klik per kata. */
    private static void renderCaption() {
        if (captionView == null || shownText.isEmpty()) return;
        final String text = shownText;
        final int len = text.length();
        SpannableString sp = new SpannableString(text);
        if (selStart >= 0 && selEnd <= len && selStart < selEnd) {
            if (selStart > 0) sp.setSpan(new PassSpan(captionView, false), 0, selStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new PassSpan(captionView, true), selStart, selEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (selEnd < len) sp.setSpan(new PassSpan(captionView, false), selEnd, len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            sp.setSpan(new PassSpan(captionView, false), 0, len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        Matcher m = WORD.matcher(text);
        while (m.find()) {
            final String word = m.group();
            final int start = m.start();
            final int end = m.end();
            sp.setSpan(new ClickableSpan() {
                @Override
                public void onClick(View v) {
                    onWordTapped(word, start, end);
                }

                @Override
                public void updateDrawState(TextPaint ds) {
                    // warna & garis diatur PassSpan
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        captionView.setText(sp);
    }

    // ------------------------------------------------------------ popup

    private static void onWordTapped(String word, int start, int end) {
        if (captionView == null || bubble == null) return;
        if (!settingsOpen) VideoInformation.setPlayerPlaying(false);
        popupOpen = true;
        selStart = start;
        selEnd = end;
        renderCaption();

        String meaning = LearnDictionary.lookup(word);
        if (meaning != null) {
            LearnHistory.add(word.toLowerCase(), meaning);
        } else {
            meaning = LearnDictionary.isReady() ? "\u2013" : "Kamus masih dimuat\u2026";
        }
        bubble.setText(meaning);
        bubble.setVisibility(View.VISIBLE);

        final int s = start, e = end;
        bubble.post(() -> positionBubble(s, e));
    }

    private static void positionBubble(int start, int end) {
        Layout layout = captionView.getLayout();
        if (layout == null || bubble == null || overlay == null) return;
        final int line = layout.getLineForOffset(start);
        final float cx = (layout.getPrimaryHorizontal(start) + layout.getPrimaryHorizontal(end)) / 2f;
        final int[] cloc = new int[2];
        final int[] oloc = new int[2];
        captionView.getLocationInWindow(cloc);
        overlay.getLocationInWindow(oloc);
        final float anchorX = cloc[0] - oloc[0] + captionView.getTotalPaddingLeft() + cx;
        final float wordTop = cloc[1] - oloc[1] + captionView.getTotalPaddingTop() + layout.getLineTop(line);
        final int margin = dp(captionView.getContext(), 8);
        float x = Math.max(margin, Math.min(anchorX - bubble.getWidth() / 2f,
                overlay.getWidth() - bubble.getWidth() - margin));
        float y = Math.max(margin, wordTop - bubble.getHeight() - dp(captionView.getContext(), 2));
        bubble.setX(x);
        bubble.setY(y);
        bubble.setArrowX(anchorX - x);
    }

    private static void closePopup(boolean resume) {
        boolean wasOpen = popupOpen;
        popupOpen = false;
        if (bubble != null) bubble.setVisibility(View.GONE);
        if (wasOpen) {
            clearSelection();
            renderCaption();
            if (resume && !settingsOpen) VideoInformation.setPlayerPlaying(true);
        }
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    // ------------------------------------------------------------ view khusus

    /**
     * TextView dengan latar hitam PER BARIS (seperti CC YouTube) dan garis tepi (outline):
     * latar digambar dulu, lalu teks dua kali (garis, lalu isi).
     */
    static final class CaptionText extends TextView {
        volatile boolean strokePass = false;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CaptionText(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            drawLineBackgrounds(canvas);
            if (LearnSettings.outlinePx() > 0f) {
                strokePass = true;
                super.onDraw(canvas);
                strokePass = false;
            }
            super.onDraw(canvas);
        }

        private void drawLineBackgrounds(Canvas canvas) {
            Layout l = getLayout();
            int percent = LearnSettings.bgPercent();
            if (l == null || percent <= 0 || getText().length() == 0) return;
            bgPaint.setColor(Color.argb(Math.round(255f * percent / 100f), 0, 0, 0));
            final float ox = getTotalPaddingLeft();
            final float oy = getTotalPaddingTop();
            final float padH = dp(getContext(), 6);
            final float padV = dp(getContext(), 1);
            final float r = dp(getContext(), 4);
            final int last = l.getLineCount() - 1;
            for (int i = 0; i <= last; i++) {
                float left = l.getLineLeft(i);
                float right = l.getLineRight(i);
                if (right <= left) continue;
                canvas.drawRoundRect(ox + left - padH,
                        oy + l.getLineTop(i) - (i == 0 ? padV : 0),
                        ox + right + padH,
                        oy + l.getLineBottom(i) + (i == last ? padV : 0),
                        r, r, bgPaint);
            }
        }
    }

    /** Mengatur warna/garis/bayangan per putaran gambar. */
    static final class PassSpan extends CharacterStyle {
        private final CaptionText view;
        private final boolean selected;

        PassSpan(CaptionText view, boolean selected) {
            this.view = view;
            this.selected = selected;
        }

        @Override
        public void updateDrawState(TextPaint ds) {
            final float outline = LearnSettings.outlinePx();
            final float shadow = LearnSettings.shadowPx();
            if (view.strokePass) {
                ds.setStyle(Paint.Style.STROKE);
                ds.setStrokeWidth(outline * 2f);
                ds.setStrokeJoin(Paint.Join.ROUND);
                ds.setColor(Color.BLACK);
                if (shadow > 0f) ds.setShadowLayer(shadow, shadow / 3f, shadow / 3f, Color.BLACK);
            } else {
                ds.setStyle(Paint.Style.FILL);
                ds.setColor(selected ? GREEN : Color.WHITE);
                if (outline <= 0f && shadow > 0f) {
                    ds.setShadowLayer(shadow, shadow / 3f, shadow / 3f, Color.BLACK);
                } else {
                    ds.clearShadowLayer();
                }
            }
        }
    }

    /** Gelembung arti dengan ujung runcing ke bawah (menunjuk kata yang diketuk). */
    static final class Bubble extends TextView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private final int arrowH;
        private final int arrowW;
        private final int radius;
        private float arrowX = -1f;

        Bubble(Context c) {
            super(c);
            setWillNotDraw(false);
            paint.setColor(Color.parseColor("#3B4658"));
            arrowH = dp(c, 9);
            arrowW = dp(c, 9);
            radius = dp(c, 14);
            setPadding(dp(c, 22), dp(c, 8), dp(c, 22), dp(c, 8) + arrowH);
        }

        void setArrowX(float x) {
            arrowX = x;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final float w = getWidth();
            final float h = getHeight() - arrowH;
            rect.set(0, 0, w, h);
            path.reset();
            path.addRoundRect(rect, radius, radius, Path.Direction.CW);
            float ax = arrowX < 0 ? w / 2f
                    : Math.max(radius + arrowW, Math.min(w - radius - arrowW, arrowX));
            path.moveTo(ax - arrowW, h - 1);
            path.lineTo(ax, h + arrowH);
            path.lineTo(ax + arrowW, h - 1);
            path.close();
            canvas.drawPath(path, paint);
            super.onDraw(canvas);
        }
    }
}
