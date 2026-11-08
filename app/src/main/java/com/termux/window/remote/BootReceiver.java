package com.termux.window.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Boot / app update -> start the comrade remote listener (a plain started service; foreground only with a card). */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        c.startService(new Intent(c, RemoteService.class).setAction(RemoteService.ACTION_REMOTE_ON));
    }
}
