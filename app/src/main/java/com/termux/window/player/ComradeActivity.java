package com.termux.window.player;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.termux.window.R;
import com.termux.window.remote.MusicData;
import com.termux.window.remote.MusicLink;

import java.util.ArrayList;
import java.util.List;

/**
 * Comrade mode (scope 2026-11-13): the DESKTOP's music queue and library, looking like the phone's own player.
 * Queue tab = comrade's mpv playlist (shuffled order): tap = play it, hold + drag = move, swipe = remove.
 * Library tab = every analysed song on comrade, searchable: tap = desktop now / next / end, play here (smb://), fav.
 * Header = what comrade plays + prev / play-pause / next (cybersyn-relay MPRIS) + reshuffle / start all / favs / stop.
 * Talks to comrade's music-queue-bridge through MusicLink, which lives only while this screen is open.
 * Same see-through cyberpunk look as the browser.
 */
public class ComradeActivity extends Activity implements MusicLink.Listener {
    private static final int TAB_QUEUE = 0, TAB_LIBRARY = 1;
    private static final int RED = 0xFFFF0062, DIM_RED = 0xB3FF0062, TEXT = 0xFFE6FFFB;

    private MusicLink link;
    private MusicData.Queue queue;
    private MusicData.Library library;
    private MusicData.Queue pendingQueue;         // arrived mid-drag: applied on drop
    private int tab;
    private String state = "connecting";
    private boolean dragging, scrolledOnce;
    private long lastCurrent = -2;

    private TextView[] tabViews;
    private TextView now, stateView;
    private ImageButton playPause;
    private EditText search;
    private RecyclerView list;
    private final List<MusicData.Song> rows = new ArrayList<>();
    private RowAdapter adapter;
    private ItemTouchHelper touch;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xB3000000);
        root.setPadding(0, dp(40), 0, dp(16));

        // ---- tabs ----
        LinearLayout tabs = new LinearLayout(this);
        tabs.setPadding(dp(8), 0, dp(4), 0);
        tabs.setBackground(new com.termux.window.skin.CutPanel(density));
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"☭ Queue", "Library"};
        int[] ids = {R.id.comrade_tab_queue, R.id.comrade_tab_library};
        tabViews = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            TextView t = label(names[i], 16, TEXT);
            t.setPadding(dp(12), dp(12), dp(12), dp(12));
            t.setBackground(ripple(false));
            final int idx = i;
            t.setOnClickListener(v -> openTab(idx));
            t.setId(ids[i]);
            tabViews[i] = t;
            tabs.addView(t);
        }
        tabs.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        stateView = label("", 11, DIM_RED);
        stateView.setId(R.id.comrade_state);
        tabs.addView(stateView);
        ImageButton close = iconButton(R.drawable.ic_close, "Close", v -> finish());
        close.setId(R.id.comrade_close);
        tabs.addView(close);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.setMargins(dp(12), 0, dp(12), dp(8));
        root.addView(tabs, tl);

        // ---- now playing + transport ----
        now = label("comrade: connecting…", 14, PlayerControls.TEAL);
        now.setId(R.id.comrade_now);
        now.setSingleLine(true);
        now.setEllipsize(TextUtils.TruncateAt.END);
        now.setPadding(dp(20), 0, dp(20), dp(2));
        root.addView(now);
        LinearLayout tr = new LinearLayout(this);
        tr.setGravity(Gravity.CENTER_VERTICAL);
        tr.setPadding(dp(8), 0, dp(8), dp(4));
        tr.addView(button(R.id.comrade_prev, R.drawable.ic_skip_previous, "Previous", v -> link.relay("mpris.prev")));
        playPause = button(R.id.comrade_playpause, R.drawable.ic_pause, "Pause", v -> {
            if (queue == null || !queue.running) { link.send(MusicData.cmdStart(false)); return; }
            link.relay(queue.paused ? "mpris.play" : "mpris.pause");
        });
        tr.addView(playPause);
        tr.addView(button(R.id.comrade_next, R.drawable.ic_skip_next, "Next", v -> link.relay("mpris.next")));
        tr.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        tr.addView(button(R.id.comrade_reshuffle, R.drawable.ic_shuffle, "Reshuffle the queue", v -> {
            link.send(MusicData.cmd("shuffle"));
            toast("reshuffled");
        }));
        tr.addView(button(R.id.comrade_start_all, R.drawable.ic_music_note, "Start: shuffle all analysed songs",
                v -> confirm(v, "New shuffle of all songs (replaces the queue)", () -> link.send(MusicData.cmdStart(false)))));
        tr.addView(button(R.id.comrade_start_favs, R.drawable.ic_star, "Start: shuffle favourites",
                v -> confirm(v, "New shuffle of favourites (replaces the queue)", () -> link.send(MusicData.cmdStart(true)))));
        ImageButton stop = button(R.id.comrade_stop, R.drawable.ic_close, "Stop desktop music",
                v -> confirm(v, "Stop the desktop music", () -> link.send(MusicData.cmd("stop"))));
        stop.setImageTintList(ColorStateList.valueOf(RED));
        tr.addView(stop);
        root.addView(tr);

        // ---- search (library tab) ----
        search = new EditText(this);
        search.setId(R.id.comrade_search);
        search.setHint("search title, artist, album");
        search.setHintTextColor(0x8066FFE8);
        search.setTextColor(TEXT);
        search.setTypeface(com.termux.window.skin.Skin.font());
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setBackgroundTintList(ColorStateList.valueOf(PlayerControls.TEAL));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c) {}
            @Override public void afterTextChanged(Editable e) { if (tab == TAB_LIBRARY) showLibrary(); }
        });
        search.setOnEditorActionListener((v, id, ev) -> { hideKeyboard(); return true; });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.setMargins(dp(16), 0, dp(16), dp(4));
        root.addView(search, sl);

        // ---- list ----
        list = new RecyclerView(this);
        list.setId(R.id.comrade_list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setItemAnimator(null);                    // whole-queue refreshes would otherwise flicker
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        touch = new ItemTouchHelper(new QueueTouch());
        touch.attachToRecyclerView(list);
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        openTab(TAB_QUEUE);
        link = new MusicLink(this);
    }

    @Override protected void onDestroy() {
        if (link != null) link.close();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- tabs
    private void openTab(int t) {
        tab = t;
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == t;
            tabViews[i].setTextColor(on ? PlayerControls.TEAL : DIM_RED);
            tabViews[i].setTypeface(com.termux.window.skin.Skin.font(), on ? Typeface.BOLD : Typeface.NORMAL);
        }
        search.setVisibility(t == TAB_LIBRARY ? View.VISIBLE : View.GONE);
        if (t == TAB_QUEUE) { hideKeyboard(); scrolledOnce = false; showQueue(); }
        else showLibrary();
    }

    private void showQueue() {
        if (tab != TAB_QUEUE || dragging) return;
        rows.clear();
        if (queue != null) rows.addAll(queue.items);
        adapter.notifyDataSetChanged();
        long cur = queue == null ? -1 : queue.currentId;
        if (!scrolledOnce || cur != lastCurrent) {       // follow the playing song (one above it stays visible)
            int i = queue == null ? -1 : queue.currentIndex();
            if (i >= 0) {
                ((LinearLayoutManager) list.getLayoutManager()).scrollToPositionWithOffset(Math.max(0, i - 1), 0);
                scrolledOnce = true;
            }
        }
        lastCurrent = cur;
    }

    private void showLibrary() {
        if (tab != TAB_LIBRARY) return;
        rows.clear();
        if (library != null) rows.addAll(MusicData.filter(library.items, search.getText().toString()));
        adapter.notifyDataSetChanged();
        list.scrollToPosition(0);
    }

    // ---------------------------------------------------------------- MusicLink.Listener (main thread)
    @Override public void onQueue(MusicData.Queue q) {
        if (dragging) { pendingQueue = q; return; }
        queue = q;
        showNow();
        if (tab == TAB_QUEUE) showQueue();
    }

    @Override public void onLibrary(MusicData.Library l) {
        library = l;
        if (tab == TAB_LIBRARY) showLibrary();
        else adapter.notifyDataSetChanged();           // fav stars in the queue follow the library
    }

    @Override public void onAck(String op, boolean ok, String err) {
        if (!ok) toast(op + ": " + err);
    }

    @Override public void onState(String s) {
        state = s;
        stateView.setText(s.equals("connected") ? "" : s.equals("bridge-offline") ? "bridge offline" : s);
        showNow();
    }

    private void showNow() {
        String text;
        if (!state.equals("connected") && queue == null) text = "comrade: " + state;
        else if (queue == null || !queue.running) text = "comrade: nothing playing  (▶ = shuffle all)";
        else {
            int i = queue.currentIndex();
            MusicData.Song s = i >= 0 ? queue.items.get(i) : null;
            text = s == null ? "comrade: idle" : (queue.paused ? "❚❚ " : "▶ ") + s.title + (s.artist.isEmpty() ? "" : " — " + s.artist);
        }
        if (!text.contentEquals(now.getText())) now.setText(text);
        boolean paused = queue == null || !queue.running || queue.paused;
        playPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
        playPause.setContentDescription(paused ? "Play" : "Pause");
    }

    // ---------------------------------------------------------------- actions
    private void tapped(MusicData.Song s, View anchor) {
        if (tab == TAB_QUEUE) { link.send(MusicData.cmdJump(s.id)); return; }
        PopupMenu m = new PopupMenu(this, anchor, Gravity.END);
        Menu mm = m.getMenu();
        mm.add(0, 1, 0, "Desktop: play now");
        mm.add(0, 2, 1, "Desktop: play next");
        mm.add(0, 3, 2, "Desktop: add to end");
        mm.add(0, 4, 3, "Play here (phone)");
        mm.add(0, 5, 4, isFav(s) ? "★ Unfavourite" : "☆ Favourite");
        m.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: link.send(MusicData.cmdAdd(s.src, "now")); toast("desktop: " + s.title); break;
                case 2: link.send(MusicData.cmdAdd(s.src, "next")); toast("next on desktop: " + s.title); break;
                case 3: link.send(MusicData.cmdAdd(s.src, "end")); toast("queued on desktop: " + s.title); break;
                case 4: playHere(s); break;
                case 5: link.send(MusicData.cmdFav(s.src)); break;
            }
            return true;
        });
        m.show();
    }

    /** Local playback of the desktop file over comrade's Samba share (ffmpeg rev 4 smb://). */
    private void playHere(MusicData.Song s) {
        String url = library == null ? null : MusicData.smbUrl(s.src, library.smbMap);
        if (url == null) { toast("not on a comrade share: " + s.src); return; }
        startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY).putExtra("uri", url));
        toast("playing here: " + s.title);
    }

    /** The bridge stamps fav on library AND queue items (it republishes the queue when favourites change). */
    private boolean isFav(MusicData.Song s) { return s.fav; }

    private void confirm(View anchor, String what, Runnable r) {
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add(what + "?");
        m.setOnMenuItemClickListener(it -> { r.run(); return true; });
        m.show();
    }

    // ---------------------------------------------------------------- queue drag / swipe
    private final class QueueTouch extends ItemTouchHelper.Callback {
        private long dragId = -1;

        @Override public int getMovementFlags(RecyclerView rv, RecyclerView.ViewHolder vh) {
            if (tab != TAB_QUEUE || queue == null || !queue.running) return 0;
            return makeMovementFlags(ItemTouchHelper.UP | ItemTouchHelper.DOWN, ItemTouchHelper.START | ItemTouchHelper.END);
        }

        @Override public boolean isLongPressDragEnabled() { return true; }

        @Override public void onSelectedChanged(RecyclerView.ViewHolder vh, int actionState) {
            super.onSelectedChanged(vh, actionState);
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && vh != null) {
                dragging = true;
                dragId = rows.get(vh.getBindingAdapterPosition()).id;
                vh.itemView.setBackgroundColor(0x3366FFE8);
            }
        }

        @Override public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
            int a = from.getBindingAdapterPosition(), b = to.getBindingAdapterPosition();
            rows.add(b, rows.remove(a));
            adapter.notifyItemMoved(a, b);
            return true;
        }

        @Override public void clearView(RecyclerView rv, RecyclerView.ViewHolder vh) {
            super.clearView(rv, vh);
            vh.itemView.setBackgroundColor(Color.TRANSPARENT);
            if (!dragging) return;
            dragging = false;
            int i = indexOfId(dragId);
            if (i >= 0 && queue != null) {
                long before = i + 1 < rows.size() ? rows.get(i + 1).id : -1;
                int old = queue.indexOf(dragId);
                long oldBefore = old >= 0 && old + 1 < queue.items.size() ? queue.items.get(old + 1).id : -1;
                if (before != oldBefore) link.send(MusicData.cmdMove(dragId, before));   // only a real move
            }
            dragId = -1;
            if (pendingQueue != null) { MusicData.Queue q = pendingQueue; pendingQueue = null; onQueue(q); }
        }

        @Override public void onSwiped(RecyclerView.ViewHolder vh, int dir) {
            int p = vh.getBindingAdapterPosition();
            if (p < 0 || p >= rows.size()) return;
            MusicData.Song s = rows.remove(p);
            adapter.notifyItemRemoved(p);
            link.send(MusicData.cmdRemove(s.id));
            toast("removed: " + s.title);
        }
    }

    private int indexOfId(long id) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).id == id) return i;
        return -1;
    }

    // ---------------------------------------------------------------- rows
    private final class RowAdapter extends RecyclerView.Adapter<Holder> {
        @Override public Holder onCreateViewHolder(ViewGroup parent, int type) { return new Holder(new Row(ComradeActivity.this)); }
        @Override public void onBindViewHolder(Holder h, int pos) { ((Row) h.itemView).bind(rows.get(pos), pos); }
        @Override public int getItemCount() { return rows.size(); }
    }

    private static final class Holder extends RecyclerView.ViewHolder { Holder(View v) { super(v); } }

    private final class Row extends LinearLayout {
        final View bar = new View(getContext());
        final TextView title = label("", 15, TEXT), sub = label("", 12, 0x9966FFE8);
        final TextView star = label("", 15, PlayerControls.TEAL);
        MusicData.Song song;

        Row(Context c) {
            super(c);
            setId(R.id.comrade_row);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(12), dp(6), dp(16), dp(6));
            setMinimumHeight(dp(56));
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            setBackground(ripple(false));
            addView(bar, new LayoutParams(dp(3), dp(36)));
            LinearLayout text = new LinearLayout(c);
            text.setOrientation(VERTICAL);
            text.setPadding(dp(12), 0, dp(8), 0);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(title);
            text.addView(sub);
            addView(text, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            addView(star);
            setOnClickListener(v -> { if (song != null) tapped(song, this); });
        }

        void bind(MusicData.Song s, int pos) {
            song = s;
            title.setText(s.title);
            sub.setText(s.subtitle());
            boolean q = tab == TAB_QUEUE && queue != null;
            int cur = q ? queue.currentIndex() : -1;
            boolean isCur = q && s.id == queue.currentId;
            bar.setBackgroundColor(isCur ? RED : Color.TRANSPARENT);
            title.setTextColor(isCur ? PlayerControls.TEAL : TEXT);
            title.setTypeface(com.termux.window.skin.Skin.font(), isCur ? Typeface.BOLD : Typeface.NORMAL);
            setAlpha(q && cur >= 0 && pos < cur ? 0.45f : 1f);           // already played this round
            boolean fav = isFav(s);
            star.setText(fav ? "★" : tab == TAB_LIBRARY && s.stage < 2 ? "·" : "");
            star.setContentDescription(fav ? "favourite" : null);
        }
    }

    // ---------------------------------------------------------------- helpers
    private TextView label(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTypeface(com.termux.window.skin.Skin.font());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private ImageButton button(int id, int icon, String desc, View.OnClickListener l) {
        ImageButton b = iconButton(icon, desc, l);
        b.setId(id);
        b.setImageTintList(ColorStateList.valueOf(PlayerControls.TEAL));
        return b;
    }

    private ImageButton iconButton(int icon, String desc, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setContentDescription(desc);
        b.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        b.setBackground(ripple(true));
        int p = dp(12);
        b.setPadding(p, p, p, p);
        b.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return b;
    }

    private android.graphics.drawable.Drawable ripple(boolean borderless) {
        TypedArray a = obtainStyledAttributes(new int[]{borderless ? android.R.attr.selectableItemBackgroundBorderless
                : android.R.attr.selectableItemBackground});
        android.graphics.drawable.Drawable d = a.getDrawable(0);
        a.recycle();
        return d != null ? d : new ColorDrawable(Color.TRANSPARENT);
    }

    private void hideKeyboard() {
        InputMethodManager im = getSystemService(InputMethodManager.class);
        if (im != null) im.hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
