package app.morphe.extension.youtube.patches.learn;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port Java dari mesin Clean-Auto-Subs (https://github.com/toml12791/Clean-Auto-Subs, lisensi MIT,
 * Copyright toml12791). Aslinya plugin yt-dlp (Python); di sini hanya inti mesinnya yang dibawa:
 *
 *  1. de-rolling (membuang teks bergulir yang berulang) untuk input per-baris,
 *  2. membuang anotasi non-ucapan seperti [Music],
 *  3. pengelompokan "speech region" berdasarkan jeda,
 *  4. segmentasi dinamis (DP) dengan skor tata bahasa (RG1.2) + cadence waktu kata,
 *  5. perbaikan cue terlalu pendek/cepat,
 *  6. normalisasi waktu tampil (tahan setelah ucapan, tanpa tumpang tindih, rantai jeda pendek),
 *  7. pemotongan baris linguistik (maks 2 baris x 42 huruf).
 *
 * Kelas ini murni Java (tanpa Android) supaya bisa diuji di JVM biasa.
 * Teks lisensi MIT asli ada di LICENSE-Clean-Auto-Subs.txt.
 */
public final class CleanAutoSubs {

    // ---------------------------------------------------------------- tipe data

    /** Satu kata dengan waktu. {@code exact} = waktu mulai berasal dari sumber (bukan interpolasi). */
    public static final class Token {
        public String text;
        public long start;
        public long end;
        public boolean exact;

        public Token(String text, long start, long end, boolean exact) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.exact = exact;
        }

        Token copy() {
            return new Token(text, start, end, exact);
        }
    }

    /** Cue sumber per baris (input tanpa waktu per kata). */
    public static final class SourceLine {
        public final long start;
        public final long end;
        public final String text;

        public SourceLine(long start, long end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    /** Hasil akhir. */
    public static final class Cue {
        public final long start;
        public final long end;
        public final List<String> lines;

        Cue(long start, long end, List<String> lines) {
            this.start = start;
            this.end = end;
            this.lines = lines;
        }

        /** Teks satu baris (baris digabung dengan spasi). */
        public String text() {
            StringBuilder sb = new StringBuilder();
            for (String l : lines) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(l);
            }
            return sb.toString();
        }
    }

    /** Cue kerja internal. */
    private static final class Work {
        long start;
        long end;
        List<String> lines;
        long speechEnd;
        /** true = waktu kata dari sumber (VTT/json3); false = interpolasi lama. */
        boolean timed;
        boolean nonSpeechBefore;
        boolean nonSpeechAfter;
        boolean hardRegionBefore;

        Work copy() {
            Work w = new Work();
            w.start = start;
            w.end = end;
            w.lines = new ArrayList<>(lines);
            w.speechEnd = speechEnd;
            w.timed = timed;
            w.nonSpeechBefore = nonSpeechBefore;
            w.nonSpeechAfter = nonSpeechAfter;
            w.hardRegionBefore = hardRegionBefore;
            return w;
        }
    }

    /** Satu token di dalam DP. */
    private static final class Tok {
        final String text;
        final long start;
        final long end;
        final boolean exact;
        final boolean timed;

        Tok(String text, long start, long end, boolean exact, boolean timed) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.exact = exact;
            this.timed = timed;
        }
    }

    /** Region = urutan token yang dianggap satu aliran ucapan. */
    private static final class Region {
        final List<Tok> tokens = new ArrayList<>();
        boolean nonSpeechBefore;
        boolean nonSpeechAfter;
    }

    private static final class Cand {
        final double cost;
        final List<String> lines;
        final String text;

        Cand(double cost, List<String> lines, String text) {
            this.cost = cost;
            this.lines = lines;
            this.text = text;
        }
    }

    private static final class Span {
        int startIndex;
        int endIndex;
        List<String> lines;
    }

    // ---------------------------------------------------------------- profil keterbacaan (sama dengan aslinya)

    static final int SINGLE_LINE_MAX = 42;
    static final double OPTIMAL_CPS = 15;
    static final double MAX_CPS = 22;
    static final double MAX_WPM = 400;
    static final long MIN_DURATION_MS = 1000;
    static final long MAX_DURATION_MS = 7000;
    static final long MIN_GAP_MS = 24;
    static final long POST_SPEECH_HOLD_MS = 500;
    static final long MAX_CHAIN_GAP_MS = 500;
    static final long READABILITY_PADDING_MS = 250;
    static final int MAX_LINES = 2;
    static final int UNBREAK_SHORTER_THAN = 33;
    static final long REGION_GAP_MS = 650;
    static final long REGION_TAIL_BRIDGE_MAX_GAP_MS = 1250;
    static final int REGION_TAIL_BRIDGE_MAX_WORDS = 3;
    static final int EARLY_CUE_PUNCTUATION_MAX_WORDS = 3;
    static final double EARLY_CUE_MEDIUM_START_PENALTY = 125;
    static final int CADENCE_LOOKAROUND_WORDS = 3;
    static final int MAX_CUE_CHARS = SINGLE_LINE_MAX * MAX_LINES;
    static final long TERMINAL_HOLD_MIN_MS = 250;
    static final long TERMINAL_HOLD_MAX_MS = 1000;

    static final String SPEAKER_MARKER = ">>";
    static final String SPEAKER_INTERNAL_PREFIX = ">> ";

    public static final String VERSION = "CleanAutoSubs-Java 1.0 (engine 1.0.0, RG1.2-opt)";

    private static final Pattern STRONG_END = Pattern.compile("[.!?][\"')\\]]*$");
    private static final Pattern MEDIUM_END = Pattern.compile("[,;:][\"')\\]]*$");
    private static final Pattern SOUND_EFFECT = Pattern.compile("^\\[[^\\]]+\\]");
    private static final Pattern WORD_COUNT = Pattern.compile(
            "[\\p{L}\\p{N}_’'-]*[\\p{L}\\p{N}_][\\p{L}\\p{N}_’'-]*");
    private static final Pattern PLAIN_EDGES = Pattern.compile(
            "^[^\\p{L}\\p{N}_]+|[^\\p{L}\\p{N}_]+$");
    private static final Pattern SPEAKER_SPACING = Pattern.compile("\\s*>>\\s*");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    private static final Set<String> TITLE_ABBREVIATIONS = set("mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.");
    private static final Set<String> CONJUNCTIONS = set(
            "and", "but", "or", "so", "yet", "nor", "for",
            "because", "although", "though", "while", "whereas",
            "if", "when", "where", "unless", "until", "since");
    private static final Set<String> PREPOSITIONS = set(
            "about", "above", "across", "after", "against", "along", "among", "around",
            "at", "before", "behind", "below", "beneath", "beside", "between", "beyond",
            "by", "despite", "during", "except", "for", "from", "in", "inside", "into",
            "near", "of", "off", "on", "onto", "out", "outside", "over", "past",
            "through", "to", "toward", "under", "until", "up", "upon", "with", "within",
            "without");
    private static final Set<String> DETERMINERS = set(
            "a", "an", "the", "this", "that", "these", "those",
            "my", "your", "his", "her", "its", "our", "their");
    private static final Set<String> SUBJECT_PRONOUNS = set("i", "you", "he", "she", "it", "we", "they");
    private static final Set<String> AUXILIARIES = set(
            "am", "is", "are", "was", "were", "be", "been", "being",
            "do", "does", "did",
            "have", "has", "had",
            "can", "could", "will", "would", "shall", "should",
            "may", "might", "must");

    // ---- RG1.2 (tata bahasa)
    private static final Map<String, String[]> RG_CONTRACTIONS = new HashMap<>();
    private static final Set<String> RG_AUX = set(
            "am", "is", "are", "was", "were", "be", "been", "being",
            "do", "does", "did", "have", "has", "had",
            "can", "could", "will", "would", "shall", "should",
            "may", "might", "must", "need");
    private static final Set<String> RG_SUBJECT = set(
            "i", "you", "he", "she", "it", "we", "they",
            "who", "whoever", "what", "whatever");
    private static final Set<String> RG_EXTRA_DETERMINERS = set(
            "each", "every", "either", "neither", "some", "any", "no",
            "enough", "much", "many", "few", "several", "all", "both",
            "half", "such", "what", "whatever", "which", "whichever", "whose");
    private static final Set<String> RG_PREDICATE_LINKERS = set(
            "gonna", "wanna", "gotta", "hafta", "very", "quite", "extremely", "really");
    private static final Set<String> RG_CLAUSE_STARTERS = set(
            "although", "though", "because", "while", "whereas", "unless",
            "until", "since", "once", "whenever", "wherever", "whether",
            "if", "when", "where");
    private static final Set<String> RG_TRANSITIONS = set(
            "however", "therefore", "meanwhile", "instead", "otherwise",
            "anyway", "anyhow", "still", "then", "also", "besides",
            "moreover", "furthermore", "consequently", "nevertheless",
            "nonetheless", "finally");
    /** Frasa tak boleh dipotong, dikelompokkan per panjang (kata dipisah spasi). */
    private static final Map<Integer, Set<String>> RG_NO_BREAK = new HashMap<>();

    static {
        String[][] c = {
                {"i'm", "i", "am"}, {"you're", "you", "are"}, {"he's", "he", "is", "has"},
                {"she's", "she", "is", "has"}, {"it's", "it", "is", "has"}, {"we're", "we", "are"},
                {"they're", "they", "are"}, {"i've", "i", "have"}, {"you've", "you", "have"},
                {"we've", "we", "have"}, {"they've", "they", "have"}, {"i'll", "i", "will"},
                {"you'll", "you", "will"}, {"he'll", "he", "will"}, {"she'll", "she", "will"},
                {"it'll", "it", "will"}, {"we'll", "we", "will"}, {"they'll", "they", "will"},
                {"i'd", "i", "would", "had"}, {"you'd", "you", "would", "had"},
                {"he'd", "he", "would", "had"}, {"she'd", "she", "would", "had"},
                {"we'd", "we", "would", "had"}, {"they'd", "they", "would", "had"},
                {"don't", "do", "not"}, {"doesn't", "does", "not"}, {"didn't", "did", "not"},
                {"isn't", "is", "not"}, {"aren't", "are", "not"}, {"wasn't", "was", "not"},
                {"weren't", "were", "not"}, {"haven't", "have", "not"}, {"hasn't", "has", "not"},
                {"hadn't", "had", "not"}, {"can't", "can", "not"}, {"couldn't", "could", "not"},
                {"won't", "will", "not"}, {"wouldn't", "would", "not"}, {"shouldn't", "should", "not"},
                {"mustn't", "must", "not"}, {"mightn't", "might", "not"}, {"needn't", "need", "not"},
                {"that's", "that", "is", "has"}, {"there's", "there", "is", "has"},
                {"here's", "here", "is"}, {"what's", "what", "is", "has"},
                {"who's", "who", "is", "has"}, {"let's", "let", "us"},
        };
        for (String[] row : c) {
            RG_CONTRACTIONS.put(row[0], Arrays.copyOfRange(row, 1, row.length));
        }
        String[] phrases = {
                "a lot of", "a bunch of", "a couple of", "a few of", "kind of", "sort of", "type of",
                "one of", "some of", "all of", "both of", "each of", "none of", "most of", "part of",
                "because of", "instead of", "out of", "due to", "according to", "thanks to", "prior to",
                "in order to", "so as to", "as well as", "as long as", "as soon as", "as far as",
                "as much as", "as many as", "rather than", "more than", "less than", "other than",
                "at least", "at most", "at all", "such as", "even though", "even if", "as if", "what if",
                "whether or not", "not only", "but also", "have to", "has to", "had to", "having to",
                "need to", "needs to", "needed to", "want to", "wants to", "wanted to", "try to",
                "tries to", "trying to", "used to", "supposed to", "able to", "going to",
                "would have", "could have", "should have", "might have", "must have", "will have",
                "have been", "has been", "had been", "will be", "would be", "could be", "should be",
                "might be", "must be",
        };
        for (String p : phrases) {
            int size = p.split(" ").length;
            Set<String> s = RG_NO_BREAK.get(size);
            if (s == null) {
                s = new HashSet<>();
                RG_NO_BREAK.put(size, s);
            }
            s.add(p);
        }
    }

    private CleanAutoSubs() {}

    private static Set<String> set(String... v) {
        return new HashSet<>(Arrays.asList(v));
    }

    // ---------------------------------------------------------------- API

    /**
     * Input kata-per-kata (auto-sub json3). Kata punya waktu mulai tepat; waktu akhir diperkirakan.
     * Hasil sudah disegmentasi ulang, diberi waktu tampil, dan dibungkus per baris.
     */
    public static List<Cue> fromWords(List<Token> in) {
        List<Token> toks = prepareWordTokens(in);
        List<Region> regions = regionsFromWords(toks);
        return finish(regions, true);
    }

    /** Input per baris (XML / panel transkrip). Teks bergulir dibuang dan waktu kata diinterpolasi. */
    public static List<Cue> fromLines(List<SourceLine> in) {
        List<SourceLine> cleaned = declutterLines(in);
        List<Region> regions = regionsFromLines(cleaned);
        return finish(regions, false);
    }

    private static List<Cue> finish(List<Region> regions, boolean timed) {
        List<Work> segmented = new ArrayList<>();
        for (int r = 0; r < regions.size(); r++) {
            Region region = regions.get(r);
            List<Work> part = segmentRegion(region, timed);
            if (part.isEmpty()) continue;
            if (r > 0) part.get(0).hardRegionBefore = true;
            if (region.nonSpeechBefore) part.get(0).nonSpeechBefore = true;
            if (region.nonSpeechAfter) part.get(part.size() - 1).nonSpeechAfter = true;
            segmented.addAll(part);
        }
        List<Work> cues = repairShortOrFast(segmented);
        for (Work w : cues) {
            w.speechEnd = Math.max(w.start + 1, Math.min(w.end, w.speechEnd));
        }
        normalizeTimings(cues);
        rewrapAll(cues);
        List<Cue> out = new ArrayList<>();
        for (Work w : cues) {
            // Penanda ">>" jadi "- " (dialog) hanya kalau satu cue memuat lebih dari satu baris.
            List<String> lines = new ArrayList<>();
            boolean multi = w.lines.size() > 1;
            for (String line : w.lines) {
                String s = line.trim();
                boolean marked = s.startsWith(SPEAKER_MARKER);
                if (marked) s = s.substring(SPEAKER_MARKER.length()).trim();
                if (s.isEmpty()) continue;
                lines.add(marked && multi ? "- " + s : s);
            }
            if (!lines.isEmpty()) out.add(new Cue(w.start, w.end, lines));
        }
        return out;
    }

    // ---------------------------------------------------------------- teks umum

    private static String normalizeText(String text) {
        text = SPEAKER_SPACING.matcher(text).replaceAll(" >> ");
        return MULTI_SPACE.matcher(text).replaceAll(" ").trim();
    }

    private static String plainWord(String token) {
        return PLAIN_EDGES.matcher(token).replaceAll("").toLowerCase();
    }

    private static int wordCount(String text) {
        Matcher m = WORD_COUNT.matcher(text);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    private static boolean isTitleAbbreviation(String token) {
        return TITLE_ABBREVIATIONS.contains(token.trim().toLowerCase().replace('’', '\''));
    }

    private static boolean endsStrongly(String text) {
        String s = text.trim();
        if (isTitleAbbreviation(s)) return false;
        return STRONG_END.matcher(s).find();
    }

    private static boolean endsMedium(String text) {
        return MEDIUM_END.matcher(text.trim()).find();
    }

    private static boolean endsPossessive(String t) {
        String l = t.toLowerCase();
        return l.endsWith("'s") || l.endsWith("’s");
    }

    private static double cps(String text, long durationMs) {
        return text.length() / Math.max(durationMs / 1000.0, 0.001);
    }

    private static double wpm(String text, long durationMs) {
        return wordCount(text) / Math.max(durationMs / 60000.0, 0.001);
    }

    private static long minimumReadableDurationMs(String text) {
        long charTarget = text.isEmpty() ? 0 : (long) Math.ceil((text.length() / MAX_CPS) * 1000);
        long wordTarget = text.isEmpty() ? 0 : (long) Math.ceil((wordCount(text) / MAX_WPM) * 60000);
        return Math.min(MAX_DURATION_MS, Math.max(MIN_DURATION_MS, Math.max(charTarget, wordTarget)));
    }

    private static String workText(Work w) {
        return normalizeText(String.join(" ", w.lines));
    }

    private static String joinTokens(List<Tok> t, int from, int toInclusive) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= toInclusive; i++) {
            if (i > from) sb.append(' ');
            sb.append(t.get(i).text);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- non-ucapan

    private static boolean isCensorContent(String content) {
        return content != null && content.matches("^\\s*_+\\s*$");
    }

    private static boolean isAnnotationContent(String content) {
        if (isCensorContent(content)) return false;
        if (content == null) return false;
        for (int i = 0; i < content.length(); i++) {
            if (Character.isLetter(content.charAt(i))) return true;
        }
        return false;
    }

    /**
     * Buang anotasi [..] dari satu teks. Kembalikan teks bersih; {@code removed[0]} = jumlah dibuang.
     * Kurung yang tak berpasangan dibiarkan.
     */
    private static String stripAnnotations(String text, int[] removed) {
        return stripAnnotations(text, removed, false);
    }

    private static String stripAnnotations(String text, int[] removed, boolean keepBareMarkers) {
        text = normalizeText(text);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            char ch = text.charAt(i);
            if (ch != '[') {
                out.append(ch);
                i++;
                continue;
            }
            int close = text.indexOf(']', i + 1);
            if (close < 0) {
                out.append(text.substring(i));
                break;
            }
            String content = text.substring(i + 1, close);
            if (isCensorContent(content) || !isAnnotationContent(content)) {
                out.append(text, i, close + 1);
            } else {
                removed[0]++;
            }
            i = close + 1;
        }
        String cleaned = normalizeText(out.toString());
        List<String> words = new ArrayList<>(Arrays.asList(cleaned.isEmpty() ? new String[0] : cleaned.split(" ")));
        while (!keepBareMarkers && !words.isEmpty() && words.get(words.size() - 1).equals(SPEAKER_MARKER)) {
            words.remove(words.size() - 1);
        }
        boolean allMarkers = !words.isEmpty();
        for (String w : words) {
            if (!w.equals(SPEAKER_MARKER)) {
                allMarkers = false;
                break;
            }
        }
        if (allMarkers && !keepBareMarkers) words.clear();
        return String.join(" ", words);
    }

    // ---------------------------------------------------------------- input kata

    /** Bersihkan token mentah, jadikan ">>" penanda pembicara, perkirakan waktu akhir tiap kata. */
    private static List<Token> prepareWordTokens(List<Token> in) {
        // 1) urutkan + buang duplikat murni (kata sama di waktu sama)
        List<Token> sorted = new ArrayList<>(in);
        java.util.Collections.sort(sorted, (a, b) -> Long.compare(a.start, b.start));
        List<Token> flat = new ArrayList<>();
        for (Token t : sorted) {
            if (!flat.isEmpty()) {
                Token p = flat.get(flat.size() - 1);
                if (p.start == t.start && p.text.equals(t.text)) continue;
            }
            flat.add(t);
        }
        // 2) bersihkan anotasi, pisahkan ">>" jadi penanda sendiri, sisipkan pemutus aliran bila ada anotasi
        List<Token> out = new ArrayList<>();
        for (Token t : flat) {
            int[] removed = new int[1];
            String cleaned = stripAnnotations(normalizeText(t.text), removed, true);
            cleaned = normalizeText(cleaned.replaceAll("[\u266a\u266b\u2669]", " "));
            if (!cleaned.isEmpty()) {
                String[] parts = cleaned.split(" ");
                for (int k = 0; k < parts.length; k++) {
                    out.add(new Token(parts[k], t.start, t.start, k == 0));
                }
            }
            if (removed[0] > 0) markBreak(out);
        }
        // 3) waktu akhir tiap kata: sampai kata berikutnya bila rapat, kalau tidak perkiraan ekor
        for (int i = 0; i < out.size(); i++) {
            Token t = out.get(i);
            if (t.text.equals(BREAK_TOKEN)) continue;
            int next = i + 1;
            while (next < out.size() && out.get(next).text.equals(BREAK_TOKEN)) next++;
            long nextStart = next < out.size() ? out.get(next).start : Long.MAX_VALUE;
            long gap = nextStart == Long.MAX_VALUE ? Long.MAX_VALUE : nextStart - t.start;
            long end = (gap > 0 && gap <= TERMINAL_HOLD_MAX_MS) ? nextStart : t.start + estimateTail(t.text);
            t.end = Math.max(t.start + 1, end);
        }
        return out;
    }

    private static final String BREAK_TOKEN = "\u0000BREAK";

    private static void markBreak(List<Token> out) {
        if (out.isEmpty()) return;
        if (out.get(out.size() - 1).text.equals(BREAK_TOKEN)) return;
        out.add(new Token(BREAK_TOKEN, out.get(out.size() - 1).start, out.get(out.size() - 1).start, false));
    }

    private static long estimateTail(String word) {
        long est = 150 + 80L * Math.max(1, word.length());
        return Math.max(TERMINAL_HOLD_MIN_MS, Math.min(TERMINAL_HOLD_MAX_MS, est));
    }

    private static List<Region> regionsFromWords(List<Token> toks) {
        List<Region> regions = new ArrayList<>();
        Region cur = new Region();
        boolean breakPending = false;
        Token prev = null;
        for (Token t : toks) {
            if (t.text.equals(BREAK_TOKEN)) {
                breakPending = true;
                continue;
            }
            if (prev != null && !cur.tokens.isEmpty()) {
                long gap = t.start - prev.end;
                boolean split = false;
                if (breakPending) {
                    split = true;
                } else if (gap > REGION_GAP_MS && !shouldBridgeWords(toks, prev, t, gap)) {
                    split = true;
                }
                if (split) {
                    if (breakPending) {
                        cur.nonSpeechAfter = true;
                    }
                    regions.add(cur);
                    Region next = new Region();
                    next.nonSpeechBefore = breakPending;
                    cur = next;
                }
            }
            breakPending = false;
            cur.tokens.add(new Tok(t.text, t.start, Math.max(t.start + 1, t.end), t.exact, true));
            prev = t;
        }
        if (!cur.tokens.isEmpty()) regions.add(cur);
        return regions;
    }

    /** Analog _should_bridge_region_gap untuk kata: jeda pendek di tengah kalimat tidak memutus region. */
    private static boolean shouldBridgeWords(List<Token> toks, Token previous, Token next, long gap) {
        if (gap > REGION_TAIL_BRIDGE_MAX_GAP_MS) return false;
        if (endsStrongly(previous.text)) return false;
        if (next.text.equals(SPEAKER_MARKER) || SOUND_EFFECT.matcher(next.text).find()) return false;
        if (endsMedium(previous.text)) return true;
        int idx = toks.indexOf(next);
        StringBuilder lead = new StringBuilder();
        int count = 0;
        for (int i = idx; i < toks.size() && count < REGION_TAIL_BRIDGE_MAX_WORDS; i++) {
            Token t = toks.get(i);
            if (t.text.equals(BREAK_TOKEN)) break;
            if (t.text.equals(SPEAKER_MARKER)) return false;
            if (lead.length() > 0) lead.append(' ');
            lead.append(t.text);
            count++;
            if (endsStrongly(t.text) || endsMedium(t.text)) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- input baris

    /** Buang teks bergulir (awalan baris ini = akhiran baris sebelumnya) dan tumpang tindih waktu. */
    private static List<SourceLine> declutterLines(List<SourceLine> in) {
        List<long[]> times = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (SourceLine l : in) {
            String t = normalizeText(l.text == null ? "" : l.text);
            if (t.isEmpty()) continue;
            long end = Math.max(l.end, l.start + 1);
            // buang awalan yang sama dengan akhiran baris sebelumnya
            if (!texts.isEmpty()) {
                String[] prevW = texts.get(texts.size() - 1).split(" ");
                String[] curW = t.split(" ");
                int max = Math.min(prevW.length, curW.length);
                int overlap = 0;
                for (int size = max; size > 0; size--) {
                    boolean same = true;
                    for (int k = 0; k < size; k++) {
                        if (!prevW[prevW.length - size + k].equals(curW[k])) {
                            same = false;
                            break;
                        }
                    }
                    if (same) {
                        overlap = size;
                        break;
                    }
                }
                if (overlap > 0) {
                    if (overlap >= curW.length) {
                        long[] p = times.get(times.size() - 1);
                        p[1] = Math.max(p[1], end);
                        continue;
                    }
                    t = String.join(" ", Arrays.copyOfRange(curW, overlap, curW.length));
                }
            }
            long start = l.start;
            if (!times.isEmpty()) {
                long[] p = times.get(times.size() - 1);
                if (p[1] >= start) p[1] = Math.max(p[0] + 1, start - 1);
            }
            if (end <= start) end = start + 1;
            times.add(new long[]{start, end});
            texts.add(t);
        }
        List<SourceLine> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            out.add(new SourceLine(times.get(i)[0], times.get(i)[1], texts.get(i)));
        }
        return out;
    }

    private static List<Region> regionsFromLines(List<SourceLine> lines) {
        // buang anotasi per baris; baris yang habis jadi pembatas keras
        List<SourceLine> kept = new ArrayList<>();
        List<boolean[]> flags = new ArrayList<>(); // {boundaryBefore, boundaryAfter}
        boolean pending = false;
        for (SourceLine l : lines) {
            int[] removed = new int[1];
            String cleaned = stripAnnotations(l.text, removed);
            if (cleaned.isEmpty()) {
                if (removed[0] > 0) {
                    if (!flags.isEmpty()) flags.get(flags.size() - 1)[1] = true;
                    pending = true;
                }
                continue;
            }
            kept.add(new SourceLine(l.start, l.end, cleaned));
            flags.add(new boolean[]{pending, false});
            pending = false;
        }

        List<Region> regions = new ArrayList<>();
        Region cur = new Region();
        SourceLine prev = null;
        for (int i = 0; i < kept.size(); i++) {
            SourceLine l = kept.get(i);
            boolean[] f = flags.get(i);
            if (prev != null && !cur.tokens.isEmpty()) {
                boolean prevAfter = flags.get(i - 1)[1];
                boolean split;
                if (f[0] || prevAfter) {
                    split = true;
                } else {
                    long gap = l.start - prev.end;
                    split = gap > REGION_GAP_MS && !shouldBridgeLines(prev, l, gap);
                }
                if (split) {
                    cur.nonSpeechAfter = prevAfter;
                    regions.add(cur);
                    cur = new Region();
                    cur.nonSpeechBefore = f[0];
                }
            }
            appendInterpolated(cur, l);
            prev = l;
        }
        if (!cur.tokens.isEmpty()) regions.add(cur);
        return regions;
    }

    private static boolean shouldBridgeLines(SourceLine previous, SourceLine next, long gap) {
        if (gap > REGION_TAIL_BRIDGE_MAX_GAP_MS) return false;
        String pt = normalizeText(previous.text);
        String nt = normalizeText(next.text);
        if (pt.isEmpty() || nt.isEmpty()) return false;
        if (endsStrongly(pt)) return false;
        String[] nw = nt.split(" ");
        if (nw[0].equals(SPEAKER_MARKER) || SOUND_EFFECT.matcher(nw[0]).find()) return false;
        if (endsMedium(pt)) return true;
        int limit = Math.min(REGION_TAIL_BRIDGE_MAX_WORDS, nw.length);
        for (int count = 1; count <= limit; count++) {
            String[] lead = Arrays.copyOfRange(nw, 0, count);
            for (String w : lead) if (w.equals(SPEAKER_MARKER)) return false;
            String leading = String.join(" ", lead);
            if (endsStrongly(leading) || endsMedium(leading)) return true;
        }
        return false;
    }

    /** Waktu kata diinterpolasi menurut panjang huruf (cara lama aslinya). */
    private static void appendInterpolated(Region region, SourceLine l) {
        String[] words = normalizeText(l.text).split(" ");
        if (words.length == 0 || (words.length == 1 && words[0].isEmpty())) return;
        long start = l.start;
        long end = Math.max(start + 1, l.end);
        long duration = end - start;
        int total = 0;
        for (String w : words) total += Math.max(1, w.length());
        total += Math.max(0, words.length - 1);
        int pos = 0;
        for (int i = 0; i < words.length; i++) {
            long ws = start + Math.round((double) duration * pos / total);
            pos += Math.max(1, words[i].length());
            long we = start + Math.round((double) duration * pos / total);
            region.tokens.add(new Tok(words[i], ws, Math.max(ws + 1, we), false, false));
            if (i < words.length - 1) pos++;
        }
    }

    // ---------------------------------------------------------------- pembungkus baris

    private static double lineBreakScore(String[] words, int split, int leftLimit, int rightLimit) {
        if (split <= 0 || split >= words.length) return Double.NEGATIVE_INFINITY;
        String left = String.join(" ", Arrays.copyOfRange(words, 0, split));
        String right = String.join(" ", Arrays.copyOfRange(words, split, words.length));
        if (left.length() > leftLimit || right.length() > rightLimit) return Double.NEGATIVE_INFINITY;

        String previous = words[split - 1];
        String nextWord = words[split];
        String previousPlain = plainWord(previous);
        String nextPlain = plainWord(nextWord);

        double score = -Math.abs(left.length() - right.length());
        if (endsStrongly(previous)) score += 50;
        else if (endsMedium(previous)) score += 18;

        if (CONJUNCTIONS.contains(nextPlain)) score += 16;
        else if (PREPOSITIONS.contains(nextPlain)) score += 8;

        if (DETERMINERS.contains(previousPlain)) score -= 70;
        if (SUBJECT_PRONOUNS.contains(previousPlain)) score -= 55;
        if (AUXILIARIES.contains(previousPlain)) score -= 60;
        if (PREPOSITIONS.contains(previousPlain) && !endsMedium(previous)) score -= 35;
        if (endsPossessive(previous)) score -= 80;

        return score + rgAdjustment(words, split, false, null);
    }

    private static List<String> wrapSingleSegment(String text, String prefix) {
        text = normalizeText(text);
        if (text.isEmpty()) return null;
        int firstLimit = SINGLE_LINE_MAX - prefix.length();
        if (firstLimit <= 0) return null;
        if (text.length() <= UNBREAK_SHORTER_THAN && prefix.length() + text.length() <= SINGLE_LINE_MAX) {
            return single(prefix + text);
        }
        if (prefix.length() + text.length() <= SINGLE_LINE_MAX) return single(prefix + text);

        String[] words = text.split(" ");
        List<String> best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int split = 1; split < words.length; split++) {
            double score = lineBreakScore(words, split, firstLimit, SINGLE_LINE_MAX);
            if (score > bestScore) {
                String left = String.join(" ", Arrays.copyOfRange(words, 0, split));
                String right = String.join(" ", Arrays.copyOfRange(words, split, words.length));
                if (prefix.length() + left.length() <= SINGLE_LINE_MAX && right.length() <= SINGLE_LINE_MAX) {
                    bestScore = score;
                    best = new ArrayList<>(Arrays.asList(prefix + left, right));
                }
            }
        }
        return best;
    }

    private static List<String> single(String s) {
        List<String> l = new ArrayList<>();
        l.add(s);
        return l;
    }

    /** Pisah di penanda >>; kembalikan pasangan (bertanda?, teks). */
    private static List<Object[]> splitSpeakerSegments(String text) {
        text = normalizeText(text);
        List<Object[]> segs = new ArrayList<>();
        if (text.isEmpty()) return segs;
        if (!text.contains(SPEAKER_MARKER)) {
            segs.add(new Object[]{false, text});
            return segs;
        }
        String[] pieces = text.split(Pattern.quote(SPEAKER_MARKER), -1);
        String lead = pieces[0].trim();
        if (!lead.isEmpty()) segs.add(new Object[]{false, lead});
        for (int i = 1; i < pieces.length; i++) {
            String p = pieces[i].trim();
            if (!p.isEmpty()) segs.add(new Object[]{true, p});
        }
        return segs;
    }

    private static List<String> wrapLinguistically(String text) {
        text = normalizeText(text);
        if (text.isEmpty()) return null;
        List<Object[]> segs = splitSpeakerSegments(text);
        if (segs.isEmpty()) return null;
        if (segs.size() == 1 && !(Boolean) segs.get(0)[0]) return wrapSingleSegment((String) segs.get(0)[1], "");
        if (segs.size() == 1) return wrapSingleSegment((String) segs.get(0)[1], SPEAKER_INTERNAL_PREFIX);
        if (segs.size() == 2) {
            List<String> lines = new ArrayList<>();
            for (Object[] s : segs) {
                String prefix = (Boolean) s[0] ? SPEAKER_INTERNAL_PREFIX : "";
                String rendered = prefix + s[1];
                if (rendered.length() > SINGLE_LINE_MAX) return null;
                lines.add(rendered);
            }
            return lines;
        }
        return null;
    }

    // ---------------------------------------------------------------- skor tata bahasa (RG1.2)

    private static String rgNormalize(String token) {
        return plainWord(token).replace('’', '\'').toLowerCase();
    }

    /** Teks asli di indeks i; untuk Tok atau String. */
    private static String textAt(Object seq, int i) {
        if (seq instanceof String[]) return ((String[]) seq)[i];
        @SuppressWarnings("unchecked") List<Tok> l = (List<Tok>) seq;
        return l.get(i).text;
    }

    private static int lenOf(Object seq) {
        if (seq instanceof String[]) return ((String[]) seq).length;
        @SuppressWarnings("unchecked") List<Tok> l = (List<Tok>) seq;
        return l.size();
    }

    private static String normAt(Object seq, int i, Map<Integer, String> cache) {
        String v = cache.get(i);
        if (v == null) {
            v = rgNormalize(textAt(seq, i));
            cache.put(i, v);
        }
        return v;
    }

    private static boolean crossesFixedPhrase(Object seq, int split, Map<Integer, String> cache) {
        int n = lenOf(seq);
        if (split <= 0 || split >= n) return false;
        for (Map.Entry<Integer, Set<String>> e : RG_NO_BREAK.entrySet()) {
            int size = e.getKey();
            int firstStart = Math.max(0, split - size + 1);
            int lastStart = Math.min(split - 1, n - size);
            for (int start = firstStart; start <= lastStart; start++) {
                StringBuilder sb = new StringBuilder();
                for (int i = start; i < start + size; i++) {
                    if (i > start) sb.append(' ');
                    sb.append(normAt(seq, i, cache));
                }
                if (e.getValue().contains(sb.toString())) return true;
            }
        }
        return false;
    }

    private static String[] formsOf(String normalized) {
        if (normalized.isEmpty()) return new String[0];
        String[] f = RG_CONTRACTIONS.get(normalized);
        return f != null ? f : new String[]{normalized};
    }

    private static boolean anyIn(String[] forms, Set<String> set) {
        for (String f : forms) if (set.contains(f)) return true;
        return false;
    }

    /** mode: false = baris, true = cue. */
    private static double rgAdjustment(Object seq, int split, boolean cueMode, Map<Integer, String> sharedCache) {
        int n = lenOf(seq);
        if (split <= 0 || split >= n) return 0.0;
        Map<Integer, String> cache = sharedCache != null ? sharedCache : new HashMap<Integer, String>();

        String previousRaw = textAt(seq, split - 1);
        String nextRaw = textAt(seq, split);
        if (previousRaw.equals(SPEAKER_MARKER) || nextRaw.equals(SPEAKER_MARKER)) return 0.0;

        String previous = normAt(seq, split - 1, cache);
        String nextWord = normAt(seq, split, cache);
        String[] previousForms = formsOf(previous);

        double phrase, abbrev, aux, subj, det, linker, inf, trans, clause;
        if (cueMode) {
            phrase = -190; abbrev = -260; aux = -58; subj = -48; det = -42;
            linker = -58; inf = -45; trans = 24; clause = 14;
        } else {
            phrase = -120; abbrev = -130; aux = -38; subj = -30; det = -28;
            linker = -40; inf = -30; trans = 15; clause = 9;
        }

        double score = 0.0;
        if (TITLE_ABBREVIATIONS.contains(previousRaw.toLowerCase().replace('’', '\''))) score += abbrev;
        if (crossesFixedPhrase(seq, split, cache)) score += phrase;
        if (anyIn(previousForms, RG_AUX)) score += aux;
        if (anyIn(previousForms, RG_SUBJECT)) score += subj;
        if (RG_EXTRA_DETERMINERS.contains(previous)) score += det;
        if (RG_PREDICATE_LINKERS.contains(previous)) score += linker;
        if (previous.equals("to")) score += inf;

        if (RG_TRANSITIONS.contains(nextWord)) {
            score += trans;
            if (endsStrongly(previousRaw)) score += trans;
            else if (endsMedium(previousRaw)) score += trans * 0.5;
        } else if (RG_CLAUSE_STARTERS.contains(nextWord)) {
            score += clause;
        }
        return score;
    }

    private static double cueBoundaryScore(List<Tok> tokens, int endIndex) {
        String token = tokens.get(endIndex).text;
        String tokenPlain = plainWord(token);
        String nextPlain = endIndex + 1 < tokens.size() ? plainWord(tokens.get(endIndex + 1).text) : "";

        double score = 0;
        if (endsStrongly(token)) score += 180;
        else if (endsMedium(token)) score += 55;

        if (CONJUNCTIONS.contains(nextPlain)) score += 14;
        else if (PREPOSITIONS.contains(nextPlain)) score += 7;

        if (DETERMINERS.contains(tokenPlain)) score -= 100;
        if (SUBJECT_PRONOUNS.contains(tokenPlain)) score -= 75;
        if (AUXILIARIES.contains(tokenPlain)) score -= 80;
        if (PREPOSITIONS.contains(tokenPlain) && !endsMedium(token)) score -= 55;
        if (endsPossessive(token)) score -= 110;

        return score + rgAdjustment(tokens, endIndex + 1, true, null);
    }

    private static double earlyCueMediumStartPenalty(List<Tok> tokens, int startIndex) {
        if (startIndex <= 0 || startIndex >= tokens.size()) return 0;
        String previousText = tokens.get(startIndex - 1).text;
        if (endsStrongly(previousText)) return 0;
        String first = tokens.get(startIndex).text;
        if (first.equals(SPEAKER_MARKER) || SOUND_EFFECT.matcher(first).find()) return 0;

        int seen = 0;
        for (int i = startIndex; i < tokens.size(); i++) {
            String t = tokens.get(i).text;
            if (t.equals(SPEAKER_MARKER) || SOUND_EFFECT.matcher(t).find()) return 0;
            seen += wordCount(t);
            if (seen > EARLY_CUE_PUNCTUATION_MAX_WORDS) break;
            if (endsStrongly(t)) return 0;
            if (endsMedium(t)) return EARLY_CUE_MEDIUM_START_PENALTY;
        }
        return 0;
    }

    // ---------------------------------------------------------------- cadence

    private static boolean cadenceBoundaryLocked(List<Tok> tokens, int endIndex) {
        if (endIndex < 0 || endIndex + 1 >= tokens.size()) return true;
        String prev = tokens.get(endIndex).text;
        String next = tokens.get(endIndex + 1).text;
        if (prev.equals(SPEAKER_MARKER) || next.equals(SPEAKER_MARKER)) return true;
        if (endsStrongly(prev) || endsMedium(prev)) return true;
        return earlyCueMediumStartPenalty(tokens, endIndex + 1) != 0;
    }

    private static boolean cadenceCandidateAcceptable(List<Tok> tokens, int endIndex) {
        if (endIndex < 0 || endIndex + 1 >= tokens.size()) return false;
        String prev = tokens.get(endIndex).text;
        String next = tokens.get(endIndex + 1).text;
        if (prev.equals(SPEAKER_MARKER) || next.equals(SPEAKER_MARKER)) return false;
        if (endsStrongly(prev) || endsMedium(prev)) return true;
        if (earlyCueMediumStartPenalty(tokens, endIndex + 1) != 0) return false;
        if (crossesFixedPhrase(tokens, endIndex + 1, new HashMap<Integer, String>())) return false;

        String pp = plainWord(prev);
        if (CONJUNCTIONS.contains(pp)) return false;
        if (DETERMINERS.contains(pp)) return false;
        if (SUBJECT_PRONOUNS.contains(pp)) return false;
        if (AUXILIARIES.contains(pp)) return false;
        if (PREPOSITIONS.contains(pp) && !endsMedium(prev)) return false;
        if (endsPossessive(prev)) return false;

        String prg = rgNormalize(prev);
        String[] forms = formsOf(prg);
        if (TITLE_ABBREVIATIONS.contains(prev.toLowerCase().replace('’', '\''))) return false;
        if (anyIn(forms, RG_AUX)) return false;
        if (anyIn(forms, RG_SUBJECT)) return false;
        if (RG_EXTRA_DETERMINERS.contains(prg)) return false;
        if (RG_PREDICATE_LINKERS.contains(prg)) return false;
        if (prg.equals("to")) return false;
        return true;
    }

    private static long exactOnsetInterval(List<Tok> tokens, int endIndex) {
        if (endIndex < 0 || endIndex + 1 >= tokens.size()) return -1;
        Tok p = tokens.get(endIndex);
        Tok f = tokens.get(endIndex + 1);
        if (!p.exact || !f.exact) return -1;
        long interval = f.start - p.start;
        return interval > 0 ? interval : -1;
    }

    private static int[] cadenceQualityFlags(List<Tok> tokens, int startIndex, int endIndex) {
        Cand c = candidateCost(tokens, startIndex, endIndex);
        if (c == null) return null;
        long start = tokens.get(startIndex).start;
        long end = tokens.get(endIndex).end;
        long duration = Math.max(1, end - start);
        return new int[]{
                duration < MIN_DURATION_MS ? 1 : 0,
                duration > MAX_DURATION_MS ? 1 : 0,
                cps(c.text, duration) > MAX_CPS ? 1 : 0,
                wpm(c.text, duration) > MAX_WPM ? 1 : 0,
                c.lines.size() > MAX_LINES ? 1 : 0,
                anyLineTooLong(c.lines) ? 1 : 0,
        };
    }

    private static boolean anyLineTooLong(List<String> lines) {
        for (String l : lines) if (l.length() > SINGLE_LINE_MAX) return true;
        return false;
    }

    private static boolean cadenceCanReach(List<Tok> tokens, int currentEnd, int candidateEnd) {
        if (candidateEnd == currentEnd) return true;
        int first = Math.min(currentEnd, candidateEnd) + 1;
        int last = Math.max(currentEnd, candidateEnd);
        for (int crossed = first; crossed < last; crossed++) {
            if (cadenceBoundaryLocked(tokens, crossed)) return false;
        }
        return true;
    }

    private static void refineByCadence(List<Tok> tokens, List<Span> spans) {
        if (spans.size() < 2) return;
        for (int b = 0; b < spans.size() - 1; b++) {
            Span left = spans.get(b);
            Span right = spans.get(b + 1);
            int currentEnd = left.endIndex;
            if (right.startIndex != currentEnd + 1) continue;
            if (cadenceBoundaryLocked(tokens, currentEnd)) continue;

            int leftStart = left.startIndex;
            int rightEnd = right.endIndex;
            int firstCand = Math.max(leftStart, currentEnd - CADENCE_LOOKAROUND_WORDS);
            int lastCand = Math.min(rightEnd - 1, currentEnd + CADENCE_LOOKAROUND_WORDS);

            int[] curL = cadenceQualityFlags(tokens, leftStart, currentEnd);
            int[] curR = cadenceQualityFlags(tokens, currentEnd + 1, rightEnd);
            if (curL == null || curR == null) continue;

            long longest = -1;
            int winners = 0;
            int bestEnd = -1;
            int evidence = 0;
            for (int cand = firstCand; cand <= lastCand; cand++) {
                if (!cadenceCanReach(tokens, currentEnd, cand)) continue;
                long interval = exactOnsetInterval(tokens, cand);
                if (interval < 0) continue;
                evidence++;
                if (interval > longest) {
                    longest = interval;
                    winners = 1;
                    bestEnd = cand;
                } else if (interval == longest) {
                    winners++;
                }
            }
            if (evidence < 2 || winners != 1) continue;
            if (bestEnd == currentEnd) continue;
            if (!cadenceCandidateAcceptable(tokens, bestEnd)) continue;

            int[] nl = cadenceQualityFlags(tokens, leftStart, bestEnd);
            int[] nr = cadenceQualityFlags(tokens, bestEnd + 1, rightEnd);
            if (nl == null || nr == null) continue;
            boolean worse = false;
            for (int k = 0; k < 6; k++) {
                if (nl[k] + nr[k] > curL[k] + curR[k]) {
                    worse = true;
                    break;
                }
            }
            if (worse) continue;

            Cand lc = candidateCost(tokens, leftStart, bestEnd);
            Cand rc = candidateCost(tokens, bestEnd + 1, rightEnd);
            if (lc == null || rc == null) continue;
            left.endIndex = bestEnd;
            left.lines = lc.lines;
            right.startIndex = bestEnd + 1;
            right.lines = rc.lines;
        }
    }

    // ---------------------------------------------------------------- DP

    private static Cand candidateCost(List<Tok> tokens, int startIndex, int endIndex) {
        if (tokens.get(endIndex).text.equals(SPEAKER_MARKER)) return null;
        if (startIndex > 0 && tokens.get(startIndex - 1).text.equals(SPEAKER_MARKER)) return null;

        String text = joinTokens(tokens, startIndex, endIndex);
        if (text.length() > MAX_CUE_CHARS) return null;

        List<String> lines = wrapLinguistically(text);
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) return null;

        long start = tokens.get(startIndex).start;
        long end = tokens.get(endIndex).end;
        long duration = Math.max(1, end - start);
        if (duration > MAX_DURATION_MS + 500) return null;

        double cps = cps(text, duration);
        double wpm = wpm(text, duration);
        int words = endIndex - startIndex + 1;

        double cost = 18.0;
        cost += earlyCueMediumStartPenalty(tokens, startIndex);

        if (duration < MIN_DURATION_MS) {
            double shortage = (MIN_DURATION_MS - duration) / 100.0;
            cost += 100 + shortage * shortage * 1.5;
        } else if (duration > MAX_DURATION_MS) {
            double excess = (duration - MAX_DURATION_MS) / 100.0;
            cost += 120 + excess * excess * 3.0;
        }

        if (cps > MAX_CPS) cost += 120 + Math.pow(cps - MAX_CPS, 2) * 10;
        else if (cps > OPTIMAL_CPS) cost += Math.pow(cps - OPTIMAL_CPS, 2);
        else cost += (OPTIMAL_CPS - cps) * 0.08;

        if (wpm > MAX_WPM) cost += 60 + Math.pow(wpm - MAX_WPM, 2) / 400.0;

        int internalEnds = 0;
        for (int i = startIndex; i < endIndex; i++) {
            if (endsStrongly(tokens.get(i).text)) internalEnds++;
        }
        cost += internalEnds * 95;

        if (endIndex < tokens.size() - 1) cost -= cueBoundaryScore(tokens, endIndex);
        else cost -= 100;

        if (words <= 2 && tokens.size() > 3) cost += 45;

        return new Cand(cost, lines, text);
    }

    private static Work workFromSpan(List<Tok> tokens, int s, int e, List<String> lines, boolean timed) {
        Work w = new Work();
        w.start = tokens.get(s).start;
        w.end = tokens.get(e).end;
        w.lines = lines;
        w.speechEnd = tokens.get(e).end;
        w.timed = timed;
        return w;
    }

    private static List<Work> fallbackSegment(List<Tok> tokens, boolean timed) {
        List<Work> result = new ArrayList<>();
        int index = 0;
        while (index < tokens.size()) {
            int best = -1;
            for (int e = index; e < tokens.size(); e++) {
                if (tokens.get(e).text.equals(SPEAKER_MARKER)) continue;
                String text = joinTokens(tokens, index, e);
                if (text.length() > MAX_CUE_CHARS + 8) break;
                if (wrapLinguistically(text) != null) best = e;
            }
            if (best < 0) {
                if (tokens.get(index).text.equals(SPEAKER_MARKER) && index + 1 < tokens.size()) best = index + 1;
                else best = index;
            }
            String text = joinTokens(tokens, index, best);
            List<String> lines = wrapLinguistically(text);
            if (lines == null) {
                if (text.startsWith(SPEAKER_MARKER)) {
                    lines = single(SPEAKER_INTERNAL_PREFIX + text.substring(SPEAKER_MARKER.length()).trim());
                } else {
                    lines = single(text);
                }
            }
            result.add(workFromSpan(tokens, index, best, lines, timed));
            index = best + 1;
        }
        return result;
    }

    private static List<Work> segmentRegion(Region region, boolean timed) {
        List<Tok> tokens = region.tokens;
        int count = tokens.size();
        if (count == 0) return new ArrayList<>();

        double[] bestCost = new double[count + 1];
        Arrays.fill(bestCost, Double.POSITIVE_INFINITY);
        int[] prevStart = new int[count + 1];
        List<List<String>> prevLines = new ArrayList<>();
        for (int i = 0; i <= count; i++) prevLines.add(null);
        Arrays.fill(prevStart, -1);
        bestCost[0] = 0.0;

        for (int s = 0; s < count; s++) {
            if (bestCost[s] == Double.POSITIVE_INFINITY) continue;
            int limit = Math.min(count, s + 40);
            for (int e = s; e < limit; e++) {
                Cand c = candidateCost(tokens, s, e);
                if (c == null) {
                    if (joinTokens(tokens, s, e).length() > MAX_CUE_CHARS) break;
                    continue;
                }
                double total = bestCost[s] + c.cost;
                if (total < bestCost[e + 1]) {
                    bestCost[e + 1] = total;
                    prevStart[e + 1] = s;
                    prevLines.set(e + 1, c.lines);
                }
            }
        }

        if (prevStart[count] < 0) return fallbackSegment(tokens, timed);

        List<Span> spans = new ArrayList<>();
        int cursor = count;
        while (cursor > 0) {
            Span sp = new Span();
            sp.startIndex = prevStart[cursor];
            sp.endIndex = cursor - 1;
            sp.lines = prevLines.get(cursor);
            spans.add(sp);
            cursor = sp.startIndex;
        }
        java.util.Collections.reverse(spans);
        refineByCadence(tokens, spans);

        List<Work> out = new ArrayList<>();
        for (Span sp : spans) out.add(workFromSpan(tokens, sp.startIndex, sp.endIndex, sp.lines, timed));
        return out;
    }

    // ---------------------------------------------------------------- perbaikan + waktu

    private static Work mergePair(Work left, Work right) {
        if (left.nonSpeechAfter || right.nonSpeechBefore || right.hardRegionBefore) return null;
        String text = normalizeText(workText(left) + " " + workText(right));
        List<String> lines = wrapLinguistically(text);
        if (lines == null) return null;
        long start = left.start;
        long end = right.end;
        if (end - start > MAX_DURATION_MS) return null;
        Work m = new Work();
        m.start = start;
        m.end = end;
        m.lines = lines;
        m.speechEnd = right.speechEnd;
        m.timed = right.timed;
        m.nonSpeechBefore = left.nonSpeechBefore;
        m.hardRegionBefore = left.hardRegionBefore;
        m.nonSpeechAfter = right.nonSpeechAfter;
        return m;
    }

    private static double mergeQuality(Work cue) {
        String text = workText(cue);
        long duration = Math.max(1, cue.end - cue.start);
        double penalty = 0.0;
        if (duration < MIN_DURATION_MS) penalty += (MIN_DURATION_MS - duration) / 10.0;
        double c = cps(text, duration);
        if (c > MAX_CPS) penalty += (c - MAX_CPS) * 10;
        if (wpm(text, duration) > MAX_WPM) penalty += 20;
        if (endsStrongly(text)) penalty -= 12;
        return penalty;
    }

    private static List<Work> repairShortOrFast(List<Work> in) {
        List<Work> cues = new ArrayList<>();
        for (Work w : in) cues.add(w.copy());
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 10000) {
            changed = false;
            for (int index = 0; index < cues.size(); index++) {
                Work cue = cues.get(index);
                String text = workText(cue);
                long duration = Math.max(1, cue.end - cue.start);
                boolean needs = duration < MIN_DURATION_MS || cps(text, duration) > MAX_CPS
                        || wpm(text, duration) > MAX_WPM;
                if (!needs) continue;

                Work mergedPrev = index > 0 ? mergePair(cues.get(index - 1), cue) : null;
                Work mergedNext = index + 1 < cues.size() ? mergePair(cue, cues.get(index + 1)) : null;
                if (mergedPrev == null && mergedNext == null) continue;

                boolean usePrev;
                if (mergedPrev != null && mergedNext != null) {
                    usePrev = mergeQuality(mergedPrev) <= mergeQuality(mergedNext);
                } else {
                    usePrev = mergedPrev != null;
                }
                if (usePrev) {
                    cues.set(index - 1, mergedPrev);
                    cues.remove(index);
                } else {
                    cues.set(index, mergedNext);
                    cues.remove(index + 1);
                }
                changed = true;
                break;
            }
        }
        return cues;
    }

    private static void normalizeTimings(List<Work> cues) {
        for (int index = 0; index < cues.size(); index++) {
            Work cue = cues.get(index);
            String text = workText(cue);
            long currentEnd = cue.end;
            long speechEnd = Math.max(cue.start + 1, Math.min(currentEnd, cue.speechEnd));
            Long hardEnd = index + 1 < cues.size() ? cues.get(index + 1).start - MIN_GAP_MS : null;

            long readableEnd = cue.start + minimumReadableDurationMs(text);
            long targetEnd;
            if (cue.timed) {
                long natural = Math.max(speechEnd + POST_SPEECH_HOLD_MS, readableEnd + READABILITY_PADDING_MS);
                long cap = Math.max(speechEnd, cue.start + MAX_DURATION_MS);
                targetEnd = Math.min(natural, cap);
            } else {
                long natural = Math.max(currentEnd, readableEnd + READABILITY_PADDING_MS);
                long cap = Math.max(currentEnd, cue.start + MAX_DURATION_MS);
                targetEnd = Math.min(natural, cap);
            }

            if (hardEnd != null) {
                targetEnd = Math.min(targetEnd, hardEnd);
                Work next = cues.get(index + 1);
                if (!cue.nonSpeechAfter && !next.nonSpeechBefore && !next.hardRegionBefore) {
                    long blank = next.start - targetEnd;
                    if (blank > 0 && blank < MAX_CHAIN_GAP_MS) targetEnd = hardEnd;
                }
            }
            targetEnd = Math.max(cue.start + 1, targetEnd);
            cue.end = targetEnd;
        }
    }

    private static void rewrapAll(List<Work> cues) {
        for (Work cue : cues) {
            String text = workText(cue);
            List<String> lines = wrapLinguistically(text);
            cue.lines = lines != null ? lines : single(text);
        }
    }
}
