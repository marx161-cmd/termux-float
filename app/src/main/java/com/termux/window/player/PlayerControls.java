package com.termux.window.player;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.termux.window.R;

/**
 * Player-screen controls, plain Material for now (user 2026-11-08: "wire in Google's Material stack", optics later).
 * Title + close on top, seek bar + transport row at the bottom, scrims only behind them; the middle stays
 * see-through. Video: tap toggles, auto-hide after 3 s while playing. Music: always shown.
 * Main thread only; reads mpv through PlayerService.
 */
final class PlayerControls {
    static final int TEAL = 0xFF66FFE8;
    private static final long HIDE_MS = 3000, TICK_MS = 1000;

    interface Host { void onClose(); void onPip(); void onBrowse(); }

    final FrameLayout root;
    private final View top, bottom;
    private final TextView title, time;
    private final SeekBar seek;
    private final ImageButton playPause, pip;
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean video, dragging, shown = true, running;
    private Boolean lastPaused;
    private final Runnable hide = () -> setShown(false);
    private final Runnable tick = new Runnable() { @Override public void run() { update(); if (running) h.postDelayed(this, TICK_MS); } };

    PlayerControls(Context c, Host host) {
        root = new FrameLayout(c);

        LinearLayout t = new LinearLayout(c);
        t.setOrientation(LinearLayout.HORIZONTAL);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setBackgroundResource(R.drawable.scrim_top);
        int pad = dp(c, 16);
        t.setPadding(pad, dp(c, 40), dp(c, 4), dp(c, 24));
        title = new TextView(c);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        t.addView(button(c, R.drawable.ic_folder_open, "Browse", 48, v -> host.onBrowse()));
        t.getChildAt(1).setId(R.id.ctl_browse);
        t.addView(button(c, R.drawable.ic_close, "Close", 48, v -> host.onClose()));
        t.getChildAt(2).setId(R.id.ctl_close);
        t.setId(R.id.ctl_top);
        top = t;
        root.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout b = new LinearLayout(c);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setBackgroundResource(R.drawable.scrim_bottom);
        b.setPadding(pad, dp(c, 48), pad, dp(c, 32));
        seek = new SeekBar(c);
        seek.setContentDescription("Seek");
        seek.setId(R.id.ctl_seek);
        seek.setMax(1000);
        seek.setProgressTintList(ColorStateList.valueOf(TEAL));
        seek.setThumbTintList(ColorStateList.valueOf(TEAL));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x66FFFFFF));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) showTime(p / 1000.0 * dur()); }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; h.removeCallbacks(hide); }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                PlayerService ps = PlayerService.get();
                if (ps != null) ps.seekAbsolute(s.getProgress() / 1000.0 * dur());
                poke();
            }
        });
        b.addView(seek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        time = new TextView(c);
        time.setTextColor(0xCCFFFFFF);
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        time.setPadding(dp(c, 16), 0, 0, dp(c, 8));
        b.addView(time);
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER);
        row.addView(button(c, R.drawable.ic_replay_10, "Back 10 seconds", 56, v -> seekBy(-10)));
        row.getChildAt(0).setId(R.id.ctl_back10);
        playPause = button(c, R.drawable.ic_pause, "Pause", 72, v -> {
            PlayerService ps = PlayerService.get();
            if (ps != null) ps.togglePause();
            h.postDelayed(PlayerControls.this::update, 150);
            poke();
        });
        playPause.setId(R.id.ctl_playpause);
        row.addView(playPause);
        row.addView(button(c, R.drawable.ic_forward_10, "Forward 10 seconds", 56, v -> seekBy(10)));
        row.getChildAt(2).setId(R.id.ctl_fwd10);
        pip = button(c, R.drawable.ic_pip, "Picture in picture", 56, v -> host.onPip());
        pip.setId(R.id.ctl_pip);
        row.addView(pip);
        b.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setId(R.id.ctl_bottom);
        bottom = b;
        root.addView(b, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    }

    /** Video (tap to toggle, auto-hide) or music (always shown, no PiP button). */
    void setVideo(boolean v) {
        video = v;
        pip.setVisibility(v ? View.VISIBLE : View.GONE);
        if (!v) setShown(true); else poke();
    }

    /** Tap on the screen (video): toggle. */
    void toggle() { if (!video) return; if (shown) setShown(false); else { setShown(true); poke(); } }

    void start() { if (!running) { running = true; h.post(tick); } poke(); }
    void stop() { running = false; h.removeCallbacks(tick); h.removeCallbacks(hide); }

    /** In PiP the system draws its own controls. */
    void setInPip(boolean inPip) { root.setVisibility(inPip ? View.GONE : View.VISIBLE); }

    private void setShown(boolean s) {
        shown = s;
        int v = s ? View.VISIBLE : View.GONE;
        top.setVisibility(v); bottom.setVisibility(v);
        h.removeCallbacks(hide);
    }

    /** Restart the auto-hide timer (video, playing). */
    private void poke() {
        h.removeCallbacks(hide);
        PlayerService ps = PlayerService.get();
        if (video && shown && ps != null && !ps.isPaused() && !dragging) h.postDelayed(hide, HIDE_MS);
    }

    private void seekBy(double s) {
        PlayerService ps = PlayerService.get();
        if (ps != null) ps.seekRelative(s);
        poke();
    }

    private double dur() { PlayerService ps = PlayerService.get(); return ps == null ? 0 : ps.duration(); }

    private void update() {
        PlayerService ps = PlayerService.get();
        if (ps == null) return;
        // only touch views that changed (each change is an accessibility event; constant churn keeps the UI
        // from ever being "idle" for uiautomator / accessibility services)
        String tt = ps.title();
        if (!tt.contentEquals(title.getText())) title.setText(tt);
        boolean paused = ps.isPaused();
        if (lastPaused == null || lastPaused != paused) {
            lastPaused = paused;
            playPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            playPause.setContentDescription(paused ? "Play" : "Pause");
        }
        double d = ps.duration(), p = ps.position();
        if (seek.isEnabled() != d > 0) seek.setEnabled(d > 0);
        if (!dragging) {
            int pr = d > 0 ? (int) Math.round(p / d * 1000) : 0;
            if (pr != seek.getProgress()) seek.setProgress(pr);
            showTime(p);
        }
        if (paused) h.removeCallbacks(hide);
        else if (video && shown && !h.hasCallbacks(hide) && !dragging) h.postDelayed(hide, HIDE_MS);
    }

    private void showTime(double p) {
        String t = fmt(p) + " / " + fmt(dur());
        if (!t.contentEquals(time.getText())) time.setText(t);
    }

    static String fmt(double s) {
        if (!(s > 0)) s = 0;
        long t = (long) s, hh = t / 3600, mm = t / 60 % 60, ss = t % 60;
        return hh > 0 ? String.format("%d:%02d:%02d", hh, mm, ss) : String.format("%d:%02d", mm, ss);
    }

    private static ImageButton button(Context c, int icon, String desc, int sizeDp, View.OnClickListener l) {
        ImageButton b = new ImageButton(c);
        b.setImageResource(icon);
        b.setContentDescription(desc);
        b.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        TypedArray a = c.obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackgroundBorderless});
        b.setBackground(a.getDrawable(0));
        a.recycle();
        b.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        int p = dp(c, sizeDp >= 72 ? 14 : 12);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return b;
    }

    private static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }
}
