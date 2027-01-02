package com.feitan.music;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.widget.RemoteViews;

public class FeitanCompactWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        RemoteViews views = buildCompactViews(context);
        for (int id : appWidgetIds) {
            appWidgetManager.updateAppWidget(id, views);
        }
    }

    public static void pushCompactUpdate(Context context) {
        if (context == null) return;
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            ComponentName cn = new ComponentName(context, FeitanCompactWidgetProvider.class);
            int[] ids = mgr.getAppWidgetIds(cn);
            if (ids != null && ids.length > 0) {
                RemoteViews views = buildCompactViews(context);
                for (int id : ids) {
                    mgr.updateAppWidget(id, views);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static RemoteViews buildCompactViews(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_feitan_compact);
        views.setTextViewText(R.id.widget_title, FeitanWidgetProvider.getSharedTitle());
        String artist = FeitanWidgetProvider.getSharedArtist();
        views.setTextViewText(R.id.widget_artist, (artist == null || artist.isEmpty()) ? "Feitan Music" : artist);
        views.setImageViewResource(R.id.widget_play,
                FeitanWidgetProvider.isSharedPlaying() ? R.drawable.ic_widget_pause : R.drawable.ic_widget_play);

        long dur = FeitanWidgetProvider.getSharedDurationMs();
        long pos = FeitanWidgetProvider.getSharedPositionMs();
        int prog = dur > 0 ? (int) Math.max(0, Math.min(1000, (pos * 1000L) / dur)) : 0;
        views.setProgressBar(R.id.widget_progress, 1000, prog, false);

        Bitmap bg = FeitanWidgetProvider.getSharedGlassBg();
        if (bg != null && !bg.isRecycled()) {
            views.setImageViewBitmap(R.id.widget_bg_img, bg);
        } else {
            views.setImageViewResource(R.id.widget_bg_img, R.drawable.widget_bg_fallback);
        }

        Bitmap art = FeitanWidgetProvider.getSharedRoundedArt();
        if (art != null && !art.isRecycled()) {
            views.setImageViewBitmap(R.id.widget_art, art);
        } else {
            views.setImageViewResource(R.id.widget_art, R.drawable.ic_stat_music);
        }

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPI = PendingIntent.getActivity(
                context, 300, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        views.setOnClickPendingIntent(R.id.widget_art, openPI);
        views.setOnClickPendingIntent(R.id.widget_title, openPI);
        views.setOnClickPendingIntent(R.id.widget_artist, openPI);

        views.setOnClickPendingIntent(R.id.widget_prev, svcAction(context, MediaPlaybackService.ACTION_PREV, 301));
        views.setOnClickPendingIntent(R.id.widget_play, svcAction(context, MediaPlaybackService.ACTION_PLAY_PAUSE, 302));
        views.setOnClickPendingIntent(R.id.widget_next, svcAction(context, MediaPlaybackService.ACTION_NEXT, 303));
        return views;
    }

    private static PendingIntent svcAction(Context context, String action, int reqCode) {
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
}
