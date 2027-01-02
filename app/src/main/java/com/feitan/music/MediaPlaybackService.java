package com.feitan.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Equalizer;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Visualizer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media.app.NotificationCompat.MediaStyle;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class MediaPlaybackService extends Service {

    public static final String CHANNEL_ID = "feitan_playback_channel";
    public static final int NOTIF_ID = 1001;

    public static final String ACTION_UPDATE = "com.feitan.music.ACTION_UPDATE";
    public static final String ACTION_PLAY_QUEUE = "com.feitan.music.ACTION_PLAY_QUEUE";
    public static final String ACTION_CMD = "com.feitan.music.ACTION_CMD";
    public static final String ACTION_SET_EQ = "com.feitan.music.ACTION_SET_EQ";
    public static final String ACTION_SET_PARAMS = "com.feitan.music.ACTION_SET_PARAMS";
    public static final String ACTION_SET_SLEEP = "com.feitan.music.ACTION_SET_SLEEP";
    public static final String ACTION_SET_WIDGET_STYLE = "com.feitan.music.ACTION_SET_WIDGET_STYLE";
    public static final String ACTION_SYNC_STATE = "com.feitan.music.ACTION_SYNC_STATE";
    public static final String ACTION_SET_V9_OPTS = "com.feitan.music.ACTION_SET_V9_OPTS";
    public static final String ACTION_SET_AB_LOOP = "com.feitan.music.ACTION_SET_AB_LOOP";

    public static final String ACTION_PLAY_PAUSE = "com.feitan.music.ACTION_PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.feitan.music.ACTION_NEXT";
    public static final String ACTION_PREV = "com.feitan.music.ACTION_PREV";

    public static volatile String pendingArtData = null;
    public static volatile String pendingQueueJson = null;
    public static volatile String lastKnownQueueJson = null;
    public static volatile int lastKnownStartIndex = 0;

    private static final float[] EQ_CUTOFF_HZ = {
            45f, 90f, 180f, 360f, 720f, 1450f, 2900f, 5800f, 11500f, 20000f
    };
    private static final int[] UI_BAND_HZ = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};

    private static class QueueEntry {
        String id;
        long mediaId;
        String title;
        String artist;
        String album;
        double durationSec;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<QueueEntry> queue = new ArrayList<>();

    private ExoPlayer exoPlayer;
    private MediaSessionCompat mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;

    private boolean nativeMode = false;
    private boolean hasAudioFocus = false;
    private boolean pausedByTransientFocus = false;
    private boolean isDucked = false;
    private boolean noisyRegistered = false;
    private boolean widgetFrosted = false;

    // Hardware Audio Effects (API 28+ True 10-Band DynamicsProcessing + Legacy Fallback)
    private int activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
    private DynamicsProcessing dynamicsProcessing;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private LoudnessEnhancer loudnessEnhancer;
    private String eqBackendLabel = "Standby";

    private boolean eqEnabled = false;
    private final float[] eqGainsDb = new float[10];
    private int bassStrength = 0; // 0..1000
    private int preampMb = 0;     // 0..1200 mB

    // Playback parameters
    private float userVolume = 0.85f;
    private float speed = 1.0f;
    private float pitch = 1.0f;
    private int crossfadeSec = 0;
    private boolean loopOne = false;
    private boolean shuffleOn = false;
    private boolean autoplayOn = true;
    private boolean skipSilence = false;
    private boolean normalizeVolume = false;
    private boolean btAutoResume = false;
    private boolean visualizerEnabled = false;
    private long abStartMs = -1L;
    private long abEndMs = -1L;
    private Visualizer audioVisualizer;
    private long lastVisDispatchMs = 0L;
    private boolean deviceCbRegistered = false;
    private final ExecutorService bgExecutor = Executors.newFixedThreadPool(2);

    // Sleep timer
    private long sleepEndElapsedMs = 0;
    private boolean sleepEndOfTrack = false;

    // Metadata cache for HyperIsland + Widget
    private Bitmap cachedArtwork = null;
    private long lastMediaId = -1;
    private String lastTrackId = "";
    private String lastTitle = "Feitan";
    private String lastArtist = "";
    private String lastAlbum = "Feitan";
    private long lastDuration = 0;
    private long lastPosition = 0;
    private boolean lastPlaying = false;
    private long lastWidgetTickMs = 0;

    private final Runnable tickerRunnable = new Runnable() {
        @Override
        public void run() {
            if (nativeMode && exoPlayer != null) {
                long pos = Math.max(0, exoPlayer.getCurrentPosition());
                long dur = Math.max(0, exoPlayer.getDuration());
                if (dur == C.TIME_UNSET || dur < 0) dur = lastDuration;
                lastPosition = pos;
                if (dur > 0) lastDuration = dur;

                boolean playing = exoPlayer.isPlaying();
                if (playing) {
                    if (abStartMs >= 0 && abEndMs > abStartMs + 500L && pos >= abEndMs) {
                        exoPlayer.seekTo(abStartMs);
                        pos = abStartMs;
                        lastPosition = pos;
                    }
                    applyEnvelopeVolume(pos, dur);
                    checkSleepTimer();
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastWidgetTickMs >= 1000L) {
                        lastWidgetTickMs = now;
                        FeitanWidgetProvider.updateProgressOnly(MediaPlaybackService.this, pos, dur, true);
                    }
                }
                pushStateToUi();
                if (playing) {
                    mainHandler.postDelayed(this, 1000);
                }
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            hasAudioFocus = false;
            pausedByTransientFocus = false;
            if (nativeMode && exoPlayer != null) exoPlayer.pause();
            else MainActivity.dispatchMediaAction("pause", 0);
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            if (nativeMode && exoPlayer != null) {
                if (exoPlayer.isPlaying()) {
                    pausedByTransientFocus = true;
                    exoPlayer.pause();
                }
            } else {
                pausedByTransientFocus = lastPlaying;
                MainActivity.dispatchMediaAction("pause", 0);
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            isDucked = true;
            if (nativeMode && exoPlayer != null) applyEnvelopeVolume(exoPlayer.getCurrentPosition(), exoPlayer.getDuration());
            else MainActivity.dispatchMediaAction("duck", 1);
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            isDucked = false;
            if (nativeMode && exoPlayer != null) {
                applyEnvelopeVolume(exoPlayer.getCurrentPosition(), exoPlayer.getDuration());
                if (pausedByTransientFocus) {
                    pausedByTransientFocus = false;
                    exoPlayer.play();
                }
            } else {
                MainActivity.dispatchMediaAction("duck", 0);
                if (pausedByTransientFocus) {
                    pausedByTransientFocus = false;
                    MainActivity.dispatchMediaAction("play", 0);
                }
            }
        }
    };

    private String detectAudioRoute() {
        try {
            if (audioManager != null) {
                AudioDeviceInfo[] devs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                for (AudioDeviceInfo d : devs) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                        return "bluetooth";
                    }
                    if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                        return "wired";
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "speaker";
    }

    private final AudioDeviceCallback audioDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            boolean headsetAdded = false;
            if (addedDevices != null) {
                for (AudioDeviceInfo d : addedDevices) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                            || t == AudioDeviceInfo.TYPE_BLE_SPEAKER || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                        headsetAdded = true;
                        break;
                    }
                }
            }
            MainActivity.dispatchMediaAction("route_" + detectAudioRoute(), 0);
            MainActivity.dispatchMediaAction("device", 0);
            if (headsetAdded && btAutoResume && nativeMode && exoPlayer != null
                    && exoPlayer.getMediaItemCount() > 0 && !exoPlayer.isPlaying()) {
                mainHandler.postDelayed(() -> {
                    if (btAutoResume && nativeMode && exoPlayer != null && !exoPlayer.isPlaying()) {
                        requestFocus();
                        exoPlayer.play();
                    }
                }, 450);
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            MainActivity.dispatchMediaAction("route_" + detectAudioRoute(), 0);
            MainActivity.dispatchMediaAction("device", 0);
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pausedByTransientFocus = false;
                if (nativeMode && exoPlayer != null) exoPlayer.pause();
                else MainActivity.dispatchMediaAction("pause", 0);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Feitan::NativePlaybackWakeLock");
            wakeLock.setReferenceCounted(false);
        }

        initExoPlayer();

        mediaSession = new MediaSessionCompat(this, "FeitanMediaSession");
        mediaSession.setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS |
                MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
        );

        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { handlePlay(); }
            @Override public void onPause() { handlePause(); }
            @Override public void onSkipToNext() { handleNext(); }
            @Override public void onSkipToPrevious() { handlePrev(); }
            @Override public void onSeekTo(long pos) { handleSeek(pos); }
        });
        mediaSession.setActive(true);

        try {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        } catch (Exception ignored) {
        }
        try {
            if (audioManager != null) {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler);
                deviceCbRegistered = true;
            }
        } catch (Exception ignored) {
        }
    }

    private void initExoPlayer() {
        exoPlayer = new ExoPlayer.Builder(this).build();
        androidx.media3.common.AudioAttributes m3Attrs = new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();
        exoPlayer.setAudioAttributes(m3Attrs, false);
        exoPlayer.setHandleAudioBecomingNoisy(true);
        exoPlayer.setWakeMode(C.WAKE_MODE_LOCAL);
        exoPlayer.setVolume(userVolume);

        exoPlayer.addListener(new Player.Listener() {
            @Override
            public void onAudioSessionIdChanged(int audioSessionId) {
                attachAudioEffectsForSession(audioSessionId);
                pushStateToUi();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (!nativeMode) return;
                lastPlaying = isPlaying;
                if (isPlaying) {
                    acquireWakeLock();
                    attachAudioEffectsForSession(exoPlayer.getAudioSessionId());
                    mainHandler.removeCallbacks(tickerRunnable);
                    mainHandler.post(tickerRunnable);
                } else {
                    releaseWakeLock();
                    mainHandler.removeCallbacks(tickerRunnable);
                }
                syncCurrentQueueItemMetadata(false);
                updateSessionAndNotification();
                pushStateToUi();
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (!nativeMode) return;
                if (playbackState == Player.STATE_READY) {
                    attachAudioEffectsForSession(exoPlayer.getAudioSessionId());
                    long dur = exoPlayer.getDuration();
                    if (dur != C.TIME_UNSET && dur > 0) lastDuration = dur;
                    updateSessionAndNotification();
                    pushStateToUi();
                } else if (playbackState == Player.STATE_ENDED) {
                    if (sleepEndOfTrack) {
                        sleepEndOfTrack = false;
                        exoPlayer.pause();
                    }
                    lastPlaying = false;
                    releaseWakeLock();
                    updateSessionAndNotification();
                    pushStateToUi();
                }
            }

            @Override
            public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
                if (!nativeMode) return;
                if (sleepEndOfTrack && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    sleepEndOfTrack = false;
                    exoPlayer.pause();
                }
                abStartMs = -1L;
                abEndMs = -1L;
                syncCurrentQueueItemMetadata(true);
                updateSessionAndNotification();
                pushStateToUi();
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (!nativeMode) return;
                if (exoPlayer.hasNextMediaItem()) {
                    exoPlayer.seekToNextMediaItem();
                    exoPlayer.prepare();
                    exoPlayer.play();
                }
            }
        });

        attachAudioEffectsForSession(exoPlayer.getAudioSessionId());
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    // TRUE 10-BAND HARDWARE DSP ENGINE (DynamicsProcessing on API 28+ with Equalizer fallback)
    private void attachAudioEffectsForSession(int sid) {
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid <= 0) return;
        if (sid == activeAudioSessionId && (dynamicsProcessing != null || equalizer != null)) {
            applyEqSettings();
            return;
        }

        releaseAudioEffects();
        activeAudioSessionId = sid;

        try {
            Intent openFx = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
            openFx.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sid);
            openFx.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName());
            openFx.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
            sendBroadcast(openFx);
        } catch (Exception ignored) {
        }

        boolean dpReady = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                DynamicsProcessing.Config.Builder cfgBuilder = new DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,      // stereo channels
                        false,  // preEq
                        0,
                        false,  // mbc
                        0,
                        true,   // postEq (true 10-band EQ!)
                        10,
                        true    // limiter (prevents clipping on heavy bass/preamp)
                );
                DynamicsProcessing.Eq postEq = new DynamicsProcessing.Eq(true, true, 10);
                for (int i = 0; i < 10; i++) {
                    postEq.setBand(i, new DynamicsProcessing.EqBand(true, EQ_CUTOFF_HZ[i], 0f));
                }
                cfgBuilder.setPostEqAllChannelsTo(postEq);
                DynamicsProcessing.Limiter limiter = new DynamicsProcessing.Limiter(
                        true, true, 0, 2.0f, 60.0f, 10.0f, -0.5f, 0.0f
                );
                cfgBuilder.setLimiterAllChannelsTo(limiter);
                dynamicsProcessing = new DynamicsProcessing(0, sid, cfgBuilder.build());
                dpReady = true;
                eqBackendLabel = "10-Band DSP";
            } catch (Exception ignored) {
                dynamicsProcessing = null;
                dpReady = false;
            }
        }

        if (!dpReady) {
            try {
                equalizer = new Equalizer(0, sid);
                eqBackendLabel = "Hardware EQ";
            } catch (Exception ignored) {
                equalizer = null;
                eqBackendLabel = "External DSP";
            }
            try {
                loudnessEnhancer = new LoudnessEnhancer(sid);
            } catch (Exception ignored) {
                loudnessEnhancer = null;
            }
        }

        try {
            bassBoost = new BassBoost(0, sid);
        } catch (Exception ignored) {
            bassBoost = null;
        }

        applyEqSettings();
        setupVisualizerIfNeeded();
    }

    private void releaseVisualizer() {
        try {
            if (audioVisualizer != null) {
                audioVisualizer.setEnabled(false);
                audioVisualizer.release();
            }
        } catch (Exception ignored) {
        }
        audioVisualizer = null;
    }

    private void setupVisualizerIfNeeded() {
        releaseVisualizer();
        if (!visualizerEnabled || activeAudioSessionId == C.AUDIO_SESSION_ID_UNSET || activeAudioSessionId <= 0) return;
        try {
            audioVisualizer = new Visualizer(activeAudioSessionId);
            int[] range = Visualizer.getCaptureSizeRange();
            int capSize = range != null && range.length >= 2 ? Math.max(range[0], Math.min(256, range[1])) : 128;
            audioVisualizer.setCaptureSize(capSize);
            int rate = Math.min(Visualizer.getMaxCaptureRate() / 2, 20000);
            audioVisualizer.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer v, byte[] waveform, int samplingRate) {}

                @Override
                public void onFftDataCapture(Visualizer v, byte[] fft, int samplingRate) {
                    if (fft == null || fft.length < 32 || !lastPlaying) return;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastVisDispatchMs < 85L) return;
                    lastVisDispatchMs = now;
                    int bins = 16;
                    int half = fft.length / 2;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < bins; i++) {
                        int k = Math.min(half - 1, 1 + i * Math.max(1, (half - 2) / bins));
                        float r = fft[2 * k];
                        float im = fft[2 * k + 1];
                        double mag = Math.hypot(r, im);
                        int norm = (int) Math.max(0, Math.min(100, Math.round(Math.log1p(mag) * 24.0)));
                        if (i > 0) sb.append(',');
                        sb.append(norm);
                    }
                    MainActivity.dispatchVisualizer(sb.toString());
                }
            }, rate, false, true);
            audioVisualizer.setEnabled(true);
        } catch (Throwable ignored) {
            releaseVisualizer();
        }
    }

    private void applyEqSettings() {
        // 1. Primary API 28+ True 10-Band DynamicsProcessing
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dynamicsProcessing != null) {
            try {
                boolean dpOn = eqEnabled || normalizeVolume;
                dynamicsProcessing.setEnabled(dpOn);
                if (dpOn) {
                    float normDb = normalizeVolume ? 2.4f : 0f;
                    float preampDb = Math.max(0f, Math.min(12f, (eqEnabled ? (preampMb / 100f) : 0f) + normDb));
                    dynamicsProcessing.setInputGainAllChannelsTo(preampDb);

                    // Musical low-shelf bass boost added smoothly to sub-bass/bass bands
                    float bassAdd = (bassStrength / 1000f) * 8.0f;
                    DynamicsProcessing.Eq postEq = new DynamicsProcessing.Eq(true, true, 10);
                    for (int i = 0; i < 10; i++) {
                        float shelf = eqEnabled ? ((i == 0) ? bassAdd : ((i == 1) ? bassAdd * 0.8f : ((i == 2) ? bassAdd * 0.42f : 0f))) : 0f;
                        float gain = eqEnabled ? Math.max(-15f, Math.min(15f, eqGainsDb[i] + shelf)) : 0f;
                        postEq.setBand(i, new DynamicsProcessing.EqBand(true, EQ_CUTOFF_HZ[i], gain));
                    }
                    dynamicsProcessing.setPostEqAllChannelsTo(postEq);
                } else {
                    dynamicsProcessing.setInputGainAllChannelsTo(0f);
                }
            } catch (Exception ignored) {
            }
        }

        // 2. Fallback Legacy Equalizer + LoudnessEnhancer
        if (equalizer != null) {
            try {
                equalizer.setEnabled(eqEnabled);
                if (eqEnabled) {
                    short numBands = equalizer.getNumberOfBands();
                    short[] range = equalizer.getBandLevelRange();
                    short minLvl = range != null && range.length >= 2 ? range[0] : -1200;
                    short maxLvl = range != null && range.length >= 2 ? range[1] : 1200;
                    for (short b = 0; b < numBands; b++) {
                        int centerHz = Math.max(20, equalizer.getCenterFreq(b) / 1000);
                        float db = sampleUiEqDb(centerHz);
                        short mb = (short) Math.max(minLvl, Math.min(maxLvl, Math.round(db * 100f)));
                        equalizer.setBandLevel(b, mb);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (loudnessEnhancer != null) {
            try {
                int targetGain = (eqEnabled ? preampMb : 0) + (normalizeVolume ? 240 : 0);
                boolean on = targetGain > 0;
                loudnessEnhancer.setEnabled(on);
                if (on) loudnessEnhancer.setTargetGain(Math.max(0, Math.min(1200, targetGain)));
            } catch (Exception ignored) {
            }
        }

        // 3. Hardware BassBoost (active on legacy fallback or gentle complement)
        if (bassBoost != null) {
            try {
                boolean useHwBass = eqEnabled && bassStrength > 0 && (dynamicsProcessing == null);
                bassBoost.setEnabled(useHwBass);
                if (useHwBass && bassBoost.getStrengthSupported()) {
                    bassBoost.setStrength((short) Math.max(0, Math.min(1000, bassStrength)));
                }
            } catch (Exception ignored) {
            }
        }
    }

    private float sampleUiEqDb(int hz) {
        if (hz <= UI_BAND_HZ[0]) return eqGainsDb[0];
        int last = UI_BAND_HZ.length - 1;
        if (hz >= UI_BAND_HZ[last]) return eqGainsDb[last];
        for (int i = 0; i < last; i++) {
            if (hz >= UI_BAND_HZ[i] && hz <= UI_BAND_HZ[i + 1]) {
                double logHz = Math.log(hz);
                double logA = Math.log(UI_BAND_HZ[i]);
                double logB = Math.log(UI_BAND_HZ[i + 1]);
                double t = (logHz - logA) / Math.max(0.0001, (logB - logA));
                return (float) (eqGainsDb[i] + (eqGainsDb[i + 1] - eqGainsDb[i]) * t);
            }
        }
        return 0f;
    }

    private void releaseAudioEffects() {
        if (activeAudioSessionId != C.AUDIO_SESSION_ID_UNSET && activeAudioSessionId > 0) {
            try {
                Intent closeFx = new Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
                closeFx.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, activeAudioSessionId);
                closeFx.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName());
                sendBroadcast(closeFx);
            } catch (Exception ignored) {
            }
        }
        activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
        eqBackendLabel = "Standby";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { if (dynamicsProcessing != null) dynamicsProcessing.release(); } catch (Exception ignored) {}
            dynamicsProcessing = null;
        }
        try { if (equalizer != null) equalizer.release(); } catch (Exception ignored) {}
        try { if (bassBoost != null) bassBoost.release(); } catch (Exception ignored) {}
        releaseVisualizer();
        try { if (loudnessEnhancer != null) loudnessEnhancer.release(); } catch (Exception ignored) {}
        equalizer = null;
        bassBoost = null;
        loudnessEnhancer = null;
    }

    private void applyEnvelopeVolume(long posMs, long durMs) {
        if (exoPlayer == null) return;
        float mult = isDucked ? 0.25f : 1.0f;

        if (crossfadeSec > 0 && durMs > (crossfadeSec * 2500L)) {
            long cfMs = crossfadeSec * 1000L;
            if (posMs < cfMs) mult *= Math.max(0.08f, (float) posMs / cfMs);
            else if (durMs - posMs < cfMs) mult *= Math.max(0.08f, (float) (durMs - posMs) / cfMs);
        }

        if (sleepEndElapsedMs > 0) {
            long rem = sleepEndElapsedMs - SystemClock.elapsedRealtime();
            if (rem > 0 && rem < 10000L) mult *= Math.max(0.05f, (float) rem / 10000f);
        }

        exoPlayer.setVolume(Math.max(0f, Math.min(1f, userVolume * mult)));
    }

    private void checkSleepTimer() {
        if (sleepEndElapsedMs > 0 && SystemClock.elapsedRealtime() >= sleepEndElapsedMs) {
            sleepEndElapsedMs = 0;
            pausedByTransientFocus = false;
            if (exoPlayer != null) {
                exoPlayer.pause();
                exoPlayer.setVolume(userVolume);
            }
            pushStateToUi();
        }
    }

    private void requestFocus() {
        if (audioManager == null || hasAudioFocus) return;
        try {
            int res;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(true)
                        .setOnAudioFocusChangeListener(focusChangeListener)
                        .build();
                res = audioManager.requestAudioFocus(focusRequest);
            } else {
                res = audioManager.requestAudioFocus(
                        focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
                );
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        } catch (Exception ignored) {
        }
    }

    private void abandonFocus() {
        if (audioManager == null || !hasAudioFocus) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusChangeListener);
            }
        } catch (Exception ignored) {
        }
        hasAudioFocus = false;
    }

    private boolean ensureQueueReady(boolean autoPlay) {
        if (nativeMode && exoPlayer != null && !queue.isEmpty()) return true;
        if (lastKnownQueueJson != null && !lastKnownQueueJson.isEmpty()) {
            loadNativeQueue(lastKnownQueueJson, lastKnownStartIndex, autoPlay);
            return nativeMode && !queue.isEmpty();
        }
        return false;
    }

    private void handlePlay() {
        pausedByTransientFocus = false;
        requestFocus();
        if (ensureQueueReady(true) && exoPlayer != null) {
            int st = exoPlayer.getPlaybackState();
            if (st == Player.STATE_IDLE) exoPlayer.prepare();
            else if (st == Player.STATE_ENDED) exoPlayer.seekTo(0);
            exoPlayer.play();
            lastPlaying = true;
            updateSessionAndNotification();
            pushStateToUi();
        } else {
            MainActivity.dispatchMediaAction("play", 0);
        }
    }

    private void handlePause() {
        pausedByTransientFocus = false;
        if (nativeMode && exoPlayer != null) {
            exoPlayer.pause();
            lastPlaying = false;
            updateSessionAndNotification();
            pushStateToUi();
        } else {
            MainActivity.dispatchMediaAction("pause", 0);
        }
    }

    private void handleToggle() {
        if (ensureQueueReady(false) && exoPlayer != null) {
            if (exoPlayer.isPlaying()) handlePause();
            else handlePlay();
        } else {
            MainActivity.dispatchMediaAction("toggle", 0);
        }
    }

    private void handleNext() {
        if (ensureQueueReady(false) && exoPlayer != null && !queue.isEmpty()) {
            requestFocus();
            if (exoPlayer.getPlaybackState() == Player.STATE_IDLE) exoPlayer.prepare();
            if (exoPlayer.hasNextMediaItem()) exoPlayer.seekToNextMediaItem();
            else exoPlayer.seekTo(0, 0);
            exoPlayer.play();
            lastPlaying = true;
            syncCurrentQueueItemMetadata(true);
            updateSessionAndNotification();
            pushStateToUi();
        } else {
            MainActivity.dispatchMediaAction("next", 0);
        }
    }

    private void handlePrev() {
        if (ensureQueueReady(false) && exoPlayer != null && !queue.isEmpty()) {
            requestFocus();
            if (exoPlayer.getPlaybackState() == Player.STATE_IDLE) exoPlayer.prepare();
            if (exoPlayer.getCurrentPosition() > 3000) exoPlayer.seekTo(0);
            else if (exoPlayer.hasPreviousMediaItem()) exoPlayer.seekToPreviousMediaItem();
            else exoPlayer.seekTo(queue.size() - 1, 0);
            exoPlayer.play();
            lastPlaying = true;
            syncCurrentQueueItemMetadata(true);
            updateSessionAndNotification();
            pushStateToUi();
        } else {
            MainActivity.dispatchMediaAction("prev", 0);
        }
    }

    private void handleSeek(long posMs) {
        if (nativeMode && exoPlayer != null) {
            exoPlayer.seekTo(Math.max(0, posMs));
            lastPosition = Math.max(0, posMs);
            updateSessionAndNotification();
            pushStateToUi();
        } else {
            MainActivity.dispatchMediaAction("seek", posMs);
        }
    }

    private void syncCurrentQueueItemMetadata(boolean trackChanged) {
        if (exoPlayer == null || queue.isEmpty()) return;
        int idx = exoPlayer.getCurrentMediaItemIndex();
        if (idx < 0 || idx >= queue.size()) return;
        lastKnownStartIndex = idx;
        QueueEntry e = queue.get(idx);
        lastTrackId = e.id;
        lastTitle = e.title;
        lastArtist = e.artist;
        lastAlbum = e.album;
        long d = exoPlayer.getDuration();
        lastDuration = (d != C.TIME_UNSET && d > 0) ? d : Math.round(e.durationSec * 1000.0);
        lastPosition = Math.max(0, exoPlayer.getCurrentPosition());

        if (e.mediaId > 0 && (trackChanged || e.mediaId != lastMediaId || cachedArtwork == null)) {
            lastMediaId = e.mediaId;
            byte[] bytes = MainActivity.getArtBytesSync(this, e.mediaId);
            cachedArtwork = (bytes != null && bytes.length > 0)
                    ? BitmapFactory.decodeByteArray(bytes, 0, bytes.length)
                    : null;
        }
    }

    private void loadNativeQueue(String json, int startIndex, boolean autoPlay) {
        try {
            JSONArray arr = new JSONArray(json);
            List<QueueEntry> parsed = new ArrayList<>();
            List<MediaItem> items = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                long mid = o.optLong("mediaId", -1);
                if (mid <= 0) continue;
                QueueEntry e = new QueueEntry();
                e.id = o.optString("id", "dev_" + mid);
                e.mediaId = mid;
                e.title = o.optString("title", "Unknown");
                e.artist = o.optString("artist", "Unknown Artist");
                e.album = o.optString("album", "Feitan");
                e.durationSec = o.optDouble("duration", 0);
                parsed.add(e);
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mid);
                items.add(MediaItem.fromUri(uri));
            }
            if (items.isEmpty()) return;

            nativeMode = true;
            queue.clear();
            queue.addAll(parsed);
            int idx = Math.max(0, Math.min(items.size() - 1, startIndex));

            exoPlayer.setRepeatMode(loopOne ? Player.REPEAT_MODE_ONE : (autoplayOn ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF));
            exoPlayer.setShuffleModeEnabled(shuffleOn);
            exoPlayer.setPlaybackParameters(new PlaybackParameters(speed, pitch));
            exoPlayer.setMediaItems(items, idx, 0L);
            exoPlayer.prepare();

            if (autoPlay) {
                requestFocus();
                exoPlayer.play();
            } else {
                exoPlayer.pause();
            }

            attachAudioEffectsForSession(exoPlayer.getAudioSessionId());
            syncCurrentQueueItemMetadata(true);
            updateSessionAndNotification();
            pushStateToUi();
        } catch (Exception ignored) {
        }
    }

    private void pushStateToUi() {
        if (!nativeMode) return;
        final boolean snapNativeMode = nativeMode;
        final String snapTrackId = lastTrackId;
        final boolean snapPlaying = lastPlaying;
        final long snapPos = lastPosition;
        final long snapDur = lastDuration;
        final int snapSid = activeAudioSessionId > 0 ? activeAudioSessionId : 0;
        final String snapEqLabel = eqBackendLabel;
        final boolean snapEqActive = eqEnabled && (dynamicsProcessing != null || equalizer != null);
        final long snapSleepEnd = sleepEndElapsedMs;
        final boolean snapSleepEot = sleepEndOfTrack;
        try {
            bgExecutor.execute(() -> {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("nativeMode", snapNativeMode);
                    obj.put("trackId", snapTrackId);
                    obj.put("playing", snapPlaying);
                    obj.put("positionSec", snapPos / 1000.0);
                    obj.put("durationSec", snapDur / 1000.0);
                    obj.put("audioSessionId", snapSid);
                    obj.put("eqBackend", snapEqLabel);
                    obj.put("eqActive", snapEqActive);
                    long remSleep = snapSleepEnd > 0 ? Math.max(0, (snapSleepEnd - SystemClock.elapsedRealtime()) / 1000L) : 0;
                    obj.put("sleepRemainingSec", remSleep);
                    obj.put("sleepEndOfTrack", snapSleepEot);
                    MainActivity.dispatchNativeState(obj.toString());
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;
        if (intent.getBooleanExtra("asForeground", false)) {
            updateSessionAndNotification();
        }
        String action = intent.getAction();

        if (ACTION_PLAY_PAUSE.equals(action)) { handleToggle(); return START_STICKY; }
        else if (ACTION_NEXT.equals(action)) { handleNext(); return START_STICKY; }
        else if (ACTION_PREV.equals(action)) { handlePrev(); return START_STICKY; }
        else if (ACTION_PLAY_QUEUE.equals(action)) {
            String qJson = pendingQueueJson;
            pendingQueueJson = null;
            int idx = intent.getIntExtra("startIndex", 0);
            boolean autoPlay = intent.getBooleanExtra("autoPlay", true);
            if (qJson != null) loadNativeQueue(qJson, idx, autoPlay);
            return START_STICKY;
        } else if (ACTION_CMD.equals(action)) {
            String cmd = intent.getStringExtra("cmd");
            long arg = intent.getLongExtra("arg", 0);
            if ("play".equals(cmd)) handlePlay();
            else if ("pause".equals(cmd)) handlePause();
            else if ("toggle".equals(cmd)) handleToggle();
            else if ("next".equals(cmd)) handleNext();
            else if ("prev".equals(cmd)) handlePrev();
            else if ("seek".equals(cmd)) handleSeek(arg);
            else if ("stop_native".equals(cmd)) {
                nativeMode = false;
                if (exoPlayer != null) exoPlayer.pause();
                releaseWakeLock();
            } else if ("volume".equals(cmd)) {
                userVolume = Math.max(0f, Math.min(1f, arg / 100f));
                if (exoPlayer != null) applyEnvelopeVolume(exoPlayer.getCurrentPosition(), exoPlayer.getDuration());
            } else if ("loop".equals(cmd)) {
                loopOne = (arg == 1);
                if (exoPlayer != null) exoPlayer.setRepeatMode(loopOne ? Player.REPEAT_MODE_ONE : (autoplayOn ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF));
            } else if ("shuffle".equals(cmd)) {
                shuffleOn = (arg == 1);
                if (exoPlayer != null) exoPlayer.setShuffleModeEnabled(shuffleOn);
            } else if ("autoplay".equals(cmd)) {
                autoplayOn = (arg == 1);
                if (exoPlayer != null && !loopOne) exoPlayer.setRepeatMode(autoplayOn ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
            }
            return START_STICKY;
        } else if (ACTION_SET_EQ.equals(action)) {
            eqEnabled = intent.getBooleanExtra("enabled", false);
            float[] bands = intent.getFloatArrayExtra("bands");
            if (bands != null) {
                for (int i = 0; i < Math.min(10, bands.length); i++) eqGainsDb[i] = bands[i];
            }
            bassStrength = intent.getIntExtra("bass", 0);
            preampMb = intent.getIntExtra("preamp", 0);
            if (exoPlayer != null) attachAudioEffectsForSession(exoPlayer.getAudioSessionId());
            applyEqSettings();
            pushStateToUi();
            return START_STICKY;
        } else if (ACTION_SET_PARAMS.equals(action)) {
            speed = Math.max(0.5f, Math.min(2.0f, intent.getFloatExtra("speed", 1.0f)));
            pitch = Math.max(0.5f, Math.min(1.5f, intent.getFloatExtra("pitch", 1.0f)));
            crossfadeSec = Math.max(0, Math.min(8, intent.getIntExtra("crossfade", 0)));
            if (exoPlayer != null) exoPlayer.setPlaybackParameters(new PlaybackParameters(speed, pitch));
            return START_STICKY;
        } else if (ACTION_SET_SLEEP.equals(action)) {
            int mins = intent.getIntExtra("minutes", 0);
            boolean endOfTrack = intent.getBooleanExtra("endOfTrack", false);
            sleepEndOfTrack = endOfTrack;
            sleepEndElapsedMs = (!endOfTrack && mins > 0) ? (SystemClock.elapsedRealtime() + mins * 60_000L) : 0;
            if (exoPlayer != null && sleepEndElapsedMs == 0) applyEnvelopeVolume(exoPlayer.getCurrentPosition(), exoPlayer.getDuration());
            pushStateToUi();
            return START_STICKY;
        } else if (ACTION_SET_WIDGET_STYLE.equals(action)) {
            widgetFrosted = intent.getBooleanExtra("frosted", false);
            FeitanWidgetProvider.setStyle(this, widgetFrosted);
            return START_STICKY;
        } else if (ACTION_SET_V9_OPTS.equals(action)) {
            skipSilence = intent.getBooleanExtra("skipSilence", false);
            normalizeVolume = intent.getBooleanExtra("normalize", false);
            btAutoResume = intent.getBooleanExtra("btAutoResume", false);
            boolean visReq = intent.getBooleanExtra("visualizer", false);
            if (exoPlayer != null) {
                try { exoPlayer.setSkipSilenceEnabled(skipSilence); } catch (Exception ignored) {}
            }
            applyEqSettings();
            if (visReq != visualizerEnabled) {
                visualizerEnabled = visReq;
                setupVisualizerIfNeeded();
            }
            pushStateToUi();
            return START_STICKY;
        } else if (ACTION_SET_AB_LOOP.equals(action)) {
            abStartMs = intent.getLongExtra("startMs", -1L);
            abEndMs = intent.getLongExtra("endMs", -1L);
            pushStateToUi();
            return START_STICKY;
        } else if (ACTION_SYNC_STATE.equals(action)) {
            pushStateToUi();
            return START_STICKY;
        }

        // Fallback for manually imported WebView blob tracks
        nativeMode = false;
        if (exoPlayer != null && exoPlayer.isPlaying()) exoPlayer.pause();

        String title = intent.getStringExtra("title");
        String artist = intent.getStringExtra("artist");
        String album = intent.getStringExtra("album");
        long mediaId = intent.getLongExtra("mediaId", -1);
        long duration = intent.getLongExtra("duration", 0);
        long position = intent.getLongExtra("position", 0);
        boolean playing = intent.getBooleanExtra("playing", false);
        String artData = pendingArtData;
        pendingArtData = null;

        if (title != null) lastTitle = title;
        if (artist != null) lastArtist = artist;
        if (album != null) lastAlbum = album;
        lastDuration = duration;
        lastPosition = position;
        lastPlaying = playing;

        if (playing) { requestFocus(); acquireWakeLock(); }
        else { releaseWakeLock(); }

        if (mediaId > 0) {
            if (mediaId != lastMediaId || cachedArtwork == null) {
                lastMediaId = mediaId;
                byte[] bytes = MainActivity.getArtBytesSync(this, mediaId);
                cachedArtwork = (bytes != null && bytes.length > 0)
                        ? BitmapFactory.decodeByteArray(bytes, 0, bytes.length)
                        : null;
            }
        } else if (artData != null) {
            lastMediaId = -1;
            cachedArtwork = decodeDataUrl(artData);
        }

        updateSessionAndNotification();
        return START_STICKY;
    }

    private Bitmap decodeDataUrl(String dataUrl) {
        try {
            if (dataUrl == null || dataUrl.isEmpty()) return null;
            int comma = dataUrl.indexOf(',');
            String b64 = comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl;
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            return null;
        }
    }

    private void updateSessionAndNotification() {
        MediaMetadataCompat.Builder meta = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, lastTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, lastArtist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, lastAlbum)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, lastDuration);

        if (cachedArtwork != null) {
            meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, cachedArtwork);
            meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, cachedArtwork);
        }
        mediaSession.setMetadata(meta.build());

        long actions = PlaybackStateCompat.ACTION_PLAY
                | PlaybackStateCompat.ACTION_PAUSE
                | PlaybackStateCompat.ACTION_PLAY_PAUSE
                | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                | PlaybackStateCompat.ACTION_SEEK_TO;

        int state = lastPlaying ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED;
        PlaybackStateCompat playbackState = new PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, lastPosition, lastPlaying ? speed : 0.0f, SystemClock.elapsedRealtime())
                .build();
        mediaSession.setPlaybackState(playbackState);

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPI = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        PendingIntent prevPI = serviceActionPI(ACTION_PREV, 1);
        PendingIntent playPausePI = serviceActionPI(ACTION_PLAY_PAUSE, 2);
        PendingIntent nextPI = serviceActionPI(ACTION_NEXT, 3);

        int playIcon = lastPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;
        String playTitle = lastPlaying ? "Pause" : "Play";

        NotificationCompat.Builder nb = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(lastTitle)
                .setContentText(lastArtist)
                .setSubText(lastAlbum)
                .setLargeIcon(cachedArtwork)
                .setContentIntent(contentPI)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setOngoing(lastPlaying)
                .addAction(android.R.drawable.ic_media_previous, "Previous", prevPI)
                .addAction(playIcon, playTitle, playPausePI)
                .addAction(android.R.drawable.ic_media_next, "Next", nextPI)
                .setStyle(new MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        Notification notification = nb.build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception ignored) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notification);
        }

        // Update Exact Screenshot Widget with blurred artwork + live elapsed/duration + progress!
        FeitanWidgetProvider.updateState(
                this, lastTitle, lastArtist, cachedArtwork, lastPlaying, lastPosition, lastDuration, widgetFrosted
        );
    }

    private PendingIntent serviceActionPI(String action, int reqCode) {
        Intent i = new Intent(this, MediaPlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Music Playback",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Controls music playback and HyperIsland live status");
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        bgExecutor.shutdownNow();
        releaseWakeLock();
        releaseAudioEffects();
        abandonFocus();
        if (exoPlayer != null) {
            exoPlayer.release();
            exoPlayer = null;
        }
        if (noisyRegistered) {
            try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
            noisyRegistered = false;
        }
        if (deviceCbRegistered && audioManager != null) {
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback); } catch (Exception ignored) {}
            deviceCbRegistered = false;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
