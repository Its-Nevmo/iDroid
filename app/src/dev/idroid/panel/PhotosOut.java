// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * New photos, screenshots and videos of iOS in Android's gallery: iOS keeps what its camera and
 * screenshots make in /private/var/mobile/Media/DCIM (100APPLE and on), a directory of the app
 * here; a look every few seconds, for the life of the app's process, copies what is new there
 * into Android's Pictures/iOS and Movies/iOS (MediaStore, Android 10 and later). A file is taken
 * once its size has held for one look. What was there when this first ran stays in iOS.
 */
final class PhotosOut {
    private static final String TAG = "iDroid";
    private static final long PERIOD_MS = 5000;
    private static PhotosOut instance;

    private final Context context;
    private final File dcim;
    private final SharedPreferences prefs;
    private final Map<String, Long> sizes = new HashMap<>();  // last look's size of each newer file
    /**
     * Each folder's modification time at its last listing: a folder no file was added to,
     * removed from or renamed into since, with no file of it still settling, is not listed
     * again (a library of thousands of photos was every file's stat each five seconds).
     */
    private final Map<String, Long> listed = new HashMap<>();
    private Handler handler;
    private long since;  // files modified after this (ms) are new

    private PhotosOut(Context c) {
        context = c.getApplicationContext();
        dcim = new File(Kernel.home(context), "root/private/var/mobile/Media/DCIM");
        prefs = context.getSharedPreferences("photos", Context.MODE_PRIVATE);
        since = prefs.getLong("since", 0);
        if (since == 0) {  // the first run: what is there now is not new
            since = System.currentTimeMillis();
            prefs.edit().putLong("since", since).apply();
        }
    }

    static synchronized void start(Context c) {
        if (instance != null || android.os.Build.VERSION.SDK_INT < 29) return;
        instance = new PhotosOut(c);
        HandlerThread t = new HandlerThread("photos-out");
        t.start();
        instance.handler = new Handler(t.getLooper());
        instance.handler.postDelayed(instance::look, PERIOD_MS);
    }

    private void look() {
        try {
            File[] dirs = dcim.listFiles(File::isDirectory);
            long newest = since;
            if (dirs != null) {
                for (File d : dirs) {
                    long dirTime = d.lastModified();
                    Long listedAt = listed.get(d.getPath());
                    if (listedAt != null && listedAt == dirTime && !settling(d)) continue;
                    listed.put(d.getPath(), dirTime);
                    File[] files = d.listFiles(File::isFile);
                    if (files == null) continue;
                    for (File f : files) {
                        long m = f.lastModified();
                        if (m <= since || kind(f.getName()) == null) continue;
                        Long before = sizes.put(f.getPath(), f.length());
                        if (before == null || before != f.length() || f.length() == 0) {
                            newest = -1;  // not settled: keep the mark where it is
                            continue;
                        }
                        if (export(f)) sizes.remove(f.getPath());
                        if (newest >= 0) newest = Math.max(newest, m);
                    }
                }
            }
            if (newest > since && sizes.isEmpty()) {
                since = newest;
                prefs.edit().putLong("since", since).apply();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "photos: look failed", e);
        }
        handler.postDelayed(this::look, PERIOD_MS);
    }

    /** Whether a file of folder `d` was still being written at the last look. */
    private boolean settling(File d) {
        String prefix = d.getPath() + File.separator;
        for (String path : sizes.keySet())
            if (path.startsWith(prefix)) return true;
        return false;
    }

    /** "image/png" and the like for a photo or video iOS makes; null for anything else. */
    private static String kind(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith(".")) return null;
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mp4")) return "video/mp4";
        return null;
    }

    private final java.util.Set<String> done = new java.util.HashSet<>();

    private boolean export(File f) {
        if (!done.add(f.getPath())) return true;
        String mime = kind(f.getName());
        boolean video = mime.startsWith("video/");
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, "iOS_" + f.getParentFile().getName() + "_" + f.getName());
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, video ? "Movies/iOS" : "Pictures/iOS");
        v.put(MediaStore.MediaColumns.DATE_TAKEN, f.lastModified());
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = video ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri item = null;
        try {
            item = cr.insert(collection, v);
            if (item == null) throw new IOException("MediaStore refused " + f.getName());
            try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(item)) {
                if (out == null) throw new IOException("no stream for " + item);
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(item, v, null, null);
            Log.i(TAG, "photos: " + f.getName() + " to Android's gallery");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "photos: cannot copy " + f, e);
            if (item != null) cr.delete(item, null, null);
            done.remove(f.getPath());
            return false;
        }
    }
}
