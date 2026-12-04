package app.morphe.extension.youtube.patches.learn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class CleanAutoSubsTest {
    private static List<CleanAutoSubs.Token> words(String text, long startMs, long stepMs) {
        List<CleanAutoSubs.Token> out = new ArrayList<>();
        long t = startMs;
        for (String w : text.split(" ")) {
            out.add(new CleanAutoSubs.Token(w, t, t, true));
            t += stepMs;
        }
        return out;
    }

    private static void assertSane(List<CleanAutoSubs.Cue> cues) {
        for (int i = 0; i < cues.size(); i++) {
            CleanAutoSubs.Cue c = cues.get(i);
            assertTrue("durasi harus positif", c.end > c.start);
            assertFalse("teks tidak boleh kosong", c.text().isEmpty());
            for (String line : c.lines) assertTrue(line.length() <= 44); // 42 + awalan "- "
            if (i + 1 < cues.size()) assertTrue("tidak boleh tumpang tindih", c.end < cues.get(i + 1).start);
        }
    }

    @Test
    public void wordInputIsSegmentedAndNeverOverlaps() {
        String text = "so how does he do it well I do have a physics background that's helpful as a foundation, "
                + "and then I read a lot of books. Then talk to a lot of smart people yourself taught";
        List<CleanAutoSubs.Cue> cues = CleanAutoSubs.fromWords(words(text, 1000, 330));
        assertTrue(cues.size() >= 3);
        assertSane(cues);
    }

    @Test
    public void musicAnnotationIsRemoved() {
        List<CleanAutoSubs.Token> in = words("[Music] hello there my friend", 0, 400);
        List<CleanAutoSubs.Cue> cues = CleanAutoSubs.fromWords(in);
        StringBuilder all = new StringBuilder();
        for (CleanAutoSubs.Cue c : cues) all.append(c.text()).append(' ');
        assertFalse(all.toString().contains("Music"));
        assertTrue(all.toString().contains("hello"));
    }

    @Test
    public void rollingLinesAreDeduplicated() {
        List<CleanAutoSubs.SourceLine> in = new ArrayList<>();
        in.add(new CleanAutoSubs.SourceLine(0, 2000, "we are going to learn"));
        in.add(new CleanAutoSubs.SourceLine(2000, 4000, "going to learn how rockets work"));
        in.add(new CleanAutoSubs.SourceLine(4000, 6000, "how rockets work in practice"));
        List<CleanAutoSubs.Cue> cues = CleanAutoSubs.fromLines(in);
        StringBuilder all = new StringBuilder();
        for (CleanAutoSubs.Cue c : cues) all.append(c.text()).append(' ');
        String joined = all.toString().trim();
        assertEquals("we are going to learn how rockets work in practice", joined);
        assertSane(cues);
    }
}
