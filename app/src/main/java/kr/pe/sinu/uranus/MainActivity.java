// Copyright 2026 Woohyun Shin (sinusinu)
// SPDX-License-Identifier: GPL-3.0-only

package kr.pe.sinu.uranus;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.TooltipCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.media3.common.C;
import androidx.media3.common.Player;

import com.bumptech.glide.Glide;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.UUID;

import kr.pe.sinu.uranus.databinding.ActivityMainBinding;
import kr.pe.sinu.uranus.databinding.PopupMoreBinding;

public class MainActivity extends AppCompatActivity {
    public static final String EXTRA_NEW_PLAYLIST = "new_playlist";
    public static final String EXTRA_NEW_PLAYLIST_SERIALIZED = "new_playlist_serialized";
    public static final String EXTRA_NEW_PLAYLIST_NAME = "new_playlist_name";
    public static final String EXTRA_JUMP_POSITION_INDEX = "jump_position_index";

    private static final int UPDATE_MPS_STATUS_INTERVAL_MS = 450;

    private ActivityMainBinding binding;
    private SharedPreferences sp;

    private MediaPlaybackService mps;
    private boolean bound = false;

    private Handler handler;
    private Runnable rUpdateMpsState;
    private boolean shouldShowAlbumArt = true;

    PopupMoreBinding mwBinding = null;
    private PopupWindow pwMoreWindow = null;
    private BroadcastReceiver mwTimerUpdater = null;

    private boolean isSeeking = false;
    private boolean wasPlayingOnBeginSeek = false;
    private final int doubleTapSeekIntervalSec = 5;

    private ArrayList<PlaylistItem> pendingPlaylistUpdate = null;
    private String pendingPlaylistNameUpdate = null;
    private int pendingJumpPosIndex = -1;

    private ActivityResultLauncher<Intent> playlistResult;
    private ActivityResultLauncher<Intent> settingsResult;

    public MpsEventListener mpsEventListener;
    public class MpsEventListener implements MediaPlaybackService.MpsEventListener {
        @Override
        public void onMediaChanged() {
            updateMpsState();
            updateMediaMetadata();
        }

        @Override
        public void onMpsExiting() {
            if (pwMoreWindow.isShowing()) pwMoreWindow.dismiss();
            finish();
        }
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            MediaPlaybackService.LocalBinder binder = (MediaPlaybackService.LocalBinder)service;
            mps = binder.getService();
            mps.setEventListener(mpsEventListener);
            bound = true;

            if (pendingPlaylistUpdate != null) {
                mps.setPlaylist(pendingPlaylistUpdate);
                pendingPlaylistUpdate = null;
                if (pendingPlaylistNameUpdate != null) {
                    mps.setCurrentPlaylistName(pendingPlaylistNameUpdate);
                    pendingPlaylistNameUpdate = null;
                }
                if (pendingJumpPosIndex != -1) {
                    mps.jumpTo(pendingJumpPosIndex);
                    // user wants to play, start playing now
                    mps.play();
                }
                Toast.makeText(MainActivity.this, R.string.main_playlist_updated, Toast.LENGTH_SHORT).show();
            }

            updateRepeatMode();
            updateMediaMetadata();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mps = null;
            bound = false;
        }
    };

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.ll_main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        sp = getSharedPreferences("kr.pe.sinu.uranus.prefs", MODE_PRIVATE);
        var initialRepeatMode = sp.getInt("repeat_mode", MediaPlaybackService.REPEAT_MODE_NO_REPEAT);
        updateRepeatModeIcon(initialRepeatMode);

        playlistResult = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), (result) -> {
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                ArrayList<PlaylistItem> newPlaylist = null;
                try {
                    String serializedPlaylistFilename = result.getData().getStringExtra(EXTRA_NEW_PLAYLIST_SERIALIZED);
                    if (serializedPlaylistFilename == null) throw new Exception();
                    newPlaylist = Util.deserializePlaylistItems(this, serializedPlaylistFilename);
                } catch (Exception e) {
                    // either serialized filename is not given for parse failed, check the old way
                    //noinspection deprecation
                    var uncastedNewPlaylist = result.getData().getParcelableArrayListExtra(EXTRA_NEW_PLAYLIST);
                    if (uncastedNewPlaylist != null) {
                        newPlaylist = new ArrayList<PlaylistItem>(uncastedNewPlaylist.size());
                        for (var pi : uncastedNewPlaylist) newPlaylist.add((PlaylistItem) pi);
                    }
                }
                var newPlaylistName = result.getData().getStringExtra(EXTRA_NEW_PLAYLIST_NAME);
                if (newPlaylistName == null) newPlaylistName = getString(R.string.common_default_playlist_name);
                var jumpPosIndex = result.getData().getIntExtra(EXTRA_JUMP_POSITION_INDEX, -1);
                if (newPlaylist != null) {
                    // if service is not bound right now, keep the changes as pending - pending changes will be applied when the service is bound
                    if (bound) {
                        mps.setPlaylist(newPlaylist);
                        mps.setCurrentPlaylistName(newPlaylistName);
                        if (jumpPosIndex != -1) {
                            mps.jumpTo(jumpPosIndex);
                            // user wants to play, start playing now
                            mps.play();
                        }
                        Toast.makeText(MainActivity.this, R.string.main_playlist_updated, Toast.LENGTH_SHORT).show();
                    } else {
                        pendingPlaylistUpdate = newPlaylist;
                        pendingPlaylistNameUpdate = newPlaylistName;
                        pendingJumpPosIndex = jumpPosIndex;
                    }
                    if (newPlaylist.isEmpty()) {
                        resetDisplay();
                    }
                }
            }
        });

        settingsResult = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), (result) -> {
            //if (result.getData() != null) {
                // do something if command comes
            //}
        });

        int mwWidthInPx = (int)TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 320, getResources().getDisplayMetrics());
        int mwElevationInPx = (int)TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4, getResources().getDisplayMetrics());

        mwBinding = PopupMoreBinding.inflate(getLayoutInflater(), binding.getRoot(), false);
        pwMoreWindow = new PopupWindow(mwBinding.getRoot(), ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pwMoreWindow.setWidth(mwWidthInPx);
        pwMoreWindow.setElevation(mwElevationInPx);

        mwBinding.ivMoreVolMul.setOnClickListener(v -> {
            mwBinding.tvMoreTitle.setVisibility(View.VISIBLE);
            mwBinding.tvMoreTitle.setText(R.string.main_more_vol_mul);
            mwBinding.llMoreVolMul.setVisibility(View.VISIBLE);
            mwBinding.llMoreTimer.setVisibility(View.GONE);
            mwBinding.llMoreSpeed.setVisibility(View.GONE);

            int volMulValue;
            if (bound) volMulValue = mps.getVolumeMultiplier();
            else volMulValue = sp.getInt("vol_mul", 100);

            mwBinding.sbMoreVolMul.setProgress(volMulValue);
            mwBinding.tvMoreVolMulValue.setText(String.format(getString(R.string.main_more_vol_mul_value), volMulValue));
        });
        mwBinding.ivMoreTimer.setOnClickListener(v -> {
            mwBinding.tvMoreTitle.setVisibility(View.VISIBLE);
            mwBinding.tvMoreTitle.setText(R.string.main_more_timer);
            mwBinding.llMoreVolMul.setVisibility(View.GONE);
            mwBinding.llMoreTimer.setVisibility(View.VISIBLE);
            mwBinding.llMoreSpeed.setVisibility(View.GONE);

            updateSleepTimerText();
        });
        mwBinding.ivMoreSpeed.setOnClickListener(v -> {
            mwBinding.tvMoreTitle.setVisibility(View.VISIBLE);
            mwBinding.tvMoreTitle.setText(R.string.main_more_speed);
            mwBinding.llMoreVolMul.setVisibility(View.GONE);
            mwBinding.llMoreTimer.setVisibility(View.GONE);
            mwBinding.llMoreSpeed.setVisibility(View.VISIBLE);

            updateSpeedText();
        });
        mwBinding.sbMoreVolMul.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                mwBinding.tvMoreVolMulValue.setText(String.format(getString(R.string.main_more_vol_mul_value), progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (bound) {
                    mps.setVolumeMultiplier(mwBinding.sbMoreVolMul.getProgress(), true);
                } else {
                    sp.edit().putInt("vol_mul", mwBinding.sbMoreVolMul.getProgress()).apply();
                }
            }
        });
        mwBinding.btnMoreTimerAdd5min.setOnClickListener(v -> {
            addSleepTimerTime(5);
            updateSleepTimerText();
        });
        mwBinding.btnMoreTimerAdd15min.setOnClickListener(v -> {
            addSleepTimerTime(15);
            updateSleepTimerText();
        });
        mwBinding.btnMoreTimerAdd30min.setOnClickListener(v -> {
            addSleepTimerTime(30);
            updateSleepTimerText();
        });
        mwBinding.btnMoreTimerAdd60min.setOnClickListener(v -> {
            addSleepTimerTime(60);
            updateSleepTimerText();
        });
        mwBinding.btnMoreTimerCancel.setOnClickListener(v -> {
            if (bound) mps.setSleepTimerTargetMinutes(0);
            updateSleepTimerText();
        });
        mwBinding.btnMoreSpeedDecrease.setOnClickListener(v -> {
            if (bound) mps.setPlaybackSpeed(mps.getPlaybackSpeed() - 1);
            updateSpeedText();
        });
        mwBinding.btnMoreSpeedReset.setOnClickListener(v -> {
            if (bound) mps.setPlaybackSpeed(MediaPlaybackService.PLAYBACK_SPEED_1X);
            updateSpeedText();
        });
        mwBinding.btnMoreSpeedIncrease.setOnClickListener(v -> {
            if (bound) mps.setPlaybackSpeed(mps.getPlaybackSpeed() + 1);
            updateSpeedText();
        });

        binding.ivMainPlaylist.setOnClickListener(v -> {
            Intent intent = new Intent(this, PlaylistActivity.class);
            if (bound) {
                try {
                    String filename = UUID.randomUUID().toString();
                    Util.serializePlaylistItems(this, filename, mps.getPlaylist());
                    intent.putExtra(PlaylistActivity.EXTRA_PLAYLIST_SERIALIZED, filename);
                } catch (Exception e) {
                    Log.w("Uranus", "Failed to serialize mps playlist, will fallback to the old method");
                    intent.putParcelableArrayListExtra(PlaylistActivity.EXTRA_PLAYLIST, mps.getPlaylist());
                }
                intent.putExtra(PlaylistActivity.EXTRA_PLAYLIST_NAME, mps.getCurrentPlaylistName());
            }
            playlistResult.launch(intent);
        });
        binding.ivMainPrevious.setOnClickListener(v -> {
            if (bound) mps.goPrevious();
        });
        binding.ivMainNext.setOnClickListener(v -> {
            if (bound) mps.goNext();
        });
        binding.ivMainRepeat.setOnClickListener(v -> {
            if (bound) {
                var repeatMode = mps.getRepeatMode();
                repeatMode += 1;
                if (repeatMode == 4) repeatMode = 0;
                mps.setRepeatMode(repeatMode, true);
                updateRepeatModeIcon(repeatMode);
            }
        });
        binding.ivMainPlayPause.setOnClickListener(v -> {
            if (bound) {
                if (mps.isPlaying()) mps.pause();
                else if (!mps.play()) Toast.makeText(MainActivity.this, R.string.main_error_playlist_empty, Toast.LENGTH_SHORT).show();
            }
        });
        binding.ivMainSettings.setOnClickListener(v -> {
            settingsResult.launch(new Intent(this, SettingsActivity.class));
        });
        binding.ivMainMore.setOnClickListener(v -> {
            mwBinding.tvMoreTitle.setVisibility(View.GONE);
            mwBinding.llMoreVolMul.setVisibility(View.GONE);
            mwBinding.llMoreTimer.setVisibility(View.GONE);
            mwBinding.llMoreSpeed.setVisibility(View.GONE);

            pwMoreWindow.showAtLocation(binding.ivMainMore, Gravity.CENTER, 0, 0);
        });

        binding.sbMainSeekbar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                if (!bound || !mps.isReadyOrBuffering()) return;
                binding.tvMainScrub.setText(Util.toTimestamp(seekBar.getProgress() / 1000));
                beginSeek();
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!bound || !mps.isReadyOrBuffering()) return;
                endSeek();
            }

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (isSeeking) {
                    binding.tvMainTimeCurrent.setText(Util.toTimestamp(progress / 1000));
                    binding.tvMainScrub.setText(Util.toTimestamp(progress / 1000));
                }
            }
        });

        mwTimerUpdater = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!pwMoreWindow.isShowing() || mwBinding.llMoreTimer.getVisibility() != View.VISIBLE) return;
                updateSleepTimerText();
            }
        };
        final GestureDetector backwardSeekGestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (bound && mps.getPlaybackState() == Player.STATE_READY) {
                    var currentPos = mps.getCurrentPosition();
                    var duration = mps.getDuration(); if (duration == C.TIME_UNSET) duration = Long.MAX_VALUE;
                    var newPos = (int)(Math.clamp(currentPos - (doubleTapSeekIntervalSec * 1000), 0, duration));
                    mps.seekTo(newPos);

                    binding.tvMainScrub.setText(String.format(getString(R.string.main_placeholder_scrub_seek_backwards), doubleTapSeekIntervalSec));
                    binding.tvMainScrub.animate().cancel();
                    binding.tvMainScrub.setAlpha(1f);
                    binding.tvMainScrub.setVisibility(View.VISIBLE);
                    binding.tvMainScrub.animate()
                            .alpha(0f)
                            .setDuration(300)
                            .withEndAction(() -> binding.tvMainScrub.setVisibility(View.GONE))
                            .start();
                }
                return true;
            }
        });
        binding.vwMainSeekBackward.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                var handled = backwardSeekGestureDetector.onTouchEvent(event);
                if (event.getAction() == MotionEvent.ACTION_DOWN) return true;
                else return handled;
            }
        });
        final GestureDetector forwardSeekGestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (bound && mps.getPlaybackState() == Player.STATE_READY) {
                    var currentPos = mps.getCurrentPosition();
                    var duration = mps.getDuration(); if (duration == C.TIME_UNSET) duration = Long.MAX_VALUE;
                    var newPos = (int)(Math.clamp(currentPos + (doubleTapSeekIntervalSec * 1000), 0, duration));
                    mps.seekTo(newPos);

                    binding.tvMainScrub.setText(String.format(getString(R.string.main_placeholder_scrub_seek_forwards), doubleTapSeekIntervalSec));
                    binding.tvMainScrub.animate().cancel();
                    binding.tvMainScrub.setAlpha(1f);
                    binding.tvMainScrub.setVisibility(View.VISIBLE);
                    binding.tvMainScrub.animate()
                            .alpha(0f)
                            .setDuration(300)
                            .withEndAction(() -> binding.tvMainScrub.setVisibility(View.GONE))
                            .start();
                }
                return true;
            }
        });
        binding.vwMainSeekForward.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                var handled = forwardSeekGestureDetector.onTouchEvent(event);
                if (event.getAction() == MotionEvent.ACTION_DOWN) return true;
                else return handled;
            }
        });

        for (View v : new View[] {
                binding.ivMainPlaylist,
                binding.ivMainMore,
                binding.ivMainPrevious,
                binding.ivMainRepeat,
                binding.ivMainPlayPause,
                binding.ivMainSettings,
                binding.ivMainNext,
                mwBinding.ivMoreVolMul,
                mwBinding.ivMoreTimer,
                mwBinding.ivMoreSpeed,
        }) {
            TooltipCompat.setTooltipText(v, v.getContentDescription());
        }

        mpsEventListener = new MpsEventListener();

        handler = new Handler(Looper.getMainLooper());
        rUpdateMpsState = () -> {
            if (bound) updateMpsState();
            handler.postDelayed(rUpdateMpsState, UPDATE_MPS_STATUS_INTERVAL_MS);
        };
    }

    private void updateMpsState() {
        var mpsState = mps.getMpsState();
        if (mpsState != null) {
            if (!isSeeking) {
                if (mpsState.duration == C.TIME_UNSET) binding.tvMainTimeTotal.setText(R.string.main_placeholder_time);
                else binding.tvMainTimeTotal.setText(Util.toTimestamp(mpsState.duration / 1000));
                binding.tvMainTimeCurrent.setText(Util.toTimestamp(mpsState.position / 1000));
                binding.sbMainSeekbar.setMax((int) mpsState.duration);
                binding.sbMainSeekbar.setProgress((int) mpsState.position);
            }
            binding.ivMainPlayPause.setImageResource(mpsState.playButtonIsPlay ? R.drawable.ic_pause : R.drawable.ic_play);
        } else {
            if (!isSeeking) {
                binding.tvMainTimeTotal.setText(R.string.main_placeholder_time);
                binding.tvMainTimeCurrent.setText(R.string.main_placeholder_time);
                if (mps.getPlaybackState() != Player.STATE_READY && mps.getPlaybackState() != Player.STATE_BUFFERING) {
                    binding.sbMainSeekbar.setMax(0);
                    binding.sbMainSeekbar.setProgress(0);
                }
            }
            binding.ivMainPlayPause.setImageResource(R.drawable.ic_play);
        }
    }

    @MainThread
    private void updateMediaMetadata() {
        Log.d("Uranus", "activity is updating metadata...");
        if (!mps.isReadyOrBuffering()) {
            resetDisplay();
            return;
        }
        var currentMeta = mps.getMpsCurrentMeta();
        if (currentMeta == null) {
            Log.w("Uranus", "mps meta is null, will be ignored");
            return;
        }

        // only fetch metadata if service returned null metadata (hopefully it shouldn't...)
        if (currentMeta.mm == null) {
            String filename;
            long size;
            long lastModified;
            try (var cursor = getContentResolver().query(currentMeta.uri, new String[] {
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
            var mmc = MediaMetadataCache.getInstance();
            currentMeta.mm = mmc.getMediaMetadata(this, filename, currentMeta.uri, size, lastModified);
        }

        try {
            var mm = currentMeta.mm;
            String artist = mm.artist;
            if (artist.equals("??unk")) artist = getString(R.string.main_unknown_artist);
            String album = mm.album;
            binding.tvMainTitle.setText(mm.title);
            if (album.equals("??unk")) {
                // do not display album title if album title is unknown
                binding.tvMainSubtitle.setText(artist);
            } else {
                binding.tvMainSubtitle.setText(String.format(getString(R.string.main_subtitle_aa_format), artist, album));
            }
            if (shouldShowAlbumArt) {
                if (mm.cover != null) {
                    var f = new File(getCacheDir(), mm.cover);
                    if (f.exists()) {
                        Glide.with(this)
                                .load(f)
                                .into(binding.ivMainCover);
                    } else {
                        // file was there but gone? try caching again
                        try (var mmr = new MediaMetadataRetriever()) {
                            mmr.setDataSource(this, currentMeta.uri);
                            var art = mmr.getEmbeddedPicture();
                            if (art != null) {
                                var artBitmapTarget = Glide.with(this)
                                        .asBitmap()
                                        .load(art)
                                        .submit(512, 512);
                                var artBitmap = artBitmapTarget.get();
                                var tSave = new Thread(() -> {
                                    try (var fos = new FileOutputStream(f)) {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                            artBitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, fos);
                                        } else {
                                            //noinspection deprecation
                                            artBitmap.compress(Bitmap.CompressFormat.WEBP, 85, fos);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                });
                                tSave.start();
                                tSave.join();
                                Glide.with(this)
                                        .clear(artBitmapTarget);
                                Glide.with(this)
                                        .load(art)
                                        .into(binding.ivMainCover);
                            } else {
                                Log.w("Uranus", "media does not have an embedded picture? (triggered from MainActivity)");
                                binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
                            }
                        }
//                        try {
//                            var fdo = getContentResolver().openFileDescriptor(currentMeta.uri, "r");
//                            if (fdo != null) {
//                                var fd = fdo.dup().detachFd();
//                                var arts = TagLib.getPictures(fd);
//                                fdo.close();
//                                if (arts != null && arts.length > 0) {
//                                    var art = arts[0].getData();
//                                    var artBitmapFull = BitmapFactory.decodeByteArray(art, 0, art.length);
//                                    var artOriginalWidth = artBitmapFull.getWidth();
//                                    var artOriginalHeight = artBitmapFull.getHeight();
//                                    Bitmap artBitmap;
//                                    if (artOriginalWidth > 512) {
//                                        var artScaledHeight = (int) (512f * (artOriginalHeight / (float) artOriginalWidth));
//                                        artBitmap = Bitmap.createScaledBitmap(artBitmapFull, 512, artScaledHeight, true);
//                                        artBitmapFull.recycle();
//                                    } else if (artOriginalHeight > 512) {
//                                        var artScaledWidth = (int) (512f * (artOriginalWidth / (float) artOriginalHeight));
//                                        artBitmap = Bitmap.createScaledBitmap(artBitmapFull, artScaledWidth, 512, true);
//                                        artBitmapFull.recycle();
//                                    } else {
//                                        artBitmap = artBitmapFull;
//                                    }
//                                    artBitmapFull = null;
//                                    var tSave = new Thread(() -> {
//                                        try (var fos = new FileOutputStream(f)) {
//                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
//                                                artBitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, fos);
//                                            } else {
//                                                //noinspection deprecation
//                                                artBitmap.compress(Bitmap.CompressFormat.WEBP, 85, fos);
//                                            }
//                                        } catch (Exception ignored) {}
//                                    });
//                                    tSave.start();
//                                    tSave.join();
//                                    currentCover = artBitmap;
//                                    binding.ivMainCover.setImageBitmap(currentCover);
//                                } else {
//                                    // cache says there was a cover but cover file is gone and now there is no cover????
//                                    binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
//                                }
//                            } else {
//                                binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
//                            }
//                        } catch (IOException e) {
//                            Log.w("Uranus", "Failed to parse embedded picture! (triggered from MainActivity)");
//                            Log.w("Uranus", e.toString());
//                            binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
//                        }
                    }
                } else {
                    binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
                }
            } else {
                // user wants to hide cover
                binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
            }
        } catch (Exception e) {
            Log.w("Uranus", "Failed to parse media metadata!");
            Log.w("Uranus", e.toString());
        }
    }

    private void updateRepeatMode() {
        if (!bound) return;
        var repeatMode = mps.getRepeatMode();
        updateRepeatModeIcon(repeatMode);
    }

    private void updateRepeatModeIcon(int repeatMode) {
        switch (repeatMode) {
            case MediaPlaybackService.REPEAT_MODE_NO_REPEAT:
                binding.ivMainRepeat.setImageResource(R.drawable.ic_line_end);
                binding.ivMainRepeat.setContentDescription(getString(R.string.acc_repeat_none));
                break;
            case MediaPlaybackService.REPEAT_MODE_REPEAT_ALL:
                binding.ivMainRepeat.setImageResource(R.drawable.ic_repeat);
                binding.ivMainRepeat.setContentDescription(getString(R.string.acc_repeat_all));
                break;
            case MediaPlaybackService.REPEAT_MODE_REPEAT_ONE:
                binding.ivMainRepeat.setImageResource(R.drawable.ic_repeat_one);
                binding.ivMainRepeat.setContentDescription(getString(R.string.acc_repeat_one));
                break;
            case MediaPlaybackService.REPEAT_MODE_SHUFFLE:
                binding.ivMainRepeat.setImageResource(R.drawable.ic_shuffle);
                binding.ivMainRepeat.setContentDescription(getString(R.string.acc_repeat_shuffle));
                break;
        }
        TooltipCompat.setTooltipText(binding.ivMainRepeat, binding.ivMainRepeat.getContentDescription());
    }

    private void beginSeek() {
        if (isSeeking) return;
        isSeeking = true;
        binding.tvMainScrub.animate().cancel();
        binding.tvMainScrub.setAlpha(1f);
        binding.tvMainScrub.setVisibility(View.VISIBLE);
        if (mps.isReadyOrBuffering() && mps.getPlayWhenReady()) {
            wasPlayingOnBeginSeek = true;
            mps.pause();
        } else {
            wasPlayingOnBeginSeek = false;
        }
    }

    private void endSeek() {
        if (!isSeeking) return;
        isSeeking = false;
        binding.tvMainScrub.animate()
                .alpha(0f)
                .setDuration(300)
                .withEndAction(() -> binding.tvMainScrub.setVisibility(View.GONE))
                .start();
        if (mps.getPlaybackState() == Player.STATE_READY) {
            mps.seekTo(binding.sbMainSeekbar.getProgress());
            if (wasPlayingOnBeginSeek) mps.play();
        }
    }

    private void addSleepTimerTime(int minutes) {
        if (bound) {
            var nowMinutes = System.currentTimeMillis() / 60000L;
            var currentTimerTargetMinutes = mps.getSleepTimerTargetMinutes();
            if (currentTimerTargetMinutes == 0) currentTimerTargetMinutes = nowMinutes;
            var newTimerTargetMinutes = currentTimerTargetMinutes + minutes;
            if (newTimerTargetMinutes - nowMinutes > 24 * 60) {
                Toast.makeText(this, R.string.main_more_timer_error_too_long, Toast.LENGTH_SHORT).show();
            } else {
                mps.setSleepTimerTargetMinutes(newTimerTargetMinutes);
            }
        }
    }

    private void updateSleepTimerText() {
        if (bound) {
            var currentTimerTargetMinutes = mps.getSleepTimerTargetMinutes();
            if (currentTimerTargetMinutes == 0) {
                mwBinding.tvMoreTimerValue.setText(R.string.main_more_timer_desc_off);
            } else {
                int minutesLeft = (int)(currentTimerTargetMinutes - (System.currentTimeMillis() / 60000L));
                if (minutesLeft >= 60) {
                    int hoursLeft = minutesLeft / 60;
                    minutesLeft = minutesLeft % 60;
                    mwBinding.tvMoreTimerValue.setText(
                            String.format(
                                    getString(R.string.main_more_timer_desc_on_template),
                                    String.format(
                                            getString(R.string.main_more_timer_desc_on_hm),
                                            hoursLeft,
                                            minutesLeft
                                    )
                            )
                    );
                } else {
                    mwBinding.tvMoreTimerValue.setText(
                            String.format(
                                    getString(R.string.main_more_timer_desc_on_template),
                                    String.format(
                                            getString(R.string.main_more_timer_desc_on_m),
                                            minutesLeft
                                    )
                            )
                    );
                }
            }
        } else {
            mwBinding.tvMoreTimerValue.setText(R.string.main_more_timer_desc_off);
        }
    }

    private void updateSpeedText() {
        if (bound) {
            int[] texts = {
                    R.string.main_more_speed_0p25x,
                    R.string.main_more_speed_0p50x,
                    R.string.main_more_speed_0p75x,
                    R.string.main_more_speed_0p90x,
                    R.string.main_more_speed_1x,
                    R.string.main_more_speed_1p10x,
                    R.string.main_more_speed_1p25x,
                    R.string.main_more_speed_1p50x,
                    R.string.main_more_speed_1p75x,
                    R.string.main_more_speed_2x,
            };
            mwBinding.tvMoreSpeedValue.setText(String.format(getString(R.string.main_more_speed_value), getString(texts[mps.getPlaybackSpeed() + 4])));
        }
    }

    private void resetDisplay() {
        binding.ivMainCover.setImageResource(R.drawable.cover_placeholder);
        Glide.with(this).clear(binding.ivMainCover);
        binding.tvMainTitle.setText(R.string.main_placeholder_title);
        binding.tvMainSubtitle.setText(R.string.main_placeholder_subtitle);
        binding.tvMainTimeCurrent.setText(R.string.main_placeholder_time);
        binding.tvMainTimeTotal.setText(R.string.main_placeholder_time);
        binding.sbMainSeekbar.setProgress(0);
        binding.sbMainSeekbar.setMax(0);
    }

    private void loadSettings() {
        shouldShowAlbumArt = sp.getInt("hide_album_art", 0) == 0;
        binding.ivMainCover.setVisibility(shouldShowAlbumArt ? View.VISIBLE : View.INVISIBLE);
    }

    @Override
    public void finish() {
        super.finish();
        if (bound) {
            mps.unloadCache();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent intent = new Intent(this, MediaPlaybackService.class);
        try {
            startService(intent);
            bindService(intent, connection, BIND_AUTO_CREATE);
        } catch (Exception ignored) {
            finish();
            return;
        }
        rUpdateMpsState.run();
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(rUpdateMpsState);
        if (bound) {
            unbindService(connection);
            bound = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadSettings();
        registerReceiver(mwTimerUpdater, new IntentFilter(Intent.ACTION_TIME_TICK));
    }

    @Override
    protected void onPause() {
        super.onPause();
        unregisterReceiver(mwTimerUpdater);
    }
}