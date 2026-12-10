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
import java.util.Locale;
import java.util.Map;

/**
 * iOS to Android, for any file: iOS's Files app has a folder "Send to Android" in On My iPhone
 * (made here once iOS has made On My iPhone); what is saved or moved there (Share > Save to
 * Files, from any app) goes to Android's Download/iOS folder, is taken out of the folder, and is
 * announced with a notification that opens it. A look every few seconds, for the life of the
 * app's process; a file is taken once its size has held for one look. Off with "sendtoandroid"
 * in files/guest-off. Safari's downloads are copied there as well (copyDownloads; off with
 * "downloads").
 */
final class SendToAndroid {
    private static final String TAG = "iDroid";
    static final String FOLDER = "Send to Android";
    private static final long PERIOD_MS = 3000;
    private static final String CHANNEL = "ios-files";
    private static SendToAndroid instance;

    private final Context context;
    private final Map<String, Long> sizes = new HashMap<>();
    private boolean downloads;  // Safari's downloads are copied too
    private Handler handler;

    private SendToAndroid(Context c) {
        context = c.getApplicationContext();
    }

    static synchronized void start(Context c) {
        if (instance != null || android.os.Build.VERSION.SDK_INT < 29) return;
        if (GuestFiles.isOff(new File(Kernel.home(c), "root"), "sendtoandroid")) return;
        instance = new SendToAndroid(c);
        instance.downloads = !GuestFiles.isOff(new File(Kernel.home(c), "root"), "downloads");
        HandlerThread t = new HandlerThread("send-to-android");
        t.start();
        instance.handler = new Handler(t.getLooper());
        instance.handler.post(instance::look);
    }

    private void look() {
        try {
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
                        Long before = sizes.put(f.getPath(), f.length());
                        if (before == null || before != f.length()) continue;  // still being written
                        sizes.remove(f.getPath());
                        Uri u = export(f);
                        if (u != null) {
                            if (!f.delete()) Log.w(TAG, "send to Android: cannot remove " + f);
                            announce(f.getName(), u);
                        }
                    }
                }
            }
            if (storage != null && downloads) copyDownloads(new File(storage, "Downloads"));
        } catch (RuntimeException e) {
            Log.w(TAG, "send to Android: look failed", e);
        }
        handler.postDelayed(this::look, PERIOD_MS);
    }

    /**
     * Safari's downloads (On My iPhone/Downloads), copied to Download/iOS as they finish: files
     * there modified after the mark (set to the first run's time), once their size has held for
     * one look. They stay in iOS.
     */
    private void copyDownloads(File dir) {
        File[] files = dir.listFiles(File::isFile);
        if (files == null) return;
        android.content.SharedPreferences prefs = context.getSharedPreferences("send-to-android", Context.MODE_PRIVATE);
        long since = prefs.getLong("downloads-since", 0);
        if (since == 0) {
            prefs.edit().putLong("downloads-since", System.currentTimeMillis()).apply();
            return;
        }
        long newest = since;
        boolean settling = false;
        for (File f : files) {
            long m = f.lastModified();
            if (f.getName().startsWith(".") || m <= since) continue;
            Long before = sizes.put(f.getPath(), f.length());
            if (before == null || before != f.length() || f.length() == 0) {
                settling = true;
                continue;
            }
            sizes.remove(f.getPath());
            Uri u = export(f);
            if (u != null) announce(f.getName(), u);
            newest = Math.max(newest, m);
        }
        if (!settling && newest > since) prefs.edit().putLong("downloads-since", newest).apply();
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
