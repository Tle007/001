package com.hunterquest.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** เล่นเพลงเบื้องหลัง: ปิดจอหรือออกจากแอปเพลงก็ยังเล่นต่อ มีปุ่มควบคุมในแถบแจ้งเตือน/หน้าจอล็อก/หูฟัง */
public class MusicService extends Service implements MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener, AudioManager.OnAudioFocusChangeListener {

    static final String A_PLAY_QUEUE = "hq.music.PLAY_QUEUE", A_TOGGLE = "hq.music.TOGGLE", A_NEXT = "hq.music.NEXT",
            A_PREV = "hq.music.PREV", A_STOP = "hq.music.STOP", A_SEEK = "hq.music.SEEK", A_MODE = "hq.music.MODE";
    static final String CHANNEL = "music";
    static final int NID = 4242;

    static class Track {
        final String uri, title;
        Track(String u, String t) { uri = u; title = t; }
    }

    interface Listener { void onState(); }

    static volatile MusicService inst;
    static volatile Listener listener;
    static List<Track> pendingQueue;
    static int pendingIndex;
    static boolean shuffle = false;
    static int repeat = 0; // 0 = ไม่วน, 1 = วนทั้งรายการ, 2 = วนเพลงเดียว

    private final List<Track> queue = new ArrayList<>();
    private final List<Integer> order = new ArrayList<>();
    private int pos = -1;
    private MediaPlayer mp;
    private boolean prepared = false, playing = false, resumeOnFocus = false, noisyRegistered = false;
    private int errors = 0;
    private MediaSession session;
    private AudioManager am;
    private AudioFocusRequest focusRequest;

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); } // ถอดหูฟัง → หยุดชั่วคราว
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "เครื่องเล่นเพลง", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        session = new MediaSession(this, "HunterQuestMusic");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(true); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long p) { seek((int) p); }
            @Override public void onStop() { stopAll(); }
        });
        Intent open = new Intent(this, MainActivity.class);
        session.setSessionActivity(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (A_PLAY_QUEUE.equals(a)) {
            goForeground(); // ต้องเรียกทันทีเมื่อเริ่มด้วย startForegroundService
            if (pendingQueue != null) setQueue(pendingQueue, pendingIndex);
            pendingQueue = null;
        } else if (A_TOGGLE.equals(a)) { if (playing) pause(); else play(); }
        else if (A_NEXT.equals(a)) next(true);
        else if (A_PREV.equals(a)) prev();
        else if (A_STOP.equals(a)) stopAll();
        else if (A_SEEK.equals(a)) seek(intent.getIntExtra("ms", 0));
        else if (A_MODE.equals(a)) { rebuildOrder(); update(); }
        else if (queue.isEmpty()) stopSelf();
        return START_NOT_STICKY;
    }

    // ---------- คิวเพลง ----------
    private void setQueue(List<Track> list, int index) {
        queue.clear();
        queue.addAll(list);
        if (queue.isEmpty()) { stopAll(); return; }
        buildOrder(Math.max(0, Math.min(index, queue.size() - 1)));
        playCurrent();
    }

    private void buildOrder(int startIdx) {
        order.clear();
        for (int i = 0; i < queue.size(); i++) order.add(i);
        if (shuffle) {
            order.remove(Integer.valueOf(startIdx));
            Collections.shuffle(order);
            order.add(0, startIdx);
            pos = 0;
        } else {
            pos = startIdx;
        }
    }

    private void rebuildOrder() {
        if (queue.isEmpty()) return;
        buildOrder(currentIndex());
    }

    private int currentIndex() { return (pos >= 0 && pos < order.size()) ? order.get(pos) : 0; }

    private Track current() { return queue.isEmpty() ? null : queue.get(currentIndex()); }

    // ---------- การเล่น ----------
    private void playCurrent() {
        Track t = current();
        if (t == null) return;
        releasePlayer();
        mp = new MediaPlayer();
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mp.setOnPreparedListener(this);
        mp.setOnCompletionListener(this);
        mp.setOnErrorListener(this);
        prepared = false;
        playing = true;
        try {
            mp.setDataSource(this, Uri.parse(t.uri));
            mp.prepareAsync();
        } catch (Exception e) {
            onError(mp, 0, 0);
            return;
        }
        update();
    }

    @Override
    public void onPrepared(MediaPlayer p) {
        prepared = true;
        errors = 0;
        if (playing && requestFocus()) p.start();
        else playing = false;
        update();
    }

    @Override
    public void onCompletion(MediaPlayer p) {
        if (repeat == 2 && prepared) { p.seekTo(0); p.start(); update(); return; }
        next(false);
    }

    @Override
    public boolean onError(MediaPlayer p, int what, int extra) {
        errors++;
        prepared = false;
        if (errors < queue.size()) next(false); // ไฟล์เปิดไม่ได้ → ข้ามไปเพลงถัดไป
        else { playing = false; update(); }
        return true;
    }

    void play() {
        if (mp != null && prepared) {
            if (requestFocus()) { mp.start(); playing = true; }
            update();
        } else if (!queue.isEmpty()) {
            playCurrent();
        }
    }

    void pause() {
        if (mp != null && prepared && mp.isPlaying()) mp.pause();
        playing = false;
        update();
    }

    void next(boolean byUser) {
        if (queue.isEmpty()) return;
        if (pos + 1 < order.size()) pos++;
        else if (repeat == 1 || byUser) { if (shuffle) buildOrder(order.get(0)); pos = 0; }
        else { // จบรายการ
            playing = false;
            if (mp != null && prepared) mp.seekTo(0);
            update();
            return;
        }
        playCurrent();
    }

    void prev() {
        if (queue.isEmpty()) return;
        if (mp != null && prepared && mp.getCurrentPosition() > 3000) { mp.seekTo(0); update(); return; }
        pos = (pos - 1 + order.size()) % order.size();
        playCurrent();
    }

    void seek(int ms) {
        if (mp != null && prepared) mp.seekTo(Math.max(0, ms));
        update();
    }

    void stopAll() {
        releasePlayer();
        playing = false;
        queue.clear();
        order.clear();
        abandonFocus();
        unregisterNoisy();
        stopForegroundCompat(true);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NID);
        stopSelf();
        notifyListener();
    }

    private void releasePlayer() {
        if (mp != null) {
            try { mp.reset(); } catch (Exception ignored) {}
            mp.release();
            mp = null;
        }
        prepared = false;
    }

    // ---------- เสียงจากแอปอื่น (สายเข้า, วิดีโอ ฯลฯ) ----------
    private boolean requestFocus() {
        int r;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setOnAudioFocusChangeListener(this).setWillPauseWhenDucked(false).build();
            }
            r = am.requestAudioFocus(focusRequest);
        } else {
            r = am.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) { if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest); }
        else am.abandonAudioFocus(this);
    }

    @Override
    public void onAudioFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) { resumeOnFocus = false; pause(); }
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) { resumeOnFocus = playing; pause(); }
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) { if (mp != null) mp.setVolume(.3f, .3f); }
        else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (mp != null) mp.setVolume(1f, 1f);
            if (resumeOnFocus) { resumeOnFocus = false; play(); }
        }
    }

    private void registerNoisy() {
        if (!noisyRegistered) {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(noisy, f);
            noisyRegistered = true;
        }
    }

    private void unregisterNoisy() {
        if (noisyRegistered) { try { unregisterReceiver(noisy); } catch (Exception ignored) {} noisyRegistered = false; }
    }

    // ---------- แจ้งเตือน + หน้าจอล็อก ----------
    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, MusicService.class).setAction(a);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        Track t = current();
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        open.putExtra("page", "music");
        b.setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF3EA6FF)
                .setContentTitle(t == null ? "Hunter Quest" : t.title)
                .setContentText(playing ? "กำลังเล่น · Hunter Quest" : "หยุดชั่วคราว · Hunter Quest")
                .setContentIntent(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setDeleteIntent(action(A_STOP, 14))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_previous), "ก่อนหน้า", action(A_PREV, 11)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                        playing ? "หยุด" : "เล่น", action(A_TOGGLE, 12)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_next), "ถัดไป", action(A_NEXT, 13)).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NID, buildNotification());
        } catch (Exception ignored) {}
    }

    private void stopForegroundCompat(boolean remove) {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(remove ? STOP_FOREGROUND_REMOVE : STOP_FOREGROUND_DETACH);
        else stopForeground(remove);
    }

    private void update() {
        Track t = current();
        int dur = (mp != null && prepared) ? mp.getDuration() : 0;
        int p = (mp != null && prepared) ? mp.getCurrentPosition() : 0;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t == null ? "" : t.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Hunter Quest")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, dur).build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, p, playing ? 1f : 0f).build());
        if (t != null) {
            if (playing) { registerNoisy(); goForeground(); }
            else {
                unregisterNoisy();
                stopForegroundCompat(false);
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                try { if (nm != null) nm.notify(NID, buildNotification()); } catch (Exception ignored) {}
            }
        }
        notifyListener();
    }

    private static void notifyListener() {
        Listener l = listener;
        if (l != null) try { l.onState(); } catch (Exception ignored) {}
    }

    /** สถานะสำหรับหน้าแอป */
    static String stateJson() {
        JSONObject o = new JSONObject();
        try {
            MusicService s = inst;
            o.put("shuffle", shuffle);
            o.put("repeat", repeat);
            if (s == null || s.queue.isEmpty()) { o.put("active", false); return o.toString(); }
            Track t = s.current();
            o.put("active", true);
            o.put("playing", s.playing);
            o.put("title", t.title);
            o.put("uri", t.uri);
            o.put("pos", (s.mp != null && s.prepared) ? s.mp.getCurrentPosition() : 0);
            o.put("dur", (s.mp != null && s.prepared) ? s.mp.getDuration() : 0);
        } catch (Exception ignored) {}
        return o.toString();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!playing) stopAll(); // ปัดแอปทิ้งตอนหยุดอยู่ → ปิดเครื่องเล่น (ถ้ากำลังเล่น ให้เล่นต่อ)
    }

    @Override
    public void onDestroy() {
        releasePlayer();
        abandonFocus();
        unregisterNoisy();
        session.release();
        inst = null;
        notifyListener();
        super.onDestroy();
    }
}
