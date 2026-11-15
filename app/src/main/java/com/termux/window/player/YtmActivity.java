package com.termux.window.player;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.window.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * YouTube Music in Float (termux-float scope 2026-11-14). Tabs: Home (YT Music's own suggestions for the user),
 * New (releases of the artists the user follows, newest year first), Library (playlists), Search. Albums, artists and
 * playlists open as pages (back = previous page). Tap a song = play it + queue the rest of its section, AUDIO ONLY,
 * through mpv + yt-dlp with the user's login (LibreWolf cookies, pushed from comrade every 15 min).
 * Data: ~/.config/float-mpv/ytm.py (ytmusicapi in Termux's python) prints {"items": [...]} of normalised items
 * {type: header|song|album|single|playlist|artist, id, title, sub, thumb, dur}. Each screen's last answer is cached
 * and shown at once; "New" (one request per followed artist, ~30 s) refreshes only when older than 6 h or on ⟳.
 */
public class YtmActivity extends Activity {
    private static final int RED = 0xFFFF0062, DIM_RED = 0xB3FF0062, TEXT = 0xFFE6FFFB;
    private static final String PREFIX = "/data/data/com.termux/files/usr", HOME = "/data/data/com.termux/files/home";
    private static final String[] TABS = {"Home", "New", "Library", "Search"};
    private static final long NEW_MAX_AGE_MS = 6 * 3600_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private static final LruCache<String, Bitmap> THUMBS = new LruCache<String, Bitmap>(16 << 20) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };

    /** One screen: a tab or an opened album/artist/playlist page. */
    private static final class Page {
        final String key, title; final String[] args; final int tab;
        Page(int tab, String key, String title, String... args) { this.tab = tab; this.key = key; this.title = title; this.args = args; }
    }

    private TextView[] tabViews;
    private TextView title, state;
    private EditText search;
    private ListView list;
    private final List<JSONObject> rows = new ArrayList<>();
    private final ArrayDeque<Page> back = new ArrayDeque<>();
    private Page page;
    private RowAdapter adapter;
    private int generation;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xB3000000);
        root.setPadding(0, dp(40), 0, dp(16));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setBackground(new com.termux.window.skin.CutPanel(density));
        tabViews = new TextView[TABS.length];
        for (int i = 0; i < TABS.length; i++) {
            TextView t = label(TABS[i], 15, DIM_RED);
            t.setPadding(dp(10), dp(12), dp(10), dp(12));
            t.setBackground(ripple());
            final int idx = i;
            t.setOnClickListener(v -> openTab(idx));
            tabViews[i] = t;
            bar.addView(t);
        }
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        state = label("", 11, DIM_RED);
        bar.addView(state);
        bar.addView(iconButton(R.drawable.ic_replay_10, "Refresh", v -> { if (page != null) load(page, true); }));
        bar.addView(iconButton(R.drawable.ic_close, "Close", v -> finish()));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.setMargins(dp(12), 0, dp(12), dp(4));
        root.addView(bar, bl);

        title = label("", 14, PlayerControls.TEAL);
        title.setTypeface(com.termux.window.skin.Skin.font(), Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(20), dp(4), dp(20), dp(4));
        title.setOnClickListener(v -> onBackPressed());
        root.addView(title);

        search = new EditText(this);
        search.setHint("search songs, albums, artists, playlists");
        search.setHintTextColor(0x8066FFE8);
        search.setTextColor(TEXT);
        search.setTypeface(com.termux.window.skin.Skin.font());
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setBackgroundTintList(ColorStateList.valueOf(PlayerControls.TEAL));
        search.setOnEditorActionListener((v, id, ev) -> {
            String q = search.getText().toString().trim();
            if (!q.isEmpty()) {
                hideKeyboard();
                back.clear();
                go(new Page(3, "search-" + q, "Search: " + q, "search", q), false);
            }
            return true;
        });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.setMargins(dp(16), 0, dp(16), dp(4));
        root.addView(search, sl);

        list = new ListView(this);
        list.setDivider(null);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> tap(pos));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        openTab(0);
    }

    @Override public void onBackPressed() {
        if (!back.isEmpty()) go(back.pop(), false);
        else super.onBackPressed();
    }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }

    // ---------------------------------------------------------------- navigation
    private void openTab(int i) {
        back.clear();
        search.setVisibility(i == 3 ? View.VISIBLE : View.GONE);
        switch (i) {
            case 0: go(new Page(0, "home", "Suggestions for you", "home"), false); break;
            case 1: go(new Page(1, "new", "New from artists you follow", "new"), false); break;
            case 2: go(new Page(2, "library", "Your playlists", "library"), false); break;
            default:
                page = new Page(3, "search", "Search");
                showTabs(3);
                title.setText("Search");
                rows.clear(); adapter.notifyDataSetChanged();
                search.requestFocus();
                getSystemService(InputMethodManager.class).showSoftInput(search, 0);
        }
    }

    private void open(Page p) { if (page != null) back.push(page); go(p, false); }

    private void go(Page p, boolean force) {
        page = p;
        showTabs(p.tab);
        search.setVisibility(p.tab == 3 && back.isEmpty() ? View.VISIBLE : View.GONE);
        title.setText((back.isEmpty() ? "" : "‹ ") + p.title);
        load(p, force);
    }

    private void showTabs(int t) {
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == t;
            tabViews[i].setTextColor(on ? PlayerControls.TEAL : DIM_RED);
            tabViews[i].setTypeface(com.termux.window.skin.Skin.font(), on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    /** Cached answer at once, then the helper (Termux python + ytmusicapi) in the background. */
    private void load(Page p, boolean force) {
        if (p.args.length == 0) return;
        int gen = ++generation;
        File cache = new File(getCacheDir(), "ytm-" + p.key.replaceAll("[^A-Za-z0-9_-]", "_") + ".json");
        JSONObject cached = readJson(cache);
        show(cached);
        list.setSelection(0);
        boolean fresh = cached != null && "new".equals(p.key) && System.currentTimeMillis() - cache.lastModified() < NEW_MAX_AGE_MS;
        if (fresh && !force) { state.setText(""); return; }
        state.setText(cached == null ? ("new".equals(p.key) ? "checking your artists…" : "loading…") : "refreshing…");
        io.execute(() -> {
            JSONObject got = runHelper(p.args);
            main.post(() -> {
                if (gen != generation || isFinishing()) return;
                if (got == null || got.has("error")) {
                    state.setText("offline");
                    String e = got == null ? "helper did not answer" : got.optString("error");
                    if (cached == null) Toast.makeText(this, "YouTube Music: " + e, Toast.LENGTH_LONG).show();
                    return;
                }
                state.setText(got.has("following") ? got.optInt("following") + " artists" : "");
                writeJson(cache, got);
                int first = list.getFirstVisiblePosition();
                show(got);
                if (cached != null) list.setSelection(first);   // a refresh keeps the scroll position
            });
        });
    }

    private void show(JSONObject o) {
        rows.clear();
        JSONArray a = o == null ? null : o.optJSONArray("items");
        if (a != null) for (int i = 0; i < a.length(); i++) rows.add(a.optJSONObject(i));
        adapter.notifyDataSetChanged();
    }

    private void tap(int pos) {
        JSONObject r = rows.get(pos);
        String type = r.optString("type"), id = r.optString("id"), name = r.optString("title");
        switch (type) {
            case "header": return;
            case "album": case "single": open(new Page(page.tab, "album-" + id, name, "album", id)); return;
            case "artist": open(new Page(page.tab, "artist-" + id, name, "artist", id)); return;
            case "playlist": open(new Page(page.tab, "pl-" + id, name, "playlist", id, "500")); return;
            case "song": playFrom(pos); return;
            default:
        }
    }

    /** Play the tapped song, queue the songs after it up to the next section header. */
    private void playFrom(int pos) {
        JSONObject r = rows.get(pos);
        ArrayList<String> rest = new ArrayList<>();
        for (int i = pos + 1; i < rows.size(); i++) {
            JSONObject x = rows.get(i);
            if ("header".equals(x.optString("type"))) break;
            if ("song".equals(x.optString("type"))) rest.add(url(x.optString("id")));
        }
        startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY)
                .putExtra("uri", url(r.optString("id"))).putExtra("audio_only", true).putStringArrayListExtra("queue", rest));
        Toast.makeText(this, "▶ " + r.optString("title") + (rest.isEmpty() ? "" : "  (+" + rest.size() + " queued)"),
                Toast.LENGTH_SHORT).show();
    }

    private static String url(String videoId) { return "https://music.youtube.com/watch?v=" + videoId; }

    // ---------------------------------------------------------------- helper process
    private JSONObject runHelper(String[] args) {
        String cfg = FloatMpvConfig.ensure(this);
        if (cfg == null) return null;
        List<String> cmd = new ArrayList<>();
        cmd.add(PREFIX + "/bin/python");
        cmd.add(cfg + "/ytm.py");
        for (String a : args) cmd.add(a);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("HOME", HOME);
            pb.environment().put("PREFIX", PREFIX);
            pb.environment().put("TMPDIR", PREFIX + "/tmp");
            pb.environment().put("PATH", PREFIX + "/bin:" + System.getenv("PATH"));
            pb.environment().put("LD_LIBRARY_PATH", PREFIX + "/lib");
            pb.environment().put("LANG", "en_US.UTF-8");
            pb.redirectError(new File(PREFIX + "/tmp/float-ytm.err"));
            Process p = pb.start();
            byte[] out = readAll(p.getInputStream());
            if (!p.waitFor(150, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return null; }
            return new JSONObject(new String(out, StandardCharsets.UTF_8));
        } catch (Exception e) {
            android.util.Log.w(PlayerService.TAG, "ytm helper: " + e);
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
        return o.toByteArray();
    }

    private static JSONObject readJson(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) { return new JSONObject(new String(readAll(in), StandardCharsets.UTF_8)); }
        catch (Exception e) { return null; }
    }

    private static void writeJson(File f, JSONObject o) {
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(o.toString().getBytes(StandardCharsets.UTF_8)); }
        catch (Exception ignored) {}
    }

    // ---------------------------------------------------------------- rows
    private final class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int p) { return rows.get(p); }
        @Override public long getItemId(int p) { return p; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int p) { return "header".equals(rows.get(p).optString("type")) ? 0 : 1; }
        @Override public boolean isEnabled(int p) { return getItemViewType(p) == 1; }
        @Override public View getView(int pos, View v, ViewGroup parent) {
            JSONObject o = rows.get(pos);
            if (getItemViewType(pos) == 0) {
                TextView h = v instanceof TextView ? (TextView) v : label("", 14, RED);
                h.setTypeface(com.termux.window.skin.Skin.font(), Typeface.BOLD);
                h.setPadding(dp(20), dp(14), dp(16), dp(4));
                h.setText(o.optString("title"));
                return h;
            }
            Row r = v instanceof Row ? (Row) v : new Row(YtmActivity.this);
            r.bind(o);
            return r;
        }
    }

    private final class Row extends LinearLayout {
        final ImageView thumb = new ImageView(getContext());
        final TextView name = label("", 15, TEXT), sub = label("", 12, DIM_RED), kind = label("", 10, 0x9966FFE8);
        String url;

        Row(Context c) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16), dp(6), dp(12), dp(6));
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(thumb, new LayoutParams(dp(48), dp(48)));
            LinearLayout t = new LinearLayout(c);
            t.setOrientation(VERTICAL);
            t.setPadding(dp(14), 0, dp(6), 0);
            name.setSingleLine(true); name.setEllipsize(TextUtils.TruncateAt.END);
            sub.setSingleLine(true); sub.setEllipsize(TextUtils.TruncateAt.END);
            t.addView(name); t.addView(sub);
            addView(t, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            addView(kind);
        }

        void bind(JSONObject o) {
            String type = o.optString("type");
            name.setText(o.optString("title"));
            String s = o.optString("sub", "");
            int d = o.optInt("dur", 0);
            if ("song".equals(type) && d > 0) s = (s.isEmpty() ? "" : s + " · ") + PlayerControls.fmt(d);
            sub.setText("null".equals(s) ? "" : s);
            kind.setText("song".equals(type) ? "" : type);
            String u = o.optString("thumb", null);
            if ("null".equals(u)) u = null;
            url = u;
            Bitmap hit = u == null ? null : THUMBS.get(u);
            if (hit != null) { thumb.setImageTintList(null); thumb.setImageBitmap(hit); return; }
            thumb.setImageResource(R.drawable.ic_music_note);
            thumb.setImageTintList(ColorStateList.valueOf(0x5566FFE8));
            if (u == null) return;
            final String fu = u;
            io.execute(() -> {
                Bitmap bmp = fetch(fu);
                if (bmp != null) THUMBS.put(fu, bmp);
                main.post(() -> { if (bmp != null && fu.equals(url)) { thumb.setImageTintList(null); thumb.setImageBitmap(bmp); } });
            });
        }
    }

    private static Bitmap fetch(String u) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(8000);
            try (InputStream in = c.getInputStream()) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeStream(in, null, o);
            } finally { c.disconnect(); }
        } catch (Exception e) { return null; }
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

    private android.graphics.drawable.Drawable ripple() {
        TypedArray a = obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackground});
        android.graphics.drawable.Drawable d = a.getDrawable(0);
        a.recycle();
        return d;
    }

    private ImageButton iconButton(int icon, String desc, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setContentDescription(desc);
        b.setImageTintList(ColorStateList.valueOf(RED));
        TypedArray a = obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackgroundBorderless});
        b.setBackground(a.getDrawable(0));
        a.recycle();
        b.setPadding(dp(10), dp(12), dp(10), dp(12));
        b.setOnClickListener(l);
        return b;
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
