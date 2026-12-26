// Copyright 2026 Woohyun Shin (sinusinu)
// SPDX-License-Identifier: GPL-3.0-only

package kr.pe.sinu.uranus;

import static android.content.Intent.ACTION_TIME_TICK;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.provider.DocumentsContract;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaStyleNotificationHelper;

import java.util.ArrayList;

public class MediaPlaybackService extends Service {
    private static final int NOTIFICATION_ID = 1;
    private static final String CHANNEL_ID = "kr.pe.sinu.uranus.notification";
    private static final String ACTION_NOTIFICATION_DISMISSED = "kr.pe.sinu.uranus.NOTIFICATION_DISMISSED";
    private static final String ACTION_NOTIFICATION_PLAY_PAUSE = "kr.pe.sinu.uranus.NOTIFICATION_PLAY_PAUSE";
    private static final String ACTION_NOTIFICATION_PREV = "kr.pe.sinu.uranus.NOTIFICATION_PREV";
    private static final String ACTION_NOTIFICATION_NEXT = "kr.pe.sinu.uranus.NOTIFICATION_NEXT";

    public static final int REPEAT_MODE_NO_REPEAT = 0;
    public static final int REPEAT_MODE_REPEAT_ALL = 1;
    public static final int REPEAT_MODE_REPEAT_ONE = 2;
    public static final int REPEAT_MODE_SHUFFLE = 3;

    public static final int PLAYBACK_SPEED_0P25X = -4;
    public static final int PLAYBACK_SPEED_0P50X = -3;
    public static final int PLAYBACK_SPEED_0P75X = -2;
    public static final int PLAYBACK_SPEED_0P90X = -1;
    public static final int PLAYBACK_SPEED_1X    =  0;
    public static final int PLAYBACK_SPEED_1P10X =  1;
    public static final int PLAYBACK_SPEED_1P25X =  2;
    public static final int PLAYBACK_SPEED_1P50X =  3;
    public static final int PLAYBACK_SPEED_1P75X =  4;
    public static final int PLAYBACK_SPEED_2X    =  5;

    public class LocalBinder extends Binder {
        public MediaPlaybackService getService() {
            return MediaPlaybackService.this;
        }
    }

    private final IBinder binder = new LocalBinder();

    private MediaSession mediaSession;
    private ExoPlayer player;

    private SharedPreferences sp;
    private int repeatMode = REPEAT_MODE_NO_REPEAT;
    private int volumeMultiplier = 100;

    private long sleepTimerTargetMinutes = 0;
    private BroadcastReceiver sleepTimeCheckReceiver;

    private int playbackSpeed = PLAYBACK_SPEED_1X;

    private ArrayList<PlaylistItem> playlist;
    private String playlistName;

    private MpsEventListener eventListener;
    private NotificationIntentsReceiver notificationIntentsReceiver;
    private BecomingNoisyReceiver noisyReceiver;

    // FIXME: notification not updating properly when using "Play from" feature?

    @OptIn(markerClass = UnstableApi.class)
    @Override
    public void onCreate() {
        super.onCreate();

        player = new ExoPlayer.Builder(this)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setUsage(C.USAGE_MEDIA)
                        .build(), true)
                .build();

        player.setPlayWhenReady(false);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_ENDED && repeatMode == REPEAT_MODE_NO_REPEAT) {
                    // playback ended with repeat mode set to no repeat
                    // seek back to the beginning of the last track, keep the player paused
                    // this should make pressing play button on this state play the last song again
                    player.setPlayWhenReady(false);
                    player.seekTo(playlist.size() - 1, 0);
                    player.prepare();
                }
                updateNotification();
                if (eventListener != null) eventListener.onMediaChanged();
            }

            @Override
            public void onMediaMetadataChanged(@NonNull MediaMetadata mediaMetadata) {
                updateNotification();
                if (eventListener != null) eventListener.onMediaChanged();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                try {
                    if (isPlaying) startForeground(NOTIFICATION_ID, buildNotification());
                    else stopForeground(Service.STOP_FOREGROUND_DETACH);
                } catch (RuntimeException ignored) {}
                updateNotification();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                Log.e("Uranus", "Player error! " + error.getMessage());
            }
        });

        mediaSession = new MediaSession.Builder(this, player)
                .build();

        playlist = new ArrayList<>();
        playlistName = getString(R.string.common_default_playlist_name);

        sp = getSharedPreferences("kr.pe.sinu.uranus.prefs", MODE_PRIVATE);
        setRepeatMode(sp.getInt("repeat_mode", REPEAT_MODE_NO_REPEAT), false);
        setVolumeMultiplier(Math.clamp(sp.getInt("vol_mul", 100), 0, 100), false);

        sleepTimeCheckReceiver = new SleepTimerCheckReceiver();
        ContextCompat.registerReceiver(this, sleepTimeCheckReceiver, new IntentFilter(ACTION_TIME_TICK), ContextCompat.RECEIVER_NOT_EXPORTED);

        notificationIntentsReceiver = new NotificationIntentsReceiver();
        ContextCompat.registerReceiver(this, notificationIntentsReceiver, new IntentFilter(ACTION_NOTIFICATION_PLAY_PAUSE), ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(this, notificationIntentsReceiver, new IntentFilter(ACTION_NOTIFICATION_PREV), ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(this, notificationIntentsReceiver, new IntentFilter(ACTION_NOTIFICATION_NEXT), ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(this, notificationIntentsReceiver, new IntentFilter(ACTION_NOTIFICATION_DISMISSED), ContextCompat.RECEIVER_NOT_EXPORTED);

        noisyReceiver = new BecomingNoisyReceiver();
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        eventListener = null;
        if (sleepTimerTargetMinutes == 0 && playbackSpeed == PLAYBACK_SPEED_1X && playlist.isEmpty()) {
            stopSelf();
        }
        return false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mediaSession.release();
        player.release();
        try { unregisterReceiver(notificationIntentsReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(sleepTimeCheckReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    public ArrayList<PlaylistItem> getPlaylist() {
        return new ArrayList<>(playlist);
    }

    public void setPlaylist(ArrayList<PlaylistItem> newPlaylist) {
        boolean newPlaylistContainsCurrentSong = false;
        var currentPlayingIndex = getCurrentPlayingIndex();
        if (currentPlayingIndex != -1) {
            var currentPlayingItem = playlist.get(currentPlayingIndex);
            for (var newItems : newPlaylist) {
                if (newItems.uriSource.equals(currentPlayingItem.uriSource)) {
                    newPlaylistContainsCurrentSong = true;
                    break;
                }
            }
        }
        playlist.clear();
        if (newPlaylist.isEmpty()) {
            player.setMediaItems(new ArrayList<>(), true);
            player.stop();
            return;
        }
        playlist.addAll(newPlaylist);
        ArrayList<MediaItem> playerPlaylist = new ArrayList<>(newPlaylist.size());
        for (var pi : newPlaylist) {
            var pmi = MediaItem.fromUri(pi.uriSource);
            if (pmi.mediaMetadata.title == null) {
                Log.d("Uranus", "Media with null title found");
                pmi = new MediaItem.Builder()
                        .setUri(pi.uriSource)
                        .setMediaMetadata(
                                new MediaMetadata.Builder()
                                        .setTitle(Util.stripFileExt(pi.filename))
                                        .build()
                        )
                        .build();
            }
            playerPlaylist.add(pmi);
        }
        player.setMediaItems(playerPlaylist, !newPlaylistContainsCurrentSong);
        if (!newPlaylistContainsCurrentSong) {
            player.seekTo(0, 0);
            player.stop();
        }
    }

    public boolean play() {
        if (playlist.isEmpty()) return false;
        if (player.getPlaybackState() != Player.STATE_READY) player.prepare();
        if (!player.getPlayWhenReady()) player.setPlayWhenReady(true);
        return true;
    }

    public void pause() {
        if (!isReadyOrBuffering() || !player.getPlayWhenReady()) return;
        player.setPlayWhenReady(false);
    }

    public void goPrevious() { player.seekToPrevious(); }

    public void goNext() { player.seekToNext(); }

    public void jumpTo(int index) { player.seekTo(index, 0); }

    public void setCurrentPlaylistName(String newName) { playlistName = newName; }

    public String getCurrentPlaylistName() { return playlistName; }

    public boolean isReadyOrBuffering() { return player.getPlaybackState() == Player.STATE_READY || player.getPlaybackState() == Player.STATE_BUFFERING; }

    public boolean isPlaying() { return player.isPlaying(); }

    public int getPlaybackState() { return player.getPlaybackState(); }

    public boolean getPlayWhenReady() { return player.getPlayWhenReady(); }

    public void seekTo(int position) { player.seekTo(position); }

    public long getCurrentPosition() { return player.getCurrentPosition(); }

    public long getDuration() { return player.getDuration(); }

    public int getCurrentPlayingIndex() {
        if (player.getPlaybackState() != Player.STATE_READY && player.getPlaybackState() != Player.STATE_BUFFERING) return -1;
        return player.getCurrentMediaItemIndex();
    }

    public int getRepeatMode() { return repeatMode; }

    public void setRepeatMode(int repeatMode, boolean save) {
        this.repeatMode = repeatMode;
        if (save) sp.edit().putInt("repeat_mode", repeatMode).apply();

        switch (repeatMode) {
            case REPEAT_MODE_NO_REPEAT:
                player.setRepeatMode(Player.REPEAT_MODE_OFF);
                player.setShuffleModeEnabled(false);
                break;
            case REPEAT_MODE_REPEAT_ALL:
                player.setRepeatMode(Player.REPEAT_MODE_ALL);
                player.setShuffleModeEnabled(false);
                break;
            case REPEAT_MODE_REPEAT_ONE:
                player.setRepeatMode(Player.REPEAT_MODE_ONE);
                player.setShuffleModeEnabled(false);
                break;
            case REPEAT_MODE_SHUFFLE:
                player.setRepeatMode(Player.REPEAT_MODE_ALL);
                player.setShuffleModeEnabled(true);
                break;
        }
    }

    public int getVolumeMultiplier() {
        return volumeMultiplier;
    }

    public void setVolumeMultiplier(int percent, boolean save) {
        volumeMultiplier = percent;
        player.setVolume(volumeMultiplier / 100f);
        if (save) sp.edit().putInt("vol_mul", percent).apply();
    }

    public long getSleepTimerTargetMinutes() {
        return sleepTimerTargetMinutes;
    }

    public void setSleepTimerTargetMinutes(long timestamp) {
        sleepTimerTargetMinutes = timestamp;
    }

    public int getPlaybackSpeed() {
        return playbackSpeed;
    }

    public void setPlaybackSpeed(int speed) {
        playbackSpeed = Math.clamp(speed, PLAYBACK_SPEED_0P25X, PLAYBACK_SPEED_2X);
        switch (playbackSpeed) {
            case PLAYBACK_SPEED_0P25X:
                player.setPlaybackSpeed(0.25f);
                break;
            case PLAYBACK_SPEED_0P50X:
                player.setPlaybackSpeed(0.5f);
                break;
            case PLAYBACK_SPEED_0P75X:
                player.setPlaybackSpeed(0.75f);
                break;
            case PLAYBACK_SPEED_0P90X:
                player.setPlaybackSpeed(0.90f);
                break;
            case PLAYBACK_SPEED_1P10X:
                player.setPlaybackSpeed(1.10f);
                break;
            case PLAYBACK_SPEED_1P25X:
                player.setPlaybackSpeed(1.25f);
                break;
            case PLAYBACK_SPEED_1P50X:
                player.setPlaybackSpeed(1.5f);
                break;
            case PLAYBACK_SPEED_1P75X:
                player.setPlaybackSpeed(1.75f);
                break;
            case PLAYBACK_SPEED_2X:
                player.setPlaybackSpeed(2f);
                break;
            default:
                player.setPlaybackSpeed(1f);
                break;
        }
    }

    public MpsMeta getMpsCurrentMeta() {
        if (player.getPlaybackState() != Player.STATE_READY && player.getPlaybackState() != Player.STATE_BUFFERING) return null;
        var currentPlayingIndex = getCurrentPlayingIndex();
        var nowPlaying = playlist.get(currentPlayingIndex);
        var nowPlayingUri = Uri.parse(nowPlaying.uriSource);

        String filename;
        long size;
        long lastModified;
        try (var cursor = getContentResolver().query(nowPlayingUri, new String[] {
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        }, null, null, null)) {
            if (cursor == null) {
                filename = null;
                size = 0;
                lastModified = 0;
            } else {
                cursor.moveToFirst();
                filename = cursor.getString(0);
                size = cursor.getLong(1);
                lastModified = cursor.getLong(2);
            }
        }

        String title;
        String artist;
        String album;

        MediaMetadataCache.CacheableMediaMetadata mm = null;

        if (filename == null) {
            // couldn't retrieve file info, fallback to using player metadata
            var nowPlayingMetadata = player.getMediaMetadata();
            title = (nowPlayingMetadata.displayTitle != null ? nowPlayingMetadata.displayTitle.toString() : Util.stripFileExt(playlist.get(currentPlayingIndex).filename));
            artist = "??unk";
            if (nowPlayingMetadata.artist != null) artist = nowPlayingMetadata.artist.toString();
            album = "??unk";
            if (nowPlayingMetadata.albumTitle != null) album = nowPlayingMetadata.albumTitle.toString();
        } else {
            // use data from mmc
            var mmc = MediaMetadataCache.getInstance();
            mm = mmc.getMediaMetadata(this, filename, nowPlayingUri, size, lastModified);
            title = mm.title;
            artist = mm.artist;
            album = mm.album;
        }

        return new MpsMeta(title, artist, album, Uri.parse(playlist.get(currentPlayingIndex).uriSource), mm);
    }

    public static class MpsMeta {
        String title;
        String artist;
        String album;
        Uri uri;
        MediaMetadataCache.CacheableMediaMetadata mm;

        public MpsMeta(String title, String artist, String album, Uri uri, MediaMetadataCache.CacheableMediaMetadata mm) {
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.uri = uri;
            this.mm = mm;
        }
    }

    public MpsState getMpsState() {
        if (player.getPlaybackState() == Player.STATE_READY || player.getPlaybackState() == Player.STATE_BUFFERING) {
            return new MpsState(
                    player.getDuration(),
                    player.getCurrentPosition(),
                    player.getPlayWhenReady()
            );
        } else {
            return null;
        }
    }

    public static class MpsState {
        public long duration;
        public long position;
        public boolean playButtonIsPlay;

        public MpsState(long duration, long position, boolean playButtonIsPlay) {
            this.duration = duration;
            this.position = position;
            this.playButtonIsPlay = playButtonIsPlay;
        }
    }

    public void unloadCache() {
        MediaMetadataCache.getInstance().unloadCache();
    }

    public void setEventListener(MpsEventListener eventListener) { this.eventListener = eventListener; }

    private Notification buildNotification() {
        createNotificationChannel();

        return buildNotificationBuilder().build();
    }

    private void updateNotification() {
        var notif = buildNotificationBuilder().build();

        var nm = (NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, notif);
    }

    @OptIn(markerClass = UnstableApi.class)
    private NotificationCompat.Builder buildNotificationBuilder() {
        Intent openActivityIntent = new Intent(this, MainActivity.class);
        openActivityIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openActivityPendingIntent = PendingIntent.getActivity(this, 0, openActivityIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent dismissIntent = new Intent(ACTION_NOTIFICATION_DISMISSED);
        dismissIntent.setPackage(getPackageName()); // required for implicit intents on newer APIs

        Intent ppIntent = new Intent(ACTION_NOTIFICATION_PLAY_PAUSE); ppIntent.setPackage(getPackageName());
        PendingIntent ppPendingIntent = PendingIntent.getBroadcast(this, 0, ppIntent, PendingIntent.FLAG_IMMUTABLE);
        Intent prevIntent = new Intent(ACTION_NOTIFICATION_PREV); prevIntent.setPackage(getPackageName());
        PendingIntent prevPendingIntent = PendingIntent.getBroadcast(this, 0, prevIntent, PendingIntent.FLAG_IMMUTABLE);
        Intent nextIntent = new Intent(ACTION_NOTIFICATION_NEXT); nextIntent.setPackage(getPackageName());
        PendingIntent nextPendingIntent = PendingIntent.getBroadcast(this, 0, nextIntent, PendingIntent.FLAG_IMMUTABLE);

        var currentMeta = getMpsCurrentMeta();
        String notiTitle = getString(R.string.service_empty_notification_title);
        String notiText = "";
        if (currentMeta != null) {
            // == keep this part in parity with MainActivity.updateMediaMetadata ==
            notiTitle = currentMeta.title;
            var artist = currentMeta.artist;
            if (artist.equals("??unk")) artist = getString(R.string.main_unknown_artist);
            var album = currentMeta.album;
            if (album.equals("??unk")) {
                notiText = artist;
            } else {
                notiText = String.format(getString(R.string.main_subtitle_aa_format), artist, currentMeta.album);
            }
            // == keep this part in parity with MainActivity.updateMediaMetadata ==
        }

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSmallIcon(R.drawable.ic_noti)
                .setContentTitle(notiTitle)
                .setContentText(notiText)
                .addAction(R.drawable.ic_previous, getString(R.string.acc_prev), prevPendingIntent)
                .addAction(isPlaying() ? R.drawable.ic_pause : R.drawable.ic_play, getString(R.string.acc_play_pause), ppPendingIntent)
                .addAction(R.drawable.ic_next, getString(R.string.acc_next), nextPendingIntent)
                .setStyle(new MediaStyleNotificationHelper.MediaStyle(mediaSession))
                .setContentIntent(openActivityPendingIntent)
                .setDeleteIntent(PendingIntent.getBroadcast(this, 0, dismissIntent, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(false);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.service_name), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.service_desc));
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    public interface MpsEventListener {
        void onMediaChanged();
        void onMpsExiting();
    }

    public class NotificationIntentsReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            switch (intent.getAction()) {
                case ACTION_NOTIFICATION_PLAY_PAUSE:
                    if (isPlaying()) {
                        pause();
                        stopForeground(Service.STOP_FOREGROUND_DETACH);
                    } else {
                        play();
                        try {
                            startForeground(NOTIFICATION_ID, buildNotification());
                        } catch (RuntimeException ignored) { // may trigger ForegroundServiceStartNotAllowedException on API 31+
                            updateNotification();
                        }
                    }
                    break;
                case ACTION_NOTIFICATION_PREV:
                    goPrevious();
                    break;
                case ACTION_NOTIFICATION_NEXT:
                    goNext();
                    break;
                case ACTION_NOTIFICATION_DISMISSED:
                    if (eventListener != null) eventListener.onMpsExiting();
                    stopSelf();
                    break;
            }
        }
    }

    public class SleepTimerCheckReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (sleepTimerTargetMinutes == 0) return;

            var nowMins = System.currentTimeMillis() / 60000L;
            if (sleepTimerTargetMinutes <= nowMins) {
                if (eventListener != null) eventListener.onMpsExiting();
                stopSelf();
            }
        }
    }

    public class BecomingNoisyReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pause();
            }
        }
    }
}
