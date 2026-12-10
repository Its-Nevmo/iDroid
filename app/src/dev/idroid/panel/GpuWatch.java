// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Hardware rendering, watched. Where the device's Vulkan driver has no
 * VK_EXT_attachment_feedback_loop_layout, metal2vulkan refuses a pipeline that reads the
 * attachment it draws into. Some of those are Core Animation's, built at run time rather
 * than taken from its pipeline manifest, so the switches Gpu gives ikernel do not reach
 * them: backboardd builds one ("luma boost"), is refused, and aborts on the nil pipeline --
 * SpringBoard dies with it and launchd starts both again, forever, on the boot screen.
 *
 * This watch reads ikernel's log for that abort, and where it happens boots the same system
 * again on the CPU: the file `no-gpu` is what Gpu.start reads, and it stays until the
 * package is updated, so the next starts draw on the CPU from the first moment (slower, and
 * a system); a new package tries the GPU again (Gpu.noGpu).
 */
final class GpuWatch implements Runnable {
    private static final String TAG = "iDroid";
    /** backboardd's abort_with_payload, as ikernel writes it: `Metal failed to build render pipeline`. */
    private static final String ABORT = "Metal failed to build render pipeline";
    /** A system that has not said its Home Screen is up in this long is not going to. */
    private static final long PATIENCE = 120_000;

    private final Context app;
    private final PanelView panel;

    private GpuWatch(Context app, PanelView panel) {
        this.app = app;
        this.panel = panel;
    }

    /** Starts watching a boot that draws with the GPU; nothing where it draws on the CPU. */
    static void start(Context c, PanelView panel) {
        if (!Kernel.drawsWithGpu()) return;
        Thread watch = new Thread(new GpuWatch(c.getApplicationContext(), panel), "gpu-watch");
        watch.setDaemon(true);
        watch.start();
    }

    @Override
    public void run() {
        File home = Kernel.home(app), log = new File(home, "ikernel.log");
        long deadline = System.currentTimeMillis() + PATIENCE;
        while (System.currentTimeMillis() < deadline) {
            if (homeReady(home)) return;  // the system is up: nothing to fall back from
            if (says(log, ABORT)) {
                fallback(home);
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
        Log.i(TAG, "the GPU's boot said nothing either way");
    }

    /** iOS's Home Screen is up (HomeReady, which the boot forgets before it starts). */
    private static boolean homeReady(File home) {
        return new File(home, "root/private/var/idroid/home-ready").exists();
    }

    /** Once: the CPU for this device from now on, and the system booted again on it. */
    private void fallback(File home) {
        File f = new File(home, "no-gpu");
        try {
            if (!f.createNewFile()) return;  // said already
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                o.write(("auto " + Gpu.installStamp(app) + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot write no-gpu: staying on the boot screen", e);
            return;
        }
        Log.w(TAG, "the GPU cannot build iOS's pipelines here: booting on the CPU (no-gpu)");
        panel.setStatus(app.getString(R.string.status_no_gpu), app.getString(R.string.status_no_gpu_detail));
        Kernel.reboot(app);  // boot() alone would find this one still running
    }

    /** Says `what` in the first 64 KiB of the log (it grows: the boot's own messages are there). */
    private static boolean says(File log, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            byte[] b = new byte[(int) Math.min(r.length(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;  // not written yet
        }
    }
}
