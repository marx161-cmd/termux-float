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
        float density = c.getResources().getDisplayMetrics().density;
        t.setBackground(new com.termux.window.skin.CutPanel(density));
        int pad = dp(c, 16);
        t.setPadding(pad, dp(c, 4), dp(c, 4), dp(c, 4));
        title = new TextView(c);
        title.setTypeface(com.termux.window.skin.Skin.font());
        title.setTextColor(TEAL);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // play/pause top right = where the invisible tap zone is when the menu is hidden (user's gesture design)
        playPause = button(c, R.drawable.ic_pause, "Pause", 56, v -> {
            PlayerService ps = PlayerService.get();
            if (ps != null) ps.togglePause();
            h.postDelayed(PlayerControls.this::update, 150);
            poke();
        });
        playPause.setId(R.id.ctl_playpause);
        t.addView(playPause);
        t.setId(R.id.ctl_top);
        top = t;
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        tl.setMargins(dp(c, 12), dp(c, 48), dp(c, 12), 0);       // below the status bar
        root.addView(t, tl);

        LinearLayout b = new LinearLayout(c);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setBackground(new com.termux.window.skin.CutPanel(density));
        b.setPadding(pad, dp(c, 4), pad, dp(c, 8));
        seek = new SeekBar(c);
        seek.setContentDescription("Seek");
        seek.setId(R.id.ctl_seek);
        seek.setMax(1000);
        seek.setProgressTintList(ColorStateList.valueOf(TEAL));
        seek.setThumbTintList(ColorStateList.valueOf(com.termux.window.skin.CutPanel.RED));   // red playhead
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x5566FFE8));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) { showTime(p / 1000.0 * dur()); placeNeko(p, p >= lastNekoProgress ? com.termux.window.skin.NekoView.Mode.RUN_R : com.termux.window.skin.NekoView.Mode.RUN_L); }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; h.removeCallbacks(hide); }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                PlayerService ps = PlayerService.get();
                if (ps != null) ps.seekAbsolute(s.getProgress() / 1000.0 * dur());
                poke();
            }
        });
        // track: the neko walks above the seek bar at the playhead (Termux pet sheet)
        FrameLayout track = new FrameLayout(c);
        neko = new com.termux.window.skin.NekoView(c, "neko", 36);
        track.addView(neko, new FrameLayout.LayoutParams(dp(c, 36), dp(c, 36), Gravity.TOP | Gravity.START));
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        sl.topMargin = neko.available() ? dp(c, 30) : 0;
        track.addView(seek, sl);
        if (!neko.available()) neko.setVisibility(View.GONE);
        b.addView(track, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        time = new TextView(c);
        time.setTypeface(com.termux.window.skin.Skin.font());
        time.setTextColor(0xCC66FFE8);
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        time.setPadding(dp(c, 16), 0, 0, dp(c, 8));
        b.addView(time);
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton browse = button(c, R.drawable.ic_folder_open, "Browse", 52, v -> host.onBrowse());
        browse.setId(R.id.ctl_browse);
        row.addView(browse);
        pip = button(c, R.drawable.ic_pip, "Picture in picture", 52, v -> host.onPip());
        pip.setId(R.id.ctl_pip);
        row.addView(pip);
        View gap = new View(c);
        row.addView(gap, new LinearLayout.LayoutParams(0, 1, 1));
        ImageButton close = button(c, R.drawable.ic_close, "Close", 52, v -> host.onClose());
        close.setId(R.id.ctl_close);
        close.setImageTintList(ColorStateList.valueOf(com.termux.window.skin.CutPanel.RED));
        row.addView(close);
        b.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setId(R.id.ctl_bottom);
        bottom = b;
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        bl.setMargins(dp(c, 12), 0, dp(c, 12), dp(c, 28));
        root.addView(b, bl);
        topFx = new com.termux.window.fx.PanelFx(t, "player-top");
        bottomFx = new com.termux.window.fx.PanelFx(b, "player-bottom");
    }

    private final com.termux.window.skin.NekoView neko;
    private final com.termux.window.fx.PanelFx topFx, bottomFx;
    private int lastNekoProgress = -1;

    /** Neko over the playhead; mode by what the playhead does. */
    private void placeNeko(int progress, com.termux.window.skin.NekoView.Mode m) {
        if (neko.getVisibility() != View.VISIBLE) return;
        View track = (View) neko.getParent();
        float x = (track.getWidth() - neko.getWidth()) * (progress / 1000f);
        if (Math.abs(neko.getTranslationX() - x) > 1) neko.setTranslationX(x);
        neko.setMode(m);
        lastNekoProgress = progress;
    }

    /** Glitch burst on both panels (menu opened, scrub). */
    void burst(long ms) { topFx.trigger(ms); bottomFx.trigger(ms); }

    /** Video (tap to toggle, auto-hide) or music (always shown, no PiP button). */
    void setVideo(boolean v) {
        video = v;
        pip.setVisibility(v ? View.VISIBLE : View.GONE);
        if (!v) setShown(true); else poke();
    }

    boolean isShown() { return shown; }

    /** Tap on the screen (video): toggle. */
    void toggle() { if (!video) return; if (shown) setShown(false); else { setShown(true); poke(); } }

    void start() { if (!running) { running = true; h.post(tick); } topFx.attach(); bottomFx.attach(); poke(); }
    void stop() { running = false; h.removeCallbacks(tick); h.removeCallbacks(hide); topFx.detach(); bottomFx.detach(); }

    /** In PiP the system draws its own controls. */
    void setInPip(boolean inPip) { root.setVisibility(inPip ? View.GONE : View.VISIBLE); }

    private void setShown(boolean s) {
        if (s && !shown) h.post(() -> burst(220));               // the menu "glitches in"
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
            // asleep when paused; a few steps when the playhead moved; else sitting
            placeNeko(pr, paused ? com.termux.window.skin.NekoView.Mode.SLEEP
                    : pr != lastNekoProgress && lastNekoProgress >= 0 ? com.termux.window.skin.NekoView.Mode.RUN_R
                    : com.termux.window.skin.NekoView.Mode.SIT);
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
        b.setImageTintList(ColorStateList.valueOf(TEAL));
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
