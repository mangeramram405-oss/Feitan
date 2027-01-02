package com.feitan.music;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.provider.Settings;
import android.widget.RemoteViews;

import java.util.Locale;

public class FeitanWidgetProvider extends AppWidgetProvider {

    private static volatile String sTitle = "Feitan";
    private static volatile String sArtist = "Tap to play music";
    private static volatile boolean sPlaying = false;
    private static volatile Bitmap sArt = null;
    private static volatile Bitmap sCachedRoundedArt = null;
    private static volatile Bitmap sCachedGlassBg = null;
    private static volatile Bitmap sLastArtSource = null;
    private static volatile boolean sLastBgFrosted = false;
    private static volatile boolean sFrosted = false;
    private static volatile long sPositionMs = 0;
    private static volatile long sDurationMs = 0;

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context));
        }
    }

    public static void updateState(Context context, String title, String artist, Bitmap art,
                                   boolean playing, long posMs, long durMs, boolean frosted) {
        if (title != null && !title.isEmpty()) sTitle = title;
        if (artist != null) sArtist = artist;
        sArt = art;
        sPlaying = playing;
        sPositionMs = Math.max(0, posMs);
        sDurationMs = Math.max(0, durMs);
        sFrosted = frosted;
        rebuildArtCachesIfNeeded();
        pushUpdate(context);
    }

    public static void updateProgressOnly(Context context, long posMs, long durMs, boolean playing) {
        sPositionMs = Math.max(0, posMs);
        if (durMs > 0) sDurationMs = durMs;
        sPlaying = playing;
        pushUpdate(context);
    }

    public static void setStyle(Context context, boolean frosted) {
        sFrosted = frosted;
        rebuildArtCachesIfNeeded();
        pushUpdate(context);
    }

    private static void rebuildArtCachesIfNeeded() {
        if (sArt != sLastArtSource || sFrosted != sLastBgFrosted) {
            sLastArtSource = sArt;
            sLastBgFrosted = sFrosted;
            if (sArt != null && !sArt.isRecycled()) {
                sCachedRoundedArt = makeRoundedArtWithNoteBadge(sArt);
                sCachedGlassBg = makeBlurredGlassBackground(sArt, sFrosted);
            } else {
                sCachedRoundedArt = null;
                sCachedGlassBg = null;
            }
        }
    }

    private static void pushUpdate(Context context) {
        if (context == null) return;
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            ComponentName cn = new ComponentName(context, FeitanWidgetProvider.class);
            int[] ids = mgr.getAppWidgetIds(cn);
            if (ids != null && ids.length > 0) {
                RemoteViews views = buildViews(context);
                for (int id : ids) {
                    mgr.updateAppWidget(id, views);
                }
            }
        } catch (Exception ignored) {
        }
        FeitanCompactWidgetProvider.pushCompactUpdate(context);
    }

    static String getSharedTitle() { return sTitle; }
    static String getSharedArtist() { return sArtist; }
    static boolean isSharedPlaying() { return sPlaying; }
    static long getSharedPositionMs() { return sPositionMs; }
    static long getSharedDurationMs() { return sDurationMs; }
    static Bitmap getSharedGlassBg() { return sCachedGlassBg; }
    static Bitmap getSharedRoundedArt() { return sCachedRoundedArt; }

    private static String fmtMmSs(long ms) {
        long totalSec = Math.max(0, ms / 1000L);
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private static RemoteViews buildViews(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_feitan);
        views.setTextViewText(R.id.widget_title, sTitle);
        views.setTextViewText(R.id.widget_artist, sArtist.isEmpty() ? "Feitan Music" : sArtist);
        views.setImageViewResource(R.id.widget_play,
                sPlaying ? R.drawable.ic_widget_pause : R.drawable.ic_widget_play);

        views.setTextViewText(R.id.widget_elapsed, fmtMmSs(sPositionMs));
        views.setTextViewText(R.id.widget_duration, fmtMmSs(sDurationMs));
        int prog = sDurationMs > 0 ? (int) Math.max(0, Math.min(1000, (sPositionMs * 1000L) / sDurationMs)) : 0;
        views.setProgressBar(R.id.widget_progress, 1000, prog, false);

        if (sCachedGlassBg != null && !sCachedGlassBg.isRecycled()) {
            views.setImageViewBitmap(R.id.widget_bg_img, sCachedGlassBg);
        } else {
            views.setImageViewResource(R.id.widget_bg_img, R.drawable.widget_bg_fallback);
        }

        if (sCachedRoundedArt != null && !sCachedRoundedArt.isRecycled()) {
            views.setImageViewBitmap(R.id.widget_art, sCachedRoundedArt);
        } else {
            views.setImageViewResource(R.id.widget_art, R.drawable.ic_stat_music);
        }

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPI = PendingIntent.getActivity(
                context, 200, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        views.setOnClickPendingIntent(R.id.widget_art, openPI);
        views.setOnClickPendingIntent(R.id.widget_title, openPI);
        views.setOnClickPendingIntent(R.id.widget_artist, openPI);

        Intent btIntent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        btIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent btPI = PendingIntent.getActivity(
                context, 204, btIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        views.setOnClickPendingIntent(R.id.widget_output, btPI);

        views.setOnClickPendingIntent(R.id.widget_prev, serviceAction(context, MediaPlaybackService.ACTION_PREV, 201));
        views.setOnClickPendingIntent(R.id.widget_play, serviceAction(context, MediaPlaybackService.ACTION_PLAY_PAUSE, 202));
        views.setOnClickPendingIntent(R.id.widget_next, serviceAction(context, MediaPlaybackService.ACTION_NEXT, 203));
        return views;
    }

    private static PendingIntent serviceAction(Context context, String action, int reqCode) {
        Intent i = new Intent(context, MediaPlaybackService.class);
        i.setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(
                    context, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
        }
        return PendingIntent.getService(
                context, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    // Rounded square cover art + crisp white music note badge in bottom-right corner (matches screenshot!)
    private static Bitmap makeRoundedArtWithNoteBadge(Bitmap src) {
        try {
            int size = 180;
            Bitmap scaled = Bitmap.createScaledBitmap(src, size, size, true);
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            Rect rect = new Rect(0, 0, size, size);
            RectF rectF = new RectF(rect);
            canvas.drawRoundRect(rectF, 30f, 30f, paint);
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            canvas.drawBitmap(scaled, rect, rect, paint);
            if (scaled != src) scaled.recycle();

            // Draw subtle dark bottom-right vignette + crisp white eighth note
            Paint notePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            notePaint.setColor(Color.WHITE);
            notePaint.setStyle(Paint.Style.FILL);
            notePaint.setShadowLayer(8f, 0f, 2f, Color.argb(170, 0, 0, 0));

            // Music note head + stem + flag at bottom-right
            canvas.drawCircle(142f, 152f, 8.5f, notePaint);
            canvas.drawRect(147.5f, 118f, 153f, 152f, notePaint);
            Path flag = new Path();
            flag.moveTo(148f, 118f);
            flag.lineTo(165f, 123f);
            flag.lineTo(165f, 132f);
            flag.lineTo(153f, 128f);
            flag.close();
            canvas.drawPath(flag, notePaint);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // Dynamic blurred album-art glass backdrop with rounded corners & refractive sheen
    private static Bitmap makeBlurredGlassBackground(Bitmap src, boolean frosted) {
        try {
            // Downscale very small then upscale smoothly for fast, silky Gaussian-like ambient blur!
            Bitmap tiny = Bitmap.createScaledBitmap(src, 14, 8, true);
            Bitmap blurred = Bitmap.createScaledBitmap(tiny, 360, 190, true);
            tiny.recycle();

            Bitmap out = Bitmap.createBitmap(360, 190, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            RectF rf = new RectF(0, 0, 360, 190);
            canvas.drawRoundRect(rf, 56f, 56f, maskPaint);

            maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            canvas.drawBitmap(blurred, 0, 0, maskPaint);
            blurred.recycle();

            // Dark translucent glass tint + diagonal refractive sheen
            Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
            int cTop = frosted ? Color.argb(206, 22, 22, 28) : Color.argb(176, 18, 22, 46);
            int cMid = frosted ? Color.argb(198, 24, 24, 30) : Color.argb(162, 16, 19, 36);
            int cBot = frosted ? Color.argb(212, 28, 28, 36) : Color.argb(182, 28, 32, 58);
            tint.setShader(new LinearGradient(0, 0, 360, 190, new int[]{cTop, cMid, cBot}, null, Shader.TileMode.CLAMP));
            tint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP));
            canvas.drawRoundRect(rf, 56f, 56f, tint);

            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
