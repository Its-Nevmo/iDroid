// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.function.Supplier;

/**
 * iOS's modes follow Android's, while iOS is on the screen and whenever it comes back:
 * <ul>
 * <li>the ring/silent switch, Android's ringer mode (silent or vibrate: silent). The switch is
 * a HID event over the panel link, like the buttons; the ringer module of the host bridges'
 * daemon (guest/hostd/ringer.m) says where iOS has it. Which way the event's down goes is
 * learnt: when iOS answers a change the wrong way round, the other way is kept from then on;</li>
 * <li>Low Power Mode, Android's battery saver (guest/hostd/lowpower.m);</li>
 * <li>Do Not Disturb, Android's (any interruption filter but "all"; guest/hostd/focus.m).</li>
 * </ul>
 * Between Android's changes, what the user sets in iOS stays.
 */
final class SystemModes implements HostBridge.Handler {
    private static final String TAG = "iDroid";
    private static final long ANSWER_MS = 3000;  // how long iOS may take to move the switch

    private final Context context;
    private final HostBridge host;
    private final Supplier<PanelLink> link;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean wantSilent;
    private int iosSilent = -1;   // where iOS has the switch, as last said; -1: not yet
    private long sentAt;          // when the switch was last moved (uptime ms); 0: not waiting
    private boolean flipped;      // the down direction was learnt in this process already

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (AudioManager.RINGER_MODE_CHANGED_ACTION.equals(a)) ringer();
            else if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(a)) powerSave();
            else if (NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED.equals(a)) dnd();
        }
    };

    SystemModes(Context c, HostBridge host, Supplier<PanelLink> link) {
        context = c;
        this.host = host;
        this.link = link;
        prefs = c.getSharedPreferences("modes", Context.MODE_PRIVATE);
        host.on("ringer", this);
    }

    void start() {
        IntentFilter f = new IntentFilter();
        f.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        f.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        f.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        context.registerReceiver(receiver, f);
        ringer();
        powerSave();
        dnd();
    }

    void stop() {
        context.unregisterReceiver(receiver);
        main.removeCallbacksAndMessages(null);
    }

    private void powerSave() {
        PowerManager pm = context.getSystemService(PowerManager.class);
        if (pm != null) host.write("lowpower", pm.isPowerSaveMode() ? "1 on\n" : "1 off\n");
    }

    private void dnd() {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        int filter = nm.getCurrentInterruptionFilter();
        boolean on = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN;
        host.write("dnd", on ? "1 on\n" : "1 off\n");
    }

    private void ringer() {
        AudioManager am = context.getSystemService(AudioManager.class);
        if (am == null) return;
        boolean silent = am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL;
        boolean changed = silent != wantSilent;
        wantSilent = silent;
        if (changed || iosSilent >= 0 && (iosSilent == 1) != wantSilent) move();
    }

    /** Moves iOS's switch to where Android's ringer is. */
    private void move() {
        PanelLink l = link.get();
        if (l == null || !l.connected()) return;  // the ringer module's next word tries again
        boolean downIsSilent = prefs.getBoolean("down-is-silent", true);
        l.key(PanelLink.PAGE_TELEPHONY, PanelLink.USAGE_RING_ENABLE, downIsSilent == wantSilent);
        sentAt = SystemClock.uptimeMillis();
        main.removeCallbacksAndMessages(null);
        main.postDelayed(() -> {
            String text = host.read("ringer");
            if (sentAt != 0 && text != null) onText(text);
            if (sentAt != 0 && SystemClock.uptimeMillis() - sentAt >= ANSWER_MS) {
                Log.w(TAG, "ringer: iOS did not move its switch to " + (wantSilent ? "silent" : "ring"));
                sentAt = 0;
            }
        }, ANSWER_MS);
    }

    /** The ringer module: "1 SILENT STATE". Called on the observer's thread or the main one. */
    @Override
    public void onText(String text) {
        main.post(() -> {
            String[] f = text.split("\\s+");
            if (f.length < 2 || !f[0].equals("1")) return;
            int now = f[1].equals("1") ? 1 : 0;
            boolean moved = iosSilent >= 0 && now != iosSilent;
            iosSilent = now;
            if ((now == 1) == wantSilent) {
                sentAt = 0;
                return;
            }
            long since = SystemClock.uptimeMillis() - sentAt;
            if (sentAt != 0 && since < ANSWER_MS && moved && !flipped) {
                // It moved, the other way: its down is the other position.
                flipped = true;
                boolean downIsSilent = !prefs.getBoolean("down-is-silent", true);
                prefs.edit().putBoolean("down-is-silent", downIsSilent).apply();
                Log.i(TAG, "ringer: the switch's down is " + (downIsSilent ? "silent" : "ring"));
                move();
            } else if (sentAt == 0) {
                move();  // iOS came up, or the link came back, elsewhere than Android's ringer
            }
        });
    }
}
