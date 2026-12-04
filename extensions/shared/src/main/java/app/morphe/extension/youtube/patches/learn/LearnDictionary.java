package app.morphe.extension.youtube.patches.learn;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.shared.utils.ResourceType;
import app.morphe.extension.shared.utils.ResourceUtils;
import app.morphe.extension.shared.utils.Utils;

/**
 * Kamus offline KataKlik (port dari Dictionary.kt).
 * Format morphe_learn_dict.tsv (res/raw): kata, TAB, arti.
 */
public final class LearnDictionary {
    private static final HashMap<String, String> MAP = new HashMap<>(150_000);
    private static volatile boolean ready = false;
    private static volatile boolean loading = false;

    private LearnDictionary() {}

    public static boolean isReady() {
        return ready;
    }

    public static synchronized void loadAsync() {
        if (ready || loading) return;
        loading = true;
        Utils.runOnBackgroundThread(() -> {
            try (InputStream in = Utils.getContext().getResources().openRawResource(
                    ResourceUtils.getIdentifierOrThrow("morphe_learn_dict", ResourceType.RAW));
                 BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int i = line.indexOf('\t');
                    if (i > 0) MAP.put(line.substring(0, i), line.substring(i + 1));
                }
                ready = true;
            } catch (Exception ex) {
                Logger.printException(() -> "Kamus gagal dimuat", ex);
            } finally {
                loading = false;
            }
        });
    }

    /** @return arti, atau null kalau tidak ada. */
    public static String lookup(String word) {
        String key = word.toLowerCase().replace('\u2019', '\'').trim();
        String hit = MAP.get(key);
        if (hit != null) return hit;
        final int n = key.length();
        List<String> c = new ArrayList<>();
        if (key.endsWith("ies") && n > 4) c.add(key.substring(0, n - 3) + "y");
        if (key.endsWith("es") && n > 3) c.add(key.substring(0, n - 2));
        if (key.endsWith("s") && n > 2) c.add(key.substring(0, n - 1));
        if (key.endsWith("ied") && n > 4) c.add(key.substring(0, n - 3) + "y");
        if (key.endsWith("ed") && n > 3) {
            c.add(key.substring(0, n - 2));
            c.add(key.substring(0, n - 1));
        }
        if (key.endsWith("ing") && n > 4) {
            c.add(key.substring(0, n - 3));
            c.add(key.substring(0, n - 3) + "e");
            c.add(key.substring(0, n - 3) + key.charAt(n - 4));
        }
        for (String x : c) {
            hit = MAP.get(x);
            if (hit != null) return hit;
        }
        return null;
    }
}
