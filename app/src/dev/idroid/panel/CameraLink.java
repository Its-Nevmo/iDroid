// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;

/**
 * The client end of ikernel's camera link (kernel/hostlink.h, docs/camera.md): this device's
 * camera, as NV12 frames, for a guest program that has opened /dev/idroid-camera. Experimental:
 * nothing of iOS's own camera stack reads the device yet; guest/camera's probe does.
 *
 * The camera is open only while the guest asks for frames (the link says when, which camera
 * and what size), so Android's indicator shows only then. Without the CAMERA permission it
 * asks for it once (through {@code ask}) and sends nothing. Reconnects for as long as it runs.
 */
final class CameraLink {
    private static final String TAG = "iDroid";
    /** ikernel's listener: a private socket beside the panel's (tiann/iDroid#144). */
    private final java.io.File path;
    private static final int CONTROL = 0x43434449;  // 'IDCC'
    private static final int FRAME = 0x46434449;    // 'IDCF'
    private static final int LENS = 0x5a434449;     // 'IDCZ': zoom and focus point
    private static final int REFUSED = 0x44434449;  // 'IDCD': no camera for iOS, and why
    private static final int NO_PERMISSION = 1, NO_CAMERA = 2;
    private static final int NV12 = 0;              // kCameraNV12
    private static final int TURN_SHIFT = 8, MIRRORED = 1 << 10;  // kCameraTurnShift, kCameraMirrored
    private static final int HEADER = 24;

    private final Context context;
    private final Runnable ask;
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private Thread thread;
    private boolean asked;

    /** {@code ask} requests the CAMERA permission; it is run at most once, on the link's thread. */
    CameraLink(Context context, Runnable ask) {
        this.context = context.getApplicationContext();
        path = new java.io.File(Kernel.home(this.context), "camera.sock");
        this.ask = ask;
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void start() {
        thread = new Thread(this::run, "camera-link");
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
            Capture capture = null;
            try (LocalSocket s = new LocalSocket()) {
                s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] message = new byte[24];
                float[] lens = {1, -1, -1};  // the link's latest zoom and focus point
                while (running) {
                    in.readFully(message);
                    ByteBuffer m = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = m.getInt();
                    if (magic == LENS) {
                        lens = new float[] {m.getFloat(), m.getFloat(), m.getFloat()};
                        if (capture != null) capture.lens(lens);
                        continue;
                    }
                    if (magic != CONTROL) throw new IOException("unexpected message");
                    boolean on = m.getInt() != 0;
                    boolean front = m.getInt() != 0;
                    int width = m.getInt(), height = m.getInt(), fps = m.getInt();
                    if (capture != null) {  // any change: the old capture ends
                        capture.finish();
                        capture = null;
                    }
                    if (!on) continue;
                    if (!permitted(context)) {
                        if (!asked && ask != null) {
                            asked = true;
                            ask.run();
                        }
                        Log.i(TAG, "camera link: iOS asks for the camera, without the CAMERA permission");
                        refuse(s.getOutputStream(), NO_PERMISSION);
                        continue;
                    }
                    capture = new Capture(context, s.getOutputStream(), front, width, height, fps);
                    capture.lens(lens);
                    capture.begin();
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, or gone: try again.
            } finally {
                socket = null;
                if (capture != null) capture.finish();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Tells iOS's side that it gets no camera, and why (kernel/hostlink.h). */
    static void refuse(OutputStream out, int why) throws IOException {
        byte[] m = new byte[HEADER];
        ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN).putInt(REFUSED).putInt(why);
        synchronized (out) {
            out.write(m);
        }
    }

    /** One camera, open and sending, until finished or the socket fails. */
    private static final class Capture {
        private final Context context;
        private final OutputStream out;
        private final boolean front;
        private final int width, height, fps;
        private HandlerThread thread;
        private Handler handler;
        private CameraDevice device;
        private ImageReader reader;
        private byte[] frame;
        private int format = NV12;  // with the picture's turn and mirroring (kernel/hostlink.h)
        private volatile boolean finished;
        private boolean opening;  // openCamera asked, no answer yet: its callback ends the thread
        private float[] lens = {1, -1, -1};  // zoom, focus point (sensor frame, 0..1; -1 none)
        private CameraCharacteristics chars;
        private CameraCaptureSession session;
        private CaptureRequest.Builder request;

        Capture(Context context, OutputStream out, boolean front, int width, int height, int fps) {
            this.context = context;
            this.out = out;
            this.front = front;
            this.width = width;
            this.height = height;
            this.fps = fps;
        }

        @SuppressWarnings("MissingPermission")  // permitted() first
        void begin() {
            thread = new HandlerThread("camera-capture");
            thread.start();
            handler = new Handler(thread.getLooper());
            CameraManager cameras = context.getSystemService(CameraManager.class);
            try {
                String id = pick(cameras, front);
                if (id == null) {
                    Log.w(TAG, "camera link: no " + (front ? "front" : "back") + " camera");
                    try { refuse(out, NO_CAMERA); } catch (IOException ignored) { }
                    return;
                }
                chars = cameras.getCameraCharacteristics(id);
                Size size = nearest(chars, width, height);
                Integer sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
                format = NV12 | (((sensor == null ? 0 : sensor) / 90) & 3) << TURN_SHIFT | (front ? MIRRORED : 0);
                reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
                reader.setOnImageAvailableListener(r -> {
                    Image image = r.acquireLatestImage();
                    if (image == null) return;
                    try {
                        send(image);
                    } catch (IOException e) {
                        finished = true;  // the link is gone; its reader sees it too
                    } finally {
                        image.close();
                    }
                }, handler);
                Log.i(TAG, "camera link: camera " + id + " at " + size + " for iOS's " + width + "x" + height);
                opening = true;
                cameras.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice d) {
                        opening = false;
                        device = d;
                        if (finished) end(); else session(d);
                    }
                    @Override public void onDisconnected(CameraDevice d) {
                        opening = false;
                        d.close();
                        if (finished) end();
                    }
                    @Override public void onError(CameraDevice d, int error) {
                        opening = false;
                        Log.w(TAG, "camera link: camera error " + error);
                        d.close();
                        if (finished) end();
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                opening = false;
                Log.w(TAG, "camera link: cannot open the camera", e);
            }
        }

        @SuppressWarnings("deprecation")  // the list form: API 26
        private void session(CameraDevice d) {
            try {
                request = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(reader.getSurface());
                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(Math.min(fps, 15), fps));
                d.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) {
                        session = s;
                        apply(false);
                    }
                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                        Log.w(TAG, "camera link: capture session refused");
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "camera link: cannot make the capture session", e);
            }
        }

        /** iOS's zoom and focus point, from any thread: applied on the capture's. */
        void lens(float[] now) {
            float[] copy = now.clone();
            if (handler == null) {
                lens = copy;
                return;
            }
            handler.post(() -> {
                boolean refocus = copy[1] != lens[1] || copy[2] != lens[2];
                lens = copy;
                apply(refocus);
            });
        }

        /**
         * On the capture's thread: the repeating request with the zoom as a crop of the sensor's
         * active array (Camera2's digital zoom) and the focus point as an AF/AE region, and, when
         * the point changed, one autofocus trigger.
         */
        private void apply(boolean refocus) {
            if (session == null || request == null || chars == null || finished) return;
            android.graphics.Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            try {
                if (active != null) {
                    float zoom = Math.max(1, Math.min(lens[0], maxZoom == null ? 1 : maxZoom));
                    int cw = Math.round(active.width() / zoom), ch = Math.round(active.height() / zoom);
                    int cx = active.left + (active.width() - cw) / 2, cy = active.top + (active.height() - ch) / 2;
                    request.set(CaptureRequest.SCALER_CROP_REGION, new android.graphics.Rect(cx, cy, cx + cw, cy + ch));
                    Integer afRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                    if (lens[1] >= 0 && lens[2] >= 0 && afRegions != null && afRegions > 0) {
                        // The point is across the (cropped) picture: into the active array.
                        int px = cx + Math.round(lens[1] * cw), py = cy + Math.round(lens[2] * ch);
                        int half = Math.max(16, Math.min(cw, ch) / 10);
                        android.hardware.camera2.params.MeteringRectangle[] at = {
                            new android.hardware.camera2.params.MeteringRectangle(
                                Math.max(active.left, px - half), Math.max(active.top, py - half),
                                2 * half, 2 * half, android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX - 1)};
                        request.set(CaptureRequest.CONTROL_AF_REGIONS, at);
                        request.set(CaptureRequest.CONTROL_AE_REGIONS, at);
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    } else {
                        request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
                        request.set(CaptureRequest.CONTROL_AE_REGIONS, null);
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    }
                }
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                session.setRepeatingRequest(request.build(), null, handler);
                if (refocus && lens[1] >= 0) {
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    session.capture(request.build(), null, handler);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                }
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "camera link: cannot start or change the capture", e);
            }
        }

        /** The image as NV12 behind a frame header, to the link. */
        private void send(Image image) throws IOException {
            if (finished) return;
            int w = image.getWidth() & ~1, h = image.getHeight() & ~1;
            int bytes = w * h * 3 / 2;
            if (frame == null || frame.length != HEADER + bytes) frame = new byte[HEADER + bytes];
            ByteBuffer hdr = ByteBuffer.wrap(frame, 0, HEADER).order(ByteOrder.LITTLE_ENDIAN);
            long ts = image.getTimestamp();
            if (ts <= 0) ts = SystemClock.elapsedRealtimeNanos();
            hdr.putInt(FRAME).putInt(w).putInt(h).putInt(format).putLong(ts);
            Image.Plane[] planes = image.getPlanes();
            // Luma: row by row, as rows may be padded.
            ByteBuffer y = planes[0].getBuffer();
            int yRow = planes[0].getRowStride();
            for (int row = 0; row < h; ++row) {
                y.position(row * yRow);
                y.get(frame, HEADER + row * w, w);
            }
            // Chroma: Cb Cr interleaved at half size, whatever the planes' pixel stride.
            ByteBuffer u = planes[1].getBuffer(), v = planes[2].getBuffer();
            int cRow = planes[1].getRowStride(), cPix = planes[1].getPixelStride();
            int at = HEADER + w * h;
            for (int row = 0; row < h / 2; ++row) {
                int base = row * cRow;
                for (int col = 0; col < w / 2; ++col) {
                    int i = base + col * cPix;
                    frame[at++] = u.get(i);
                    frame[at++] = v.get(i);
                }
            }
            synchronized (out) {
                out.write(frame);
            }
        }

        void finish() {
            finished = true;
            if (handler != null) handler.post(() -> { if (!opening) end(); });
        }

        /** On the capture's thread: the camera closed, the thread gone. */
        private void end() {
            if (device != null) device.close();
            device = null;
            if (reader != null) reader.close();
            reader = null;
            thread.quitSafely();
        }

        private static String pick(CameraManager cameras, boolean front) throws CameraAccessException {
            int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : cameras.getCameraIdList()) {
                Integer facing = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == want) return id;
            }
            return null;
        }

        /** The camera's YUV size closest in area to what iOS asked for. */
        private static Size nearest(CameraCharacteristics c, int width, int height) {
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size best = new Size(640, 480);
            if (map == null) return best;
            long area = (long) width * height, bestDiff = Long.MAX_VALUE;
            for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                if (s.getWidth() > 4096 || s.getHeight() > 4096) continue;
                long diff = Math.abs((long) s.getWidth() * s.getHeight() - area);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = s;
                }
            }
            return best;
        }
    }
}
