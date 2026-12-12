// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * iOS to Android, for any file: iOS's Files app has a folder "Send to Android" in On My iPhone
 * (made here once iOS has made On My iPhone); what is saved or moved there (Share > Save to
 * Files, from any app) goes to Android's Download/iOS folder, is taken out of the folder, and is
 * announced with a notification that opens it. A look every few seconds, for the life of the
 * app's process; a file is taken once its size and time have held for one look and no process
 * has it open (closed). It is removed only if it did not change while it was copied. Safari's
 * downloads are copied there as well (copyDownloads). Each look also tells Android when the
 * Files roots change (IosFiles.rootsChanged).
 */
final class SendToAndroid {
    private static final String TAG = "iDroid";
    static final String FOLDER = "Send to Android";
    private static final long PERIOD_MS = 3000;
    private static final String CHANNEL = "ios-files";
    private static SendToAndroid instance;

    private final Context context;
    private final Map<String, String> sizes = new HashMap<>();  // path: "size time" at the last look
    private Handler handler;
    private String roots;  // IosFiles.rootsState at the last look

    private SendToAndroid(Context c) {
        context = c.getApplicationContext();
    }

    static synchronized void start(Context c) {
        if (instance != null || android.os.Build.VERSION.SDK_INT < 29) return;
        instance = new SendToAndroid(c);
        HandlerThread t = new HandlerThread("send-to-android");
        t.start();
        instance.handler = new Handler(t.getLooper());
        instance.handler.post(instance::look);
    }

    private static String version(File f) {
        return f.length() + " " + f.lastModified();
    }

    /** Whether f has held its size and time since the last look (and is not empty, for a download). */
    private boolean settled(File f) {
        String now = version(f);
        String before = sizes.put(f.getPath(), now);
        return now.equals(before);
    }

    /**
     * Whether a process has f open: iOS's processes are this app's uid, so their descriptors
     * are readable in /proc. False where /proc cannot be read (then settled() alone decides).
     */
    private static boolean open(File f) {
        String path;
        try {
            path = f.getCanonicalPath();
        } catch (IOException e) {
            return true;
        }
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return false;
        for (File p : procs) {
            String name = p.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            File[] fds = new File(p, "fd").listFiles();
            if (fds == null) continue;
            for (File fd : fds) {
                try {
                    if (path.equals(java.nio.file.Files.readSymbolicLink(fd.toPath()).toString())) return true;
                } catch (IOException | RuntimeException e) {
                    // gone meanwhile, or not ours
                }
            }
        }
        return false;
    }

    private void look() {
        try {
            String state = IosFiles.rootsState(context);
            if (!state.equals(roots)) {
                roots = state;
                IosFiles.rootsChanged(context);
            }
            File storage = IosFiles.localStorage(context);
            if (storage != null) {
                File dir = new File(storage, FOLDER);
                if (!dir.isDirectory() && dir.mkdirs()) {
                    dir.setReadable(true, false);
                    dir.setWritable(true, false);
                    dir.setExecutable(true, false);
                }
                File[] files = dir.listFiles(File::isFile);
                if (files != null) {
                    for (File f : files) {
                        if (f.getName().startsWith(".")) continue;
                        if (!settled(f) || open(f)) continue;  // still being written
                        String v = version(f);
                        Uri u = export(f);
                        if (u == null) continue;  // tried again next look
                        if (!v.equals(version(f)) || open(f)) {
                            // Written to while it was copied: the copy is not the file.
                            context.getContentResolver().delete(u, null, null);
                            continue;
                        }
                        sizes.remove(f.getPath());
                        if (!f.delete()) Log.w(TAG, "send to Android: cannot remove " + f);
                        announce(f.getName(), u);
                    }
                }
            }
            copyDownloads(storage != null ? new File(storage, "Downloads") : null);
        } catch (RuntimeException e) {
            Log.w(TAG, "send to Android: look failed", e);
        }
        handler.postDelayed(this::look, PERIOD_MS);
    }

    /**
     * Safari's downloads (On My iPhone/Downloads), copied to Download/iOS as they finish: files
     * there modified after the mark, once their size and time have held for one look and no
     * process has them open. They stay in iOS. The mark starts at the first look of a device
     * (whether or not Downloads exists yet) and moves only past files copied: one still being
     * written, or whose copy failed, keeps it behind, and the copies made past it are kept in
     * "done" so that they are not made again.
     */
    private void copyDownloads(File dir) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("send-to-android", Context.MODE_PRIVATE);
        String device = Device.current(context).name();
        String sinceKey = "downloads-since:" + device, doneKey = "downloads-done:" + device;
        long since = prefs.getLong(sinceKey, 0);
        if (since == 0) {
            prefs.edit().putLong(sinceKey, System.currentTimeMillis()).apply();
            return;
        }
        File[] files = dir != null ? dir.listFiles(File::isFile) : null;
        if (files == null) return;
        Set<String> done = new HashSet<>(prefs.getStringSet(doneKey, new HashSet<>()));
        long newest = since, waiting = Long.MAX_VALUE;  // waiting: the oldest file not yet copied
        for (File f : files) {
            long m = f.lastModified();
            if (f.getName().startsWith(".") || m <= since) continue;
            String key = f.getName() + "\n" + version(f);
            if (done.contains(key)) {
                newest = Math.max(newest, m);
                continue;
            }
            if (f.length() == 0 || !settled(f) || open(f)) {
                waiting = Math.min(waiting, m);
                continue;
            }
            Uri u = export(f);
            if (u == null || !key.equals(f.getName() + "\n" + version(f))) {
                if (u != null) context.getContentResolver().delete(u, null, null);
                waiting = Math.min(waiting, m);  // failed or changed: again at a later look
                continue;
            }
            sizes.remove(f.getPath());
            announce(f.getName(), u);
            done.add(key);
            newest = Math.max(newest, m);
        }
        long mark = waiting == Long.MAX_VALUE ? newest : Math.max(since, Math.min(newest, waiting - 1));
        // What the mark now covers needs no record.
        Set<String> kept = new HashSet<>();
        for (String k : done) {
            String[] parts = k.substring(k.indexOf('\n') + 1).split(" ");
            if (parts.length == 2 && Long.parseLong(parts[1]) > mark) kept.add(k);
        }
        prefs.edit().putLong(sinceKey, mark).putStringSet(doneKey, kept).apply();
    }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String m = dot < 0 ? null
                : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return m != null ? m : "application/octet-stream";
    }

    private Uri export(File f) {
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName());
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime(f.getName()));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/iOS");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri item = null;
        try {
            item = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (item == null) return null;
            try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(item)) {
                if (out == null) throw new IOException("no stream");
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(item, done, null, null);
            Log.i(TAG, "send to Android: " + f.getName());
            return item;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "send to Android: cannot copy " + f, e);
            if (item != null) cr.delete(item, null, null);
            return null;
        }
    }

    private void announce(String name, Uri u) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.send_to_android_channel),
                NotificationManager.IMPORTANCE_DEFAULT));
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(u, mime(name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(context, name.hashCode(), Intent.createChooser(view, name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(context.getString(R.string.send_to_android_received))
                .setContentText(name)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(("ios-file:" + name).hashCode(), n);
        } catch (SecurityException e) {
            Log.w(TAG, "send to Android: cannot notify", e);
        }
    }
}
