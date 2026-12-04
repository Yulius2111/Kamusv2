package app.morphe.extension.youtube.patches.learn;

import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.shared.utils.Logger;

/**
 * Pemoles subtitle hasil Layer 2.
 *
 * Dua mode (pengaturan "Mode Layer 2"):
 *  - NORMAL: susunan lama ({@link LearnSegmenter}), tap seperti biasa, tanpa mesin.
 *  - ENGINE: teks mentah Layer 2 dimasukkan dulu ke mesin {@link CleanAutoSubs} (de-rolling, buang [Music],
 *    segmentasi per tata bahasa, waktu tampil), baru hasil saringannya jadi subtitle di layar.
 *
 * Di kedua mode, kalau "Tahan sampai teks berikutnya" ON, tiap subtitle tetap tampil sampai teks berikutnya
 * muncul (tidak hilang sendiri 2-3 detik lalu layar kosong).
 */
final class LearnLayer2Polisher {
    /** Batas tambahan tahan supaya subtitle tidak menempel selamanya di jeda sangat panjang. */
    static final long HOLD_EXTRA_MAX_MS = 12_000;
    /** Cue terakhir (tidak ada teks berikutnya) ditahan segini lagi. */
    static final long LAST_CUE_EXTRA_MS = 4_000;
    private static final long GAP_BEFORE_NEXT_MS = 30;

    private LearnLayer2Polisher() {}

    static List<LearnCaptions.Cue> build(LearnCaptions.Transcript t, int maxChars, long holdMs) {
        List<LearnCaptions.Cue> base = null;
        if (LearnSettings.layer2Mode() == LearnSettings.L2_ENGINE) {
            try {
                base = engine(t);
            } catch (Throwable ex) {
                Logger.printException(() -> "Mesin Clean-Auto-Subs gagal, pakai susunan normal", ex);
            }
        }
        if (base == null || base.isEmpty()) base = normal(t, maxChars, holdMs);

        List<LearnCaptions.Cue> merged = LearnSegmenter.mergeSentences(base, LearnSettings.sentenceCount(), maxChars);
        return LearnSettings.layer2HoldUntilNext() ? holdUntilNext(merged) : merged;
    }

    private static List<LearnCaptions.Cue> normal(LearnCaptions.Transcript t, int maxChars, long holdMs) {
        return t.wordLevel
                ? LearnSegmenter.fromWords(t.words, maxChars, holdMs)
                : LearnSegmenter.fromLines(t.lines, holdMs);
    }

    private static List<LearnCaptions.Cue> engine(LearnCaptions.Transcript t) {
        List<CleanAutoSubs.Cue> out;
        if (t.wordLevel) {
            List<CleanAutoSubs.Token> in = new ArrayList<>(t.words.size());
            for (LearnSegmenter.Word w : t.words) {
                in.add(new CleanAutoSubs.Token(w.text, w.startMs, w.startMs, true));
            }
            out = CleanAutoSubs.fromWords(in);
        } else {
            List<CleanAutoSubs.SourceLine> in = new ArrayList<>(t.lines.size());
            for (LearnCaptions.Cue c : t.lines) in.add(new CleanAutoSubs.SourceLine(c.startMs, c.endMs, c.text));
            out = CleanAutoSubs.fromLines(in);
        }
        List<LearnCaptions.Cue> cues = new ArrayList<>(out.size());
        for (CleanAutoSubs.Cue c : out) cues.add(new LearnCaptions.Cue(c.start, c.end, c.text()));
        return cues;
    }

    /** Perpanjang akhir tiap subtitle sampai sesaat sebelum subtitle berikutnya mulai. */
    static List<LearnCaptions.Cue> holdUntilNext(List<LearnCaptions.Cue> in) {
        List<LearnCaptions.Cue> out = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) {
            LearnCaptions.Cue c = in.get(i);
            long end = c.endMs;
            if (i + 1 < in.size()) {
                long target = in.get(i + 1).startMs - GAP_BEFORE_NEXT_MS;
                end = Math.max(end, Math.min(target, c.endMs + HOLD_EXTRA_MAX_MS));
            } else {
                end = c.endMs + LAST_CUE_EXTRA_MS;
            }
            out.add(end == c.endMs ? c : new LearnCaptions.Cue(c.startMs, end, c.text));
        }
        return out;
    }
}
