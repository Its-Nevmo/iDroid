// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.util.function.Supplier;

/**
 * What iOS plays, in Android's media controls: the nowplaying module of the host bridges'
 * daemon (guest/hostd/nowplaying.m, which has the format) writes the now-playing app's title,
 * artist, album, position and artwork, and this shows them as a media session with its
 * notification, for the life of the app's process. Its buttons, the lock screen's and a
 * headset's go back to iOS: as media keys over the panel link while iOS is on the screen
 * (as the app's own media keys do), through the module otherwise.
 *
 * While iOS plays, its sound goes on when the app leaves the screen (MainActivity hands the
 * speaker's link over: keep), and stops with the playing; playing again from Android's
 * controls brings it back.
 */
final class NowPlaying implements HostBridge.Handler {
    static final String FILE = "nowplaying";
    private static final String TAG = "iDroid";
    private static final String CHANNEL = "ios_media";
    private static final int NOTIFICATION = 0x4E50;  // 'NP'
    private static final String ACTION = "dev.idroid.panel.NOW_PLAYING.";
    private static NowPlaying instance;
    private static volatile Supplier<PanelLink> link = () -> null;

    private final Context context;
    private final HostBridge bridge;
    private final File art;
    private final MediaSession session;
    private boolean playing;
    private boolean shown;     // the notification is up
    private long seq = -1;
    private long artLength = -1;
    private Bitmap artwork;
    private AudioLink kept;    // the speaker's link, kept while iOS plays and the app is away
    private boolean away;      // the app is not on the screen

    private final BroadcastReceiver buttons = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a != null && a.startsWith(ACTION)) send(a.substring(ACTION.length()));
        }
    };

    private NowPlaying(Context c) {
        context = c.getApplicationContext();
        bridge = new HostBridge(context);
        art = new File(Kernel.home(context), "root/private/var/idroid/nowplaying-art");
        session = new MediaSession(context, "iOS");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { send("play"); }
            @Override public void onPause() { send("pause"); }
            @Override public void onSkipToNext() { send("next"); }
            @Override public void onSkipToPrevious() { send("previous"); }
        });
        IntentFilter f = new IntentFilter();
        for (String cmd : new String[] {"toggle", "next", "previous"}) f.addAction(ACTION + cmd);
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(buttons, f, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(buttons, f);
        bridge.on(FILE, this);
    }

    /** Starts watching, once a process; `panel` gives the panel link of the time, if any. */
    static synchronized void start(Context c, Supplier<PanelLink> panel) {
        link = panel;
        if (instance == null) {
            instance = new NowPlaying(c);
            instance.bridge.start();
        }
    }

    /**
     * The app leaves the screen: true if iOS plays and keeps `sound` going until it stops,
     * false if the caller is to stop it.
     */
    static synchronized boolean keep(AudioLink sound) {
        NowPlaying n = instance;
        if (n == null) return false;
        synchronized (n) {
            n.away = true;
            if (!n.playing) return false;
            n.kept = sound;
            return true;
        }
    }

    /** The app is on the screen again: the speaker's link it kept, or null. */
    static synchronized AudioLink takeBack() {
        NowPlaying n = instance;
        if (n == null) return null;
        synchronized (n) {
            n.away = false;
            AudioLink a = n.kept;
            n.kept = null;
            return a;
        }
    }

    private void send(String cmd) {
        PanelLink l = link.get();
        if (l != null && l.connected()) {
            int usage = cmd.equals("play") ? PanelLink.USAGE_PLAY
                    : cmd.equals("pause") ? PanelLink.USAGE_PAUSE
                    : cmd.equals("next") ? PanelLink.USAGE_NEXT
                    : cmd.equals("previous") ? PanelLink.USAGE_PREVIOUS
                    : PanelLink.USAGE_PLAY_PAUSE;
            l.key(usage, true);
            l.key(usage, false);
        } else {
            bridge.write("nowplaying-cmd", "1 " + System.currentTimeMillis() + " " + cmd + "\n");
        }
    }

    @Override
    public synchronized void onText(String text) {
        String[] f = text.split("\t", -1);
        if (f.length < 9 || !f[0].equals("1")) return;
        long s;
        double duration, elapsed;
        long artBytes;
        try {
            s = Long.parseLong(f[1]);
            duration = Double.parseDouble(f[6]);
            elapsed = Double.parseDouble(f[7]);
            artBytes = Long.parseLong(f[8].trim());
        } catch (NumberFormatException e) {
            return;
        }
        if (s == seq) return;
        seq = s;
        String title = f[3], artist = f[4], album = f[5];
        playing = f[2].equals("1") && !title.isEmpty();
        if (!playing && kept != null) {  // the sound the app kept going has stopped
            kept.stop();
            kept = null;
        } else if (playing && away && kept == null) {  // played again from Android's controls
            kept = new AudioLink();
            kept.start(Kernel.panelPort + 1);  // the speaker's port follows the panel's
        }
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (title.isEmpty()) {
            session.setActive(false);
            if (shown && nm != null) nm.cancel(NOTIFICATION);
            shown = false;
            return;
        }
        if (artBytes != artLength) {
            artLength = artBytes;
            artwork = artBytes > 0 ? BitmapFactory.decodeFile(art.getPath()) : null;
        }
        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album);
        if (duration > 0) m.putLong(MediaMetadata.METADATA_KEY_DURATION, (long) (duration * 1000));
        if (artwork != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork);
        session.setMetadata(m.build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE |
                        PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        elapsed >= 0 ? (long) (elapsed * 1000) : PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        playing ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());
        session.setActive(true);
        if (nm == null || !Notifications.permitted(context)) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.ios_media_channel),
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(artist.isEmpty() ? album : artist)
                .setLargeIcon(artwork)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(action(android.R.drawable.ic_media_previous, R.string.media_previous, "previous", 1))
                .addAction(action(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? R.string.media_pause : R.string.media_play, "toggle", 2))
                .addAction(action(android.R.drawable.ic_media_next, R.string.media_next, "next", 3))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        try {
            nm.notify(NOTIFICATION, b.build());
            shown = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "now playing: cannot post", e);
        }
    }

    private Notification.Action action(int icon, int label, String cmd, int code) {
        PendingIntent pi = PendingIntent.getBroadcast(context, code,
                new Intent(ACTION + cmd).setPackage(context.getPackageName()), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(label), pi).build();
    }
}
