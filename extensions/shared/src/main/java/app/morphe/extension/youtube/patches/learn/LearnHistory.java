package app.morphe.extension.youtube.patches.learn;

import android.content.ContentValues;
import android.content.Context;
import android.os.Build;
import android.provider.MediaStore;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import app.morphe.extension.shared.utils.Utils;

/** Riwayat kata yang diklik (port History.kt + Xlsx dari KataKlik v3). */
public final class LearnHistory {
    public static final class Entry {
        public final String word;
        public final String meaning;

        Entry(String word, String meaning) {
            this.word = word;
            this.meaning = meaning;
        }
    }

    private static final String PREFS = "morphe_learn_mode";
    private static final String KEY = "history";

    private LearnHistory() {}

    private static android.content.SharedPreferences p() {
        return Utils.getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static synchronized List<Entry> all() {
        List<Entry> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(p().getString(KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String w = o.optString("word"), m = o.optString("meaning");
                if (!w.isEmpty() && !m.isEmpty()) out.add(new Entry(w, m));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void persist(List<Entry> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : list) arr.put(new JSONObject().put("word", e.word).put("meaning", e.meaning));
        } catch (Exception ignored) {
        }
        p().edit().putString(KEY, arr.toString()).apply();
    }

    public static synchronized void add(String word, String meaning) {
        if (word == null || meaning == null || word.isEmpty() || meaning.isEmpty()) return;
        List<Entry> list = all();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equalsIgnoreCase(word)) {
                list.set(i, new Entry(word, meaning));
                persist(list);
                return;
            }
        }
        list.add(new Entry(word, meaning));
        persist(list);
    }

    public static synchronized void remove(String word) {
        List<Entry> list = all();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).word.equalsIgnoreCase(word)) list.remove(i);
        }
        persist(list);
    }

    public static synchronized void clear() {
        persist(new ArrayList<>());
    }

    /** Tulis riwayat ke Download/KataKlik_YouTube.xlsx. @return lokasi file untuk ditampilkan. */
    public static synchronized String exportXlsx(Context ctx) throws Exception {
        byte[] data = buildXlsx(all());
        final String name = "KataKlik_YouTube.xlsx";
        final String mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download");
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("Gagal membuat file di Download");
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new Exception("Gagal menulis file");
                os.write(data);
            }
            return "Download/" + name;
        }
        File dir = ctx.getExternalFilesDir(null);
        File f = new File(dir, name);
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
        return f.getAbsolutePath();
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static byte[] buildXlsx(List<Entry> rows) throws Exception {
        String head = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            int r = i + 1;
            Entry e = rows.get(i);
            sb.append("<row r=\"").append(r).append("\"><c r=\"A").append(r)
                    .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">").append(esc(e.word))
                    .append("</t></is></c><c r=\"B").append(r)
                    .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">").append(esc(e.meaning))
                    .append("</t></is></c></row>");
        }
        String[][] files = {
                {"[Content_Types].xml", head + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>"},
                {"_rels/.rels", head + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>"},
                {"xl/workbook.xml", head + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"KataKlik\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"},
                {"xl/_rels/workbook.xml.rels", head + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>"},
                {"xl/worksheets/sheet1.xml", head + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>" + sb + "</sheetData></worksheet>"},
        };
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            for (String[] f : files) {
                z.putNextEntry(new ZipEntry(f[0]));
                z.write(f[1].getBytes("UTF-8"));
                z.closeEntry();
            }
        }
        return bos.toByteArray();
    }
}
