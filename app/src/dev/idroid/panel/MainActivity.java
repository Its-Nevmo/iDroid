// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    private PanelLink link;
    private AudioLink sound;
    private MicLink mic;
    private HapticLink haptics;  // iOS's haptic actuator is this device's vibrator
    private CameraLink camera;
    private PanelView panel;
    private HomeReady homeReady;
    private Location location;
    private ClipLink clip;  // the clipboard, shared with iOS's
    /** The host bridges in iOS's userland (guest/hostd); features register their files on it. */
    private HostBridge host;
    private SystemModes modes;  // iOS's ringer, Low Power Mode and Do Not Disturb follow Android's
    private boolean modesOn;    // started this showing (the guest-off switch: "modes")
    private boolean askedLocation;  // once a showing: a refusal is not asked again until the next

    /** The phone's battery is this device's: each change goes to iOS over the panel link. */
    private final BroadcastReceiver battery = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return;
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int flags = 0;
            if (status == BatteryManager.BATTERY_STATUS_CHARGING) flags |= PanelLink.BATTERY_CHARGING;
            if (status == BatteryManager.BATTERY_STATUS_FULL) flags |= PanelLink.BATTERY_FULL;
            if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) flags |= PanelLink.BATTERY_EXTERNAL;
            PanelLink l = link;
            if (l != null)
                l.battery(Math.round(level * 100f / scale), flags, i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
                        i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) * 10);  // tenths of a degree
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen above Android's navigation bar, which stays shown (a swipe from
        // the bottom edge belongs to iOS's home indicator, not to a hidden bar), under the
        // status bar (hidden, onWindowFocusChanged) and around a camera cutout, as the
        // phone's own panel goes around its.
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel);
        location = new Location(this);
        motion = new Motion(this);
        clip = new ClipLink(this);
        host = new HostBridge(this);
        modes = new SystemModes(this, host, () -> link);
        host.on(Brightness.FILE, new Brightness(this));  // iOS's brightness slider is this screen's
        host.on(Alarms.FILE, new Alarms(this));  // iOS's alarms ring on Android when iOS is not running
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        root.addView(panel);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets nav = insets.getInsets(WindowInsets.Type.navigationBars());
                v.setPadding(nav.left, 0, nav.right, nav.bottom);
                return insets;
            });
        }
        setContentView(root);
        if (android.os.Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (android.os.Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
    }

    /** A back with no gesture to follow: nothing on iOS; with no iOS on the panel, out of the app. */
    private void backWithoutGesture() {
        if (!panel.showsIos()) moveTaskToBack(true);
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button, which gets onBackInvoked alone) are backWithoutGesture: nothing,
     * or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // iOS has no back from the right edge: that one ends in backWithoutGesture.
                        following = e.getSwipeEdge() != BackEvent.EDGE_RIGHT && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        following = false;
                        if (wasFollowing) panel.backEnd(true);
                        else backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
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
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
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

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        clip.focused();  // Android's clipboard is readable again, and may have changed
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.statusBars());
            c.show(WindowInsets.Type.navigationBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(app.getString(R.string.status_failed), app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            GpuWatch.start(app, panel);  // hardware rendering, watched: a refused pipeline boots on the CPU
        }, "boot").start();
        link.start();
        // A sticky broadcast: the current state comes at once, then every change.
        registerReceiver(battery, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        motion.start(this, link);  // the accelerometer and gyroscope, to iOS
        sound = NowPlaying.takeBack();  // the speaker's link, if iOS played on while the app was away
        if (sound == null) {
            sound = new AudioLink();
            sound.start();
        }
        mic = new MicLink(this);  // records only while iOS takes input, and only if permitted
        mic.start();
        haptics = new HapticLink(this);
        if (!GuestFiles.isOff(new java.io.File(Kernel.home(this), "root"), "haptics")) haptics.start();
        // Opens the camera only while a guest program asks for frames; asks for the permission then.
        startCamera();
        if (Location.permitted(this)) location.start(this);
        clip.start();
        host.start();
        java.io.File guestRoot = new java.io.File(Kernel.home(this), "root");
        modesOn = !GuestFiles.isOff(guestRoot, "modes") && !GuestFiles.isOff(guestRoot, "hostd");
        if (modesOn) modes.start();
        followNightMode();
        Notifications.start(this, true);  // iOS's notifications go to the shade while it is not shown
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
    private Motion motion;
    private boolean askedNotifications;
    private boolean askedContacts;
    private boolean askedCalendar;

    private static final int LOCATION_REQUEST = 1;
    private static final int CAMERA_REQUEST = 2;

    private void startCamera() {
        if (GuestFiles.isOff(new java.io.File(Kernel.home(this), "root"), "camera")) {  // guest-off
            camera = null;
            return;
        }
        camera = new CameraLink(this, () -> runOnUiThread(() ->
                requestPermissions(new String[] {android.Manifest.permission.CAMERA}, CAMERA_REQUEST)));
        camera.start();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == LOCATION_REQUEST && Location.permitted(this)) location.start(this);
        java.io.File guestRoot = new java.io.File(Kernel.home(this), "root");
        if (request == LOCATION_REQUEST && ContactsSync.permitted(this) && !GuestFiles.isOff(guestRoot, "contacts") &&
                !GuestFiles.isOff(guestRoot, "hostd")) ContactsSync.start(this);
        if (request == LOCATION_REQUEST && CalendarSync.permitted(this) && !GuestFiles.isOff(guestRoot, "calendar") &&
                !GuestFiles.isOff(guestRoot, "hostd")) CalendarSync.start(this);
        if (request == CAMERA_REQUEST && CameraLink.permitted(this) && camera != null) {
            camera.stop();  // a new connection hears the guest's ask again, now with the permission
            startCamera();
        }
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

    @Override
    protected void onStop() {
        motion.stop();
        location.stop();
        clip.stop();
        host.stop();
        if (modesOn) modes.stop();
        Notifications.shown(false);
        unregisterReceiver(battery);
        if (camera != null) camera.stop();
        mic.stop();
        haptics.stop();
        if (!NowPlaying.keep(sound)) sound.stop();  // while iOS plays, its sound goes on
        link.stop();
        volUpHeld = volDownHeld = chord = iosVolUp = iosVolDown = false;  // the new link's server has none down
        homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
