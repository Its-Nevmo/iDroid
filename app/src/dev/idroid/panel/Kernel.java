// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static final long PANEL_GONE_MS = 5000;  // for a killed system's panel link to close
    private static Process process;  // the first ikernel process (launchd), if this app process started it
    // This system's first boot (a new Data volume) is drawn on the CPU: on the GPU it stops at
    // the Apple logo (seen on the Adreno 750: backboardd draws three frames, then nothing),
    // while every later boot of the same volume comes up on the GPU. HomeReady restarts it on
    // the GPU once its Home Screen is up.
    private static boolean firstBootOnCpu;
    private static boolean gpu;  // this boot draws with the GPU's host (Gpu), not on the CPU
    private static volatile int generation;  // one more for each boot, to tell a watcher its boot is gone
    private static final Object bootLock = new Object();  // a boot beginning and a watcher reporting do not cross

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    /** The directory of the device the app is now (Device): files/ for the phone. */
    static File home(Context c) {
        return Device.current(c).home(c);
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
        if (panelAnswers(c)) return State.RUNNING;
        synchronized (bootLock) {
            killAll();  // what is left of a boot that no longer serves the panel
            ++generation;  // a watcher of the last boot's end belongs to that one, not this
        }
        File home = home(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--panel-port");
        cmd.add("0");
        cmd.add("--panel-socket");
        cmd.add(PanelLink.socketPath(c).getPath());
        cmd.add("--audio-socket");
        cmd.add(AudioLink.socketPath(c).getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        cmd.add("--wifi-socket");
        cmd.add(WifiLink.socketPath(c).getPath());
        cmd.add("--torch-socket");
        cmd.add(TorchLink.socketPath(c).getPath());
        GuestFiles.install(c, new File(home, "root"));  // the speaker's driver, the app installer, an 8-bit framebuffer
        Locales.apply(c, new File(home, "root"));  // Android's time zone, languages, clock format
        boolean phone = Device.current(c) == Device.PHONE;
        firstBootOnCpu = Setup.firstBoot(c) && Gpu.wanted(c, home);
        if (firstBootOnCpu) Log.i(TAG, "first boot of this Data volume: on the CPU, then again on the GPU");
        java.util.List<String> hardware = firstBootOnCpu ? java.util.Collections.<String>emptyList()
                : Gpu.start(c, home);  // hardware rendering, where the GPU's host starts
        gpu = !hardware.isEmpty();
        cmd.addAll(hardware);
        if (phone && hardware.isEmpty()) {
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
        // The motion sensors and the orientation sensor (tiann/iDroid#205), off by word in files/guest-off.
        File root = new File(home, "root");
        // iOS's background work at Android's background niceness (threads.h), off by word "qos".
        if (GuestFiles.isOff(root, "qos")) cmd.add("--no-qos-nice");
        // The display as iOS's backlight: off unless ikernel.args has --backlight (it stopped
        // the boot on v0.4); the word in guest-off turns it off even then.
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
     * Whether the system now running is the one this app process started: boot did not find
     * one already (another app process's, which outlives this one's watching).
     */
    static boolean started() {
        return process != null;
    }

    /** The boot this is: a watcher reports only while its own is still the latest. */
    static int generation() {
        return generation;
    }

    /** Reports on a boot that ended, unless a later one has begun meanwhile. */
    static void report(int boot, Runnable report) {
        synchronized (bootLock) {  // a boot cannot begin between the check and the report
            if (boot == generation) report.run();
        }
    }

    /**
     * Whether the system this app process started has ended: its first process, the one that
     * runs launchd. False while it runs, and when this process did not start it (a system
     * booted earlier, by another app process, still runs: boot found its panel).
     */
    static boolean ended() {
        Process p = process;  // one read: a device switch clears the field meanwhile
        return p != null && !p.isAlive();
    }

    /**
     * The last word the log has on why a boot ended: the guest process that trapped or was
     * signalled (ikernel writes "guest breakpoint", or launchd "exits, status"), a panic, an
     * abort. Null when the end of the log says nothing of the kind. Only the end: a boot that
     * fails writes the reason last, and the log of a long run is large (64 KiB read).
     */
    static String why(Context c) {
        File log = new File(home(c), "ikernel.log");
        final int tail = 64 * 1024;
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(log, "r")) {
            long from = Math.max(0, f.length() - tail);
            f.seek(from);
            byte[] b = new byte[(int) (f.length() - from)];
            f.readFully(b);
            String[] lines = new String(b, java.nio.charset.StandardCharsets.UTF_8).split("\n");
            String recent = null;
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                if (!(line.contains("guest breakpoint") || line.contains("exits, status")
                        || line.contains("panic") || line.contains("abort")))
                    continue;
                // The system's own end is launchd's: a daemon that aborted and was started again
                // before it says nothing of why this boot stopped.
                if (line.contains("launchd") || line.contains("pid 1 "))
                    return shorten(line);
                if (recent == null) recent = line;
            }
            // Nothing of launchd's: the last failure in the log, and said to be just that.
            return recent == null ? null : shorten("last log: " + recent);
        } catch (IOException e) {
            Log.w(TAG, "cannot read the end of " + log, e);
        }
        return null;
    }

    private static String shorten(String line) {
        return line.length() > 200 ? line.substring(0, 200) : line;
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
    static boolean running(Context c) {
        synchronized (Kernel.class) {
            if (process != null && process.isAlive()) return true;
        }
        return panelAnswers(c);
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

    /**
     * Makes the app another device: the one that runs is powered off and the choice is kept,
     * both under boot's lock, so a boot asked for meanwhile (an activity that came back while
     * the switch ran) waits and then starts the new device, never the old one again, and
     * never takes the old one's last moments for the new one running.
     */
    static synchronized void switchTo(Context c, Device d) {
        killAll();
        process = null;
        // The processes are ending, not ended: until the old system's panel link is gone a
        // boot would take it for a running system of the new device and start nothing.
        long deadline = android.os.SystemClock.uptimeMillis() + PANEL_GONE_MS;
        while (panelAnswers(c) && android.os.SystemClock.uptimeMillis() < deadline)
            android.os.SystemClock.sleep(50);
        Device.select(c, d);
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown() {
        TorchLink.turnOff();
        killAll();
        process = null;
    }

    /**
     * Whether a panel answers at the app's private socket (files/panel.sock, tiann/iDroid#144):
     * one served by this app's uid that says its power state as soon as it is connected
     * (kernel/hostlink.cpp). A socket that accepts and stays silent past the timeout is taken
     * for a slow panel, so a live guest is not ended for a probe that was too quick (#160).
     */
    private static boolean panelAnswers(Context c) {
        File path = PanelLink.socketPath(c);
        if (!path.exists()) return false;
        try (LocalSocket s = new LocalSocket()) {
            try {
                s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (IOException e) {
                return false;  // nothing listens
            }
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid()) return false;
            s.setSoTimeout(500);
            byte[] header = new byte[16];
            long asked = android.os.SystemClock.uptimeMillis();
            try {
                new DataInputStream(s.getInputStream()).readFully(header);
            } catch (IOException e) {
                // A local socket's read timeout is an IOException (EAGAIN), not a
                // SocketTimeoutException: one that came after the timeout is a busy panel;
                // an earlier one is a close, not a panel.
                return android.os.SystemClock.uptimeMillis() - asked >= 450;
            }
            int magic = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
            return magic == PanelLink.POWER || magic == PanelLink.FRAME;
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
        long began = android.os.SystemClock.uptimeMillis();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int mine = 0;
        java.util.List<Integer> hosts = new java.util.ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            // A phone's /proc holds a thousand entries and most are other apps' processes: their
            // exe cannot be read (EACCES), so a readlink at each is a refused permission check,
            // and on a phone that is most of what this scan costs (AGENTS.md: seconds). The
            // owner of the directory is the process's uid: one stat, which never looks at the
            // exe, tells whose it is, and only this app's - ikernel's, the GPU host's - go on.
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
            } catch (ErrnoException x) {
                continue;
            }
            ++mine;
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
        // What the scan cost, for a bug report: a phone's /proc is a thousand entries and this
        // used to readlink at nearly every one (AGENTS.md: seconds), so the number says whether
        // the uid check is doing what it is there for. Before the wait below, which is the GPU
        // host's time, not the scan's.
        Log.i(TAG, "killAll: " + entries.length + " entries, " + mine + " ours, "
                + (android.os.SystemClock.uptimeMillis() - began) + " ms");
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
