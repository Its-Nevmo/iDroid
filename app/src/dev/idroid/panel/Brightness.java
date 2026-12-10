// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.view.WindowManager;

/**
 * iOS's brightness as this window's: the brightness module of the host bridges'
 * daemon (guest/hostd/brightness.m, which has the format) writes iOS's slider, 0 to 1, as
 * it changes, and the window takes it while iOS is on the screen. Android's own setting
 * comes back when the app leaves the screen.
 */
final class Brightness implements HostBridge.Handler {
    static final String FILE = "brightness";
    /** Never darker than this: a window at 0 is too dark to find the slider again. */
    private static final float MIN = 0.02f;

    private final Activity activity;
    private long seq = -1;

    Brightness(Activity activity) {
        this.activity = activity;
    }

    @Override
    public void onText(String text) {
        String[] f = text.split("\\s+");
        if (f.length < 3 || !f[0].equals("1")) return;
        long s = Long.parseLong(f[1]);
        float level = Float.parseFloat(f[2]);
        if (s == seq || Float.isNaN(level)) return;
        seq = s;
        float value = Math.max(MIN, Math.min(1f, level));
        activity.runOnUiThread(() -> {
            WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
            if (lp.screenBrightness == value) return;
            lp.screenBrightness = value;
            activity.getWindow().setAttributes(lp);
        });
    }
}
