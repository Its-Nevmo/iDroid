// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
 */
final class ClipLink {
    private static final String TAG = "iDroid";
    private static final int MAX_TEXT = 1 << 20;  // as the bridge's

    private final ClipboardManager clipboard;
    private final File dir, toIos, fromIos;
    private final Handler main = new Handler(Looper.getMainLooper());
    private FileObserver observer;
    private long outSeq, inSeq = -1;
    private String last;  // the text last moved, either way: not sent back

    private final ClipboardManager.OnPrimaryClipChangedListener changed = this::toIos;

    ClipLink(Context c) {
        clipboard = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        dir = new File(Kernel.home(c), "root/private/var/idroid/clipboard");
        toIos = new File(dir, "to-ios");
        fromIos = new File(dir, "from-ios");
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
        // (The String constructor: the File one is Android 10's.)
        observer = new FileObserver(dir.getPath(), FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, String name) {
                if ("from-ios".equals(name)) main.post(ClipLink.this::fromIos);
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
            if (t == null) return;
            text = t.toString();
        } catch (SecurityException e) {  // not focused
            return;
        }
        if (text.equals(last) || text.length() > MAX_TEXT) return;
        last = text;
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
        clipboard.setPrimaryClip(ClipData.newPlainText("iOS", text));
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
