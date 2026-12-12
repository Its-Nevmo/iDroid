// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone (or the Apple Watch: Device) that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    /** Wait before re-hiding unexpectedly visible bars so transient swipe peeks are not fought. */
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 2000;

    private PanelLink link;
    private AudioLink sound;
    private MicLink mic;
    private CameraLink camera;
    private HapticLink haptics;         // iOS's haptics, for this device's motor
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    private float guestVolume = -1;  // iOS's, the last said
    private float sentVolume = -1;   // what the phone last told iOS
    private volatile long guestAt;   // when iOS's last came
    private PanelView panel;
    private HomeReady homeReady;
    private Location location;
    private ClipLink clip;  // the clipboard, shared with iOS's
    /** The host bridges in iOS's userland (guest/hostd); features register their files on it. */
    private HostBridge host;
    private SystemModes modes;  // iOS's ringer, Low Power Mode and Do Not Disturb follow Android's
    private boolean modesOn;    // started this showing (the guest-off switch: "modes")
    private Runnable halt;  // Kernel.onHalt while this activity is the one
    private boolean askedLocation;  // once a showing: a refusal is not asked again until the next
    private boolean watch;
    private Thread bootWatch;  // the boot's end, if this app process started it (watchBoot)
    private int bootWatched = -1;  // the boot that watcher belongs to: a new boot gets its own

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private WatchCase watchCase;

    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(watchCase = new WatchCase(this, panel, () -> link));
        return all;
    }


    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        WifiLink.start(this);     // the phone's Wi-Fi, for iOS's en0 bridge
        // Power Off in iOS: the system is off, and so is this window (the next start boots it).
        halt = () -> runOnUiThread(() -> {
            stopService(new android.content.Intent(this, BackgroundService.class));
            finishAndRemoveTask();
        });
        Kernel.onHalt = halt;
        TorchLink.start(this);    // the phone's camera LED, for the iOS running here
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen above Android's navigation bar, which stays shown (a swipe from
        // the bottom edge belongs to iOS's home indicator, not to a hidden bar), under the
        // status bar (hidden, onWindowFocusChanged) and around a camera cutout, as the
        // phone's own panel goes around its.
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        panel = new PanelView(this);
        watch = Device.current(this) == Device.WATCH;
        link = new PanelLink(this, panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel);
        location = new Location(this);
        clip = new ClipLink(this);
        host = new HostBridge(this);
        modes = new SystemModes(this, host, () -> link);
        host.on(Brightness.FILE, new Brightness(this));  // iOS's brightness slider is this screen's
        host.on(Alarms.FILE, new Alarms(this));  // iOS's alarms ring on Android when iOS is not running
        // The watch's system has no daemon of ours to say its face is up (PanelView waits instead).
        if (!watch) homeReady = new HomeReady(this, panel);
        if (watch) setContentView(withWatchCase(panel));
        else {
            setContentView(panel);
            if (hasPip(this)) panel.onLayout(this::updatePip);
        }
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
    }

    /** A completed back with no left-edge gesture takes iOS Home, or leaves an empty panel. */
    private void backWithoutGesture() {
        if (panel.showsIos()) {
            link.key(PanelLink.USAGE_HOME, true);
            link.key(PanelLink.USAGE_HOME, false);
        } else {
            moveTaskToBack(true);
        }
    }

    /**
     * A back before Android 14, which says nothing of its gesture: the panel saw where the touch
     * that became it came down (PanelView.takenEdge). From the right edge it is Home, as on
     * Android 14; from the left edge it is nothing on iOS, as before (the middle of that edge is
     * iOS's own, PanelView.updateGestureExclusion). With no such touch it is the button's, so
     * Home, where Android has a back button: where it navigates by gestures, or does not say how,
     * the gesture was one the panel did not see (begun over a system bar, say) and its edge is
     * not known, so nothing is done rather than a Home that a swipe from the left did not ask for.
     */
    private void backUnseen() {
        if (!panel.showsIos()) {
            moveTaskToBack(true);
            return;
        }
        int edge = panel.takenEdge();
        if (edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton())) backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button: onBackInvoked alone, or from Android 16 a gesture of no edge) go
     * through backWithoutGesture: Home, or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean fromLeft;   // a gesture under way from the left edge, taken or not

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // The left edge alone is iOS's: from the right, and from no edge (the
                        // button's, as Android 16 tells it), a back ends in backWithoutGesture.
                        fromLeft = e.getSwipeEdge() == BackEvent.EDGE_LEFT;
                        following = fromLeft && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = fromLeft = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromLeft = fromLeft;
                        following = fromLeft = false;
                        if (wasFollowing) panel.backEnd(true);
                        // One from the left that iOS did not take is no Home either.
                        else if (!wasFromLeft || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // An attached keyboard's keys are iOS's hardware keyboard's (HardwareKeyboard).
        if (HardwareKeyboard.from(e) && e.getKeyCode() != KeyEvent.KEYCODE_BACK) {
            int hid = HardwareKeyboard.usage(e.getKeyCode());
            if (hid != 0) {
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    link.key(HardwareKeyboard.PAGE, hid, e.getAction() == KeyEvent.ACTION_DOWN);
                return true;
            }
        }
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    volumeKey(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getAction() == KeyEvent.ACTION_DOWN);
                return true;
            // A headset's or keyboard's media keys: the consumer page's, as an iPhone's accessories send them.
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: usage = PanelLink.USAGE_PLAY_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: usage = PanelLink.USAGE_PLAY; break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: usage = PanelLink.USAGE_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_NEXT: usage = PanelLink.USAGE_NEXT; break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: usage = PanelLink.USAGE_PREVIOUS; break;
            case KeyEvent.KEYCODE_VOLUME_MUTE: usage = PanelLink.USAGE_MUTE; break;
            default: return super.dispatchKeyEvent(e);
        }
        // A watch has no volume keys: this device's turn its Digital Crown, one way each, and
        // go on turning it while held (the crown is pressed, and the side button, on the case).
        if (watch) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && watchCase != null)
                watchCase.spin(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getRepeatCount());
            return true;
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    // The volume keys are the iPhone's. Both held together are its screenshot: the side button
    // with volume up (this device's power key is Android's, which no app is given). As the
    // second goes down, iOS has volume down let go (with volume up and the side button it would
    // be the emergency slider) and the side button pressed; as either comes up, the side button
    // and volume up are let go, and nothing more is sent until both are up.
    private boolean volUpHeld, volDownHeld, chord, iosVolUp, iosVolDown;

    private void volumeKey(boolean up, boolean down) {
        if (up) volUpHeld = down; else volDownHeld = down;
        if (chord) {
            if (!down && iosVolUp) {
                link.key(PanelLink.USAGE_POWER, false);
                link.key(PanelLink.USAGE_VOLUME_UP, false);
                iosVolUp = false;
            }
            if (!volUpHeld && !volDownHeld) chord = false;
            return;
        }
        if (down && volUpHeld && volDownHeld) {
            chord = true;
            if (iosVolDown) link.key(PanelLink.USAGE_VOLUME_DOWN, false);
            iosVolDown = false;
            if (!iosVolUp) link.key(PanelLink.USAGE_VOLUME_UP, true);
            iosVolUp = true;
            link.key(PanelLink.USAGE_POWER, true);
            return;
        }
        link.key(up ? PanelLink.USAGE_VOLUME_UP : PanelLink.USAGE_VOLUME_DOWN, down);
        if (up) iosVolUp = down; else iosVolDown = down;
    }

    /** Re-hides system bars if they stay visible unexpectedly, without fighting transient peeks or IME. */
    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars()))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || insets.isVisible(WindowInsets.Type.navigationBars());
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing() || isInPictureInPictureMode()) return;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    static final String PIP = "picture-in-picture";
    private boolean resumed;

    static boolean hasPip(android.content.Context c) {
        return c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private boolean wantsPip() {
        return getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIP, false);
    }

    // Use the displayed panel, excluding any letterboxing. The guest keeps its boot geometry.
    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        android.graphics.RectF bounds = new android.graphics.RectF();
        panel.screen(bounds);
        if (!bounds.isEmpty()) {
            int[] xy = new int[2];
            // Android 13 QPR1 and later add the window origin. On the first 13 release
            // Shell may instead fall back to the task bounds for an offset split pane.
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy);
            else panel.getLocationOnScreen(xy);
            bounds.offset(xy[0], xy[1]);
            android.graphics.Rect source = new android.graphics.Rect();
            bounds.round(source);
            // Stay just inside Android's supported interval of 1:2.39 to 2.39:1.
            int ratio = Math.round(10000f * bounds.width() / bounds.height());
            b.setAspectRatio(new android.util.Rational(Math.max(4200, Math.min(23800, ratio)), 10000));
            if (!source.isEmpty()) b.setSourceRectHint(source);
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip());
        return b.build();
    }

    private void updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || panel == null || watch || !hasPip(this)
                || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        try { setPictureInPictureParams(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 31 || panel == null || watch || isFinishing()
                || isInPictureInPictureMode() || !hasPip(this) || !wantsPip()) return;
        try { enterPictureInPictureMode(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    private void openCameraLink() {
        if (camera == null) startCamera();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        if (panel == null) return;
        // The panel and audio stay connected until onStop. Release capture while minimized.
        if (small) {
            panel.cancelTouches();
            if (camera != null) { camera.close(); camera = null; }
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (resumed) {
                openCameraLink();
                applyImmersiveMode();
                updatePip();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (panel != null && !isInPictureInPictureMode()) openCameraLink();
        updatePip();
        WindowBrightness.apply(this);
        applyImmersiveMode();
    }

    @Override
    protected void onPause() {
        resumed = false;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            clip.focused();  // Android's clipboard is readable again, and may have changed
            WindowBrightness.apply(this);
            applyImmersiveMode();
        } else {
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the panel socket first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            if (homeReady != null) homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        app.getString(R.string.status_failed_detail));
            else if (first) {
                panel.clearFailure();  // a first boot on its way is not the failure the last one left
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            else if (Kernel.started())
                panel.clearFailure();  // a new system: the failure the last boot ended with is not its own
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app);
            GpuWatch.start(app, panel);  // hardware rendering, watched: a refused pipeline boots on the CPU
        }, "boot").start();
        link.start();
        sound = NowPlaying.takeBack();  // the speaker's link, if iOS played on while the app was away
        if (sound == null) {
            sound = new AudioLink(this);
            sound.start();
        }
        mic = new MicLink(this);  // records only while iOS takes input, and only if permitted
        mic.start();
        if (!GuestFiles.isOff(new java.io.File(Kernel.home(this), "root"), "haptics"))
            haptics = HapticLink.open(this);  // iOS's haptics on this device's motor (tiann/iDroid#448)
        volume = new VolumeLink(new java.io.File(Kernel.home(this), "volume.sock").getPath(), this::onGuestVolume);
        volume.start();  // iOS's volume is the phone's media volume (tiann/iDroid#291)
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
        android.content.IntentFilter ringer = new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringerMode, ringer, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, ringer);
        link.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        // iOS's camera (tiann/iDroid#231): the provider's socket, served while the app shows.
        startCamera();
        if (Location.permitted(this)) location.start(this);
        clip.start();
        host.start();
        java.io.File guestRoot = new java.io.File(Kernel.home(this), "root");
        modesOn = !GuestFiles.isOff(guestRoot, "modes") && !GuestFiles.isOff(guestRoot, "hostd");
        if (modesOn) modes.start();
        followNightMode();
        Notifications.start(this, true);  // iOS's notifications go to the shade while it is not shown
        BackgroundService.start(this);  // iOS keeps running while the app is elsewhere
        new Thread(() -> IosApps.publish(app), "apps").start();  // iOS's apps in iDroid's long-press menu
        if (!GuestFiles.isOff(guestRoot, "photos")) PhotosOut.start(this);
        SendToAndroid.start(this);  // what iOS puts in On My iPhone > Send to Android, in Download/iOS  // iOS's new photos in Android's gallery
        if (!GuestFiles.isOff(guestRoot, "nowplaying") && !GuestFiles.isOff(guestRoot, "hostd"))
            NowPlaying.start(this, () -> link);  // what iOS plays, in Android's media controls
        // Asked once a showing, together: a refusal is not asked again until the next.
        java.util.ArrayList<String> ask = new java.util.ArrayList<>();
        if (!Location.permitted(this) && !askedLocation) {  // iOS's apps get this device's location (Location)
            askedLocation = true;
            ask.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
            ask.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!MicLink.permitted(this) && !askedMic) {  // and its microphone (MicLink)
            askedMic = true;
            ask.add(android.Manifest.permission.RECORD_AUDIO);
        }
        if (!Notifications.permitted(this) && !askedNotifications) {  // and the shade (Notifications)
            askedNotifications = true;
            ask.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        boolean contactsOn = !GuestFiles.isOff(guestRoot, "contacts") && !GuestFiles.isOff(guestRoot, "hostd");
        if (contactsOn && ContactsSync.permitted(this)) ContactsSync.start(this);  // Android's contacts in iOS's
        else if (contactsOn && !askedContacts) {
            askedContacts = true;
            ask.add(android.Manifest.permission.READ_CONTACTS);
        }
        boolean calendarOn = !GuestFiles.isOff(guestRoot, "calendar") && !GuestFiles.isOff(guestRoot, "hostd");
        if (calendarOn && CalendarSync.permitted(this)) CalendarSync.start(this);  // Android's events in iOS's Calendar
        else if (calendarOn && !askedCalendar) {
            askedCalendar = true;
            ask.add(android.Manifest.permission.READ_CALENDAR);
        }
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), LOCATION_REQUEST);
    }

    private boolean askedMic;
    private boolean askedNotifications;
    private boolean askedContacts;
    private boolean askedCalendar;

    private static final int LOCATION_REQUEST = 1;

    private void startCamera() {
        camera = null;
        if (GuestFiles.isOff(new java.io.File(Kernel.home(this), "root"), "camera")) return;  // guest-off
        try { camera = new CameraLink(this); }
        catch (java.io.IOException e) { android.util.Log.w("iDroidCamera", "Cannot serve camera", e); }
    }

    /**
     * The phone's ringer mode, as iOS's ring/silent switch: silent or vibrate is the switch at
     * silent. A phone with no switch would otherwise be taken for one at silent.
     */
    private final android.content.BroadcastReceiver ringerMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            link.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        }
    };

    /**
     * A boot that ends after it started: ikernel is up, then its first process, launchd, exits
     * (a guest process trapped, a daemon crash-looped until the system gave up) and the panel
     * never answers. The panel used to keep the boot screen, and the reason stayed in
     * files/ikernel.log, where only adb found it. This watches the system this app process
     * started for five minutes and, when it ends, says so with the log's last word on it
     * (Kernel.why: the guest process and its signal, launchd's status).
     */
    private void watchBoot(android.content.Context app) {
        final int boot = Kernel.generation();  // this boot's: another one's end is not this one's
        // A watcher of an earlier boot may still be alive (its report is dropped by Kernel.report):
        // that is not a reason to leave this boot unwatched.
        if (bootWatch != null && bootWatch.isAlive() && bootWatched == boot) return;
        bootWatched = boot;
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150; i++) {
                android.os.SystemClock.sleep(2000);
                if (!Kernel.ended()) continue;
                String why = Kernel.why(app);
                Kernel.report(boot, () -> panel.showFailure(  // unless a later boot took over
                        Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        why != null ? why : app.getString(R.string.status_failed_detail)));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            if (!landing && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** An output came or went: its step can be Android's own, so iOS's is applied again. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == LOCATION_REQUEST && Location.permitted(this)) location.start(this);
        java.io.File guestRoot = new java.io.File(Kernel.home(this), "root");
        if (request == LOCATION_REQUEST && ContactsSync.permitted(this) && !GuestFiles.isOff(guestRoot, "contacts") &&
                !GuestFiles.isOff(guestRoot, "hostd")) ContactsSync.start(this);
        if (request == LOCATION_REQUEST && CalendarSync.permitted(this) && !GuestFiles.isOff(guestRoot, "calendar") &&
                !GuestFiles.isOff(guestRoot, "hostd")) CalendarSync.start(this);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    /** iOS's appearance follows Android's night mode (guest/hostd/appearance.m). */
    private void followNightMode() {
        int night = getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        host.write("appearance", night == android.content.res.Configuration.UI_MODE_NIGHT_YES ? "1 dark\n" : "1 light\n");
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        followNightMode();  // the activity is not made again for it: configChanges has uiMode
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        applyGuestVolume();
    }

    /** iOS's volume on the media stream; applied again as the output changes (a route, a
     *  device of its own volume), which Android does without telling this app. */
    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
    }

    @Override
    protected void onStop() {
        location.stop();
        clip.stop();
        host.stop();
        if (modesOn) modes.stop();
        Notifications.shown(false);
        if (camera != null) { camera.close(); camera = null; }
        if (!NowPlaying.keep(sound)) sound.stop();  // while iOS plays, its sound goes on
        mic.stop();
        if (haptics != null) { haptics.close(); haptics = null; }
        volumeHandler.removeCallbacks(volumePoll);
        audio.unregisterAudioDeviceCallback(deviceCallback);
        unregisterReceiver(ringerMode);
        if (volume != null) volume.stop();
        link.stop();
        volUpHeld = volDownHeld = chord = iosVolUp = iosVolDown = false;  // the new link's server has none down
        if (homeReady != null) homeReady.stop();
        link = new PanelLink(this, panel);
        panel.setLink(link);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (Kernel.onHalt == halt) Kernel.onHalt = null;
        super.onDestroy();
    }
}
