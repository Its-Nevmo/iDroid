// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's microphone link (kernel/hostlink.h): what this device's
 * microphone hears, for iOS's built-in microphone. The microphone is open only while iOS
 * takes input (the link says when), so Android's indicator shows only then. Without the
 * RECORD_AUDIO permission it does nothing, and iOS hears silence. Reconnects for as long as
 * it runs.
 */
final class MicLink {
    /** ikernel's listener: a private socket beside the panel's (tiann/iDroid#144). */
    private final java.io.File path;
    private static final int CONTROL = 0x434D4449;  // 'IDMC'
    private static final int RATE = 48000;          // kMicRate, kMicChannels: 48 kHz stereo
    private static final int CHUNK = RATE / 100;    // frames sent at a time: 10 ms

    private final Context context;
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private Thread thread;

    MicLink(Context context) {
        this.context = context.getApplicationContext();
        path = new java.io.File(Kernel.home(this.context), "mic.sock");
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    void start() {
        thread = new Thread(this::run, "mic-link");
        thread.start();
    }

    void stop() {
        running = false;
        LocalSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        thread.interrupt();
    }

    private void run() {
        while (running) {
            Recorder recorder = null;
            try (LocalSocket s = new LocalSocket()) {
                s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] message = new byte[8];
                while (running) {
                    in.readFully(message);
                    ByteBuffer m = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
                    if (m.getInt() != CONTROL) throw new IOException("unexpected message");
                    boolean on = m.getInt() != 0;
                    if (on && recorder == null && permitted(context)) {
                        recorder = new Recorder(s.getOutputStream());
                        recorder.start();
                    } else if (!on && recorder != null) {
                        recorder.finish();
                        recorder = null;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, or gone: try again.
            } finally {
                socket = null;
                if (recorder != null) recorder.finish();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Records and sends, mono as stereo, until finished or the socket fails. */
    private static final class Recorder extends Thread {
        private final OutputStream out;
        private volatile boolean recording = true;

        Recorder(OutputStream out) {
            super("mic-record");
            this.out = out;
        }

        void finish() {
            recording = false;
            interrupt();
            try {
                join(1000);
            } catch (InterruptedException ignored) { }
        }

        @Override
        @SuppressWarnings("MissingPermission")  // permitted() first
        public void run() {
            AudioRecord record = null;
            try {
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                // VOICE_COMMUNICATION: the platform's echo cancelling, as iOS's speaker is
                // this device's and calls would hear themselves otherwise.
                record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 8 * CHUNK * 2));
                if (record.getState() != AudioRecord.STATE_INITIALIZED) return;
                record.startRecording();
                short[] mono = new short[CHUNK];
                byte[] stereo = new byte[CHUNK * 4];
                while (recording) {
                    int n = record.read(mono, 0, CHUNK);
                    if (n < 0) return;
                    for (int i = 0; i < n; ++i) {
                        byte lo = (byte) mono[i], hi = (byte) (mono[i] >> 8);
                        stereo[4 * i] = lo;
                        stereo[4 * i + 1] = hi;
                        stereo[4 * i + 2] = lo;
                        stereo[4 * i + 3] = hi;
                    }
                    out.write(stereo, 0, n * 4);
                }
            } catch (IOException | RuntimeException e) {
                // The link is gone (the reader sees it too), or no microphone.
            } finally {
                if (record != null) {
                    try { record.stop(); } catch (IllegalStateException ignored) { }
                    record.release();
                }
            }
        }
    }
}
