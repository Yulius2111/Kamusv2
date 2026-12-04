package app.morphe.extension.youtube.patches.learn;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.shared.utils.Utils;

/** Dialog pengaturan mode belajar: tampilan subtitle, riwayat kata, export Excel. */
public final class LearnSettingsDialog {
    private static final int PANEL = Color.parseColor("#F2202530");
    private static final int ACCENT = Color.parseColor("#4DB88A");

    private LearnSettingsDialog() {}

    private interface IntChange {
        void on(int value);
    }

    private interface Fmt {
        String of(int value);
    }

    /** Dibuka dengan menahan tombol ":". */
    public static void show() {
        final Activity a = Utils.getActivity();
        if (a == null) return;
        try {
            final Dialog d = newDialog(a, false);
            LinearLayout root = column(a);
            root.addView(title(a, "Pengaturan Mode Belajar"));

            addSlider(root, a, "Ukuran font", LearnSettings.FONT_MIN, LearnSettings.FONT_MAX,
                    LearnSettings.fontSp(), v -> v + " sp", v -> {
                        LearnSettings.setFontSp(v);
                        LearnMode.applyStyle();
                    });
            addSlider(root, a, "Latar subtitle (hitam)", LearnSettings.BG_MIN, LearnSettings.BG_MAX,
                    LearnSettings.bgPercent(), v -> v + "%", v -> {
                        LearnSettings.setBgPercent(v);
                        LearnMode.applyStyle();
                    });
            addSlider(root, a, "Garis tepi kata (outline)", LearnSettings.OUTLINE_MIN, LearnSettings.OUTLINE_MAX,
                    LearnSettings.outlineHalfDp(), v -> v == 0 ? "mati" : (v / 2f) + " dp", v -> {
                        LearnSettings.setOutlineHalfDp(v);
                        LearnMode.applyStyle();
                    });
            addSlider(root, a, "Bayangan (shadow)", LearnSettings.SHADOW_MIN, LearnSettings.SHADOW_MAX,
                    LearnSettings.shadow(), v -> v == 0 ? "mati" : String.valueOf(v), v -> {
                        LearnSettings.setShadow(v);
                        LearnMode.applyStyle();
                    });

            addSlider(root, a, "Posisi subtitle (tinggi dari bawah)", LearnSettings.POS_MIN, LearnSettings.POS_MAX,
                    LearnSettings.bottomDp(), v -> v + " dp", v -> {
                        LearnSettings.setBottomDp(v);
                        LearnMode.applyStyle();
                    });
            addSlider(root, a, "Tap to seek (tombol \u00AB \u00BB)", LearnSettings.SEEK_MIN, LearnSettings.SEEK_MAX,
                    LearnSettings.seekHalfSec(), v -> String.valueOf(v / 2f).replace('.', ',') + " dtk", v -> {
                        LearnSettings.setSeekHalfSec(v);
                        LearnMode.applyStyle();
                    });
            addSlider(root, a, "Panjang subtitle (kecil = pendek, besar = kalimat utuh)",
                    LearnSettings.MAXCHARS_MIN, LearnSettings.MAXCHARS_MAX,
                    LearnSettings.maxChars(), v -> v + " huruf", v -> {
                        LearnSettings.setMaxChars(v);
                        LearnMode.rebuildCues();
                    });
            addSlider(root, a, "Kalimat per tampilan (1 = satu kalimat, 2-3 = gabung)",
                    LearnSettings.SENT_MIN, LearnSettings.SENT_MAX,
                    LearnSettings.sentenceCount(), v -> v + " kalimat", v -> {
                        LearnSettings.setSentenceCount(v);
                        LearnMode.rebuildCues();
                    });
            addSlider(root, a, "Tahan subtitle setelah kalimat selesai", LearnSettings.HOLD_MIN, LearnSettings.HOLD_MAX,
                    LearnSettings.holdUnits(), v -> String.valueOf(v / 10f).replace('.', ',') + " dtk", v -> {
                        LearnSettings.setHoldUnits(v);
                        LearnMode.rebuildCues();
                    });

            final Button[] midBtn = new Button[1];
            midBtn[0] = button(a, middleLabel(), v -> {
                LearnSettings.setCaptionMiddle(!LearnSettings.captionMiddle());
                midBtn[0].setText(middleLabel());
                LearnMode.applyStyle();
            });
            root.addView(midBtn[0]);

            // ---- Layer 2: auto-sub lewat YouTube asli di latar belakang
            root.addView(title(a, "Layer 2 (auto-sub)"));
            final TextView statusView = text(a, LearnScrape.status, 14);
            statusView.setPadding(0, dp(a, 4), 0, dp(a, 8));
            root.addView(statusView);
            final Runnable[] refresher = new Runnable[1];
            refresher[0] = () -> {
                statusView.setText(LearnScrape.status);
                statusView.postDelayed(refresher[0], 600);
            };
            statusView.postDelayed(refresher[0], 600);

            final Button[] scrapeBtn = new Button[1];
            scrapeBtn[0] = button(a, scrapeLabel(), v -> {
                LearnSettings.setScrapeEnabled(!LearnSettings.scrapeEnabled());
                scrapeBtn[0].setText(scrapeLabel());
            });
            root.addView(scrapeBtn[0]);
            final Button[] modeBtn = new Button[1];
            modeBtn[0] = button(a, layer2ModeLabel(), v -> {
                LearnSettings.setLayer2Mode(LearnSettings.layer2Mode() == LearnSettings.L2_ENGINE
                        ? LearnSettings.L2_NORMAL : LearnSettings.L2_ENGINE);
                modeBtn[0].setText(layer2ModeLabel());
                LearnMode.rebuildCues();
            });
            root.addView(modeBtn[0]);
            final Button[] holdBtn = new Button[1];
            holdBtn[0] = button(a, layer2HoldLabel(), v -> {
                LearnSettings.setLayer2HoldUntilNext(!LearnSettings.layer2HoldUntilNext());
                holdBtn[0].setText(layer2HoldLabel());
                LearnMode.rebuildCues();
            });
            root.addView(holdBtn[0]);
            root.addView(button(a, "Scrape ulang (video ini)", v -> {
                if (!LearnSettings.scrapeEnabled()) {
                    Toast.makeText(a, "Layer 2 masih OFF. Nyalakan dulu.", Toast.LENGTH_SHORT).show();
                    return;
                }
                LearnMode.scrapeNow();
            }));
            final Button[] showBtn = new Button[1];
            showBtn[0] = button(a, showWindowLabel(), v -> {
                LearnSettings.setScrapeShowWindow(!LearnSettings.scrapeShowWindow());
                showBtn[0].setText(showWindowLabel());
            });
            root.addView(showBtn[0]);

            root.addView(button(a, "Refresh subtitle", v -> {
                LearnMode.refreshCaptions();
                d.dismiss();
            }));
            root.addView(button(a, "Riwayat kata", v -> showHistory()));
            root.addView(button(a, "Export Excel", v -> export(a)));
            root.addView(button(a, "Kembalikan tampilan standar", v -> {
                LearnSettings.resetStyle();
                d.dismiss();
                LearnMode.applyStyle();
                LearnMode.rebuildCues();
                show();
            }));
            root.addView(button(a, "Tutup", v -> d.dismiss()));

            ScrollView sv = new ScrollView(a);
            sv.addView(root);
            d.setContentView(sv);
            d.setOnDismissListener(x -> {
                statusView.removeCallbacks(refresher[0]);
                LearnMode.setSettingsOpen(false);
            });
            LearnMode.setSettingsOpen(true);
            d.show();
            sizeWindow(a, d, 0.42f);
        } catch (Exception ex) {
            Logger.printException(() -> "Dialog pengaturan gagal", ex);
        }
    }

    // ------------------------------------------------------------ riwayat

    private static void showHistory() {
        final Activity a = Utils.getActivity();
        if (a == null) return;
        final Dialog d = newDialog(a, true);
        final LinearLayout root = column(a);
        ScrollView sv = new ScrollView(a);
        sv.addView(root);
        d.setContentView(sv);
        fillHistory(d, root, a);
        d.show();
        sizeWindow(a, d, 0.55f);
    }

    private static void fillHistory(final Dialog d, final LinearLayout root, final Activity a) {
        root.removeAllViews();
        final List<LearnHistory.Entry> items = LearnHistory.all();
        root.addView(title(a, "Riwayat kata (" + items.size() + ")"));
        if (items.isEmpty()) {
            TextView t = text(a, "Belum ada kata. Ketuk kata di subtitle saat mode belajar ON.", 15);
            t.setPadding(0, dp(a, 8), 0, dp(a, 8));
            root.addView(t);
        }
        for (final LearnHistory.Entry e : items) {
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(a, 4), 0, dp(a, 4));

            TextView t = text(a, e.word + "  \u2192  " + e.meaning, 16);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView del = text(a, "\u2715", 18);
            del.setPadding(dp(a, 14), dp(a, 6), dp(a, 14), dp(a, 6));
            del.setOnClickListener(v -> {
                LearnHistory.remove(e.word);
                fillHistory(d, root, a);
            });
            row.addView(del);
            root.addView(row);
        }
        root.addView(button(a, "Export Excel", v -> export(a)));
        root.addView(button(a, "Hapus semua", v -> {
            if (LearnHistory.all().isEmpty()) return;
            new AlertDialog.Builder(a)
                    .setMessage("Hapus semua kata di riwayat?")
                    .setPositiveButton("Hapus", (dlg, w) -> {
                        LearnHistory.clear();
                        fillHistory(d, root, a);
                    })
                    .setNegativeButton("Batal", null)
                    .show();
        }));
        root.addView(button(a, "Tutup", v -> d.dismiss()));
    }

    private static void export(Activity a) {
        try {
            if (LearnHistory.all().isEmpty()) {
                Toast.makeText(a, "Riwayat masih kosong.", Toast.LENGTH_SHORT).show();
                return;
            }
            String where = LearnHistory.exportXlsx(a);
            Toast.makeText(a, "Tersimpan: " + where, Toast.LENGTH_LONG).show();
        } catch (Exception ex) {
            Logger.printException(() -> "Export gagal", ex);
            Toast.makeText(a, "Export gagal: " + ex.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static String middleLabel() {
        return "Posisi subtitle: " + (LearnSettings.captionMiddle() ? "TENGAH" : "BAWAH");
    }

    private static String scrapeLabel() {
        return "Layer 2 (auto-sub latar belakang): " + (LearnSettings.scrapeEnabled() ? "ON" : "OFF");
    }

    private static String layer2ModeLabel() {
        return LearnSettings.layer2Mode() == LearnSettings.L2_ENGINE
                ? "Mode Layer 2: ENGINE (disaring Clean-Auto-Subs)"
                : "Mode Layer 2: NORMAL (tap biasa, tanpa mesin)";
    }

    private static String layer2HoldLabel() {
        return "Tahan subtitle sampai teks berikutnya (Layer 2): "
                + (LearnSettings.layer2HoldUntilNext() ? "ON" : "OFF");
    }

    private static String showWindowLabel() {
        return "Tampilkan jendela Layer 2: " + (LearnSettings.scrapeShowWindow() ? "ON" : "OFF")
                + " (berlaku scrape berikutnya)";
    }

    // ------------------------------------------------------------ pembantu UI

    private static Dialog newDialog(Activity a, boolean dim) {
        Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(PANEL);
            bg.setCornerRadius(dp(a, 16));
            w.setBackgroundDrawable(bg);
            if (!dim) w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        return d;
    }

    private static void sizeWindow(Activity a, Dialog d, float widthFraction) {
        Window w = d.getWindow();
        if (w == null) return;
        int sw = a.getResources().getDisplayMetrics().widthPixels;
        int sh = a.getResources().getDisplayMetrics().heightPixels;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.copyFrom(w.getAttributes());
        lp.width = Math.round(sw * widthFraction);
        lp.height = Math.round(sh * 0.92f);
        lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        w.setAttributes(lp);
    }

    private static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 14));
        return l;
    }

    private static TextView text(Context c, String s, int sp) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private static TextView title(Context c, String s) {
        TextView t = text(c, s, 18);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, 0, 0, dp(c, 8));
        return t;
    }

    private static Button button(Context c, String label, View.OnClickListener l) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#3B4658"));
        bg.setCornerRadius(dp(c, 10));
        b.setBackground(bg);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 44));
        lp.topMargin = dp(c, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private static void addSlider(LinearLayout parent, Context c, String label, final int min, final int max,
                                  int value, final Fmt fmt, final IntChange change) {
        final TextView head = text(c, label + ": " + fmt.of(value), 15);
        head.setPadding(0, dp(c, 10), 0, 0);
        parent.addView(head);
        SeekBar sb = new SeekBar(c);
        sb.setMax(max - min);
        sb.setProgress(value - min);
        sb.getProgressDrawable().setTint(ACCENT);
        sb.getThumb().setTint(ACCENT);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                int v = progress + min;
                head.setText(label + ": " + fmt.of(v));
                if (fromUser) change.on(v);
            }

            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        parent.addView(sb);
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }
}
