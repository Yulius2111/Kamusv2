package app.morphe.extension.youtube.videoplayer;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.utils.Logger;
import app.morphe.extension.youtube.patches.learn.LearnMode;
import app.morphe.extension.youtube.patches.learn.LearnSettingsDialog;
import app.morphe.extension.youtube.shared.PlayerControlButton;
import app.morphe.extension.youtube.shared.RootView;

/** Tombol ":" mode belajar. ON = kotak biru, OFF = transparan. */
@SuppressWarnings("unused")
public class LearnModeButton {
    private static final int BLUE = Color.parseColor("#2979FF");

    @Nullable
    private static PlayerControlButton instance;

    /** Injection point. */
    public static void initializeButton(View controlsView) {
        try {
            instance = new PlayerControlButton(
                    controlsView,
                    "morphe_learn_mode_button",
                    false,
                    () -> !RootView.isAdProgressTextVisible(),
                    v -> {
                        LearnMode.toggle();
                        paint();
                    },
                    v -> {
                        LearnSettingsDialog.show();
                        return true;
                    }
            );
            instance.setIcon("morphe_learn_mode");
            paint();
            LearnMode.setStateListener(LearnModeButton::paint);
            LearnMode.onPlayerReady();
        } catch (Exception ex) {
            Logger.printException(() -> "LearnModeButton initialize failure", ex);
        }
    }

    private static void paint() {
        PlayerControlButton b = instance;
        if (b == null) return;
        ImageView v = b.imageView();
        if (v == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(v.getResources().getDisplayMetrics().density * 6);
        bg.setColor(LearnMode.isEnabled() ? BLUE : Color.TRANSPARENT);
        v.setBackground(bg);
    }

    /** Injection point. */
    public static void setVisibilityNegatedImmediate() {
        if (instance != null) instance.setVisibilityNegatedImmediate();
    }

    /** Injection point. */
    public static void setVisibilityImmediate(boolean visible) {
        LearnMode.onControlsVisibility(visible);
        if (instance != null) instance.setVisibilityImmediate(visible);
    }

    /** Injection point. */
    public static void setVisibility(boolean visible, boolean animated) {
        LearnMode.onControlsVisibility(visible);
        if (instance != null) instance.setVisibility(visible, animated);
    }
}
