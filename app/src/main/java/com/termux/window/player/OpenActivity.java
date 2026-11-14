package com.termux.window.player;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

/**
 * Invisible ACTION_VIEW trampoline (MiXplorer & co). Hands the file to PlayerService and finishes at once, so it
 * never shows, never stays in recents, and never owns playback. content:// is opened HERE (where the caller's read
 * grant lives) and passed on as an fd: mpv plays "fdclose://N" and closes it. Same process, so the fd stays valid.
 */
public class OpenActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri uri = getIntent().getData();
        String target = null;
        if (Intent.ACTION_SEND.equals(getIntent().getAction())) {
            // shared text (YouTube's "Share", a browser page): the first http(s) link in it -> mpv + yt-dlp
            CharSequence text = getIntent().getCharSequenceExtra(Intent.EXTRA_TEXT);
            java.util.regex.Matcher m = text == null ? null
                    : java.util.regex.Pattern.compile("https?://[^\\s<>\"]+").matcher(text);
            if (m != null && m.find()) target = m.group();
            else android.widget.Toast.makeText(this, "Float: no link in the shared text", android.widget.Toast.LENGTH_SHORT).show();
            uri = null;
        }
        if (uri != null) {
            if ("content".equals(uri.getScheme())) {
                try {
                    ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
                    if (pfd != null) target = "fdclose://" + pfd.detachFd();
                } catch (Exception e) {
                    Log.e(PlayerService.TAG, "open " + uri + ": " + e);
                }
            } else if ("file".equals(uri.getScheme())) {
                target = sharedStoragePath(uri.getPath());
            } else if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                target = uri.toString();
            }
            // Anything else is refused: this activity is exported, and mpv runs as the system UID - "fdclose://",
            // "av://lavfi:" etc. from another app must never reach it (final review 2026-11-08).
        }
        Log.i(PlayerService.TAG, "VIEW " + uri + " -> " + target);
        // any user entry revives the comrade remote (a force-stop kills it with no restart; never reconfigures)
        startService(new Intent(this, com.termux.window.remote.RemoteService.class)
                .setAction(com.termux.window.remote.RemoteService.ACTION_REMOTE_ENSURE));
        if (target != null) {
            startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY).putExtra("uri", target));
        }
        finish();
        overridePendingTransition(0, 0);
    }

    /** file:// only for shared storage (canonical path, so "../" tricks don't escape). */
    private static String sharedStoragePath(String p) {
        if (p == null) return null;
        try {
            String c = new java.io.File(p).getCanonicalPath();
            if (c.startsWith("/sdcard/") || c.startsWith("/storage/") || c.startsWith("/data/media/")) return c;
        } catch (java.io.IOException ignored) {}
        Log.w(PlayerService.TAG, "refused file path " + p);
        return null;
    }
}
