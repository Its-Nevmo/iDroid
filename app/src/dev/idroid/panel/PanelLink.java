// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames and the panel's power
 * state come in, touches, button changes and the motion sensors go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    static final int FRAME = 0x42464449;  // 'IDFB'
    static final int POWER = 0x57504449;  // 'IDPW'
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int ACCELEROMETER = 0x43414449;  // 'IDAC'
    private static final int GYRO = 0x59474449;  // 'IDGY'

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "panel.sock");
    }

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = 0x30, USAGE_VOLUME_UP = 0xE9, USAGE_VOLUME_DOWN = 0xEA;
    // Media keys of the consumer page (HID Usage Tables, 15).
    static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_PLAY_PAUSE = 0xCD, USAGE_MUTE = 0xE2;
    /** The ring/silent switch: HID telephony page, Ring Enable. */
    static final int PAGE_TELEPHONY = 0x0B, USAGE_RING_ENABLE = 0x2D;

    interface Listener {
        /** A frame: width * height RGBA pixels in `pixels` (valid until the call returns). */
        void onFrame(int width, int height, ByteBuffer pixels);
        void onPower(boolean on);
        /** How often iOS draws at most, a second: what this screen should refresh at. */
        void onRefreshRate(int hz);
        void onConnection(PanelLink source, boolean connected);
    }

    private final File socketPath;
    private final Listener listener;
    private final LinkedBlockingQueue<byte[]> outgoing = new LinkedBlockingQueue<>();
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private long touchTime;  // the time the server has for the touches that follow
    private Thread reader, writer;

    PanelLink(Context c, Listener listener) {
        this.socketPath = socketPath(c);
        this.listener = listener;
    }

    void start() {
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void stop() {
        LocalSocket s;
        synchronized (this) {
            running = false;
            s = socket;
        }
        if (s != null) {
            try { s.shutdownInput(); } catch (IOException ignored) { }
            try { s.shutdownOutput(); } catch (IOException ignored) { }
            try { s.close(); } catch (IOException ignored) { }
        }
        reader.interrupt();
        writer.interrupt();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    synchronized void touch(long nanos, int finger, int phase, float x, float y) {
        if (nanos != touchTime) {
            touchTime = nanos;
            send(packet(TIME).putLong(nanos).putLong(0));
        }
        send(packet(TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y));
    }

    void key(int usage, boolean down) {
        key(0x0C, usage, down);
    }

    /** A button of another HID usage page than the consumer page's. */
    void key(int page, int usage, boolean down) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(down ? 1 : 0).putInt(0));
    }

    /** Whether a server is connected: what is sent before is lost. */
    boolean connected() {
        return socket != null;
    }

    /** An accelerometer sample: gravity and motion in g, on iOS's axes (Motion). */
    void accelerometer(float x, float y, float z) {
        send(packet(ACCELEROMETER).putFloat(x).putFloat(y).putFloat(z).putInt(0));
    }

    /** A gyroscope sample: radians a second about iOS's axes (Motion). */
    void gyro(float x, float y, float z) {
        send(packet(GYRO).putFloat(x).putFloat(y).putFloat(z).putInt(0));
    }

    private static ByteBuffer packet(int magic) {
        return ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic);
    }

    private void send(ByteBuffer packet) {
        if (socket != null) outgoing.offer(packet.array());
    }

    private void readLoop() {
        ByteBuffer pixels = null;
        byte[] header = new byte[16];
        while (running) {
            boolean notified = false;
            try (LocalSocket s = new LocalSocket()) {
                s.connect(new LocalSocketAddress(socketPath.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                    throw new IOException("unexpected panel socket peer");
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    outgoing.clear();
                    touchTime = 0;
                    socket = s;
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0));
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        int size = a * b * 4;
                        if (pixels == null || pixels.capacity() != size) pixels = ByteBuffer.allocate(size);
                        in.readFully(pixels.array(), 0, size);
                        pixels.rewind();
                        listener.onFrame(a, b, pixels);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                synchronized (this) {
                    socket = null;
                }
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void writeLoop() {
        while (running) {
            try {
                byte[] packet = outgoing.take();
                LocalSocket s = socket;
                if (s == null) continue;
                OutputStream out = s.getOutputStream();
                out.write(packet);
                out.flush();
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                // The reader notices the broken connection and reconnects.
            }
        }
    }
}
