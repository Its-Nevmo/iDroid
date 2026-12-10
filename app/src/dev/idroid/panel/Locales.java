// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;
import android.text.format.DateFormat;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

/**
 * This device's time zone, languages, region, clock format and appearance for iOS, before
 * each boot: `fwprep locale` (tools/fwprep/locale.go) writes the ones Android has changed
 * since it last wrote them, so a choice made in iOS's own Settings stays until Android's
 * changes. Without it iOS runs on UTC, in US English.
 */
final class Locales {
    private static final String TAG = "iDroid";

    private Locales() { }

    static void apply(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists() || GuestFiles.isOff(root, "locale")) return;
        List<String> cmd = new ArrayList<>();
        cmd.add(fwprep.getPath());
        cmd.add("locale");
        cmd.add("-root");
        cmd.add(root.getPath());
        cmd.add("-timezone");
        cmd.add(TimeZone.getDefault().getID());
        Locale l = Locale.getDefault();
        cmd.add("-locale");
        cmd.add(iosLocale(l));
        StringBuilder langs = new StringBuilder();
        LocaleList all = LocaleList.getDefault();
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) langs.append(',');
            langs.append(all.get(i).toLanguageTag());
        }
        if (langs.length() > 0) {
            cmd.add("-languages");
            cmd.add(langs.toString());
        }
        cmd.add("-hour24");
        cmd.add(DateFormat.is24HourFormat(c) ? "yes" : "no");
        int night = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (night != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            cmd.add("-dark");
            cmd.add(night == Configuration.UI_MODE_NIGHT_YES ? "yes" : "no");
        }
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-locale.log"))
                    .start();
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep locale failed (files/fwprep-locale.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot hand Android's locale to iOS", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** iOS's AppleLocale: language, script, region as en_US or zh-Hans_CN. */
    static String iosLocale(Locale l) {
        String s = l.getLanguage().isEmpty() ? "en" : l.getLanguage();
        if (!l.getScript().isEmpty()) s += "-" + l.getScript();
        if (!l.getCountry().isEmpty()) s += "_" + l.getCountry();
        return s;
    }
}
