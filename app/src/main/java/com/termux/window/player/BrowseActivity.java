package com.termux.window.player;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.window.R;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The player's own file browser (scope 2026-11-08): tabs Videos (/sdcard/Movies), Music (/sdcard/Music) and
 * Favorites; plain folder listing, no media library / scanning. Tap a video = play it; tap a song (Music tab) = play
 * Tap a file = play it and queue the rest of its folder (videos and music alike, user 2026-11-08); ▶ on a folder =
 * play the whole folder incl. subfolders; long-press = add to the queue; star = favorite (files and folders).
 * Same see-through Material look as the player controls (dark scrim for legibility).
 */
public class BrowseActivity extends Activity {
    static final File MOVIES = new File("/sdcard/Movies"), MUSIC = new File("/sdcard/Music");
    static final Set<String> MEDIA = new HashSet<>(Arrays.asList(
            "mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "m2ts", "mpg", "mpeg", "wmv", "flv", "3gp",
            "mp3", "flac", "opus", "ogg", "oga", "m4a", "aac", "wav", "wma", "alac", "ape", "aiff", "mka"));
    private static final int TAB_VIDEOS = 0, TAB_MUSIC = 1, TAB_FAVS = 2;

    private int tab;
    private File dir;                      // current folder (null on the Favorites tab root)
    private final List<File> items = new ArrayList<>();
    private TextView[] tabViews;
    private TextView path;
    private ListView list;
    private Adapter adapter;
    private Favorites favs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        favs = new Favorites(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xB3000000);              // see-through, dark enough to read (cyberpunk skin)
        root.setPadding(0, dp(40), 0, dp(16));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setPadding(dp(8), 0, dp(4), 0);
        tabs.setBackground(new com.termux.window.skin.CutPanel(getResources().getDisplayMetrics().density));
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"Videos", "Music", "★ Favorites"};
        tabViews = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            TextView t = new TextView(this);
            t.setText(names[i]);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t.setTypeface(com.termux.window.skin.Skin.font());
            t.setPadding(dp(12), dp(12), dp(12), dp(12));
            t.setBackground(ripple(false));
            final int idx = i;
            t.setOnClickListener(v -> openTab(idx));
            t.setId(i == 0 ? R.id.browse_tab_videos : i == 1 ? R.id.browse_tab_music : R.id.browse_tab_favs);
            tabViews[i] = t;
            tabs.addView(t);
        }
        View spacer = new View(this);
        tabs.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        ImageButton close = iconButton(R.drawable.ic_close, "Close", v -> finish());
        close.setId(R.id.browse_close);
        tabs.addView(close);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.setMargins(dp(12), 0, dp(12), dp(8));
        root.addView(tabs, tl);

        path = new TextView(this);
        path.setTextColor(0x9966FFE8);
        path.setTypeface(com.termux.window.skin.Skin.font());
        path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        path.setPadding(dp(20), 0, dp(20), dp(8));
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.START);
        root.addView(path);

        list = new ListView(this);
        list.setDivider(null);
        list.setId(R.id.browse_list);
        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> open(items.get(pos)));
        list.setOnItemLongClickListener((p, v, pos, id) -> { enqueue(items.get(pos)); return true; });
        // (no neko here any more: one unified neko lives in shaderfx since 2026-11-11)
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        String start = getIntent().getStringExtra("dir");      // tests / shortcuts
        if (start != null) { tab = start.startsWith(MUSIC.getPath()) ? TAB_MUSIC : TAB_VIDEOS; show(new File(start)); }
        else openTab(PlayerService.get() != null && PlayerService.get().videoAspect() <= 0 && PlayerService.get().isLoaded()
                ? TAB_MUSIC : TAB_VIDEOS);
    }

    private void openTab(int t) {
        // 0.29.0 (2026-11-26): the phone keeps no music; the Music tab = comrade's library streamed over Samba, played
        // by THIS phone (ComradeActivity's local face). /sdcard/Music still opens here when it has files again.
        if (t == TAB_MUSIC && isEmptyDir(MUSIC)) {
            startActivity(new Intent(this, ComradeActivity.class).putExtra("local", true));
            overridePendingTransition(0, 0);
            return;
        }
        tab = t;
        if (t == TAB_FAVS) show(null); else show(t == TAB_MUSIC ? MUSIC : MOVIES);
    }

    private static boolean isEmptyDir(File d) {
        String[] l = d.list();
        if (l == null) return true;
        for (String n : l) if (!n.startsWith(".")) return false;
        return true;
    }

    /** dir null = the Favorites list. */
    private void show(File d) {
        dir = d;
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == tab;
            tabViews[i].setTextColor(on ? PlayerControls.TEAL : 0xB3FF0062);
            tabViews[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }
        items.clear();
        if (d == null) {
            path.setText("Favorites");
            for (String p : favs.all()) items.add(new File(p));
        } else {
            path.setText(d.getPath());
            File[] fs = d.listFiles();
            if (fs != null) {
                List<File> dirs = new ArrayList<>(), files = new ArrayList<>();
                for (File f : fs) {
                    if (f.getName().startsWith(".")) continue;
                    if (f.isDirectory()) dirs.add(f);
                    else if (isMedia(f)) files.add(f);
                }
                dirs.sort((a, c) -> a.getName().compareToIgnoreCase(c.getName()));
                files.sort((a, c) -> a.getName().compareToIgnoreCase(c.getName()));
                items.addAll(dirs); items.addAll(files);
            }
        }
        adapter.notifyDataSetChanged();
        list.setSelection(0);
    }

    static boolean isMedia(File f) {
        String n = f.getName();
        int i = n.lastIndexOf('.');
        return i > 0 && MEDIA.contains(n.substring(i + 1).toLowerCase(Locale.ROOT));
    }

    private void open(File f) {
        if (f.isDirectory()) { show(f); return; }
        // the rest of the folder follows (album-style; videos too)
        List<String> rest = new ArrayList<>();
        File[] fs = f.getParentFile() != null ? f.getParentFile().listFiles() : null;
        if (fs != null) {
            Arrays.sort(fs, (a, c) -> a.getName().compareToIgnoreCase(c.getName()));
            boolean after = false;
            for (File g : fs) {
                if (after && g.isFile() && isMedia(g) && !g.getName().startsWith(".")) rest.add(g.getPath());
                if (g.equals(f)) after = true;
            }
        }
        play(f.getPath(), rest);
    }

    /** Whole folder incl. subfolders, in path order (Artist/Album/Track). */
    private void playFolder(File d) {
        List<String> all = new ArrayList<>();
        collect(d, all);
        if (all.isEmpty()) { Toast.makeText(this, "No media in " + d.getName(), Toast.LENGTH_SHORT).show(); return; }
        play(all.get(0), all.subList(1, all.size()));
    }

    static void collect(File d, List<String> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        Arrays.sort(fs, (a, c) -> a.getName().compareToIgnoreCase(c.getName()));
        for (File g : fs) {
            if (g.getName().startsWith(".")) continue;
            if (g.isDirectory()) collect(g, out);
            else if (isMedia(g)) out.add(g.getPath());
        }
    }

    private void play(String first, List<String> queue) {
        startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY).putExtra("uri", first)
                .putStringArrayListExtra("queue", new ArrayList<>(queue)));
        finish();
    }

    private void enqueue(File f) {
        PlayerService ps = PlayerService.get();
        List<String> add = new ArrayList<>();
        if (f.isDirectory()) collect(f, add); else add.add(f.getPath());
        if (add.isEmpty()) return;
        if (ps == null || !ps.isLoaded()) { play(add.get(0), add.subList(1, add.size())); return; }
        for (String p : add) ps.enqueue(p);
        Toast.makeText(this, "Queued: " + (add.size() == 1 ? f.getName() : add.size() + " files"), Toast.LENGTH_SHORT).show();
    }

    @Override public void onBackPressed() {
        File root = tab == TAB_MUSIC ? MUSIC : MOVIES;
        if (dir != null && !dir.equals(root) && tab != TAB_FAVS && dir.getParentFile() != null
                && dir.getPath().startsWith(root.getPath())) show(dir.getParentFile());
        else if (tab == TAB_FAVS && dir != null) show(null);
        else super.onBackPressed();
    }

    // ---- rows ----
    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override public View getView(int pos, View v, ViewGroup parent) {
            Row r = v instanceof Row ? (Row) v : new Row(BrowseActivity.this);
            r.bind(items.get(pos));
            return r;
        }
    }

    private final class Row extends LinearLayout {
        final ImageView icon = new ImageView(getContext());
        final int iconSmall = dp(24), iconCover = dp(44);
        final TextView name = new TextView(getContext());
        final ImageButton star, playAll;
        File file;

        Row(Context c) {
            super(c);
            setId(R.id.browse_row);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(20), dp(4), dp(8), dp(4));
            setMinimumHeight(dp(56));
            icon.setImageTintList(ColorStateList.valueOf(PlayerControls.TEAL));
            addView(icon, new LayoutParams(dp(24), dp(24)));
            name.setTextColor(0xFFE6FFFB);
            name.setTypeface(com.termux.window.skin.Skin.font());
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setPadding(dp(16), 0, dp(8), 0);
            addView(name, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            star = iconButton(R.drawable.ic_star_border, "Favorite", v -> {
                favs.toggle(file.getPath());
                bindStar();
                if (dir == null) show(null);            // un-starred on the Favorites tab: drop the row
            });
            star.setId(R.id.browse_star);
            star.setFocusable(false);                   // keep row clicks working in a ListView
            playAll = iconButton(R.drawable.ic_play, "Play folder", v -> playFolder(file));
            playAll.setId(R.id.browse_play_folder);
            playAll.setFocusable(false);
            addView(playAll);
            addView(star);
        }

        void bind(File f) {
            file = f;
            name.setText(dir == null ? f.getPath().replaceFirst("^/sdcard/", "") : f.getName());
            boolean audio = !f.isDirectory() && isAudio(f);
            showIcon(f.isDirectory() ? R.drawable.ic_folder : audio ? R.drawable.ic_music_note : R.drawable.ic_movie);
            // folder covers (user 2026-11-14): album folder = its .cover.jpg; artist folder = the first album's
            if (f.isDirectory()) Covers.load(f, bmp -> { if (bmp != null && f.equals(file)) showCover(bmp); });
            name.setAlpha(f.exists() ? 1f : 0.4f);      // a favorite that was moved/deleted
            playAll.setVisibility(f.isDirectory() ? VISIBLE : GONE);
            bindStar();
        }

        private void showIcon(int res) {
            icon.setImageResource(res);
            icon.setImageTintList(ColorStateList.valueOf(PlayerControls.TEAL));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            sizeIcon(iconSmall);
        }

        private void showCover(android.graphics.Bitmap b) {
            icon.setImageTintList(null);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            icon.setImageBitmap(b);
            sizeIcon(iconCover);
        }

        private void sizeIcon(int px) {
            LayoutParams lp = (LayoutParams) icon.getLayoutParams();
            if (lp.width != px) { lp.width = lp.height = px; icon.setLayoutParams(lp); }
        }

        void bindStar() {
            boolean on = favs.has(file.getPath());
            star.setImageResource(on ? R.drawable.ic_star : R.drawable.ic_star_border);
            star.setImageTintList(ColorStateList.valueOf(on ? PlayerControls.TEAL : 0x80FFFFFF));
            star.setContentDescription(on ? "Unfavorite" : "Favorite");
        }
    }

    /**
     * Folder pictures, read off the UI thread and cached: <dir>/.cover.jpg (hidden, so the gallery never indexes
     * it), else the first subfolder - in the browser's own order (name, case-insensitive, no dot folders) - that has
     * one. So an artist folder shows its first album's cover.
     */
    static final class Covers {
        interface Done { void on(android.graphics.Bitmap b); }
        private static final android.util.LruCache<String, android.graphics.Bitmap> CACHE =
                new android.util.LruCache<String, android.graphics.Bitmap>(8 << 20) {
                    @Override protected int sizeOf(String k, android.graphics.Bitmap b) { return b.getByteCount(); }
                };
        private static final Set<String> NONE = java.util.Collections.synchronizedSet(new HashSet<>());
        private static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newFixedThreadPool(2);
        private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

        static void load(File dir, Done d) {
            String k = dir.getPath();
            android.graphics.Bitmap hit = CACHE.get(k);
            if (hit != null) { d.on(hit); return; }
            if (NONE.contains(k)) return;
            IO.execute(() -> {
                android.graphics.Bitmap b = decode(find(dir));
                if (b != null) CACHE.put(k, b); else NONE.add(k);
                MAIN.post(() -> d.on(b));
            });
        }

        static File find(File dir) {
            File own = new File(dir, ".cover.jpg");
            if (own.isFile()) return own;
            File[] subs = dir.listFiles(f -> f.isDirectory() && !f.getName().startsWith("."));
            if (subs == null) return null;
            Arrays.sort(subs, (a, c) -> a.getName().compareToIgnoreCase(c.getName()));
            for (File s : subs) { File c = new File(s, ".cover.jpg"); if (c.isFile()) return c; }
            return null;
        }

        static android.graphics.Bitmap decode(File f) {
            if (f == null) return null;
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = 4;                       // 600 px covers -> 150 px, plenty for a 44 dp row icon
            return android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
        }
    }

    static boolean isAudio(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        for (String e : new String[]{".mp3", ".flac", ".opus", ".ogg", ".oga", ".m4a", ".aac", ".wav", ".wma", ".alac", ".ape", ".aiff", ".mka"})
            if (n.endsWith(e)) return true;
        return false;
    }

    // ---- helpers ----
    private ImageButton iconButton(int icon, String desc, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setContentDescription(desc);
        b.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        b.setBackground(ripple(true));
        int p = dp(12);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return b;
    }

    private android.graphics.drawable.Drawable ripple(boolean borderless) {
        TypedArray a = obtainStyledAttributes(new int[]{borderless ? android.R.attr.selectableItemBackgroundBorderless
                : android.R.attr.selectableItemBackground});
        android.graphics.drawable.Drawable d = a.getDrawable(0);
        a.recycle();
        return d;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** Starred paths, one per line in the app's files dir; order = when starred. */
    static final class Favorites {
        private final File file;
        private final LinkedHashSet<String> set = new LinkedHashSet<>();

        Favorites(Context c) {
            file = new File(c.getFilesDir(), "favorites.txt");
            try { for (String l : new String(java.nio.file.Files.readAllBytes(file.toPath())).split("\n")) if (!l.isEmpty()) set.add(l); }
            catch (java.io.IOException ignored) {}
        }

        boolean has(String p) { return set.contains(p); }
        List<String> all() { return new ArrayList<>(set); }

        void toggle(String p) {
            if (!set.remove(p)) set.add(p);
            try { java.nio.file.Files.write(file.toPath(), String.join("\n", set).getBytes()); }
            catch (java.io.IOException ignored) {}
        }
    }
}
