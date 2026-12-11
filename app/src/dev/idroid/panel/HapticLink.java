// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's haptic link (kernel/hostlink.h): what iOS plays to its haptic
 * actuator, on this device's vibrator. Each record says how long and how strong; records come
 * an IO cycle (about 10 ms) apart while something plays, so one vibration is let run a little
 * past its record and started again only when it would end or its strength moved. Vibrations
 * are touch feedback: Android's own setting for that scales or silences them. Reconnects for
 * as long as it runs.
 */
final class HapticLink {
    /** ikernel's listener: a private socket beside the panel's (tiann/iDroid#144). */
    private final java.io.File path;
    private static final int MAGIC = 0x50484449;  // 'IDHP'
    private static final long SLACK_MS = 30;     // how far a vibration runs past its record
    private static final int AMPLITUDE_STEP = 24;  // a change in strength worth a new vibration

    private final Vibrator vibrator;
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private Thread thread;
    private long until;     // when the vibration running now ends (uptime ms); 0: none
    private int amplitude;  // its strength

    HapticLink(Context context) {
        Context c = context.getApplicationContext();
        path = new java.io.File(Kernel.home(c), "haptic.sock");
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            VibratorManager m = c.getSystemService(VibratorManager.class);
            vibrator = m != null ? m.getDefaultVibrator() : null;
        } else {
            vibrator = c.getSystemService(Vibrator.class);
        }
    }

    void start() {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        thread = new Thread(this::run, "haptic-link");
        thread.start();
    }

    void stop() {
        running = false;
        LocalSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (thread != null) thread.interrupt();
        if (until != 0) vibrator.cancel();
    }

    private void run() {
        byte[] record = new byte[16];
        while (running) {
            try (LocalSocket s = new LocalSocket()) {
                s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(record);
                    ByteBuffer r = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN);
                    if (r.getInt() != MAGIC) throw new IOException("unexpected record");
                    int ms = r.getInt(), strength = r.getInt();
                    play(Math.max(1, Math.min(ms, 5000)), Math.max(0, Math.min(strength, 255)));
                }
            } catch (IOException e) {
                // Not running yet (audiomxd opens the device at its start), or gone: try again.
            } finally {
                socket = null;
                if (until != 0) {
                    vibrator.cancel();
                    until = 0;
                }
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void play(int ms, int strength) {
        long now = SystemClock.uptimeMillis();
        if (strength == 0) {
            if (until > now) vibrator.cancel();
            until = 0;
            return;
        }
        if (now + ms <= until && Math.abs(strength - amplitude) < AMPLITUDE_STEP) return;
        int amp = vibrator.hasAmplitudeControl() ? strength : VibrationEffect.DEFAULT_AMPLITUDE;
        VibrationEffect effect = VibrationEffect.createOneShot(ms + SLACK_MS, amp);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH));
        } else {
            vibrator.vibrate(effect);
        }
        until = now + ms + SLACK_MS;
        amplitude = strength;
    }
}
