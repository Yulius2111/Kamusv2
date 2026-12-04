package app.morphe.extension.youtube.patches.learn;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Menyusun subtitle bergaya film dari caption YouTube.
 *
 * Auto-sub (ASR) datang sebagai kata per kata dengan waktu masing-masing. Di sini kata-kata itu
 * digabung per KALIMAT (berhenti di . ? ! atau ganti pembicara ">>"), lalu kalimat yang terlalu
 * panjang dipotong di koma / jeda. Kalimat pendek dibiarkan apa adanya, cerita panjang tampil
 * panjang. Batas panjangnya diatur di pengaturan.
 */
public final class LearnSegmenter {
    /** Satu kata dengan waktu mulai. */
    public static final class Word {
        public final long startMs;
        public final String text;

        Word(long startMs, String text) {
            this.startMs = startMs;
            this.text = text;
        }
    }

    private static final Pattern ABBREV = Pattern.compile(
            "(?i)^(mr|mrs|ms|dr|prof|sr|jr|st|vs|etc|inc|ltd|no|e\\.g|i\\.e|u\\.s|[a-z])\\.$");
    private static final long LONG_PAUSE_MS = 1800;
    private static final long WORD_TAIL_MS = 700;
    private static final long MIN_SHOW_MS = 1200;
    private static final long PER_CHAR_MS = 40;
    private static final long MERGE_MAX_GAP_MS = 3000;

    private LearnSegmenter() {}

    // ------------------------------------------------------------ kata per kata (ASR)

    public static List<LearnCaptions.Cue> fromWords(List<Word> in, int maxChars, long holdMs) {
        List<LearnCaptions.Cue> cues = new ArrayList<>();
        // Bersihkan token: buang [Music], not, ♪; ">>" jadi penanda pergantian pembicara.
        List<Word> words = new ArrayList<>();
        List<Boolean> breakBefore = new ArrayList<>();
        boolean pendingBreak = false; // ">>" berdiri sendiri: berlaku untuk kata BERIKUTNYA
        for (Word w : in) {
            String t = w.text;
            boolean brk = t.contains(">>");
            t = t.replace(">>", "").replaceAll("\\[[^]]*]", "").replaceAll("[\u266a\u266b\u2669]", "").trim();
            if (t.isEmpty()) {
                if (brk) pendingBreak = true;
                continue;
            }
            words.add(new Word(w.startMs, t));
            breakBefore.add(brk || pendingBreak);
            pendingBreak = false;
        }
        final int n = words.size();
        // Akhir tiap kata: sampai kata berikutnya, paling lama WORD_TAIL_MS.
        long[] end = new long[n];
        for (int i = 0; i < n; i++) {
            long cap = words.get(i).startMs + WORD_TAIL_MS;
            end[i] = (i + 1 < n) ? Math.min(words.get(i + 1).startMs, cap) : cap;
        }

        List<Integer> group = new ArrayList<>(); // indeks kata di grup berjalan
        for (int i = 0; i < n; i++) {
            Word w = words.get(i);
            if (!group.isEmpty()) {
                int last = group.get(group.size() - 1);
                boolean speaker = breakBefore.get(i);
                boolean pause = w.startMs - words.get(last).startMs > LONG_PAUSE_MS;
                if (speaker || pause) flush(words, end, group, cues, holdMs, group.size());
            }
            if (!group.isEmpty() && length(words, group) + 1 + w.text.length() > maxChars) {
                // Terlalu panjang: potong di koma terakhir (kalau cukup ke belakang), kalau tidak di sini.
                int cut = lastCommaIndex(words, group);
                if (cut >= 0 && cut + 1 >= group.size() * 0.4) {
                    flush(words, end, group, cues, holdMs, cut + 1);
                } else {
                    flush(words, end, group, cues, holdMs, group.size());
                }
            }
            group.add(i);
            if (endsSentence(w.text)) flush(words, end, group, cues, holdMs, group.size());
        }
        flush(words, end, group, cues, holdMs, group.size());
        return finish(cues);
    }

    private static boolean endsSentence(String t) {
        if (t.endsWith("?") || t.endsWith("!") || t.endsWith("\u2026")) return true;
        if (!t.endsWith(".")) return false;
        return !ABBREV.matcher(t).matches();
    }

    private static int length(List<Word> words, List<Integer> group) {
        int len = 0;
        for (int k = 0; k < group.size(); k++) len += words.get(group.get(k)).text.length() + (k > 0 ? 1 : 0);
        return len;
    }

    private static int lastCommaIndex(List<Word> words, List<Integer> group) {
        for (int k = group.size() - 1; k >= 0; k--) {
            String t = words.get(group.get(k)).text;
            if (t.endsWith(",") || t.endsWith(";") || t.endsWith(":")) return k;
        }
        return -1;
    }

    /** Keluarkan {@code count} kata pertama dari grup sebagai satu subtitle; sisanya tetap di grup. */
    private static void flush(List<Word> words, long[] end, List<Integer> group,
                              List<LearnCaptions.Cue> out, long holdMs, int count) {
        if (group.isEmpty() || count <= 0) return;
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < count; k++) {
            if (k > 0) sb.append(' ');
            sb.append(words.get(group.get(k)).text);
        }
        int first = group.get(0);
        int last = group.get(count - 1);
        long start = words.get(first).startMs;
        long stop = end[last] + holdMs;
        String text = sb.toString();
        stop = Math.max(stop, start + Math.max(MIN_SHOW_MS, text.length() * PER_CHAR_MS));
        out.add(new LearnCaptions.Cue(start, stop, text));
        for (int k = 0; k < count; k++) group.remove(0);
    }

    // ------------------------------------------------------------ baris utuh (subtitle asli)

    public static List<LearnCaptions.Cue> fromLines(List<LearnCaptions.Cue> lines, long holdMs) {
        List<LearnCaptions.Cue> cues = new ArrayList<>();
        for (LearnCaptions.Cue c : lines) {
            long stop = c.endMs + holdMs;
            stop = Math.max(stop, c.startMs + Math.min(MIN_SHOW_MS, 1500));
            cues.add(new LearnCaptions.Cue(c.startMs, stop, c.text));
        }
        return finish(cues);
    }

    /**
     * Gabungkan {@code perCue} kalimat berurutan jadi satu tampilan (1 = tanpa gabung). Kalimat dihitung
     * dari tanda akhir (. ? !). Gabungan tidak melebihi {@code perCue * maxChars} huruf dan tidak
     * melompati jeda panjang.
     */
    public static List<LearnCaptions.Cue> mergeSentences(List<LearnCaptions.Cue> in, int perCue, int maxChars) {
        if (perCue <= 1 || in.size() < 2) return in;
        final int limit = perCue * maxChars;
        List<LearnCaptions.Cue> out = new ArrayList<>();
        LearnCaptions.Cue cur = null;
        int sentences = 0;
        for (LearnCaptions.Cue c : in) {
            if (cur != null) {
                boolean gap = c.startMs - cur.endMs > MERGE_MAX_GAP_MS;
                boolean tooLong = cur.text.length() + 1 + c.text.length() > limit;
                if (gap || tooLong) {
                    out.add(cur);
                    cur = null;
                    sentences = 0;
                }
            }
            if (cur == null) {
                cur = c;
            } else {
                cur = new LearnCaptions.Cue(cur.startMs, Math.max(cur.endMs, c.endMs), cur.text + " " + c.text);
            }
            if (endsSentence(lastToken(c.text))) sentences++;
            if (sentences >= perCue) {
                out.add(cur);
                cur = null;
                sentences = 0;
            }
        }
        if (cur != null) out.add(cur);
        return finish(out);
    }

    private static String lastToken(String text) {
        int i = text.lastIndexOf(' ');
        return i < 0 ? text : text.substring(i + 1);
    }

    /** Pastikan berurutan dan tidak saling tumpang tindih. */
    private static List<LearnCaptions.Cue> finish(List<LearnCaptions.Cue> cues) {
        for (int i = 0; i + 1 < cues.size(); i++) {
            LearnCaptions.Cue a = cues.get(i), b = cues.get(i + 1);
            if (a.endMs > b.startMs) {
                cues.set(i, new LearnCaptions.Cue(a.startMs, Math.max(a.startMs + 300, b.startMs - 20), a.text));
            }
        }
        return cues;
    }
}
