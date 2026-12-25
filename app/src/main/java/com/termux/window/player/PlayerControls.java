package com.termux.window.player;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.termux.window.R;
import com.termux.window.skin.CutPanel;

/**
 * Player controls = a pull-out SHELF at the upper-left screen edge (user 2026-11-12, replaces the top/bottom panels
 * that covered the video). Closed: only a small tab peeks from the left edge. Tap/swipe the tab (or tap the video) =
 * the shelf slides out: title, prev/play-pause/next, loop, shuffle, seek bar, time, volume, browser, PiP, close
 * (no neko: one unified neko lives in shaderfx since 2026-11-11). The stashed tab is invisible (thin edge strip that
 * takes the touch); the handle shows only while the shelf is out. Slides back after 3 s idle
 * (not on the music screen, not while the player shows a paused video).
 * PERMANENT and decoupled from the player: one shared instance in its OWN overlay window (TYPE_APPLICATION_OVERLAY),
 * put up by the always-running RemoteService (boot), so the tab is there before the player opens and stays after the
 * music is closed — the browser button starts something. The player screen only binds itself for PiP/close routing.
 * Overlay refused -> the shelf goes inside the player screen while it is up. Main thread only.
 * DESKTOP mode (user 2026-11-14): while comrade plays and the phone doesn't (nothing loaded, or paused while comrade
 * plays), the shelf shows comrade's song (RemoteService's card status) and its buttons/seek/volume drive comrade
 * through cybersyn-relay. Volume = the playing APP's own volume (phone mpv / the comrade player), never Android's
 * global media volume (that stays on the hardware keys).
 * LEVYRA tab (2026-12-25, 0.33.0): a small remote for the Levyra app's session (LevyraRemote); its volume slider is
 * the session's playback volume = the system media volume (the cast volume while Levyra casts); "make big" there =
 * open the Levyra app.
 */
final class PlayerControls {
    static final int TEAL = 0xFF66FFE8;
    private static final long HIDE_MS = 3000, TICK_MS = 1000, SLIDE_MS = 180;
    private static final int TOP_Y = 48, SHELF_W = 268, TAB_W = 24, TAB_H = 120;   // dp

    /** The player screen while it is resumed full-size. */
    interface Host { void onClose(); void onPip(); }

    private static PlayerControls shared;
    static PlayerControls get(Context any) {
        if (shared == null)
            shared = new PlayerControls(new android.view.ContextThemeWrapper(any.getApplicationContext(),
                    android.R.style.Theme_DeviceDefault));
        return shared;
    }

    private final WindowManager wm;
    private final LinearLayout win;                  // window content: [shelf][tab]
    private final LinearLayout shelf;
    private final TextView tab;
    private final TextView title, time;
    private final SeekBar seek;
    private final ImageButton playPause, pip, loop, shuffle;
    private final SeekBar volume;
    private boolean desk;                            // showing comrade's playback (see class doc)
    // SOURCE TABS (2026-11-15, user): Local / AMD switch what the shelf shows + drives; the extra full button opens
    // the selected one full screen (Browse / Comrade). AMD = comrade's song + the DESK VOLUME knob.
    // The third button (ring + play) = the LEVYRA tab (2026-12-25, 0.33.0): a remote for Levyra's playback (scope.md).
    private static final int T_LOCAL = 0, T_AMD = 1, T_LEVYRA = 2;
    private int sel = T_LOCAL;
    private final ImageButton[] srcTabs = new ImageButton[3];
    private final LevyraRemote levyra;
    private boolean lev;                             // showing Levyra's playback
    private final ImageButton close;
    // album cover as a teal hologram behind the shelf (user 2026-11-14)
    private final com.termux.window.skin.HoloCover holo;
    private String coverKey;
    private static final java.util.concurrent.ExecutorService COVER_IO = java.util.concurrent.Executors.newSingleThreadExecutor();
    private long volHoldUntil, volSentAt;            // after a drag: ignore stale comrade volume; send throttle
    private final Runnable volFlush = () -> sendDeskVolume(true);
    private int loopMode;                            // 0 off, 1 playlist, 2 this file (reset per player start)
    private boolean shuffled;
    private final com.termux.window.fx.PanelFx fx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private Object owner;                            // the player screen bound to us (null = none up)
    private FrameLayout fallbackParent;              // non-null = inside the player screen, not an overlay
    private boolean overlaid;
    private Host host;
    private boolean musicScreen;                     // shelf stays out on the music screen
    private boolean video, dragging, shown, running;
    private Boolean lastPaused;
    private final Runnable hide = () -> setShown(false);
    private final Runnable tick = new Runnable() { @Override public void run() { update(); if (running) h.postDelayed(this, TICK_MS); } };

    private PlayerControls(Context c) {
        wm = c.getSystemService(WindowManager.class);
        float density = c.getResources().getDisplayMetrics().density;

        win = new LinearLayout(c);
        win.setOrientation(LinearLayout.HORIZONTAL);
        win.setGravity(Gravity.TOP);

        // ---- shelf ----
        shelf = new LinearLayout(c);
        shelf.setOrientation(LinearLayout.VERTICAL);
        holo = new com.termux.window.skin.HoloCover(density);
        shelf.setBackground(new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{new CutPanel(density), holo}));
        shelf.setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8));
        shelf.setId(R.id.ctl_bottom);
        shelf.setVisibility(View.GONE);

        title = new TextView(c);
        title.setTypeface(com.termux.window.skin.Skin.font());
        title.setTextColor(CutPanel.RED);                  // red text over the teal hologram (user 2026-11-14)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setId(R.id.ctl_top);
        shelf.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout tr = new LinearLayout(c);                     // transport row
        tr.setGravity(Gravity.CENTER_VERTICAL);
        levyra = new LevyraRemote(c, () -> { if (lev) update(); });
        ImageButton prev = button(c, R.drawable.ic_skip_previous, "Previous", 44, v -> {
            if (lev) { levyra.prev(); h.postDelayed(PlayerControls.this::update, 300); }
            else if (desk) deskCmd("mpris.prev");
            else { PlayerService ps = PlayerService.get(); if (ps != null) ps.prev(); }
            poke();
        });
        prev.setId(R.id.ctl_back10);
        ImageButton next = button(c, R.drawable.ic_skip_next, "Next", 44, v -> {
            if (lev) { levyra.next(); h.postDelayed(PlayerControls.this::update, 300); }
            else if (desk) deskCmd("mpris.next");
            else { PlayerService ps = PlayerService.get(); if (ps != null) ps.next(); }
            poke();
        });
        next.setId(R.id.ctl_fwd10);
        loop = button(c, R.drawable.ic_repeat, "Loop off", 44, v -> {
            loopMode = (loopMode + 1) % 3;                        // off -> playlist -> this file -> off
            PlayerService ps = PlayerService.get(); if (ps != null) ps.setLoop(loopMode);
            showLoop(); poke();
        });
        shuffle = button(c, R.drawable.ic_shuffle, "Shuffle off", 44, v -> {
            shuffled = !shuffled;
            PlayerService ps = PlayerService.get(); if (ps != null) ps.setShuffle(shuffled);
            showShuffle(); poke();
        });
        playPause = button(c, R.drawable.ic_pause, "Pause", 44, v -> {
            com.termux.window.remote.RelayStatus.Snapshot cs = com.termux.window.remote.RemoteService.comradeNow();
            if (lev) levyraPlayPause(v.getContext());
            else if (desk && cs != null) deskCmd(cs.playing ? "mpris.pause" : "mpris.play");
            else { PlayerService ps = PlayerService.get(); if (ps != null) ps.togglePause(); }
            h.postDelayed(PlayerControls.this::update, 150);
            poke();
        });
        playPause.setId(R.id.ctl_playpause);
        tr.addView(prev); tr.addView(playPause); tr.addView(next);
        tr.addView(new View(c), new LinearLayout.LayoutParams(0, 1, 1));
        tr.addView(loop); tr.addView(shuffle);
        shelf.addView(tr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        showLoop(); showShuffle();
        ImageButton browse = button(c, R.drawable.ic_folder_open, "Local", 44, v -> selectTab(T_LOCAL));
        browse.setId(R.id.ctl_browse);
        row.addView(browse);
        // comrade mode (scope 2026-11-13): the desktop's queue + library
        ImageButton comrade = button(c, R.drawable.ic_comrade, "Comrade (AMD)", 44, v -> selectTab(T_AMD));
        comrade.setId(R.id.ctl_comrade);
        row.addView(comrade);
        // YouTube Music = the Levyra tab (owner 2026-12-25): remote here, "make big" opens the app
        ImageButton ytm = button(c, R.drawable.ic_ytm, "YouTube Music (Levyra)", 44, v -> selectTab(T_LEVYRA));
        row.addView(ytm);
        srcTabs[T_LOCAL] = browse; srcTabs[T_AMD] = comrade; srcTabs[T_LEVYRA] = ytm;
        // the selected tab, full screen
        ImageButton full = button(c, R.drawable.ic_open_in_full, "Open full screen", 44, v -> {
            if (sel == T_LEVYRA) { openLevyra(v.getContext()); return; }
            setShown(false);
            Class<?> a = sel == T_AMD ? ComradeActivity.class : BrowseActivity.class;
            v.getContext().startActivity(new android.content.Intent(v.getContext(), a)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        });
        row.addView(full);
        showTabs();
        // in the player: shrink into PiP; elsewhere (audio only / PiP): bring the player screen up
        // video up: native PiP (as before); video hidden (audio only): bring the video back
        pip = button(c, R.drawable.ic_pip, "Picture in picture", 44, v -> {
            PlayerService ps = PlayerService.get();
            setShown(false);
            if (ps != null && ps.videoUp()) ps.videoToPip(null);
            else service(v.getContext(), PlayerService.ACTION_SHOW);
        });
        pip.setId(R.id.ctl_pip);
        row.addView(pip);
        row.addView(new View(c), new LinearLayout.LayoutParams(0, 1, 1));
        // in the player: close the screen (audio continues, as before); elsewhere: stop playback (the tab stays)
        // video up: close the video (audio continues, as before); otherwise: stop playback (the tab stays)
        close = button(c, R.drawable.ic_close, "Close", 44, v -> {
            PlayerService ps = PlayerService.get();
            if (ps != null && ps.videoUp()) ps.stashVideo();
            else if (ps != null) service(v.getContext(), PlayerService.ACTION_STOP);
            h.postDelayed(this::update, 300);
        });
        close.setId(R.id.ctl_close);
        close.setImageTintList(ColorStateList.valueOf(CutPanel.RED));
        row.addView(close);

        seek = new SeekBar(c);
        seek.setContentDescription("Seek");
        seek.setId(R.id.ctl_seek);
        seek.setMax(1000);
        seek.setProgressTintList(ColorStateList.valueOf(TEAL));
        seek.setThumbTintList(ColorStateList.valueOf(CutPanel.RED));       // red playhead
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x5566FFE8));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) showTime(p / 1000.0 * dur()); }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; h.removeCallbacks(hide); }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                if (lev) { levyra.seekTo(Math.round(s.getProgress() / 1000.0 * dur() * 1000)); h.postDelayed(PlayerControls.this::update, 300); }
                else if (desk) deskCmd("mpris.position:" + Math.round(s.getProgress() / 1000.0 * dur()));
                else { PlayerService ps = PlayerService.get(); if (ps != null) ps.seekAbsolute(s.getProgress() / 1000.0 * dur()); }
                poke();
            }
        });
        shelf.addView(seek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        time = new TextView(c);
        time.setTypeface(com.termux.window.skin.Skin.font());
        time.setTextColor(0xCCFF0062);
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        time.setPadding(dp(c, 4), 0, 0, 0);
        shelf.addView(time);
        // volume = the playing app's own volume 0..100 (phone mpv or the comrade player), not the global one
        LinearLayout vr = new LinearLayout(c);
        vr.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView vi = new android.widget.ImageView(c);
        vi.setImageResource(R.drawable.ic_volume_up);
        vi.setImageTintList(ColorStateList.valueOf(TEAL));
        vr.addView(vi, new LinearLayout.LayoutParams(dp(c, 22), dp(c, 22)));
        volume = new SeekBar(c);
        volume.setContentDescription("Player volume");
        volume.setMax(100);
        volume.setProgressTintList(ColorStateList.valueOf(TEAL));
        volume.setThumbTintList(ColorStateList.valueOf(TEAL));
        volume.setProgressBackgroundTintList(ColorStateList.valueOf(0x5566FFE8));
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (!user) return;
                if (lev) { levyra.setVolume(p); volHoldUntil = android.os.SystemClock.elapsedRealtime() + 2000; }
                else if (desk) sendDeskVolume(false);
                else { PlayerService ps = PlayerService.get(); if (ps != null) ps.setVolume(p); }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; h.removeCallbacks(hide); }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                if (desk) sendDeskVolume(true);
                poke();
            }
        });
        vr.addView(volume, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        shelf.addView(vr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        shelf.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        win.addView(shelf, new LinearLayout.LayoutParams(dp(c, SHELF_W), ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- tab: always there while attached; tap = toggle, swipe right = open, left = close ----
        tab = new TextView(c);
        tab.setId(R.id.ctl_tab);
        tab.setContentDescription("Controls");
        tab.setText("›");
        tab.setGravity(Gravity.CENTER);
        tab.setTextColor(TEAL);
        tab.setTypeface(com.termux.window.skin.Skin.font());
        tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tab.setBackground(new CutPanel(density));
        tab.setAlpha(0f);                            // stashed = nothing visible, only the edge strip takes touches
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(dp(c, TAB_W), dp(c, TAB_H));
        tl.topMargin = dp(c, 8);
        win.addView(tab, tl);
        int slop = android.view.ViewConfiguration.get(c).getScaledTouchSlop();
        // swipe acts the moment the finger moves (not on lift): the invisible edge strip was hard to hit (2026-11-12)
        tab.setOnTouchListener(new View.OnTouchListener() {
            float x0; boolean acted;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN: x0 = e.getRawX(); acted = false; return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - x0;
                        if (!acted && dx > slop) { acted = true; open(); }
                        else if (!acted && dx < -slop) { acted = true; setShown(false); }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!acted) { if (shown) setShown(false); else open(); }
                        return true;
                }
                return true;
            }
        });

        fx = new com.termux.window.fx.PanelFx(shelf, "player-shelf");

    }

    private void open() { setShown(true); poke(); }
    void openFromEdge() { open(); }

    /** A relay action for comrade's player; the card status catches up within ~2 s. */
    private void deskCmd(String cmd) {
        com.termux.window.remote.RemoteService.comradeSend(cmd);
        h.postDelayed(this::update, 400);
    }

    /** Comrade player volume from the slider: at most every 150 ms while dragging (each one is a playerctl run on
     *  comrade), the final value always; then the slider ignores the older relay value for 4 s. */
    private void sendDeskVolume(boolean now) {
        h.removeCallbacks(volFlush);
        volHoldUntil = android.os.SystemClock.elapsedRealtime() + 4000;
        long t = android.os.SystemClock.elapsedRealtime();
        if (!now && t - volSentAt < 150) { h.postDelayed(volFlush, 150 - (t - volSentAt)); return; }
        volSentAt = t;
        // 2026-11-15: the DESK volume (the Oppo sender's capture level), not the player's -- EasyEffects' AutoGain undid
        // mpv volume changes; this one sits after EasyEffects and works with no player at all
        com.termux.window.remote.RemoteService.deskVolumeSet(volume.getProgress());
    }

    /** "Make big" on the Levyra tab: launch Levyra (its normal launcher intent); a toast when it is not installed. */
    private void openLevyra(Context c) {
        if (!LevyraRemote.installed(c)) { levyraMissing(c); return; }
        setShown(false);
        LevyraRemote.launch(c);
    }

    private static void levyraMissing(Context c) {
        android.widget.Toast.makeText(c, "Levyra is not installed", android.widget.Toast.LENGTH_SHORT).show();
    }

    /** Levyra tab play / pause. Two players (scope 2026-12-25): STARTING Levyra from here pauses Float's own mpv if it
     *  plays, so the two never play over each other from this button. Nothing else is touched (Float takes no focus). */
    private void levyraPlayPause(Context c) {
        if (!LevyraRemote.installed(c)) { levyraMissing(c); return; }
        if (!levyra.playing()) {
            PlayerService ps = PlayerService.get();
            if (ps != null && ps.hasFile() && !ps.isPaused()) ps.togglePause();
        }
        levyra.playPause();
        h.postDelayed(this::update, 400);
    }

    /** Pick the shelf's source tab (Local / AMD / Levyra). */
    private void selectTab(int t) {
        if (t == sel) { poke(); return; }
        sel = t;
        showTabs();
        update();
        poke();
    }

    private void showTabs() {
        for (int i = 0; i < srcTabs.length; i++) if (srcTabs[i] != null) srcTabs[i].setAlpha(i == sel ? 1f : 0.4f);
    }

    /** On slide-out: show what plays -- Float's mpv if it plays, else Levyra if it plays, else comrade if it plays,
     *  else the last tab. */
    private void autoTab() {
        PlayerService ps = PlayerService.get();
        boolean phone = ps != null && ps.hasFile() && !ps.isPaused();
        boolean lp = levyra.playing();
        com.termux.window.remote.RelayStatus.Snapshot cs = com.termux.window.remote.RemoteService.comradeNow();
        if (phone && (sel == T_AMD || (sel == T_LEVYRA && !lp))) sel = T_LOCAL;
        else if (!phone && lp) sel = T_LEVYRA;
        else if (!phone && cs != null && cs.playing) sel = T_AMD;
        showTabs();
    }

    /** Comrade's position now: the last status + the time since (while it plays). */
    private static double deskPos(com.termux.window.remote.RelayStatus.Snapshot cs) {
        long ms = cs.posMs;
        if (cs.playing) ms += android.os.SystemClock.elapsedRealtime() - com.termux.window.remote.RemoteService.comradeNowAt();
        if (cs.lengthMs > 0) ms = Math.min(ms, cs.lengthMs);
        return ms / 1000.0;
    }

    private void showLoop() {
        loop.setImageResource(loopMode == 2 ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
        loop.setAlpha(loopMode == 0 ? 0.4f : 1f);
        loop.setContentDescription(loopMode == 0 ? "Loop off" : loopMode == 1 ? "Loop playlist" : "Loop this file");
    }

    private void showShuffle() {
        shuffle.setAlpha(shuffled ? 1f : 0.4f);
        shuffle.setContentDescription(shuffled ? "Shuffle on" : "Shuffle off");
    }


    /** Glitch burst on the shelf (opened, scrub/zoom start). */
    void burst(long ms) { fx.trigger(ms); }

    /** Player screen shows a video (tap toggles, auto-hide) or music (shelf stays out). */
    void setVideo(boolean v) {
        video = v;
        musicScreen = owner != null && !v;
        if (musicScreen) setShown(true); else poke();
    }

    boolean isShown() { return shown; }

    private static void service(Context c, String action) {
        try { c.startService(new android.content.Intent(c, PlayerService.class).setAction(action)); }
        catch (RuntimeException e) { android.util.Log.w(PlayerService.TAG, "shelf -> " + action + ": " + e); }
    }

    /** Tap on the video: shelf out / back. */
    void toggle() { if (shown) setShown(false); else open(); }

    // the 1 Hz tick + beat glitch run only while the shelf is out (the tab alone costs nothing)
    private void start() { if (!running) { running = true; h.post(tick); fx.attach(); } }
    private void stop() { if (running) { running = false; h.removeCallbacks(tick); fx.detach(); } }

    /** Permanent: put the tab up as its own overlay window (RemoteService at boot; the player screen re-ensures). */
    static void up(Context any) { get(any).ensureOverlay(); }
    static void down() { if (shared != null) shared.removeOverlay(); }
    /** 0.24.0 (user): overlay windows of one type stack in the order they were added, so the video overlay, put up
     *  later, covered the tab. Called right after the video window is added: take the tab off and put it back = on top. */
    static void raise() { if (shared != null) shared.raiseOverlay(); }
    private WindowManager.LayoutParams overlayLp;
    private void raiseOverlay() {
        if (!overlaid || overlayLp == null) return;
        try { wm.removeViewImmediate(win); wm.addView(win, overlayLp); }
        catch (RuntimeException e) { overlaid = false; android.util.Log.w(PlayerService.TAG, "shelf raise failed: " + e); ensureOverlay(); }
    }

    private boolean ensureOverlay() {
        if (overlaid) return true;
        Context c = win.getContext();
        if (fallbackParent != null) { fallbackParent.removeView(win); fallbackParent = null; }
        try {
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                p.gravity = Gravity.TOP | Gravity.START;
                p.y = dp(c, TOP_Y);
                p.setTitle("FloatControls");
                wm.addView(win, p);
                overlayLp = p;
                overlaid = true;
                android.util.Log.i(PlayerService.TAG, "shelf tab up");
        } catch (RuntimeException e) {              // no overlay permission: only inside the player screen
            android.util.Log.w(PlayerService.TAG, "shelf overlay refused: " + e);
        }
        return overlaid;
    }

    private void removeOverlay() {
        if (!overlaid) return;
        setShown(false);
        try { wm.removeViewImmediate(win); } catch (RuntimeException ignored) {}
        overlaid = false;
    }

    /** Player screen resumed full-size: route PiP/close to it; overlay refused -> shelf goes inside {@code fallback}. */
    void bind(Object who, Host hst, FrameLayout fallback) {
        owner = who; host = hst;
        if (!ensureOverlay() && fallbackParent == null) {
            fallbackParent = fallback;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            lp.topMargin = dp(win.getContext(), TOP_Y);
            fallback.addView(win, lp);
        }
        poke();
    }

    /** Player screen paused (PiP, home, browser) or gone. The tab stays (overlay); only the routing goes. */
    void unbind(Object who) {
        if (owner != who) return;
        owner = null; host = null; musicScreen = false;
        if (fallbackParent != null) { setShown(false); fallbackParent.removeView(win); fallbackParent = null; }
        poke();
    }

    /** Slide the shelf out of / back into the left edge; the tab rides along on its right side. */
    private void setShown(boolean s) {
        h.removeCallbacks(hide);
        if (s == shown) return;
        shown = s;
        if (s) { levyra.start(); autoTab(); start(); update(); } else { stop(); levyra.stop(); }
        tab.setText("‹");
        tab.animate().alpha(s ? 1f : 0f).setDuration(SLIDE_MS).start();
        float w = shelf.getLayoutParams().width;
        shelf.animate().cancel();
        if (s) {
            shelf.setVisibility(View.VISIBLE);
            shelf.setTranslationX(-w);
            shelf.animate().translationX(0).setDuration(SLIDE_MS).withEndAction(() -> burst(220)).start();   // glitches in
        } else {
            shelf.animate().translationX(-w).setDuration(SLIDE_MS)
                    .withEndAction(() -> { if (!shown) shelf.setVisibility(View.GONE); }).start();
        }
    }

    /** Stays out on the music screen, while scrubbing, and while the player screen shows a paused video. */
    private boolean keepOut() {
        PlayerService ps = PlayerService.get();
        return musicScreen || dragging || (owner != null && ps != null && ps.isPaused());
    }

    /** Restart the 3 s auto-hide timer. */
    private void poke() {
        h.removeCallbacks(hide);
        if (shown && !keepOut()) h.postDelayed(hide, HIDE_MS);
    }

    private double dur() {
        if (lev) return levyra.durationMs() / 1000.0;
        if (desk) {
            com.termux.window.remote.RelayStatus.Snapshot cs = com.termux.window.remote.RemoteService.comradeNow();
            return cs == null ? 0 : cs.lengthMs / 1000.0;
        }
        PlayerService ps = PlayerService.get(); return ps == null ? 0 : ps.duration();
    }

    private void update() {
        PlayerService ps = PlayerService.get();
        boolean has = ps != null && ps.hasFile();
        com.termux.window.remote.RelayStatus.Snapshot cs = com.termux.window.remote.RemoteService.comradeNow();
        // desktop = the AMD tab (2026-11-15; before: auto when the phone had nothing / was paused while comrade played --
        // that choice is now autoTab() on slide-out)
        boolean dk = sel == T_AMD, lv = sel == T_LEVYRA;
        if (dk != desk || lv != lev) {
            desk = dk; lev = lv;
            int sideBtns = dk || lv ? View.GONE : View.VISIBLE;       // loop/shuffle are the phone player's
            loop.setVisibility(sideBtns); shuffle.setVisibility(sideBtns);
            close.setVisibility(lv ? View.GONE : View.VISIBLE);       // close = Float's mpv: not on the Levyra page
            volHoldUntil = 0; lastPaused = null;
        }
        updateCover(ps);
        if (lev) { updateLevyra(); return; }
        if (desk) { updateDesk(cs); return; }
        if (!dragging && has) {
            int vol = ps.volume();
            if (vol != volume.getProgress()) volume.setProgress(vol);
        }
        if (volume.isEnabled() != has) { volume.setEnabled(has); volume.setAlpha(has ? 1f : 0.35f); }
        if (playPause.isEnabled() != has) { playPause.setEnabled(has); playPause.setAlpha(has ? 1f : 0.35f); }
        boolean pipOk = has && ps.videoAspect() > 0;
        if ((pip.getVisibility() == View.VISIBLE) != pipOk) pip.setVisibility(pipOk ? View.VISIBLE : View.GONE);
        if (!has) {                                  // nothing loaded: the shelf is a launcher (browser button)
            if (!"Nothing playing".contentEquals(title.getText())) title.setText("Nothing playing");
            if (seek.isEnabled()) { seek.setEnabled(false); seek.setProgress(0); }
            if (time.length() > 0) time.setText("");
            return;
        }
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
        if (keepOut()) h.removeCallbacks(hide);
        else if (shown && !h.hasCallbacks(hide)) h.postDelayed(hide, HIDE_MS);
    }

    /** The cover for what the shelf shows: comrade = the card's art; phone = embedded art, else the folder's
     *  .cover.jpg. Loaded off the UI thread once per file; videos/streams normally have none. */
    private void updateCover(PlayerService ps) {
        if (lev) {
            android.graphics.Bitmap a = levyra.art();
            coverKey = "levyra";
            holo.setBitmap(a);
            return;
        }
        if (desk) {
            android.graphics.Bitmap a = com.termux.window.remote.RemoteService.comradeArt();
            coverKey = "comrade";
            holo.setBitmap(a);
            return;
        }
        String p = ps == null || !ps.hasFile() ? null : ps.path();
        if (p == null) { coverKey = null; holo.setBitmap(null); return; }
        if (p.equals(coverKey)) return;
        coverKey = p;
        holo.setBitmap(null);
        COVER_IO.execute(() -> {
            android.graphics.Bitmap b = localCover(p);
            h.post(() -> { if (p.equals(coverKey)) { holo.setBitmap(b); if (b != null && shown) burst(220); } });
        });
    }

    private static android.graphics.Bitmap localCover(String p) {
        if (!p.startsWith("/")) return null;               // fdclose://, smb://, http(s): no file to look at
        try {
            android.media.MediaMetadataRetriever m = new android.media.MediaMetadataRetriever();
            try {
                m.setDataSource(p);
                byte[] pic = m.getEmbeddedPicture();
                if (pic != null) return android.graphics.BitmapFactory.decodeByteArray(pic, 0, pic.length);
            } finally { m.release(); }
        } catch (Exception ignored) {}
        java.io.File c = new java.io.File(new java.io.File(p).getParentFile(), ".cover.jpg");
        return c.isFile() ? android.graphics.BitmapFactory.decodeFile(c.getPath()) : null;
    }

    private void updateDesk(com.termux.window.remote.RelayStatus.Snapshot cs) {
        if (pip.getVisibility() != View.GONE) pip.setVisibility(View.GONE);
        // the knob first: it works whether or not comrade plays anything
        int dv = com.termux.window.remote.RemoteService.deskVolume();
        boolean vOk = dv >= 0;
        if (volume.isEnabled() != vOk) { volume.setEnabled(vOk); volume.setAlpha(vOk ? 1f : 0.35f); }
        if (vOk && !dragging && android.os.SystemClock.elapsedRealtime() > volHoldUntil
                && dv != volume.getProgress()) volume.setProgress(Math.min(100, dv));
        if (cs == null) {                                        // comrade plays nothing: the knob still works
            if (playPause.isEnabled()) { playPause.setEnabled(false); playPause.setAlpha(0.35f); }
            if (!"comrade · nothing playing".contentEquals(title.getText())) title.setText("comrade · nothing playing");
            if (seek.isEnabled()) seek.setEnabled(false);
            if (!dragging && seek.getProgress() != 0) seek.setProgress(0);
            if (time.length() > 0) time.setText("");
            if (keepOut()) h.removeCallbacks(hide);
            else if (shown && !h.hasCallbacks(hide)) h.postDelayed(hide, HIDE_MS);
            return;
        }
        if (!playPause.isEnabled()) { playPause.setEnabled(true); playPause.setAlpha(1f); }
        String tt = cs.title == null ? "comrade" : cs.title;
        if (cs.artist != null && !cs.artist.isEmpty()) tt = tt + " · " + cs.artist;
        if (!tt.contentEquals(title.getText())) title.setText(tt);
        boolean paused = !cs.playing;
        if (lastPaused == null || lastPaused != paused) {
            lastPaused = paused;
            playPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            playPause.setContentDescription(paused ? "Play on comrade" : "Pause on comrade");
        }
        double d = cs.lengthMs / 1000.0, p = deskPos(cs);
        boolean sk = d > 0 && cs.canSeek;
        if (seek.isEnabled() != sk) seek.setEnabled(sk);
        if (!dragging) {
            int pr = d > 0 ? (int) Math.round(p / d * 1000) : 0;
            if (pr != seek.getProgress()) seek.setProgress(pr);
            showTime(p);
        }
        if (keepOut()) h.removeCallbacks(hide);
        else if (shown && !h.hasCallbacks(hide)) h.postDelayed(hide, HIDE_MS);
    }

    /** The Levyra tab: now-playing line, prev / play-pause / next, seek + time when the session has a position,
     *  the volume slider (works with no session too: system media volume). */
    private void updateLevyra() {
        if (pip.getVisibility() != View.GONE) pip.setVisibility(View.GONE);
        boolean vOk = !levyra.volumeFixed();
        if (volume.isEnabled() != vOk) { volume.setEnabled(vOk); volume.setAlpha(vOk ? 1f : 0.35f); }
        if (vOk && !dragging && android.os.SystemClock.elapsedRealtime() > volHoldUntil) {
            int v = levyra.volume();
            if (v != volume.getProgress()) volume.setProgress(Math.min(100, v));
        }
        if (!playPause.isEnabled()) { playPause.setEnabled(true); playPause.setAlpha(1f); }   // no session = wake + resume
        boolean paused = !levyra.playing();
        if (lastPaused == null || lastPaused != paused) {
            lastPaused = paused;
            playPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            playPause.setContentDescription(paused ? "Play in Levyra" : "Pause Levyra");
        }
        String tt = levyra.line();
        if (tt == null) tt = "Nothing playing";
        if (!tt.contentEquals(title.getText())) title.setText(tt);
        long d = levyra.durationMs(), p = levyra.positionMs();
        boolean sk = d > 0 && p >= 0 && levyra.canSeek();
        if (seek.isEnabled() != sk) seek.setEnabled(sk);
        if (!dragging) {
            int pr = d > 0 && p >= 0 ? (int) Math.round((double) p / d * 1000) : 0;
            if (pr != seek.getProgress()) seek.setProgress(pr);
            if (p >= 0 && d > 0) showTime(p / 1000.0);
            else if (time.length() > 0) time.setText("");
        }
        if (keepOut()) h.removeCallbacks(hide);
        else if (shown && !h.hasCallbacks(hide)) h.postDelayed(hide, HIDE_MS);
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
        int p = dp(c, 12);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return b;
    }

    private static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }
}
