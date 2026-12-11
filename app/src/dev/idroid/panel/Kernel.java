// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static Process process;  // the first ikernel process (launchd), if this app process started it
    // This system's first boot (a new Data volume) is drawn on the CPU: on the GPU it stops at
    // the Apple logo (seen on the Adreno 750: backboardd draws three frames, then nothing),
    // while every later boot of the same volume comes up on the GPU. HomeReady restarts it on
    // the GPU once its Home Screen is up.
    private static boolean firstBootOnCpu;
    private static boolean gpu;  // this boot draws with the GPU's host (Gpu), not on the CPU

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static File home(Context c) {
        return c.getFilesDir();
    }

    /** Does the boot under way draw with the GPU's host, rather than on the CPU? */
    static boolean drawsWithGpu() {
        return gpu;
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (process != null && process.isAlive()) return State.RUNNING;
        if (panelAnswers()) return State.RUNNING;
        killAll();  // what is left of a boot that no longer serves the panel
        File home = home(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        cmd.add("--wifi-socket");
        cmd.add(WifiLink.socketPath(c).getPath());
        GuestFiles.install(c, new File(home, "root"));  // the speaker's driver, the app installer, an 8-bit framebuffer
        Locales.apply(c, new File(home, "root"));  // Android's time zone, languages, clock format
        firstBootOnCpu = Setup.firstBoot(c) && Gpu.wanted(c, home);
        if (firstBootOnCpu) Log.i(TAG, "first boot of this Data volume: on the CPU, then again on the GPU");
        java.util.List<String> hardware = firstBootOnCpu ? java.util.Collections.<String>emptyList()
                : Gpu.start(c, home);  // hardware rendering, where the GPU's host starts
        gpu = !hardware.isEmpty();
        cmd.addAll(hardware);
        if (hardware.isEmpty()) {
            // Drawn on the CPU, going Home from an app can abort backboardd ("found !=
            // slist->end ()", push_surface, ogl-context.cpp, under
            // CA::OGL::AsynchronousNode::retain_surface), and SpringBoard starts again. It
            // depends on timing: a Pixel 6 whose shared cache traps on few PAC instructions
            // aborts every time, the same phone kept busy does not. Without Core Animation's
            // asynchronous layers the path is not taken. Like the GPU's options this is a
            // --guest-env: one of ikernel's 16, not given to the programs --only leaves out,
            // and replaced by a later one of the same name in ikernel.args.
            cmd.add("--guest-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        java.util.List<String> args = lines(new File(home, "ikernel.args"));
        if (GuestFiles.isOff(new File(home, "root"), "camera")) {  // guest-off: no camera shim
            int at = args.indexOf("--camera-apps");
            if (at >= 0) args.subList(at, Math.min(at + 2, args.size())).clear();
        }
        cmd.addAll(args);
        // The motion sensors and the orientation sensor, off by word in files/guest-off (Motion).
        File root = new File(home, "root");
        // iOS's background work at Android's background niceness (threads.h), off by word "qos".
        if (GuestFiles.isOff(root, "qos")) cmd.add("--no-qos-nice");
        // The display as iOS's backlight (the brightness slider keeps its place), off by word.
        if (GuestFiles.isOff(root, "backlight")) cmd.add("--no-backlight");
        // getaddrinfo's DNS-SD socket, served by idroid-dns (tiann/iDroid#210), off by word.
        if (GuestFiles.isOff(root, "dnssd")) cmd.add("--no-dnssd");
        if (GuestFiles.isOff(root, "motion")) cmd.add("--no-motion");
        else if (GuestFiles.isOff(root, "rotation")) cmd.add("--no-rotation");
        if (HardwareKeyboard.wanted(c, root)) cmd.add("--keyboard");  // an attached keyboard, as iOS's
        java.util.List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        File ended = new File(home, "ikernel.reboot");
        ended.delete();  // what an earlier system said as it ended
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            watchEnd(c.getApplicationContext(), process, ended);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    /**
     * Stops what is left of the boot under way and boots again, where boot() would find it
     * still running and say nothing changed: the GPU's fallback (GpuWatch) does.
     */
    static synchronized State reboot(Context c) {
        killAll();
        process = null;
        return boot(c);
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /**
     * After a first boot drawn on the CPU has reached its Home Screen (and written what makes
     * the next boot not a first one): boots again, on the GPU. Not on the main thread.
     */
    static synchronized boolean firstBootOnCpu() {
        return firstBootOnCpu;
    }

    static void restartOnGpuAfterFirstBoot(Context c) {
        synchronized (Kernel.class) {
            if (!firstBootOnCpu || Setup.firstBoot(c)) return;
            firstBootOnCpu = false;
            Log.i(TAG, "first boot done: booting again on the GPU");
            killAll();
            process = null;
        }
        boot(c);
    }

    /** Whether iOS runs, started by this app process or an earlier one. Not on the main thread. */
    static boolean running() {
        synchronized (Kernel.class) {
            if (process != null && process.isAlive()) return true;
        }
        return panelAnswers();
    }

    /** Called (on no particular thread) when iOS has shut itself down: Power Off in iOS. */
    static volatile Runnable onHalt;

    /**
     * iOS's shut down and restart (tiann/iDroid#264): launchd ends them with reboot(), which
     * ikernel answers by writing ikernel.reboot beside the root ("halt" or "restart") and
     * ending launchd's process. Then what is left of the system ends, and a restart boots
     * again; a shut down leaves it off and calls onHalt. Off by the guest-off word "reboot".
     */
    private static void watchEnd(Context c, Process p, File ended) {
        if (GuestFiles.isOff(new File(home(c), "root"), "reboot")) return;
        Thread t = new Thread(() -> {
            try {
                p.waitFor();
            } catch (InterruptedException e) {
                return;
            }
            String how;
            try {
                how = new String(java.nio.file.Files.readAllBytes(ended.toPath()),
                        java.nio.charset.StandardCharsets.US_ASCII).trim();
            } catch (IOException e) {
                return;  // ended otherwise: killed, crashed, or stopped by the app
            }
            ended.delete();
            synchronized (Kernel.class) {
                if (process != p) return;  // the app has booted again meanwhile
            }
            Log.i(TAG, "iOS ended itself: " + how);
            if ("restart".equals(how)) {
                reboot(c);
                return;
            }
            shutdown();
            Runnable r = onHalt;
            if (r != null) r.run();
        }, "ikernel-end");
        t.setDaemon(true);
        t.start();
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown() {
        killAll();
        process = null;
    }

    /**
     * Whether a panel answers at the port. A panel says its power state as soon as it is
     * connected (kernel/hostlink.cpp); a socket that accepts and stays silent is not one —
     * a foreign listener (#114), or a copy of the port a guest process kept after the
     * process that served it ended.
     */
    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            try {
                s.connect(new InetSocketAddress("127.0.0.1", PanelLink.PORT), 300);
            } catch (java.net.SocketTimeoutException e) {
                // A listener that did not take the connection in time (a busy one): taken
                // for a panel, so a live guest is not ended for a slow probe.
                return true;
            } catch (IOException e) {
                return false;  // nothing listens
            }
            s.setSoTimeout(500);
            byte[] h = new byte[16];
            try {
                new java.io.DataInputStream(s.getInputStream()).readFully(h);
            } catch (java.net.SocketTimeoutException e) {
                // It accepted and is slow to speak: taken for a panel, so a live guest is
                // not ended for a probe that was too quick.
                return true;
            } catch (IOException e) {
                return false;  // accepted and closed: not a panel
            }
            int magic = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            return magic == 0x57504449  /* 'IDPW' */ || magic == 0x42464449  /* 'IDFB' */;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Ends what a boot left. Every guest process is an ikernel process of this app (others are
     * not visible in /proc): they are killed at once, and the GPU's helpers with them. The GPU's
     * host gets SIGTERM, which it takes as a quiesce, writing its pipeline cache, so the next boot
     * does not compile again what this one did (seconds of stalls on a driver whose creates are
     * slow). A host that has not ended in HOST_EXIT_MS is killed. Not on the main thread: boot's
     * callers run it on their own.
     */
    /**
     * Ends what a boot left: iOS's processes at once, then the GPU's host with SIGTERM, which it
     * takes as a quiesce, writing its pipeline cache, so the next boot does not compile again what
     * this one did (seconds of stalls on a driver whose creates are slow). A host that has not
     * ended in HOST_EXIT_MS is killed. Not on the main thread: boot's callers run it on their own.
     */
    private static void killAll() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        java.util.List<Integer> hosts = new java.util.ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/libikernel.so")) {
                    android.os.Process.killProcess(pid);
                } else if (exe.endsWith("/" + Gpu.HOST)) {
                    hosts.add(pid);
                } else {
                    for (String program : Gpu.PROGRAMS)
                        if (exe.endsWith("/" + program)) android.os.Process.killProcess(pid);
                }
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        for (int pid : hosts) {
            try {
                Os.kill(pid, android.system.OsConstants.SIGTERM);
            } catch (ErrnoException x) {
                // gone
            }
        }
        long deadline = android.os.SystemClock.uptimeMillis() + HOST_EXIT_MS;
        for (int pid : hosts) {
            while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (new File("/proc/" + pid).exists()) android.os.Process.killProcess(pid);
        }
    }

    /**
     * How long the GPU's host may take to write its caches and end (killAll): past its own quiesce
     * deadline (2.5 s, gpu-host.cpp's exit_on_sigterm), so that a quiesce that takes its whole
     * time still reaches the last write.
     */
    private static final long HOST_EXIT_MS = 3000;
}
