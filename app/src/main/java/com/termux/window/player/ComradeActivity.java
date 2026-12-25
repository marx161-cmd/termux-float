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
import android.widget.ImageView;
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
 * Library tab (0.25.0, 2026-11-22) = Artist (picture) -> Albums (covers, by year) -> Tracks (by number), like the
 * phone's own Music browser; covers come from the bridge (ComradeCovers). Tap a track = stack it + the rest of its
 * album into the desktop queue; ▶ on an album / artist = stack all of it in order; when the stack has played the
 * desktop carries on with its shuffle of all analysed songs. Hold a track = desktop now / next / end, play here
 * (smb://), fav. Search (0.26.0, 2026-11-25) = matching artists, then albums (both with their ▶), then tracks; an
 * artist / album opened from the results goes back to the results. Hold an ARTIST = stack / exclude / rename-merge;
 * excluded artists sit behind the last row of the artist list ("Excluded artists"), hold one there to bring it back.
 * Header = what comrade plays + prev / play-pause / next (cybersyn-relay MPRIS) + reshuffle / start all / favs / stop.
 * Talks to comrade's music-queue-bridge through MusicLink, which lives only while this screen is open.
 * Same see-through cyberpunk look as the browser.
 */
public class ComradeActivity extends Activity implements MusicLink.Listener {
    private static final int TAB_QUEUE = 0, TAB_LIBRARY = 1;
    private static final Object HIDDEN_ROW = new Object();          // last row of the artist list: opens the excluded artists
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
    private final List<MusicData.Song> rows = new ArrayList<>();     // queue tab
    private final List<Object> libRows = new ArrayList<>();         // library tab: Artist / Album / Song
    private List<MusicData.Artist> artists = new ArrayList<>();
    private List<MusicData.Artist> allArtists = new ArrayList<>();     // every visible artist (search); artists = as listed
    private List<MusicData.Artist> hiddenArtists = new ArrayList<>();
    private List<MusicData.Song> downSongs = new ArrayList<>();        // thumbs-down songs (shown with the excluded artists)
    private boolean showHidden;                   // the "Excluded artists" level
    private final java.util.Map<String, MusicData.Album> albumOf = new java.util.HashMap<>();
    private MusicData.Artist curArtist;
    private MusicData.Album curAlbum;
    private final java.util.ArrayDeque<android.os.Parcelable> scrollStack = new java.util.ArrayDeque<>();
    private TextView path;
    private ComradeCovers covers;
    private RowAdapter adapter;
    private ItemTouchHelper touch;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 0.29.0 (2026-11-26, user: "move the Samba linked files to the local folder tab so it's properly separated"):
        // this screen has TWO faces. Opened from the comrade icon = the DESKTOP's queue + library, as always. Opened
        // from the local browser's Music tab (extra "local") = the same library played by THIS phone over comrade's
        // Samba share: its own queue, its own transport, nothing sent to the desktop player.
        local = getIntent().getBooleanExtra("local", false);
        here = local;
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
        String[] names = local ? new String[]{"Queue", "Music", "★ Favs"} : new String[]{"☭ Queue", "Library", "★ Favs"};      // 0.28.0: third tab = the library cut down to favourites
        int[] ids = {R.id.comrade_tab_queue, R.id.comrade_tab_library, View.generateViewId()};
        tabViews = new TextView[names.length];
        if (local) {
            TextView back = label("‹ Files", 16, DIM_RED);
            back.setPadding(dp(12), dp(12), dp(12), dp(12));
            back.setBackground(ripple(false));
            back.setOnClickListener(v -> finish());
            tabs.addView(back);
        }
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
        tr.addView(button(R.id.comrade_prev, R.drawable.ic_skip_previous, "Previous", v -> { if (local) mpv("playlist-prev"); else link.relay("mpris.prev"); }));
        playPause = button(R.id.comrade_playpause, R.drawable.ic_pause, "Pause", v -> {
            if (local) {
                if (PlayerService.get() == null || viewQueue() == null || viewQueue().items.isEmpty()) shuffleHere(true);
                else mpv("cycle", "pause");
                list.postDelayed(phonePoll, 300);
                return;
            }
            if (queue == null || !queue.running) { link.send(MusicData.cmdStart(false)); return; }
            link.relay(queue.paused ? "mpris.play" : "mpris.pause");
        });
        tr.addView(playPause);
        tr.addView(button(R.id.comrade_next, R.drawable.ic_skip_next, "Next", v -> { if (local) mpv("playlist-next"); else link.relay("mpris.next"); }));
        tr.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        tr.addView(button(R.id.comrade_reshuffle, R.drawable.ic_shuffle, "Reshuffle the queue", v -> {
            if (local) mpv("playlist-shuffle"); else link.send(MusicData.cmd("shuffle"));
            toast("reshuffled");
        }));
        tr.addView(button(R.id.comrade_start_all, R.drawable.ic_music_note, "Start: shuffle all analysed songs",
                v -> confirm(v, local ? "Shuffle all songs here (replaces the queue)" : "New shuffle of all songs (replaces the queue)", () -> { if (here) shuffleHere(false); else link.send(MusicData.cmdStart(false)); })));
        tr.addView(button(R.id.comrade_start_favs, R.drawable.ic_star, "Start: shuffle favourites",
                v -> confirm(v, local ? "Shuffle favourites here (replaces the queue)" : "New shuffle of favourites (replaces the queue)", () -> { if (here) shuffleHere(true); else link.send(MusicData.cmdStart(true)); })));
        ImageButton stop = button(R.id.comrade_stop, R.drawable.ic_close, "Stop desktop music",
                v -> confirm(v, local ? "Stop the music on the phone" : "Stop the desktop music", () -> {
                    if (local) startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_STOP));
                    else link.send(MusicData.cmd("stop"));
                }));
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
            @Override public void afterTextChanged(Editable e) {
                if (tab != TAB_LIBRARY) return;
                curArtist = null; curAlbum = null; showHidden = false;      // typing = a new search from the top
                scrollStack.clear();
                showLibrary();
            }
        });
        search.setOnEditorActionListener((v, id, ev) -> { hideKeyboard(); return true; });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.setMargins(dp(16), 0, dp(16), dp(4));
        root.addView(search, sl);
        path = label("", 12, 0x9966FFE8);
        path.setPadding(dp(20), 0, dp(20), dp(4));
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.START);
        root.addView(path);
        // ---- favourites tab: the two shuffles (0.28.0) ----
        favBar = new LinearLayout(this);
        favBar.setPadding(dp(12), 0, dp(12), dp(6));
        TextView fd = label("▶  Shuffle all favourites", 15, PlayerControls.TEAL);
        fd.setPadding(dp(12), dp(14), dp(12), dp(14));
        fd.setBackground(ripple(false));
        fd.setGravity(Gravity.CENTER);
        fd.setOnClickListener(v -> {
            if (local) shuffleHere(true);
            else { link.send(MusicData.cmdStart(true)); toast("desktop: shuffle of favourites"); }
        });
        favBar.addView(fd, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (!local) {       // 0.30.0: a walk from the playing song to similar-sounding favourites (comrade's genre fingerprints)
            TextView fs = label("≈  Similar to this song", 15, 0xFFFFC857);
            fs.setPadding(dp(12), dp(14), dp(12), dp(14));
            fs.setBackground(ripple(false));
            fs.setGravity(Gravity.CENTER);
            fs.setOnClickListener(v -> { link.send(MusicData.cmd("start", "list", "similar")); toast("desktop: similar songs, starting from this one"); });
            favBar.addView(fs, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        favBar.setVisibility(View.GONE);
        root.addView(favBar);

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

        link = new MusicLink(this);
        covers = new ComradeCovers(this, link);
        openTab(TAB_QUEUE);
    }

    @Override protected void onDestroy() {
        if (link != null) link.close();
        if (covers != null) covers.close();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- tabs
    private boolean favOnly;                    // the "★ Favs" tab: the library tab showing favourites only
    private LinearLayout favBar;

    private void openTab(int t) {
        boolean wasFav = favOnly;
        favOnly = t == 2;
        if (t == 2) t = TAB_LIBRARY;
        if (t == TAB_LIBRARY && favOnly != wasFav) {         // switching between Library and Favs: start at the top level
            curArtist = null; curAlbum = null; showHidden = false; scrollStack.clear();
            if (search.getText().length() > 0) search.setText("");
        }
        tab = t;
        if (favBar != null) favBar.setVisibility(favOnly ? View.VISIBLE : View.GONE);
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == (favOnly ? 2 : t);
            tabViews[i].setTextColor(on ? PlayerControls.TEAL : DIM_RED);
            tabViews[i].setTypeface(com.termux.window.skin.Skin.font(), on ? Typeface.BOLD : Typeface.NORMAL);
        }
        search.setVisibility(t == TAB_LIBRARY && !favOnly ? View.VISIBLE : View.GONE);
        path.setVisibility(t == TAB_LIBRARY ? View.VISIBLE : View.GONE);
        if (t == TAB_QUEUE) { hideKeyboard(); scrolledOnce = false; showQueue(); }
        else showLibrary();
    }

    // 0.28.1 (2026-11-26): with the target on PHONE the Queue tab shows THIS phone's player queue (read-only list,
    // tap = jump), not the desktop's.
    private MusicData.Queue phoneQueue;
    private final Runnable phonePoll = this::phoneTick;
    private void phoneTick() {
        if (!local || isFinishing()) return;
        list.removeCallbacks(phonePoll);
        if (tab == TAB_QUEUE && !dragging) showQueue();      // re-reads the phone queue and re-arms the poll
        else { phoneQueue = readPhoneQueue(); list.postDelayed(phonePoll, 2000); }
        showNow();
    }
    private MusicData.Queue viewQueue() { return here ? phoneQueue : queue; }

    /** The local mpv playlist as queue rows; names from the library (smb url -> song), else the file name. */
    private MusicData.Queue readPhoneQueue() {
        MusicData.Queue q = new MusicData.Queue();
        try {
            if (PlayerService.get() == null) return q;
            String c = com.termux.window.mpv.MpvBridge.getPropertyString("playlist-count");
            int n = c == null ? 0 : (int) Double.parseDouble(c);
            if (n <= 0) return q;
            String pp = com.termux.window.mpv.MpvBridge.getPropertyString("playlist-pos");
            q.currentId = pp == null ? -1 : (long) Double.parseDouble(pp);
            q.running = true;
            if (urlSongs == null && library != null) {
                urlSongs = new java.util.HashMap<>();
                for (MusicData.Song s : library.items) {
                    String u = MusicData.smbUrl(s.src, library.smbMap);
                    if (u != null) urlSongs.put(u, s);
                }
            }
            for (int i = 0; i < n; i++) {
                String f = com.termux.window.mpv.MpvBridge.getPropertyString("playlist/" + i + "/filename");
                if (f == null) continue;
                MusicData.Song lib = urlSongs == null ? null : urlSongs.get(f), r = new MusicData.Song();
                r.id = i;
                r.src = lib != null ? lib.src : f;
                r.title = lib != null ? lib.title : f.substring(f.lastIndexOf('/') + 1);
                r.artist = lib != null ? lib.artist : "";
                r.fav = lib != null && lib.fav;
                q.items.add(r);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("ComradeActivity", "phone queue: " + e);
        }
        return q;
    }
    private java.util.Map<String, MusicData.Song> urlSongs;

    private void showQueue() {
        if (tab != TAB_QUEUE || dragging) return;
        rows.clear();
        if (here) phoneQueue = readPhoneQueue();
        MusicData.Queue vq = viewQueue();
        if (vq != null) rows.addAll(vq.items);
        adapter.notifyDataSetChanged();
        list.removeCallbacks(phonePoll);
        if (here) list.postDelayed(phonePoll, 2000);     // the phone's own player has no change feed: look again
        long cur = vq == null ? -1 : vq.currentId;
        if (!scrolledOnce || cur != lastCurrent) {       // follow the playing song (one above it stays visible)
            int i = vq == null ? -1 : vq.currentIndex();
            if (i >= 0) {
                ((LinearLayoutManager) list.getLayoutManager()).scrollToPositionWithOffset(Math.max(0, i - 1), 0);
                scrolledOnce = true;
            }
        }
        lastCurrent = cur;
    }

    private void showLibrary() { showLibrary(true); }

    /** Search text -> flat matching tracks; else the current level: artists, an artist's albums, an album's tracks. */
    private void showLibrary(boolean toTop) {
        if (tab != TAB_LIBRARY) return;
        libRows.clear();
        String q = search.getText().toString().trim();
        int[] n = new int[3];
        boolean results = false;
        if (library != null) {
            if (curAlbum != null) libRows.addAll(curAlbum.tracks);
            else if (curArtist != null) libRows.addAll(curArtist.albums);
            else if (showHidden) { libRows.addAll(hiddenArtists); libRows.addAll(downSongs); }
            else if (!q.isEmpty()) { libRows.addAll(MusicData.search(allArtists, library.items, q, n)); results = true; }
            else if (favOnly) {                              // favourite artists, then the single thumbed-up songs
                for (MusicData.Artist a : artists) if (a.fav) libRows.add(a);
                for (MusicData.Song s : library.items) if (s.fav && !s.favArtist && !s.hidden && !s.ignored) libRows.add(s);
            }
            else {
                libRows.addAll(artists);
                if (!hiddenArtists.isEmpty() || !downSongs.isEmpty()) libRows.add(HIDDEN_ROW);
            }
        }
        String where = showHidden ? "comrade / excluded" : favOnly ? "comrade / favourites" : q.isEmpty() ? "comrade" : "search \"" + q + "\"";
        if (curArtist != null) where += " / " + curArtist.title();
        if (curAlbum != null) where += " / " + curAlbum.title();
        path.setText(results ? "search: " + n[0] + (n[0] == 1 ? " artist · " : " artists · ") + n[1]
                + (n[1] == 1 ? " album · " : " albums · ") + n[2] + (n[2] == 1 ? " song" : " songs") : where);
        adapter.notifyDataSetChanged();
        if (toTop) list.scrollToPosition(0);
    }

    private void openArtist(MusicData.Artist a) {
        scrollStack.push(list.getLayoutManager().onSaveInstanceState());
        curArtist = a;
        curAlbum = null;
        showLibrary(true);
    }

    private void openAlbum(MusicData.Album al) {
        scrollStack.push(list.getLayoutManager().onSaveInstanceState());
        curAlbum = al;
        showLibrary(true);
    }

    @Override public void onBackPressed() {
        if (tab == TAB_LIBRARY && (curAlbum != null || curArtist != null || showHidden)) {   // one level up
            if (curAlbum != null) curAlbum = null; else if (curArtist != null) curArtist = null; else showHidden = false;
            showLibrary(false);
            android.os.Parcelable st = scrollStack.poll();
            if (st != null) list.getLayoutManager().onRestoreInstanceState(st);
            return;
        }
        if (tab == TAB_LIBRARY && search.getText().length() > 0) { search.setText(""); return; }
        super.onBackPressed();
    }

    /** New library payload: regroup, keep the open artist / album (by name) and the scroll position. */
    private void regroup() {
        // 0.31.0: a song is listed under every one of its artists; artist stars / excludes come from the library's lists
        allArtists = MusicData.browse(library.items, false, library.favArtists, library.exclArtists);
        artists = MusicData.ordered(allArtists, library.artistOrder);     // comrade's library.json decides the order
        hiddenArtists = MusicData.browse(library.items, true, library.favArtists, library.exclArtists);
        downSongs = MusicData.thumbsDown(library.items);
        if (hiddenArtists.isEmpty() && downSongs.isEmpty()) showHidden = false;
        albumOf.clear();
        List<MusicData.Artist> all = new ArrayList<>(allArtists);
        all.addAll(hiddenArtists);
        // a song is in one album per artist now: a tap from search / favourites goes on with its PRIMARY artist's album
        for (MusicData.Artist a : all) for (MusicData.Album al : a.albums) for (MusicData.Song s : al.tracks)
            if (a.name.equalsIgnoreCase(s.albumArtist) || !albumOf.containsKey(s.src)) albumOf.put(s.src, al);
        // an album opened straight from the search results has no open artist: find it through its own artist
        String wantArtist = curArtist != null ? curArtist.name : curAlbum != null && curAlbum.artist != null ? curAlbum.artist.name : null;
        boolean hadArtist = curArtist != null;
        MusicData.Artist na = null;
        MusicData.Album nal = null;
        if (wantArtist != null) for (MusicData.Artist a : all) if (a.name.equalsIgnoreCase(wantArtist)) { na = a; break; }
        if (na != null && curAlbum != null) for (MusicData.Album al : na.albums) if (al.name.equalsIgnoreCase(curAlbum.name)) { nal = al; break; }
        if (wantArtist != null && na == null) scrollStack.clear();
        curArtist = hadArtist ? na : null;
        curAlbum = na == null ? null : nal;
    }

    private boolean here;                       // library target: false = desktop queue, true = this phone (smb)
    private boolean local;                      // opened from the local browser: everything plays on this phone
    private static final int HERE_MAX = 400;    // songs per local list (an Intent carries it); the end-of-queue shuffle carries on

    /** Play these desktop songs HERE, in this order, over comrade's Samba share (replaces the phone's queue). */
    private void playHereList(List<MusicData.Song> songs, String what) {
        java.util.ArrayList<String> urls = new java.util.ArrayList<>();
        if (library != null) for (MusicData.Song s : songs) {
            String u = MusicData.smbUrl(s.src, library.smbMap);
            if (u != null) urls.add(u);
            if (urls.size() >= HERE_MAX) break;
        }
        if (urls.isEmpty()) { toast("nothing playable here: " + what); return; }
        String first = urls.remove(0);
        startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY).putExtra("uri", first)
                .putStringArrayListExtra("queue", urls));
        toast("playing here: " + what + (urls.isEmpty() ? "" : " (" + (urls.size() + 1) + " songs)"));
    }

    /** A fresh shuffle HERE: favourites (thumbed songs + favourite artists) or every visible library song. */
    private void shuffleHere(boolean favs) {
        if (library == null) { toast("no library yet"); return; }
        List<MusicData.Song> pool = new ArrayList<>();
        for (MusicData.Song s : library.items)
            if (!s.hidden && !s.ignored && (!favs || s.fav || s.favArtist)) pool.add(s);
        java.util.Collections.shuffle(pool);
        playHereList(pool, favs ? "shuffle of favourites" : "shuffle of all songs");
    }

    private void stack(List<MusicData.Song> songs, String what) {
        if (songs.isEmpty()) return;
        if (here) { playHereList(songs, what); return; }
        link.send(MusicData.cmdStack(songs));
        toast("stacked on desktop: " + what + (songs.size() > 1 ? " (" + songs.size() + " songs)" : ""));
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
        urlSongs = null;
        regroup();
        if (tab == TAB_LIBRARY) showLibrary(false);
        else adapter.notifyDataSetChanged();           // fav stars in the queue follow the library
    }

    @Override public void onAck(String op, boolean ok, String err) {
        if (!ok) toast(op + ": " + err);
    }

    @Override public void onCover(String id, byte[] jpeg) { covers.arrived(id, jpeg); }

    @Override public void onState(String s) {
        state = s;
        stateView.setText(s.equals("connected") ? "" : s.equals("bridge-offline") ? "bridge offline" : s);
        showNow();
    }

    /** A command to the phone's own player (local face). */
    private void mpv(String... cmd) {
        if (PlayerService.get() != null) com.termux.window.mpv.MpvBridge.commandAsync(cmd);
        list.postDelayed(phonePoll, 400);
    }

    private void showNow() {
        if (local) {
            MusicData.Queue pq = phoneQueue;
            int i = pq == null ? -1 : pq.currentIndex();
            MusicData.Song s = i >= 0 ? pq.items.get(i) : null;
            PlayerService ps = PlayerService.get();
            boolean paused = ps == null || s == null || ps.isPaused();
            String text = s == null ? "phone: nothing playing  (▶ = shuffle favourites)"
                    : (paused ? "❚❚ " : "▶ ") + s.title + (s.artist == null || s.artist.isEmpty() ? "" : " — " + s.artist);
            if (!text.contentEquals(now.getText())) now.setText(text);
            playPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            playPause.setContentDescription(paused ? "Play" : "Pause");
            return;
        }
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
    private void tapped(Object o, View anchor) {
        if (o == HIDDEN_ROW) {
            scrollStack.push(list.getLayoutManager().onSaveInstanceState());
            showHidden = true;
            showLibrary(true);
            return;
        }
        if (o instanceof MusicData.Artist) { openArtist((MusicData.Artist) o); return; }
        if (o instanceof MusicData.Album) { openAlbum((MusicData.Album) o); return; }
        MusicData.Song s = (MusicData.Song) o;
        if (tab == TAB_QUEUE) {
            if (here) { com.termux.window.mpv.MpvBridge.setPropertyAsync("playlist-pos", String.valueOf(s.id)); list.postDelayed(phonePoll, 400); }
            else link.send(MusicData.cmdJump(s.id));
            return;
        }
        MusicData.Album al = curAlbum != null && curAlbum.tracks.contains(s) ? curAlbum : albumOf.get(s.src);
        stack(MusicData.fromTrack(al, s), s.title);    // the open album (this artist's view of it) first
    }

    /** Artist row, held (0.26.0): stack / exclude (or bring back) / rename-merge. */
    private void artistMenu(MusicData.Artist a, View anchor) {
        boolean hidden = hiddenArtists.contains(a);
        PopupMenu m = new PopupMenu(this, anchor, Gravity.END);
        Menu mm = m.getMenu();
        mm.add(0, 1, 0, local ? "▶ Play all" : "▶ Stack all on desktop");
        if (!a.name.isEmpty()) {
            mm.add(0, 4, 1, a.fav ? "★ Unfavourite artist" : "☆ Favourite artist");
            mm.add(0, 2, 1, hidden ? "Include again" : "Exclude artist");
            mm.add(0, 3, 2, "Rename / merge…");
        }
        m.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: stack(a.allTracks(), a.title()); break;
                case 2:
                    link.send(MusicData.cmdArtistExclude(a.name, !hidden));
                    toast(hidden ? "back in the library: " + a.name
                            : "excluded: " + a.name + "  (bring back: last row of the artist list)");
                    break;
                case 3: renameArtist(a); break;
                case 4:
                    link.send(MusicData.cmdArtistFav(a.name, !a.fav));
                    toast(a.fav ? "no longer a favourite artist: " + a.name : "favourite artist: " + a.name + "  (first in the list)");
                    break;
            }
            return true;
        });
        m.show();
    }

    /** New shown name for an artist. An existing artist's name merges the two; empty = the automatic name again. */
    private void renameArtist(MusicData.Artist a) {
        EditText e = new EditText(this);
        e.setText(a.name);
        e.setSelection(a.name.length());
        e.setSingleLine(true);
        e.setHint("empty = automatic name");
        int p = dp(20);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(p, dp(8), p, 0);
        box.addView(e);
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Rename / merge artist")
                .setMessage("Type another artist's name to merge \"" + a.name + "\" into it.")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK", (d, w) -> {
                    String to = e.getText().toString().trim();
                    if (to.equals(a.name)) return;
                    link.send(MusicData.cmdArtistRename(a.name, to));
                    toast(to.isEmpty() ? "automatic name for: " + a.name : a.name + " → " + to);
                })
                .show();
    }

    /** Library track, held: the old per-song menu. */
    private void songMenu(MusicData.Song s, View anchor) {
        PopupMenu m = new PopupMenu(this, anchor, Gravity.END);
        Menu mm = m.getMenu();
        if (local) {
            mm.add(0, 4, 0, "Play now");
            mm.add(0, 7, 1, "Add to the queue");
        } else {
            mm.add(0, 1, 0, "Desktop: play now");
            mm.add(0, 2, 1, "Desktop: play next");
            mm.add(0, 3, 2, "Desktop: add to end");
            mm.add(0, 4, 3, "Play here (phone)");
        }
        mm.add(0, 5, 4, isFav(s) ? "★ Unfavourite" : "☆ Favourite");
        mm.add(0, 6, 5, s.ignored ? "Include again" : "Exclude song (thumbs down)");
        if (s.id < 0 && s.artist != null && !s.artist.isEmpty()) mm.add(0, 8, 6, "Artists of this song…");
        m.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: link.send(MusicData.cmdAdd(s.src, "now")); toast("desktop: " + s.title); break;
                case 2: link.send(MusicData.cmdAdd(s.src, "next")); toast("next on desktop: " + s.title); break;
                case 3: link.send(MusicData.cmdAdd(s.src, "end")); toast("queued on desktop: " + s.title); break;
                case 4: playHere(s); break;
                case 7: {
                    String u = library == null ? null : MusicData.smbUrl(s.src, library.smbMap);
                    PlayerService ps = PlayerService.get();
                    if (u == null) toast("not on a comrade share");
                    else if (ps == null || !ps.isLoaded()) playHere(s);
                    else { ps.enqueue(u); toast("queued: " + s.title); }
                    list.postDelayed(phonePoll, 400);
                    break;
                }
                case 5: link.send(MusicData.cmdFav(s.src)); break;
                case 8: songArtists(s); break;
                case 6:
                    link.send(MusicData.cmdIgnore(s.src));
                    toast(s.ignored ? "back in the library: " + s.title : "excluded: " + s.title + "  (bring back: last row of the artist list)");
                    break;
            }
            return true;
        });
        m.show();
    }

    /**
     * Fix how a song's credit is split into artists (0.31.0; comrade's artist_alias.tsv via artist_rename on the whole
     * credit): "A | B" = exactly these artists; the credit as written (no "|") = one artist; empty = automatic again.
     * Applies to every song with the same credit.
     */
    private void songArtists(MusicData.Song s) {
        String now = android.text.TextUtils.join(" | ", s.artists);
        EditText e = new EditText(this);
        e.setText(now);
        e.setSelection(now.length());
        e.setSingleLine(true);
        e.setHint("empty = automatic split");
        int p = dp(20);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(p, dp(8), p, 0);
        box.addView(e);
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Artists of this song")
                .setMessage("Credit: \"" + s.artist + "\"\nSeparate artists with  |  . Type the credit as it is (no |) to keep it as ONE artist. Applies to every song with this credit.")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Keep whole", (d, w) -> {
                    link.send(MusicData.cmdArtistRename(s.artist, s.artist));
                    toast("one artist: " + s.artist);
                })
                .setPositiveButton("OK", (d, w) -> {
                    String to = e.getText().toString().trim();
                    if (to.equals(now)) return;
                    link.send(MusicData.cmdArtistRename(s.artist, to));
                    toast(to.isEmpty() ? "automatic split for: " + s.artist : s.artist + " → " + to);
                })
                .show();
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
            if (tab != TAB_QUEUE || here || queue == null || !queue.running) return 0;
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
        @Override public void onBindViewHolder(Holder h, int pos) {
            ((Row) h.itemView).bind(tab == TAB_QUEUE ? rows.get(pos) : libRows.get(pos), pos);
        }
        @Override public int getItemCount() { return tab == TAB_QUEUE ? rows.size() : libRows.size(); }
    }

    private static final class Holder extends RecyclerView.ViewHolder { Holder(View v) { super(v); } }

    private final class Row extends LinearLayout {
        final View bar = new View(getContext());
        final ImageView icon = new ImageView(getContext());
        final TextView title = label("", 15, TEXT), sub = label("", 12, 0x9966FFE8);
        final TextView star = label("", 15, PlayerControls.TEAL);        // queue tab: ★ marker
        final ImageButton play, fav;                                      // library: ▶ (artist/album), ☆ (track)
        Object item;
        String coverId = "";

        Row(Context c) {
            super(c);
            setId(R.id.comrade_row);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(12), dp(4), dp(8), dp(4));
            setMinimumHeight(dp(56));
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            setBackground(ripple(false));
            addView(bar, new LayoutParams(dp(3), dp(36)));
            addView(icon, new LayoutParams(dp(44), dp(44)));
            LinearLayout text = new LinearLayout(c);
            text.setOrientation(VERTICAL);
            text.setPadding(dp(12), 0, dp(8), 0);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(title);
            text.addView(sub);
            addView(text, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            addView(star);
            play = iconButton(R.drawable.ic_play, "Stack on desktop", v -> {
                if (item instanceof MusicData.Artist) { MusicData.Artist a = (MusicData.Artist) item; stack(a.allTracks(), a.title()); }
                else if (item instanceof MusicData.Album) { MusicData.Album al = (MusicData.Album) item; stack(al.tracks, al.title()); }
            });
            addView(play);
            fav = iconButton(R.drawable.ic_star_border, "Favourite", v -> {
                if (item instanceof MusicData.Song) link.send(MusicData.cmdFav(((MusicData.Song) item).src));
            });
            addView(fav);
            setOnClickListener(v -> { if (item != null) tapped(item, this); });
            setOnLongClickListener(v -> {
                if (tab == TAB_LIBRARY && item instanceof MusicData.Song) { songMenu((MusicData.Song) item, this); return true; }
                if (tab == TAB_LIBRARY && item instanceof MusicData.Artist) { artistMenu((MusicData.Artist) item, this); return true; }
                return false;                               // queue: ItemTouchHelper's long-press drag
            });
        }

        void bind(Object o, int pos) {
            item = o;
            boolean lib = tab == TAB_LIBRARY;
            icon.setVisibility(lib ? VISIBLE : GONE);
            star.setVisibility(lib ? GONE : VISIBLE);
            play.setVisibility(lib && (o instanceof MusicData.Artist || o instanceof MusicData.Album) ? VISIBLE : GONE);
            fav.setVisibility(lib && o instanceof MusicData.Song ? VISIBLE : GONE);
            bar.setVisibility(lib ? GONE : VISIBLE);
            setAlpha(1f);
            title.setTextColor(TEXT);
            title.setTypeface(com.termux.window.skin.Skin.font(), Typeface.NORMAL);
            if (o == HIDDEN_ROW) {
                title.setText("Excluded");
                title.setTextColor(DIM_RED);
                int songs = 0;
                for (MusicData.Artist a : hiddenArtists) songs += a.songs;
                sub.setText(hiddenArtists.size() + (hiddenArtists.size() == 1 ? " artist (" : " artists (") + songs + " songs) · "
                        + downSongs.size() + " thumbs-down songs · hold one to bring it back");
                showCover("", R.drawable.ic_folder);
                return;
            }
            boolean atResults = curArtist == null && curAlbum == null && !showHidden && search.getText().toString().trim().length() > 0;
            if (o instanceof MusicData.Artist) {
                MusicData.Artist a = (MusicData.Artist) o;
                title.setText(a.fav ? "★ " + a.title() : a.title());
                if (a.fav) title.setTextColor(PlayerControls.TEAL);
                int n = 0;
                for (MusicData.Album al : a.albums) if (!al.singles()) n++;
                sub.setText((n > 0 ? n + (n == 1 ? " album · " : " albums · ") : "") + a.songs + (a.songs == 1 ? " song" : " songs"));
                showCover(a.cover, R.drawable.ic_folder);
                return;
            }
            if (o instanceof MusicData.Album) {
                MusicData.Album al = (MusicData.Album) o;
                title.setText(al.title());
                sub.setText((atResults && al.artist != null ? al.artist.title() + " · " : "") + (al.year > 0 ? al.year + " · " : "")
                        + al.tracks.size() + (al.tracks.size() == 1 ? " song" : " songs"));
                showCover(al.cover, R.drawable.ic_folder);
                return;
            }
            MusicData.Song s = (MusicData.Song) o;
            if (lib) {
                boolean searching = atResults || (showHidden && curArtist == null && curAlbum == null);   // flat rows: name the artist
                title.setText(!searching && curAlbum != null && !curAlbum.singles() && !s.trackNo.isEmpty()
                        ? s.trackNo + "  " + s.title : s.title);
                String lb = s.lengthBpm();
                if (s.stage < 2) lb += (lb.isEmpty() ? "" : " · ") + "not analysed yet";
                sub.setText(searching ? s.subtitle() : lb);
                showCover(searching ? s.cover : "", R.drawable.ic_music_note);
                fav.setImageResource(s.fav ? R.drawable.ic_star : R.drawable.ic_star_border);
                fav.setImageTintList(ColorStateList.valueOf(s.fav ? PlayerControls.TEAL : 0x80FFFFFF));
                fav.setContentDescription(s.fav ? "Unfavourite" : "Favourite");
                return;
            }
            title.setText(s.title);
            sub.setText(s.subtitle());
            MusicData.Queue vq = viewQueue();
            boolean q = vq != null;
            int cur = q ? vq.currentIndex() : -1;
            boolean isCur = q && s.id == vq.currentId;
            bar.setBackgroundColor(isCur ? RED : Color.TRANSPARENT);
            title.setTextColor(isCur ? PlayerControls.TEAL : TEXT);
            title.setTypeface(com.termux.window.skin.Skin.font(), isCur ? Typeface.BOLD : Typeface.NORMAL);
            setAlpha(q && cur >= 0 && pos < cur ? 0.45f : 1f);           // already played this round
            boolean fv = isFav(s);
            star.setText(fv ? "★" : "");
            star.setContentDescription(fv ? "favourite" : null);
        }

        /** Like the local browser: a cover fills a 44 dp square; no cover = a small teal icon. */
        private void showCover(String id, int fallback) {
            coverId = id == null ? "" : id;
            icon.setImageTintList(ColorStateList.valueOf(PlayerControls.TEAL));
            icon.setScaleType(ImageView.ScaleType.CENTER);
            icon.setImageResource(fallback);
            if (coverId.isEmpty()) return;
            final String want = coverId;
            covers.load(want, b -> {
                if (!want.equals(coverId)) return;                   // row was rebound meanwhile
                icon.setImageTintList(null);
                icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                icon.setImageBitmap(b);
            });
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
