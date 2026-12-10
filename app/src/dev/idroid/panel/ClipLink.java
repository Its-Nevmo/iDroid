// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * This device's clipboard, as iOS's, both ways, for text: what is copied in Android can be
 * pasted in iOS and the other way round. Through two files in /private/var/idroid/clipboard
 * of the root: to-ios, written here, and from-ios, which the clipboard bridge in iOS
 * (guest/clipboard/idroid-pasteboardd.m, which has the format) writes. Runs while the screen
 * is shown: Android lets an app read the clipboard only while one of its windows has the focus,
 * so the clipboard is looked at as the window gets it and as it changes.
 *
 * Images go both ways too (to-ios-image, from-ios-image: PNG or JPEG bytes after the same
 * first line): an image copied in Android is sent as it is (PNG and JPEG) or as PNG; one copied
 * in iOS is put on Android's clipboard as a content URI of ClipImages. Off with
 * "clipboard-images" in files/guest-off (text still goes).
 */
final class ClipLink {
    private static final String TAG = "iDroid";
    private static final int MAX_TEXT = 1 << 20;  // as the bridge's
    private static final int MAX_IMAGE = 16 << 20;  // as the bridge's

    private final ClipboardManager clipboard;
    private final Context context;
    private final boolean images;
    private final File dir, toIos, fromIos, toIosImage, fromIosImage;
    private final Handler main = new Handler(Looper.getMainLooper());
    private FileObserver observer;
    private long outSeq, inSeq = -1, inImageSeq = -1;
    private String last;  // the text last moved, either way: not sent back
    private String lastImage;  // the URI of the image last moved, either way

    private final ClipboardManager.OnPrimaryClipChangedListener changed = this::toIos;

    ClipLink(Context c) {
        clipboard = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        context = c.getApplicationContext();
        dir = new File(Kernel.home(c), "root/private/var/idroid/clipboard");
        toIos = new File(dir, "to-ios");
        fromIos = new File(dir, "from-ios");
        toIosImage = new File(dir, "to-ios-image");
        fromIosImage = new File(dir, "from-ios-image");
        images = !GuestFiles.isOff(new File(Kernel.home(c), "root"), "clipboard-images");
    }

    void start() {
        if (clipboard == null || observer != null) return;
        dir.mkdirs();
        dir.setReadable(true, false);
        dir.setWritable(true, false);
        dir.setExecutable(true, false);
        // What iOS copied before this showing is not put over what Android has now.
        long[] seq = {inSeq};
        if (read(fromIos, seq) != null) inSeq = seq[0];
        long[] imageSeq = {inImageSeq};
        if (readImage(fromIosImage, imageSeq) != null) inImageSeq = imageSeq[0];
        // (The String constructor: the File one is Android 10's.)
        observer = new FileObserver(dir.getPath(), FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, String name) {
                if ("from-ios".equals(name)) main.post(ClipLink.this::fromIos);
                else if (images && "from-ios-image".equals(name)) main.post(ClipLink.this::imageFromIos);
            }
        };
        observer.startWatching();
        clipboard.addPrimaryClipChangedListener(changed);
        toIos();
    }

    void stop() {
        if (observer == null) return;
        observer.stopWatching();
        observer = null;
        clipboard.removePrimaryClipChangedListener(changed);
    }

    /** The window has the focus again: Android's clipboard can be read, and may be new. */
    void focused() {
        if (observer != null) toIos();
    }

    private void toIos() {
        String text;
        try {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence t = clip.getItemAt(0).getText();
            if (t == null) {
                Uri u = clip.getItemAt(0).getUri();
                ClipDescription d = clip.getDescription();
                if (images && u != null && d != null && d.hasMimeType("image/*")) imageToIos(u);
                return;
            }
            text = t.toString();
        } catch (SecurityException e) {  // not focused
            return;
        }
        if (text.equals(last) || text.length() > MAX_TEXT) return;
        last = text;
        lastImage = null;
        outSeq = Math.max(outSeq + 1, System.currentTimeMillis());
        write(toIos, outSeq, text);
    }

    private void fromIos() {
        if (observer == null) return;
        long[] seq = {inSeq};
        String text = read(fromIos, seq);
        if (text == null) return;
        inSeq = seq[0];
        if (text.equals(last)) return;
        last = text;
        lastImage = null;
        clipboard.setPrimaryClip(ClipData.newPlainText("iOS", text));
    }

    /** An image copied in Android, for iOS: on a thread, as reading it may take a while. */
    private void imageToIos(Uri u) {
        String key = u.toString();
        if (key.equals(lastImage) || ClipImages.AUTHORITY.equals(u.getAuthority())) return;
        lastImage = key;
        last = null;
        ContentResolver cr = context.getContentResolver();
        long seq = outSeq = Math.max(outSeq + 1, System.currentTimeMillis());
        new Thread(() -> {
            byte[] bytes = imageBytes(cr, u);
            if (bytes != null) writeBytes(toIosImage, seq, bytes);
        }, "clipboard-image").start();
    }

    /** PNG or JPEG bytes as they are; any other image Android can read, as PNG. */
    private static byte[] imageBytes(ContentResolver cr, Uri u) {
        byte[] raw;
        try (InputStream in = cr.openInputStream(u)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > MAX_IMAGE * 2) return null;
            }
            raw = out.toByteArray();
        } catch (IOException | SecurityException e) {
            return null;
        }
        boolean png = raw.length > 8 && (raw[0] & 0xff) == 0x89 && raw[1] == 'P' && raw[2] == 'N' && raw[3] == 'G';
        boolean jpeg = raw.length > 3 && (raw[0] & 0xff) == 0xFF && (raw[1] & 0xff) == 0xD8 && (raw[2] & 0xff) == 0xFF;
        if ((png || jpeg) && raw.length <= MAX_IMAGE) return raw;
        Bitmap b = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (b == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        b.recycle();
        return out.size() <= MAX_IMAGE ? out.toByteArray() : null;
    }

    private void imageFromIos() {
        if (observer == null) return;
        long[] seq = {inImageSeq};
        byte[] bytes = readImage(fromIosImage, seq);
        if (bytes == null) return;
        inImageSeq = seq[0];
        File out = ClipImages.dir(context);
        out.mkdirs();
        File[] old = out.listFiles();
        if (old != null) for (File f : old) f.delete();
        File f = new File(out, "ios-" + seq[0] + ".png");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(bytes);
        } catch (IOException e) {
            Log.w(TAG, "cannot keep iOS's copied image", e);
            return;
        }
        Uri u = ClipImages.uri(f);
        lastImage = u.toString();
        last = null;
        clipboard.setPrimaryClip(new ClipData("iOS", new String[] {"image/png"}, new ClipData.Item(u)));
    }

    /** The bytes after the first line of an image file as the bridge writes it; as read(). */
    private static byte[] readImage(File f, long[] seq) {
        if (!f.isFile() || f.length() > MAX_IMAGE + 64) return null;
        byte[] all;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            all = out.toByteArray();
        } catch (IOException e) {
            return null;
        }
        int nl = 0;
        while (nl < all.length && nl < 64 && all[nl] != '\n') nl++;
        if (nl == all.length || nl == 64) return null;
        String[] head = new String(all, 0, nl, StandardCharsets.US_ASCII).trim().split(" ");
        long s;
        try {
            if (head.length != 2 || !head[0].equals("1")) return null;
            s = Long.parseLong(head[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (s == seq[0]) return null;
        seq[0] = s;
        return java.util.Arrays.copyOfRange(all, nl + 1, all.length);
    }

    private static void writeBytes(File f, long seq, byte[] bytes) {
        File fresh = new File(f.getPath() + ".new");
        try {
            try (FileOutputStream out = new FileOutputStream(fresh)) {
                out.write(("1 " + seq + "\n").getBytes(StandardCharsets.US_ASCII));
                out.write(bytes);
            }
            fresh.setReadable(true, false);
            fresh.setWritable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot hand the clipboard's image to iOS", e);
        }
    }

    /** Text for iOS's clipboard now, from outside a showing (SendActivity): the bridge takes it as it runs. */
    static void send(Context c, String text) {
        File dir = new File(Kernel.home(c), "root/private/var/idroid/clipboard");
        dir.mkdirs();
        dir.setReadable(true, false);
        dir.setWritable(true, false);
        dir.setExecutable(true, false);
        write(new File(dir, "to-ios"), System.currentTimeMillis(), text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text);
    }

    /** The text of a file as the bridge writes it; null where none, or its SEQ is seq[0] (then set). */
    private static String read(File f, long[] seq) {
        if (!f.isFile() || f.length() > MAX_TEXT + 64) return null;
        byte[] all;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            all = out.toByteArray();
        } catch (IOException e) {
            return null;
        }
        int nl = 0;
        while (nl < all.length && all[nl] != '\n') nl++;
        if (nl == all.length) return null;
        String[] head = new String(all, 0, nl, StandardCharsets.US_ASCII).trim().split(" ");
        long s;
        try {
            if (head.length != 2 || !head[0].equals("1")) return null;
            s = Long.parseLong(head[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (s == seq[0]) return null;
        seq[0] = s;
        return new String(all, nl + 1, all.length - nl - 1, StandardCharsets.UTF_8);
    }

    private static void write(File f, long seq, String text) {
        File fresh = new File(f.getPath() + ".new");
        try {
            try (FileOutputStream out = new FileOutputStream(fresh)) {
                out.write(("1 " + seq + "\n").getBytes(StandardCharsets.US_ASCII));
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            fresh.setWritable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot hand the clipboard to iOS", e);
        }
    }
}
