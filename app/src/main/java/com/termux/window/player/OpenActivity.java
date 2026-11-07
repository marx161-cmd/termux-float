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
        if (uri != null) {
            if ("content".equals(uri.getScheme())) {
                try {
                    ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
                    if (pfd != null) target = "fdclose://" + pfd.detachFd();
                } catch (Exception e) {
                    Log.e(PlayerService.TAG, "open " + uri + ": " + e);
                }
            } else if ("file".equals(uri.getScheme())) {
                target = uri.getPath();
            } else {
                target = uri.toString();       // http(s) etc.: mpv handles it
            }
        }
        Log.i(PlayerService.TAG, "VIEW " + uri + " -> " + target);
        if (target != null) {
            startService(new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_PLAY).putExtra("uri", target));
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
