package com.feitan.music;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.LruCache;
import android.util.Size;
import android.view.Display;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import android.util.Base64;
import java.io.FileOutputStream;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMISSIONS = 101;
    private static WeakReference<MainActivity> instanceRef;

    // Fast in-memory JPEG artwork cache (up to 18 MB) for 120Hz scrolling + HyperIsland
    private static final LruCache<Long, byte[]> artCache = new LruCache<Long, byte[]>(18 * 1024 * 1024) {
        @Override
        protected int sizeOf(Long key, byte[] value) {
            return value == null ? 0 : value.length;
        }
    };
    private static final byte[] NO_ART_MARKER = new byte[0];

    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(4);
    private final ExecutorService lyricsExecutor = Executors.newFixedThreadPool(4);
    private final ExecutorService artExecutor = Executors.newFixedThreadPool(3);

    private WebView webView;
    private Vibrator vibrator;
    private ValueCallback<Uri[]> filePathCallback;
    private ActivityResultLauncher<Intent> filePickerLauncher;
    private int insetTopPx = 0;
    private int insetBottomPx = 0;
    private boolean pageReady = false;

    public static void dispatchNativeState(String stateJson) {
        MainActivity act = instanceRef != null ? instanceRef.get() : null;
        if (act == null || act.webView == null) return;
        act.runOnUiThread(() -> {
            if (act.webView != null) {
                act.webView.evaluateJavascript(
                        "window.__onNativeState && window.__onNativeState(" + stateJson + ");",
                        null
                );
            }
        });
    }

        public static void dispatchMediaAction(String action, long arg) {
        MainActivity act = instanceRef != null ? instanceRef.get() : null;
        if (act == null || act.webView == null) return;
        act.runOnUiThread(() -> {
            if (act.webView != null) {
                act.webView.evaluateJavascript(
                        "window.__nativeMediaAction && window.__nativeMediaAction('" + action + "'," + arg + ");",
                        null
                );
            }
        });
    }

    public static void dispatchVisualizer(String csv) {
        MainActivity act = instanceRef != null ? instanceRef.get() : null;
        if (act == null || act.webView == null || csv == null) return;
        act.runOnUiThread(() -> {
            if (act.webView != null) {
                act.webView.evaluateJavascript(
                        "window.__onVisualizerData && window.__onVisualizerData([" + csv + "]);",
                        null
                );
            }
        });
    }

    public static byte[] getArtBytesSync(Context ctx, long songId) {
        if (songId <= 0 || ctx == null) return null;
        byte[] cached = artCache.get(songId);
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        byte[] decoded = loadArtworkBytes(ctx.getApplicationContext(), songId);
        if (decoded != null && decoded.length > 0) {
            artCache.put(songId, decoded);
            return decoded;
        }
        artCache.put(songId, NO_ART_MARKER);
        return null;
    }

    private static byte[] loadArtworkBytes(Context ctx, long songId) {
        ContentResolver cr = ctx.getContentResolver();
        Uri songUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);

        // 1. Android 10+ native high-speed embedded cover loader (supports FLAC, MP3, M4A, Opus, WAV)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Bitmap bmp = cr.loadThumbnail(songUri, new Size(512, 512), null);
                if (bmp != null) {
                    byte[] jpg = compressBitmap(bmp);
                    bmp.recycle();
                    if (jpg != null) return jpg;
                }
            } catch (Exception ignored) {
            }
        }

        // 2. MediaMetadataRetriever fallback for embedded artwork
        MediaMetadataRetriever mmr = null;
        try {
            mmr = new MediaMetadataRetriever();
            mmr.setDataSource(ctx, songUri);
            byte[] pic = mmr.getEmbeddedPicture();
            if (pic != null && pic.length > 0) {
                return downscaleImageBytes(pic);
            }
        } catch (Exception ignored) {
        } finally {
            if (mmr != null) {
                try {
                    mmr.release();
                } catch (Exception ignored) {
                }
            }
        }

        // 3. AlbumArt MediaStore fallback
        Cursor c = null;
        try {
            c = cr.query(songUri, new String[]{MediaStore.Audio.Media.ALBUM_ID}, null, null, null);
            if (c != null && c.moveToFirst()) {
                long albumId = c.getLong(0);
                if (albumId > 0) {
                    Uri albumUri = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId);
                    try (InputStream is = cr.openInputStream(albumUri)) {
                        if (is != null) {
                            byte[] raw = readAllBytes(is);
                            if (raw.length > 0) return downscaleImageBytes(raw);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static byte[] compressBitmap(Bitmap bmp) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos);
        return baos.toByteArray();
    }

    private static byte[] downscaleImageBytes(byte[] raw) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            int maxDim = Math.max(opts.outWidth, opts.outHeight);
            int sample = 1;
            while (maxDim / sample > 640) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) return raw;
            byte[] jpg = compressBitmap(bmp);
            bmp.recycle();
            return jpg;
        } catch (Exception e) {
            return raw;
        }
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instanceRef = new WeakReference<>(this);

        // True Edge-to-Edge layout under status bar & gesture pill
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        enableHighRefreshRate();
        initVibrator();
        requestRequiredPermissions();

        filePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (filePathCallback == null) return;
                    Uri[] uris = null;
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        ClipData clipData = data.getClipData();
                        if (clipData != null && clipData.getItemCount() > 0) {
                            List<Uri> list = new ArrayList<>();
                            for (int i = 0; i < clipData.getItemCount(); i++) {
                                Uri u = clipData.getItemAt(i).getUri();
                                if (u != null) list.add(u);
                            }
                            uris = list.toArray(new Uri[0]);
                        } else if (data.getData() != null) {
                            uris = new Uri[]{data.getData()};
                        }
                    }
                    filePathCallback.onReceiveValue(uris);
                    filePathCallback = null;
                }
        );

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        setContentView(webView);

        ViewCompat.setOnApplyWindowInsetsListener(webView, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            insetTopPx = sys.top;
            insetBottomPx = sys.bottom;
            pushInsetsToWeb();
            return insets;
        });

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new MediaBridge(), "AndroidMedia");

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null && "appassets.androidplatform.net".equals(url.getHost())) {
                    String path = url.getPath();
                    if (path != null && path.startsWith("/media/audio/")) {
                        return serveAudioStream(path.substring("/media/audio/".length()), request);
                    }
                    if (path != null && path.startsWith("/media/art/")) {
                        return serveArtwork(path.substring("/media/art/".length()));
                    }
                }
                return assetLoader.shouldInterceptRequest(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                pushInsetsToWeb();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;

                boolean wantsImage = false;
                boolean wantsLrc = false;
                if (params != null && params.getAcceptTypes() != null) {
                    for (String type : params.getAcceptTypes()) {
                        if (type != null) {
                            if (type.contains("image")) wantsImage = true;
                            else if (type.contains("lrc") || type.contains("text")) wantsLrc = true;
                        }
                    }
                }

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, !wantsLrc && !wantsImage);
                if (wantsImage) {
                    intent.setType("image/*");
                } else if (wantsLrc) {
                    intent.setType("*/*");
                } else {
                    intent.setType("audio/*");
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "audio/*",
                            "application/ogg",
                            "application/octet-stream"
                    });
                }

                try {
                    String title = wantsImage ? "Select Image" : (wantsLrc ? "Select Lyrics (.lrc)" : "Add Songs");
                    filePickerLauncher.launch(Intent.createChooser(intent, title));
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                webView.evaluateJavascript(
                        "(function(){return window.__feitanBack ? window.__feitanBack() : '0';})()",
                        value -> {
                            if (value == null || !value.contains("1")) {
                                moveTaskToBack(true);
                            }
                        }
                );
            }
        });

        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void enableHighRefreshRate() {
        try {
            Window window = getWindow();
            Display display = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display = getDisplay();
            }
            if (display == null) {
                display = getWindowManager().getDefaultDisplay();
            }
            if (display != null) {
                Display.Mode current = display.getMode();
                Display.Mode best = current;
                for (Display.Mode m : display.getSupportedModes()) {
                    if (m.getPhysicalWidth() == current.getPhysicalWidth()
                            && m.getPhysicalHeight() == current.getPhysicalHeight()
                            && m.getRefreshRate() > best.getRefreshRate()) {
                        best = m;
                    }
                }
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                window.setAttributes(lp);
            }
        } catch (Exception ignored) {
        }
    }

    private void initVibrator() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
        } catch (Exception ignored) {
        }
    }

    private void pushInsetsToWeb() {
        if (!pageReady || webView == null) return;
        float density = getResources().getDisplayMetrics().density;
        if (density <= 0) density = 1f;
        int topDp = Math.round(insetTopPx / density);
        int botDp = Math.round(insetBottomPx / density);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "document.documentElement.style.setProperty('--safe-top','" + topDp + "px');"
                                + "document.documentElement.style.setProperty('--safe-bottom','" + botDp + "px');",
                        null
                );
            }
        });
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRequiredPermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS && hasAudioPermission()) {
            scanDeviceMusicAsync();
        }
    }

    // Serve local MediaStore audio files with HTTP 206 Partial Content Range support for instant scrubbing
    private WebResourceResponse serveAudioStream(String idStr, WebResourceRequest request) {
        try {
            long id = Long.parseLong(idStr.split("\\?")[0]);
            Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
            ContentResolver cr = getContentResolver();
            String mime = cr.getType(uri);
            if (mime == null || mime.isEmpty()) mime = "audio/mpeg";

            AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r");
            if (afd == null) return notFound();

            long totalLen = afd.getLength();
            if (totalLen <= 0 && afd.getParcelFileDescriptor() != null) {
                totalLen = afd.getParcelFileDescriptor().getStatSize();
            }

            String rangeHeader = null;
            if (request.getRequestHeaders() != null) {
                for (Map.Entry<String, String> e : request.getRequestHeaders().entrySet()) {
                    if ("range".equalsIgnoreCase(e.getKey())) {
                        rangeHeader = e.getValue();
                        break;
                    }
                }
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-cache");

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
                String spec = rangeHeader.substring(6).split(",")[0].trim();
                long start = 0;
                long end = totalLen - 1;
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    if (!sPart.isEmpty()) start = Long.parseLong(sPart);
                    if (!ePart.isEmpty()) end = Long.parseLong(ePart);
                }
                if (start < 0) start = 0;
                if (end >= totalLen) end = totalLen - 1;
                if (start > end) {
                    afd.close();
                    return new WebResourceResponse("text/plain", "utf-8", 416, "Range Not Satisfiable", headers, new ByteArrayInputStream(new byte[0]));
                }
                long contentLen = end - start + 1;
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                headers.put("Content-Length", String.valueOf(contentLen));

                InputStream raw = afd.createInputStream();
                skipFully(raw, start);
                InputStream bounded = new BoundedAfdStream(raw, afd, contentLen);
                return new WebResourceResponse(mime, null, 206, "Partial Content", headers, bounded);
            } else {
                if (totalLen > 0) headers.put("Content-Length", String.valueOf(totalLen));
                InputStream raw = afd.createInputStream();
                InputStream wrapped = new BoundedAfdStream(raw, afd, totalLen > 0 ? totalLen : Long.MAX_VALUE);
                return new WebResourceResponse(mime, null, 200, "OK", headers, wrapped);
            }
        } catch (Exception e) {
            return notFound();
        }
    }

    private WebResourceResponse serveArtwork(String idStr) {
        try {
            long id = Long.parseLong(idStr.split("\\?")[0]);
            byte[] bytes = getArtBytesSync(this, id);
            if (bytes == null || bytes.length == 0) return notFound();
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "public, max-age=86400");
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Content-Length", String.valueOf(bytes.length));
            return new WebResourceResponse("image/jpeg", null, 200, "OK", headers, new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            return notFound();
        }
    }

    private WebResourceResponse notFound() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, new ByteArrayInputStream(new byte[0]));
    }

    private static void skipFully(InputStream is, long n) throws IOException {
        long rem = n;
        while (rem > 0) {
            long skipped = is.skip(rem);
            if (skipped <= 0) {
                if (is.read() == -1) break;
                rem--;
            } else {
                rem -= skipped;
            }
        }
    }

    private static class BoundedAfdStream extends InputStream {
        private final InputStream in;
        private final AssetFileDescriptor afd;
        private long remaining;

        BoundedAfdStream(InputStream in, AssetFileDescriptor afd, long limit) {
            this.in = in;
            this.afd = afd;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b != -1) remaining--;
            return b;
        }

        @Override
        public int read(@NonNull byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                try {
                    afd.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void scanDeviceMusicAsync() {
        if (!hasAudioPermission()) {
            requestRequiredPermissions();
            return;
        }
        ioExecutor.execute(() -> {
            JSONArray arr = new JSONArray();
            List<String> cols = new ArrayList<>();
            cols.add(MediaStore.Audio.Media._ID);
            cols.add(MediaStore.Audio.Media.TITLE);
            cols.add(MediaStore.Audio.Media.ARTIST);
            cols.add(MediaStore.Audio.Media.ALBUM);
            cols.add(MediaStore.Audio.Media.DURATION);
            cols.add(MediaStore.Audio.Media.MIME_TYPE);
            cols.add(MediaStore.Audio.Media.DATE_ADDED);
            cols.add(MediaStore.Audio.Media.DISPLAY_NAME);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cols.add(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME);
            } else {
                cols.add(MediaStore.Audio.Media.DATA);
            }

            String selection = MediaStore.Audio.Media.DURATION + " >= 5000";
            String sortOrder = MediaStore.Audio.Media.DATE_ADDED + " DESC";

            Cursor c = null;
            try {
                c = getContentResolver().query(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        cols.toArray(new String[0]),
                        selection,
                        null,
                        sortOrder
                );
                if (c != null) {
                    int iId = c.getColumnIndex(MediaStore.Audio.Media._ID);
                    int iTitle = c.getColumnIndex(MediaStore.Audio.Media.TITLE);
                    int iArtist = c.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                    int iAlbum = c.getColumnIndex(MediaStore.Audio.Media.ALBUM);
                    int iDur = c.getColumnIndex(MediaStore.Audio.Media.DURATION);
                    int iMime = c.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE);
                    int iDate = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
                    int iName = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                    int iFolder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? c.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                            : c.getColumnIndex(MediaStore.Audio.Media.DATA);

                    while (c.moveToNext()) {
                        long id = iId >= 0 ? c.getLong(iId) : 0;
                        if (id <= 0) continue;
                        String title = iTitle >= 0 ? c.getString(iTitle) : null;
                        String artist = iArtist >= 0 ? c.getString(iArtist) : null;
                        String album = iAlbum >= 0 ? c.getString(iAlbum) : null;
                        long durMs = iDur >= 0 ? c.getLong(iDur) : 0;
                        String mime = iMime >= 0 ? c.getString(iMime) : "";
                        long added = iDate >= 0 ? c.getLong(iDate) : 0;
                        String disp = iName >= 0 ? c.getString(iName) : "";
                        String folder = "Music";
                        if (iFolder >= 0) {
                            String rawF = c.getString(iFolder);
                            if (rawF != null && !rawF.isEmpty()) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    folder = rawF;
                                } else {
                                    File parent = new File(rawF).getParentFile();
                                    if (parent != null) folder = parent.getName();
                                }
                            }
                        }

                        if (title == null || title.trim().isEmpty()) {
                            title = disp != null ? disp.replaceAll("\\.[^.]+$", "") : "Unknown";
                        }
                        if (artist == null || artist.trim().isEmpty() || "<unknown>".equalsIgnoreCase(artist.trim())) {
                            artist = "Unknown Artist";
                        }
                        if (album == null || album.trim().isEmpty() || "<unknown>".equalsIgnoreCase(album.trim())) {
                            album = folder;
                        }

                        String fmt = "AUDIO";
                        String lower = ((mime != null ? mime : "") + " " + (disp != null ? disp : "")).toLowerCase();
                        if (lower.contains("flac") || lower.contains("wav") || lower.contains("alac")) fmt = "Lossless";
                        else if (lower.contains("mp3") || lower.contains("mpeg")) fmt = "MP3";
                        else if (lower.contains("m4a") || lower.contains("aac") || lower.contains("mp4")) fmt = "AAC";
                        else if (lower.contains("ogg") || lower.contains("opus")) fmt = "OGG";

                        JSONObject obj = new JSONObject();
                        obj.put("mediaId", id);
                        obj.put("title", title.trim());
                        obj.put("artist", artist.trim());
                        obj.put("album", album.trim());
                        obj.put("folder", folder);
                        obj.put("duration", durMs / 1000.0);
                        obj.put("format", fmt);
                        obj.put("addedAt", added * 1000L);
                        arr.put(obj);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }

            final String json = arr.toString();
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("window.__onDeviceLibrary && window.__onDeviceLibrary(" + json + ");", null);
                }
            });
        });
    }

    // Crisp X-Axis Linear Motor Haptics (Android 11+ VibrationEffect.Composition primitives)
    private void triggerXAxisHaptic(String kind, float scale) {
        float amp = Math.max(0.15f, Math.min(1.0f, scale));
        try {
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    int prim = VibrationEffect.Composition.PRIMITIVE_TICK;
                    float s = amp;
                    if ("micro".equals(kind)) {
                        prim = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                ? VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                                : VibrationEffect.Composition.PRIMITIVE_TICK;
                        s = amp * 0.45f;
                    } else if ("tick".equals(kind)) {
                        prim = VibrationEffect.Composition.PRIMITIVE_TICK;
                        s = amp * 0.65f;
                    } else if ("click".equals(kind)) {
                        prim = VibrationEffect.Composition.PRIMITIVE_CLICK;
                        s = amp * 0.8f;
                    } else if ("pop".equals(kind) || "confirm".equals(kind)) {
                        prim = VibrationEffect.Composition.PRIMITIVE_CLICK;
                        s = amp;
                    }
                    if (vibrator.areAllPrimitivesSupported(prim)) {
                        VibrationEffect eff = VibrationEffect.startComposition()
                                .addPrimitive(prim, Math.max(0.1f, Math.min(1.0f, s)))
                                .compose();
                        vibrator.vibrate(eff);
                        return;
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    int pre = "micro".equals(kind) || "tick".equals(kind)
                            ? VibrationEffect.EFFECT_TICK
                            : ("pop".equals(kind) ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_CLICK);
                    vibrator.vibrate(VibrationEffect.createPredefined(pre));
                    return;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    long ms = "micro".equals(kind) ? 8 : ("tick".equals(kind) ? 12 : 18);
                    int a = Math.max(20, Math.min(255, Math.round(amp * 140)));
                    vibrator.vibrate(VibrationEffect.createOneShot(ms, a));
                    return;
                }
            }
            if (webView != null) {
                webView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        } catch (Exception ignored) {
        }
    }

    private void applySystemBarsTheme(boolean isLightBg) {
        runOnUiThread(() -> {
            try {
                WindowInsetsControllerCompat ctrl = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
                if (ctrl != null) {
                    ctrl.setAppearanceLightStatusBars(isLightBg);
                    ctrl.setAppearanceLightNavigationBars(isLightBg);
                }
                if (webView != null) {
                    webView.setBackgroundColor(isLightBg ? Color.parseColor("#F5F5F7") : Color.BLACK);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void fetchLyricsAsync(String trackId, long mediaId, String title, String artist, double durationSec, boolean forceOnline) {
        lyricsExecutor.execute(() -> {
            String lrc = null;
            String source = "none";

            if (!forceOnline && mediaId > 0) {
                lrc = readSidecarLrc(mediaId);
                if (lrc != null && !lrc.trim().isEmpty()) {
                    source = "local-lrc";
                } else {
                    lrc = readEmbeddedLyrics(mediaId);
                    if (lrc != null && !lrc.trim().isEmpty()) {
                        source = "embedded";
                    }
                }
            }

            if (lrc == null || lrc.trim().isEmpty()) {
                String online = fetchOnlineLrclib(title, artist, durationSec);
                if (online != null && !online.trim().isEmpty()) {
                    lrc = online;
                    source = "lrclib";
                }
            }

            try {
                JSONObject payload = new JSONObject();
                payload.put("id", trackId != null ? trackId : "");
                payload.put("lrc", lrc != null ? lrc : "");
                payload.put("source", source);
                final String jsArg = payload.toString();
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript("window.__onLyricsResult && window.__onLyricsResult(" + jsArg + ");", null);
                    }
                });
            } catch (Exception ignored) {
            }
        });
    }

    private String readSidecarLrc(long songId) {
        Cursor c = null;
        try {
            Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);
            c = getContentResolver().query(uri, new String[]{MediaStore.Audio.Media.DATA}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String dataPath = c.getString(0);
                if (dataPath != null && !dataPath.isEmpty()) {
                    int dot = dataPath.lastIndexOf('.');
                    String base = dot > 0 ? dataPath.substring(0, dot) : dataPath;
                    File f1 = new File(base + ".lrc");
                    if (f1.exists() && f1.canRead() && f1.length() < 512 * 1024) {
                        return readFileUtf8(f1);
                    }
                    File audioFile = new File(dataPath);
                    File parent = audioFile.getParentFile();
                    if (parent != null) {
                        String nameOnly = audioFile.getName();
                        int nd = nameOnly.lastIndexOf('.');
                        String baseName = nd > 0 ? nameOnly.substring(0, nd) : nameOnly;
                        File f2 = new File(new File(parent, "Lyrics"), baseName + ".lrc");
                        if (f2.exists() && f2.canRead() && f2.length() < 512 * 1024) {
                            return readFileUtf8(f2);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private String readFileUtf8(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] data = readAllBytes(fis);
            return new String(data, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private String readEmbeddedLyrics(long songId) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            byte[] buf = readUpTo(is, 2 * 1024 * 1024);
            if (buf.length < 16) return null;

            if (buf[0] == 'f' && buf[1] == 'L' && buf[2] == 'a' && buf[3] == 'C') {
                return parseFlacLyrics(buf);
            }
            if (buf[0] == 'I' && buf[1] == 'D' && buf[2] == '3') {
                return parseId3Lyrics(buf);
            }
            if (buf[4] == 'f' && buf[5] == 't' && buf[6] == 'y' && buf[7] == 'p') {
                return parseMp4Lyrics(buf, 0, buf.length);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private byte[] readUpTo(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int n;
        while (total < maxBytes && (n = is.read(chunk, 0, Math.min(chunk.length, maxBytes - total))) != -1) {
            bos.write(chunk, 0, n);
            total += n;
        }
        return bos.toByteArray();
    }

    private int readU32LE(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    private int readU32BE(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    private String parseFlacLyrics(byte[] b) {
        int pos = 4;
        while (pos + 4 <= b.length) {
            int hdr = b[pos] & 0xFF;
            boolean isLast = (hdr & 0x80) != 0;
            int type = hdr & 0x7F;
            int len = ((b[pos + 1] & 0xFF) << 16) | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            pos += 4;
            if (len < 0 || pos + len > b.length) break;
            if (type == 4 && len > 8) {
                int p = pos;
                int vLen = readU32LE(b, p);
                p += 4 + vLen;
                if (vLen >= 0 && p + 4 <= pos + len) {
                    int count = readU32LE(b, p);
                    p += 4;
                    String plain = null;
                    for (int i = 0; i < count && p + 4 <= pos + len; i++) {
                        int cLen = readU32LE(b, p);
                        p += 4;
                        if (cLen < 0 || p + cLen > pos + len) break;
                        String s = new String(b, p, cLen, StandardCharsets.UTF_8);
                        p += cLen;
                        int eq = s.indexOf('=');
                        if (eq > 0) {
                            String k = s.substring(0, eq).toUpperCase();
                            String v = s.substring(eq + 1).trim();
                            if ((k.equals("SYNCEDLYRICS") || k.equals("LYRICS")) && !v.isEmpty()) {
                                if (v.contains("[")) return v;
                                if (plain == null) plain = v;
                            } else if (k.equals("UNSYNCEDLYRICS") && !v.isEmpty() && plain == null) {
                                plain = v;
                            }
                        }
                    }
                    if (plain != null) return plain;
                }
            }
            pos += len;
            if (isLast) break;
        }
        return null;
    }

    private String parseId3Lyrics(byte[] b) {
        if (b.length < 10) return null;
        int ver = b[3] & 0xFF;
        if (ver < 3) return null;
        int tagSize = ((b[6] & 0x7F) << 21) | ((b[7] & 0x7F) << 14) | ((b[8] & 0x7F) << 7) | (b[9] & 0x7F);
        int end = Math.min(b.length, 10 + tagSize);
        int p = 10;
        while (p + 10 <= end) {
            String id = new String(b, p, 4, StandardCharsets.ISO_8859_1);
            if (b[p] == 0) break;
            int fs = (ver == 4)
                    ? (((b[p + 4] & 0x7F) << 21) | ((b[p + 5] & 0x7F) << 14) | ((b[p + 6] & 0x7F) << 7) | (b[p + 7] & 0x7F))
                    : readU32BE(b, p + 4);
            p += 10;
            if (fs <= 0 || p + fs > end) break;
            if ("USLT".equals(id) && fs > 5) {
                int enc = b[p] & 0xFF;
                int q = p + 4;
                if (enc == 1 || enc == 2) {
                    while (q + 1 < p + fs && !(b[q] == 0 && b[q + 1] == 0)) q += 2;
                    q += 2;
                } else {
                    while (q < p + fs && b[q] != 0) q++;
                    q++;
                }
                if (q < p + fs) {
                    String txt = decodeId3String(b, q, (p + fs) - q, enc);
                    if (txt != null && !txt.trim().isEmpty()) return txt.trim();
                }
            }
            p += fs;
        }
        return null;
    }

    private String decodeId3String(byte[] b, int off, int len, int enc) {
        try {
            if (enc == 1) return new String(b, off, len, StandardCharsets.UTF_16).replace("\u0000", "");
            if (enc == 2) return new String(b, off, len, StandardCharsets.UTF_16BE).replace("\u0000", "");
            if (enc == 3) return new String(b, off, len, StandardCharsets.UTF_8).replace("\u0000", "");
            return new String(b, off, len, StandardCharsets.ISO_8859_1).replace("\u0000", "");
        } catch (Exception e) {
            return null;
        }
    }

    private String parseMp4Lyrics(byte[] b, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            int size = readU32BE(b, p);
            if (size == 0) size = end - p;
            if (size < 8 || p + size > end) break;
            String type = new String(b, p + 4, 4, StandardCharsets.ISO_8859_1);
            int bodyStart = p + 8;
            int bodyEnd = p + size;
            if ("moov".equals(type) || "udta".equals(type) || "ilst".equals(type)) {
                String r = parseMp4Lyrics(b, bodyStart, bodyEnd);
                if (r != null) return r;
            } else if ("meta".equals(type) && bodyStart + 4 < bodyEnd) {
                String r = parseMp4Lyrics(b, bodyStart + 4, bodyEnd);
                if (r != null) return r;
            } else if ((b[p + 4] & 0xFF) == 0xA9 && b[p + 5] == 'l' && b[p + 6] == 'y' && b[p + 7] == 'r') {
                int q = bodyStart;
                while (q + 16 <= bodyEnd) {
                    int ds = readU32BE(b, q);
                    String dt = new String(b, q + 4, 4, StandardCharsets.ISO_8859_1);
                    if (ds < 16 || q + ds > bodyEnd) break;
                    if ("data".equals(dt)) {
                        return new String(b, q + 16, ds - 16, StandardCharsets.UTF_8).trim();
                    }
                    q += ds;
                }
            }
            p += size;
        }
        return null;
    }

    private String cleanQuery(String raw) {
        if (raw == null) return "";
        String s = raw;
        s = s.replaceAll("(?i)\\([^)]*(slowed|reverb|sped|official|audio|video|lyrics|hq|hd|flac|remix|bass|edit|8d)[^)]*\\)", " ");
        s = s.replaceAll("\\[[^\\]]*\\]", " ");
        s = s.replaceAll("(?i)\\b(feat\\.?|ft\\.?|prod\\.?)\\b.*$", " ");
        s = s.replaceAll("[_|]+", " ");
        return s.replaceAll("\\s+", " ").trim();
    }

    private String httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", "FeitanMusic/4.0 (Android)");
            int code = conn.getResponseCode();
            if (code != 200) return null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                return sb.toString();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String pickLrclibFromObj(JSONObject obj) {
        if (obj == null) return null;
        String synced = obj.optString("syncedLyrics", "");
        if (synced != null && !synced.trim().isEmpty() && !"null".equals(synced)) return synced.trim();
        String plain = obj.optString("plainLyrics", "");
        if (plain != null && !plain.trim().isEmpty() && !"null".equals(plain)) return plain.trim();
        return null;
    }

    private String fetchOnlineLrclib(String rawTitle, String rawArtist, double durationSec) {
        try {
            String title = rawTitle != null ? rawTitle.trim() : "";
            String artist = rawArtist != null ? rawArtist.trim() : "";
            if ("Unknown Artist".equalsIgnoreCase(artist)) artist = "";
            if (title.isEmpty()) return null;

            String cTitle = cleanQuery(title);
            String cArtist = cleanQuery(artist);
            if (cTitle.isEmpty()) cTitle = title;

            if (!cArtist.isEmpty()) {
                String qUrl = "https://lrclib.net/api/get?track_name=" + URLEncoder.encode(cTitle, "UTF-8")
                        + "&artist_name=" + URLEncoder.encode(cArtist, "UTF-8");
                if (durationSec > 10) qUrl += "&duration=" + Math.round(durationSec);
                String body = httpGet(qUrl);
                if (body != null) {
                    String found = pickLrclibFromObj(new JSONObject(body));
                    if (found != null) return found;
                }
            }

            String query1 = cArtist.isEmpty() ? cTitle : (cTitle + " " + cArtist);
            String sBody = httpGet("https://lrclib.net/api/search?q=" + URLEncoder.encode(query1, "UTF-8"));
            String picked = pickBestFromSearchJson(sBody);
            if (picked != null) return picked;

            if (!cArtist.isEmpty()) {
                String sBody2 = httpGet("https://lrclib.net/api/search?q=" + URLEncoder.encode(cTitle, "UTF-8"));
                return pickBestFromSearchJson(sBody2);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String pickBestFromSearchJson(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONArray arr = new JSONArray(json);
            String fallbackPlain = null;
            for (int i = 0; i < Math.min(arr.length(), 8); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String synced = o.optString("syncedLyrics", "");
                if (synced != null && !synced.trim().isEmpty() && !"null".equals(synced)) {
                    return synced.trim();
                }
                if (fallbackPlain == null) {
                    String plain = o.optString("plainLyrics", "");
                    if (plain != null && !plain.trim().isEmpty() && !"null".equals(plain)) {
                        fallbackPlain = plain.trim();
                    }
                }
            }
            return fallbackPlain;
        } catch (Exception e) {
            return null;
        }
    }

    private class MediaBridge {
        @JavascriptInterface
        public void updatePlayback(String title, String artist, String album, long mediaId, String artDataUrl, long durationMs, long positionMs, boolean playing) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_UPDATE);
            intent.putExtra("title", title);
            intent.putExtra("artist", artist);
            intent.putExtra("album", album);
            intent.putExtra("mediaId", mediaId);
            if (mediaId <= 0 && artDataUrl != null && !artDataUrl.equals("__KEEP__")) {
                MediaPlaybackService.pendingArtData = artDataUrl;
            }
            intent.putExtra("duration", durationMs);
            intent.putExtra("position", positionMs);
            intent.putExtra("playing", playing);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(MainActivity.this, intent);
                } else {
                    startService(intent);
                }
            } catch (Exception ignored) {
            }
        }

        private void sendServiceIntent(Intent intent, boolean foreground) {
            try {
                if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intent.putExtra("asForeground", true);
                    ContextCompat.startForegroundService(MainActivity.this, intent);
                } else {
                    intent.putExtra("asForeground", false);
                    startService(intent);
                }
            } catch (Exception ignored) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        intent.putExtra("asForeground", true);
                        ContextCompat.startForegroundService(MainActivity.this, intent);
                    } else {
                        startService(intent);
                    }
                } catch (Exception ignored2) {
                }
            }
        }

        @JavascriptInterface
        public void playNativeQueue(String queueJson, int startIndex, boolean autoPlay) {
            MediaPlaybackService.pendingQueueJson = queueJson;
            MediaPlaybackService.lastKnownQueueJson = queueJson;
            MediaPlaybackService.lastKnownStartIndex = startIndex;
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_PLAY_QUEUE);
            intent.putExtra("startIndex", startIndex);
            intent.putExtra("autoPlay", autoPlay);
            sendServiceIntent(intent, autoPlay);
        }

        @JavascriptInterface
        public void nativeCommand(String cmd, long arg) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_CMD);
            intent.putExtra("cmd", cmd);
            intent.putExtra("arg", arg);
            boolean needFg = "play".equals(cmd) || "toggle".equals(cmd) || "next".equals(cmd) || "prev".equals(cmd);
            sendServiceIntent(intent, needFg);
        }

        @JavascriptInterface
        public void setNativeEq(boolean enabled, String bandsCsv, int bassStrength, int preampMb) {
            float[] bands = new float[10];
            try {
                String[] parts = bandsCsv != null ? bandsCsv.split(",") : new String[0];
                for (int i = 0; i < Math.min(10, parts.length); i++) {
                    bands[i] = Float.parseFloat(parts[i].trim());
                }
            } catch (Exception ignored) {
            }
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_EQ);
            intent.putExtra("enabled", enabled);
            intent.putExtra("bands", bands);
            intent.putExtra("bass", bassStrength);
            intent.putExtra("preamp", preampMb);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void setNativeParams(float speed, float pitch, int crossfadeSec) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_PARAMS);
            intent.putExtra("speed", speed);
            intent.putExtra("pitch", pitch);
            intent.putExtra("crossfade", crossfadeSec);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void setNativeSleepTimer(int minutes, boolean endOfTrack) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_SLEEP);
            intent.putExtra("minutes", minutes);
            intent.putExtra("endOfTrack", endOfTrack);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void setWidgetStyle(boolean frosted) {
            FeitanWidgetProvider.setStyle(MainActivity.this, frosted);
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_WIDGET_STYLE);
            intent.putExtra("frosted", frosted);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void requestNativeState() {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SYNC_STATE);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void scanDeviceMusic() {
            runOnUiThread(MainActivity.this::scanDeviceMusicAsync);
        }

        @JavascriptInterface
        public boolean hasMediaPermission() {
            return hasAudioPermission();
        }

        @JavascriptInterface
        public void haptic(String kind, float strength) {
            triggerXAxisHaptic(kind, strength);
        }

        @JavascriptInterface
        public void setKeepScreenOn(boolean keepOn) {
            runOnUiThread(() -> {
                if (keepOn) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public String getAudioDeviceName() {
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                    for (AudioDeviceInfo d : devices) {
                        int type = d.getType();
                        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                            CharSequence name = d.getProductName();
                            if (name != null && name.length() > 0) {
                                return name.toString();
                            }
                            return (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
                                    ? "Headphones" : "Bluetooth";
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return "This Device";
        }

        @JavascriptInterface
        public void setSystemBarStyle(boolean isLightBg) {
            applySystemBarsTheme(isLightBg);
        }

        @JavascriptInterface
        public void fetchLyrics(String trackId, long mediaId, String title, String artist, double durationSec, boolean forceOnline) {
            fetchLyricsAsync(trackId, mediaId, title, artist, durationSec, forceOnline);
        }

        @JavascriptInterface
        public void openOutputSwitcher() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void setV9Options(boolean skipSilence, boolean normalize, boolean btAutoResume, boolean visualizer) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_V9_OPTS);
            intent.putExtra("skipSilence", skipSilence);
            intent.putExtra("normalize", normalize);
            intent.putExtra("btAutoResume", btAutoResume);
            intent.putExtra("visualizer", visualizer);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public void setAbLoop(long startMs, long endMs) {
            Intent intent = new Intent(MainActivity.this, MediaPlaybackService.class);
            intent.setAction(MediaPlaybackService.ACTION_SET_AB_LOOP);
            intent.putExtra("startMs", startMs);
            intent.putExtra("endMs", endMs);
            sendServiceIntent(intent, false);
        }

        @JavascriptInterface
        public String getAudioRouteType() {
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                    for (AudioDeviceInfo d : devices) {
                        int type = d.getType();
                        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                            return "bluetooth";
                        }
                        if (type == AudioDeviceInfo.TYPE_USB_HEADSET
                                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                            return "wired";
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return "speaker";
        }

        @JavascriptInterface
        public void requestAudioVisPermission() {
            runOnUiThread(() -> {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(MainActivity.this,
                            new String[]{Manifest.permission.RECORD_AUDIO}, 102);
                }
            });
        }

        @JavascriptInterface
        public void shareImageDataUrl(String dataUrl, String caption) {
            if (dataUrl == null || !dataUrl.contains(",")) return;
            ioExecutor.execute(() -> {
                try {
                    String b64 = dataUrl.substring(dataUrl.indexOf(',') + 1);
                    byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                    java.io.File dir = new java.io.File(getCacheDir(), "shared");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File outFile = new java.io.File(dir, "feitan_lyrics_card.png");
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                    Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", outFile);
                    runOnUiThread(() -> {
                        try {
                            Intent share = new Intent(Intent.ACTION_SEND);
                            share.setType("image/png");
                            share.putExtra(Intent.EXTRA_STREAM, uri);
                            if (caption != null && !caption.isEmpty()) {
                                share.putExtra(Intent.EXTRA_TEXT, caption);
                            }
                            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(Intent.createChooser(share, "Share Lyrics Card"));
                        } catch (Exception ignored) {
                        }
                    });
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void fetchCoverArt(String trackId, String title, String artist) {
            artExecutor.execute(() -> {
                String foundUrl = "";
                try {
                    String t = cleanQuery(title != null ? title : "");
                    String a = (artist != null && !"Unknown Artist".equalsIgnoreCase(artist)) ? cleanQuery(artist) : "";
                    String term = (t + " " + a).trim();
                    if (!term.isEmpty()) {
                        String body = httpGet("https://itunes.apple.com/search?media=music&entity=song&limit=3&term="
                                + URLEncoder.encode(term, "UTF-8"));
                        if (body != null) {
                            JSONObject root = new JSONObject(body);
                            JSONArray results = root.optJSONArray("results");
                            if (results != null && results.length() > 0) {
                                String art100 = results.getJSONObject(0).optString("artworkUrl100", "");
                                if (!art100.isEmpty()) {
                                    foundUrl = art100.replace("100x100bb", "600x600bb");
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
                final String finalArt = foundUrl;
                runOnUiThread(() -> {
                    if (webView != null) {
                        try {
                            JSONObject res = new JSONObject();
                            res.put("id", trackId);
                            res.put("artwork", finalArt);
                            webView.evaluateJavascript(
                                    "window.__onCoverArtResult && window.__onCoverArtResult(" + res.toString() + ");",
                                    null
                            );
                        } catch (Exception ignored) {
                        }
                    }
                });
            });
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            try { artCache.evictAll(); } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.evaluateJavascript("window.__nativeMediaAction && window.__nativeMediaAction('device', 0);", null);
            Intent syncI = new Intent(this, MediaPlaybackService.class);
            syncI.setAction(MediaPlaybackService.ACTION_SYNC_STATE);
            try { startService(syncI); } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onDestroy() {
        ioExecutor.shutdownNow();
        lyricsExecutor.shutdownNow();
        artExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
