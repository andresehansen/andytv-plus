package com.mitele.tv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PictureInPictureParams;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import android.util.Rational;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

@OptIn(markerClass = UnstableApi.class)
public class MainActivity extends Activity {

    private static final String TAG = "AndyTV";
    // URL remota en GitHub Pages: permite que la app se actualice sola en la TV sin reinstalar el APK
    private static final String REMOTE_APP_URL = BuildConfig.REMOTE_APP_URL;
    private static final String LOCAL_FALLBACK_URL = BuildConfig.LOCAL_FALLBACK_URL;
    private static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    // Lista ligera de dominios de anuncios y popups bloqueados a nivel nativo (acelera carga de embeds deportivos)
    private static final String[] AD_BLOCK_DOMAINS = {
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "popads.net", "popcash.net", "propellerads.com", "adnxs.com",
        "exoclick.com", "juicyads.com", "realsrv.com", "histats.com",
        "acscdn.com", "usrpubtrk.com", "clickadu.com", "adsterra.com",
        "hilltopads.net", "trafficjunky.net", "zedo.com", "outbrain.com",
        "taboola.com", "yandex.ru/ads", "mc.yandex.ru"
    };

    private FrameLayout rootLayout;
    private PlayerView exoPlayerView;
    private ExoPlayer exoPlayer;
    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private HlsTimeshiftProxy hlsTimeshiftProxy;
    private final ExecutorService dvrExecutor = Executors.newSingleThreadExecutor();
    private long lastBackPressTime = 0;
    private boolean usingFallback = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Manejador global de excepciones para evitar cierres silenciosos
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            Log.e(TAG, "FATAL CRASH DETECTED", throwable);
            runOnUiThread(() -> showErrorScreen("Error Inesperado en AndyTV", throwable));
        });

        try {
            // Mantener la pantalla encendida siempre que la tele esté en la app
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            // Contenedor raíz que aloja el reproductor ExoPlayer debajo y el WebView encima
            rootLayout = new FrameLayout(this);
            rootLayout.setBackgroundColor(Color.BLACK);

            // Reproductor nativo Media3 ExoPlayer (baja latencia, soporte HLS/DASH, audio AC3/EAC3/AAC y headers HTTP)
            exoPlayerView = new PlayerView(this);
            FrameLayout.LayoutParams videoParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            );
            exoPlayerView.setLayoutParams(videoParams);
            exoPlayerView.setUseController(false);
            exoPlayerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
            exoPlayerView.setVisibility(View.GONE);

            ensureExoPlayer(null);

            // Crear el WebView principal encima del PlayerView
            webView = new WebView(this);
            FrameLayout.LayoutParams webParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            );
            webView.setLayoutParams(webParams);
            webView.setBackgroundColor(Color.parseColor("#080c14"));

            rootLayout.addView(exoPlayerView);
            rootLayout.addView(webView);
            setContentView(rootLayout);

            // Ocultar barras de sistema de manera segura (después de setContentView)
            safeHideSystemUI();

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            settings.setAllowFileAccess(true);
            settings.setAllowContentAccess(true);
            settings.setAllowFileAccessFromFileURLs(true);
            settings.setAllowUniversalAccessFromFileURLs(true);
            // Bloquear apertura automática de ventanas emergentes por JS
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(true);
            // LOAD_DEFAULT con timestamp en la URL principal garantiza recibir siempre la última versión remota
            settings.setCacheMode(WebSettings.LOAD_DEFAULT);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);

            // Limpiar "; wv" del User-Agent para que YouTube no bloquee el reproductor embebido (Error 153)
            String defaultUa = settings.getUserAgentString();
            if (defaultUa != null) {
                String cleanUa = defaultUa.replace("; wv)", ")").replace(" wv ", " ");
                settings.setUserAgentString(cleanUa);
            }

            // Habilitar cookies de terceros (requerido por YouTube Live embed)
            try {
                CookieManager cookieManager = CookieManager.getInstance();
                cookieManager.setAcceptCookie(true);
                cookieManager.setAcceptThirdPartyCookies(webView, true);
            } catch (Throwable t) {
                Log.w(TAG, "No se pudieron configurar cookies:", t);
            }

            // Puente Java <-> JavaScript
            try {
                webView.addJavascriptInterface(new WebAppInterface(this), "AndroidBridge");
            } catch (Throwable t) {
                Log.w(TAG, "No se pudo registrar AndroidBridge:", t);
            }

            webView.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                    Log.d(TAG, "[WebConsole] " + consoleMessage.message());
                    return super.onConsoleMessage(consoleMessage);
                }

                @Override
                public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                    // Escudo Anti-Popups: bloquea cualquier intento de embeds deportivos de abrir ventanas nuevas
                    Log.d(TAG, "Popup bloqueado por escudo nativo");
                    return false;
                }
            });

            // Servir assets locales desde un origen HTTPS real (necesario para YouTube Live DVR API y fetch local)
            assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
            hlsTimeshiftProxy = new HlsTimeshiftProxy(this);

            webView.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    if (request != null && request.getUrl() != null) {
                        WebResourceResponse assetResp = assetLoader.shouldInterceptRequest(request.getUrl());
                        if (assetResp != null) {
                            return assetResp;
                        }
                        String url = request.getUrl().toString().toLowerCase(Locale.ROOT);
                        if (isAdDomain(url)) {
                            return new WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                new ByteArrayInputStream("".getBytes(StandardCharsets.UTF_8))
                            );
                        }
                    }
                    return super.shouldInterceptRequest(view, request);
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    if (request != null && request.getUrl() != null) {
                        String url = request.getUrl().toString();
                        String lower = url.toLowerCase(Locale.ROOT);
                        // Bloquear esquemas externos o redirecciones publicitarias fuera de la app
                        if (!lower.startsWith("http://") && !lower.startsWith("https://") && !lower.startsWith("file://")) {
                            return true;
                        }
                        if (isAdDomain(lower)) {
                            return true;
                        }
                        // Si un iframe intenta redirigir la ventana principal a otro dominio, bloquearlo
                        String remoteHost = Uri.parse(REMOTE_APP_URL).getHost();
                        boolean isAllowedRemote = remoteHost != null && lower.contains(remoteHost.toLowerCase(Locale.ROOT));
                        if (request.isForMainFrame()
                                && !isAllowedRemote
                                && !lower.startsWith("file:///android_asset/")) {
                            Log.w(TAG, "Redirección externa bloqueada en frame principal: " + url);
                            return true;
                        }
                    }
                    return false;
                }

                @Override
                public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    super.onReceivedError(view, request, error);
                    // Si falla la carga de la página principal en la nube (por ej. sin internet temporal),
                    // cae automáticamente a la copia interna empaquetada en el APK
                    if (request != null && request.isForMainFrame() && !usingFallback) {
                        usingFallback = true;
                        Log.w(TAG, "Fallo conexión remota, cargando respaldo local del APK");
                        view.loadUrl(LOCAL_FALLBACK_URL);
                    }
                }

                @Override
                public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                    super.onReceivedHttpError(view, request, errorResponse);
                    // Si la página remota devuelve 4xx/5xx (ej. 404 al pasar GitHub a privado),
                    // cae automáticamente a la copia interna empaquetada en el APK
                    if (request != null && request.isForMainFrame() && !usingFallback
                            && errorResponse != null && errorResponse.getStatusCode() >= 400) {
                        usingFallback = true;
                        Log.w(TAG, "HTTP " + errorResponse.getStatusCode() + " en remoto, cargando respaldo local del APK");
                        view.loadUrl(LOCAL_FALLBACK_URL);
                    }
                }
            });

            // Cargar siempre la versión viva desde GitHub Pages (Actualización OTA instantánea sin reinstalar APK)
            webView.loadUrl(REMOTE_APP_URL + "?t=" + System.currentTimeMillis());

        } catch (Throwable t) {
            Log.e(TAG, "Excepción durante onCreate", t);
            showErrorScreen("No se pudo iniciar AndyTV", t);
        }
    }

    private boolean isAdDomain(String urlLower) {
        for (String domain : AD_BLOCK_DOMAINS) {
            if (urlLower.contains(domain)) {
                return true;
            }
        }
        return false;
    }

    private DefaultHttpDataSource.Factory httpDataSourceFactory;
    private final AtomicLong activePlaySeq = new AtomicLong(0);
    private long lastMediaSeekRepeatMs = 0L;
    private final Handler timeshiftHandler = new Handler(Looper.getMainLooper());
    private final Timeline.Window reusableTimelineWindow = new Timeline.Window();
    private final Runnable timeshiftTicker = new Runnable() {
        @Override
        public void run() {
            if (exoPlayer != null && exoPlayerView != null && exoPlayerView.getVisibility() == View.VISIBLE) {
                pushNativeTimeshiftState();
                timeshiftHandler.postDelayed(this, 1000);
            }
        }
    };

    private void ensureExoPlayer(Map<String, String> customHeaders) {
        try {
            String userAgent = DEFAULT_USER_AGENT;
            Map<String, String> requestHeaders = new HashMap<>();
            if (customHeaders != null) {
                for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
                    String k = entry.getKey();
                    String v = entry.getValue();
                    if (k != null && v != null && !v.trim().isEmpty()) {
                        if ("user-agent".equalsIgnoreCase(k.trim())) {
                            userAgent = v.trim();
                        } else {
                            requestHeaders.put(k.trim(), v.trim());
                        }
                    }
                }
            }

            if (httpDataSourceFactory == null) {
                httpDataSourceFactory = new DefaultHttpDataSource.Factory()
                    .setUserAgent(userAgent)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8000)
                    .setReadTimeoutMs(10000);
            } else {
                httpDataSourceFactory.setUserAgent(userAgent);
                // Reemplazar headers del canal anterior para que no queden Referer/Origin viejos
                httpDataSourceFactory.setDefaultRequestProperties(new HashMap<>());
            }

            if (!requestHeaders.isEmpty()) {
                httpDataSourceFactory.setDefaultRequestProperties(requestHeaders);
            }

            // Reutilizar la misma instancia de ExoPlayer para evitar bloqueos de MediaCodec al hacer zapping rápido
            if (exoPlayer == null) {
                DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        12000, // Min buffer
                        35000, // Max buffer
                        1500,  // Buffer para empezar a reproducir rápido
                        3000   // Buffer tras re-buffering
                    )
                    .setBackBuffer(180000, true) // 3 min backBuffer en RAM complementario al proxy DVR
                    .build();

                AudioAttributes audioAttributes = new AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build();

                exoPlayer = new ExoPlayer.Builder(this)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(httpDataSourceFactory))
                    .setLoadControl(loadControl)
                    .setAudioAttributes(audioAttributes, true)
                    .build();

                exoPlayer.addListener(new Player.Listener() {
                    @Override
                    public void onPlaybackStateChanged(int playbackState) {
                        if (playbackState == Player.STATE_READY) {
                            if (webView != null) {
                                webView.evaluateJavascript("if(window.onNativeVideoPlaying) window.onNativeVideoPlaying();", null);
                            }
                        }
                    }

                    @Override
                    public void onPlayerError(@NonNull PlaybackException error) {
                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && exoPlayer != null) {
                            Log.w(TAG, "ExoPlayer detrás de la ventana en vivo; recuperando al borde en vivo...");
                            exoPlayer.seekToDefaultPosition();
                            exoPlayer.prepare();
                            exoPlayer.setPlayWhenReady(true);
                            Toast.makeText(MainActivity.this, "Límite de retroceso alcanzado · Volviendo al vivo", Toast.LENGTH_SHORT).show();
                            pushNativeTimeshiftState();
                            return;
                        }
                        Log.e(TAG, "ExoPlayer error: " + error.getMessage(), error);
                        if (webView != null) {
                            webView.evaluateJavascript("if(window.onNativeVideoError) window.onNativeVideoError();", null);
                        }
                    }
                });

                if (exoPlayerView != null) {
                    exoPlayerView.setPlayer(exoPlayer);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error inicializando ExoPlayer", t);
        }
    }

    public void resolveAndPlayWebHls(String url, String referer, String type) {
        final long mySeq = activePlaySeq.incrementAndGet();
        runOnUiThread(() -> {
            if (exoPlayer != null) {
                exoPlayer.stop();
                exoPlayer.clearMediaItems();
            }
        });
        DynamicStreamResolver.resolveStreamAsync(url, referer, type, result -> {
            runOnUiThread(() -> {
                // Si el usuario ya cambió de canal (zapping rápido), descartar este resultado viejo
                if (mySeq != activePlaySeq.get()) {
                    Log.d(TAG, "Resultado deportivo obsoleto descartado (seq=" + mySeq + ")");
                    return;
                }
                if (result.success && result.m3u8Url != null) {
                    Log.d(TAG, "Stream deportivo resuelto: " + result.m3u8Url);
                    playNativeHlsInternal(result.m3u8Url, result.headersJson, mySeq);
                    if (webView != null) {
                        String safeUrl = result.m3u8Url.replace("'", "\\'");
                        webView.evaluateJavascript("if(window.onDynamicStreamSuccess) window.onDynamicStreamSuccess('" + safeUrl + "');", null);
                    }
                } else if (result.isFallbackWeb) {
                    Log.d(TAG, "Señal requiere reproductor web de respaldo");
                    if (webView != null) {
                        webView.evaluateJavascript("if(window.onDynamicStreamFallbackWeb) window.onDynamicStreamFallbackWeb();", null);
                    }
                } else {
                    Log.w(TAG, "Fallo al resolver stream deportivo: " + result.error);
                    if (webView != null) {
                        String safeErr = (result.error != null ? result.error.replace("'", "\\'") : "Error");
                        webView.evaluateJavascript("if(window.onDynamicStreamError) window.onDynamicStreamError('" + safeErr + "');", null);
                    }
                }
            });
        });
    }

    public void playNativeHls(String url) {
        playNativeHlsWithHeaders(url, null);
    }

    public void playNativeHlsWithHeaders(String url, String headersJson) {
        final long mySeq = activePlaySeq.incrementAndGet();
        playNativeHlsInternal(url, headersJson, mySeq);
    }

    private void playNativeHlsInternal(String url, String headersJson, long mySeq) {
        runOnUiThread(() -> {
            if (mySeq != activePlaySeq.get()) return;
            try {
                if (webView != null) {
                    webView.setBackgroundColor(Color.TRANSPARENT);
                }

                Map<String, String> headersMap = new HashMap<>();
                String customUa = DEFAULT_USER_AGENT;
                if (headersJson != null && !headersJson.trim().isEmpty()) {
                    try {
                        JSONObject json = new JSONObject(headersJson);
                        Iterator<String> keys = json.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            String v = json.optString(k, "");
                            headersMap.put(k, v);
                            if ("user-agent".equalsIgnoreCase(k) && !v.trim().isEmpty()) {
                                customUa = v.trim();
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                ensureExoPlayer(headersMap);

                if (exoPlayerView != null && exoPlayer != null) {
                    exoPlayer.stop();
                    exoPlayer.clearMediaItems();
                    exoPlayerView.setVisibility(View.VISIBLE);
                    timeshiftHandler.removeCallbacks(timeshiftTicker);
                }

                final String finalUa = customUa;
                final Map<String, String> finalHeaders = new HashMap<>(headersMap);
                // Iniciar sesión local de Timeshift DVR en segundo plano (con fallback automático a HLS directo)
                dvrExecutor.execute(() -> {
                    String playUrl = url;
                    if (hlsTimeshiftProxy != null && url != null && url.toLowerCase(Locale.ROOT).contains(".m3u8")) {
                        String localDvrUrl = hlsTimeshiftProxy.startSession(url, finalHeaders, finalUa);
                        if (localDvrUrl != null) {
                            playUrl = localDvrUrl;
                        }
                    }
                    final String resolvedUrl = playUrl;
                    runOnUiThread(() -> {
                        if (mySeq != activePlaySeq.get()) return;
                        try {
                            if (exoPlayerView != null && exoPlayer != null) {
                                exoPlayerView.setVisibility(View.VISIBLE);
                                MediaItem mediaItem = MediaItem.fromUri(Uri.parse(resolvedUrl));
                                exoPlayer.setMediaItem(mediaItem);
                                exoPlayer.prepare();
                                exoPlayer.setPlayWhenReady(true);
                                timeshiftHandler.removeCallbacks(timeshiftTicker);
                                timeshiftHandler.postDelayed(timeshiftTicker, 1000);
                                if (webView != null) {
                                    webView.requestFocus();
                                }
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "Error iniciando ExoPlayer con DVR", t);
                            if (webView != null && mySeq == activePlaySeq.get()) {
                                webView.evaluateJavascript("if(window.onNativeVideoError) window.onNativeVideoError();", null);
                            }
                        }
                    });
                });
            } catch (Throwable t) {
                Log.e(TAG, "Error en playNativeHlsWithHeaders", t);
                if (webView != null && mySeq == activePlaySeq.get()) {
                    webView.evaluateJavascript("if(window.onNativeVideoError) window.onNativeVideoError();", null);
                }
            }
        });
    }

    public void stopNativeHls() {
        activePlaySeq.incrementAndGet();
        if (hlsTimeshiftProxy != null) {
            dvrExecutor.execute(() -> hlsTimeshiftProxy.stopSession());
        }
        runOnUiThread(() -> {
            try {
                timeshiftHandler.removeCallbacks(timeshiftTicker);
                if (exoPlayer != null) {
                    exoPlayer.stop();
                    exoPlayer.clearMediaItems();
                }
                if (exoPlayerView != null) {
                    exoPlayerView.setVisibility(View.GONE);
                }
                if (webView != null) {
                    webView.setBackgroundColor(Color.parseColor("#080c14"));
                }
            } catch (Throwable t) {
                Log.w(TAG, "Error en stopNativeHls", t);
            }
        });
    }

    public void seekNativeRelativeMs(long deltaMs) {
        runOnUiThread(() -> {
            try {
                if (exoPlayer == null || exoPlayerView == null || exoPlayerView.getVisibility() != View.VISIBLE) return;
                if (!exoPlayer.isCurrentMediaItemSeekable()) {
                    Toast.makeText(MainActivity.this, "Esta señal no admite retroceso", Toast.LENGTH_SHORT).show();
                    return;
                }
                long currentPos = exoPlayer.getCurrentPosition();
                long duration = exoPlayer.getDuration();
                long target = currentPos + deltaMs;
                if (target < 0) target = 0;
                if (deltaMs > 0 && duration != C.TIME_UNSET && duration > 0 && target >= duration - 3000L) {
                    exoPlayer.seekToDefaultPosition();
                    exoPlayer.setPlayWhenReady(true);
                } else {
                    if (duration != C.TIME_UNSET && duration > 0 && target > duration) {
                        target = duration;
                    }
                    exoPlayer.seekTo(target);
                }
                pushNativeTimeshiftState();
            } catch (Throwable t) {
                Log.w(TAG, "Error en seekNativeRelativeMs", t);
            }
        });
    }

    public void toggleNativePlayPause() {
        runOnUiThread(() -> {
            try {
                if (exoPlayer == null || exoPlayerView == null || exoPlayerView.getVisibility() != View.VISIBLE) return;
                boolean nextPlay = !exoPlayer.getPlayWhenReady();
                exoPlayer.setPlayWhenReady(nextPlay);
                pushNativeTimeshiftState();
            } catch (Throwable t) {
                Log.w(TAG, "Error en toggleNativePlayPause", t);
            }
        });
    }

    public void seekNativeToLive() {
        runOnUiThread(() -> {
            try {
                if (exoPlayer == null || exoPlayerView == null || exoPlayerView.getVisibility() != View.VISIBLE) return;
                exoPlayer.seekToDefaultPosition();
                exoPlayer.setPlayWhenReady(true);
                pushNativeTimeshiftState();
            } catch (Throwable t) {
                Log.w(TAG, "Error en seekNativeToLive", t);
            }
        });
    }

    private void pushNativeTimeshiftState() {
        if (exoPlayer == null || webView == null) return;
        try {
            boolean paused = !exoPlayer.getPlayWhenReady();
            boolean canSeek = exoPlayer.isCurrentMediaItemSeekable();
            long durationMs = exoPlayer.getDuration();
            long posMs = Math.max(0L, exoPlayer.getCurrentPosition());
            long liveOffsetSec = 0L;
            long windowSec = 0L;

            Timeline timeline = exoPlayer.getCurrentTimeline();
            if (timeline != null && !timeline.isEmpty()) {
                int idx = exoPlayer.getCurrentMediaItemIndex();
                if (idx >= 0 && idx < timeline.getWindowCount()) {
                    timeline.getWindow(idx, reusableTimelineWindow);
                    long winDurMs = reusableTimelineWindow.getDurationMs();
                    if (winDurMs != C.TIME_UNSET && winDurMs > 0) {
                        windowSec = winDurMs / 1000L;
                        long liveEdgeMs = reusableTimelineWindow.isLive() && reusableTimelineWindow.getDefaultPositionMs() > 0
                            ? reusableTimelineWindow.getDefaultPositionMs()
                            : winDurMs;
                        long diffMs = Math.max(0L, liveEdgeMs - posMs);
                        liveOffsetSec = diffMs / 1000L;
                    }
                }
            } else if (durationMs != C.TIME_UNSET && durationMs > 0) {
                windowSec = durationMs / 1000L;
                liveOffsetSec = Math.max(0L, (durationMs - posMs) / 1000L);
            }

            JSONObject state = new JSONObject();
            state.put("paused", paused);
            state.put("canSeek", canSeek);
            state.put("liveOffsetSec", liveOffsetSec);
            state.put("windowSec", windowSec);
            String js = "if(window.onNativeTimeshiftState) window.onNativeTimeshiftState(" + state.toString() + ");";
            webView.evaluateJavascript(js, null);
        } catch (Throwable ignored) {}
    }

    public void setVideoAspectMode(String mode) {
        runOnUiThread(() -> {
            if (exoPlayerView == null || mode == null) return;
            switch (mode.toLowerCase(Locale.ROOT)) {
                case "fill":
                    exoPlayerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FILL);
                    break;
                case "cover":
                case "zoom":
                    exoPlayerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
                    break;
                default:
                    exoPlayerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                    break;
            }
        });
    }

    public void enterPiPMode() {
        runOnUiThread(() -> {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PictureInPictureParams params = new PictureInPictureParams.Builder()
                        .setAspectRatio(new Rational(16, 9))
                        .build();
                    enterPictureInPictureMode(params);
                } else {
                    Toast.makeText(MainActivity.this, "PiP requiere Android 8.0 o superior", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Log.w(TAG, "No se pudo iniciar modo PiP", t);
            }
        });
    }

    public void reloadRemoteApp() {
        runOnUiThread(() -> {
            if (webView != null) {
                usingFallback = false;
                webView.clearCache(true);
                webView.loadUrl(REMOTE_APP_URL + "?t=" + System.currentTimeMillis());
                Toast.makeText(MainActivity.this, "Actualizando AndyTV desde la nube...", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showErrorScreen(String title, Throwable t) {
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            String stackTrace = sw.toString();

            ScrollView scrollView = new ScrollView(this);
            scrollView.setBackgroundColor(Color.parseColor("#080c14"));
            scrollView.setPadding(40, 40, 40, 40);

            TextView tv = new TextView(this);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(18);
            tv.setText("⚠️ " + title + "\n\nDetalle técnico:\n" + t.getMessage() + "\n\nTraza:\n" + stackTrace);

            scrollView.addView(tv);
            setContentView(scrollView);
        } catch (Throwable ignored) {
            finish();
        }
    }

    private void safeHideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                );
            }
        } catch (Throwable t) {
            Log.w(TAG, "safeHideSystemUI advertencia:", t);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            safeHideSystemUI();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (webView != null && event != null) {
            int keyCode = event.getKeyCode();
            boolean isChUp = (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP);
            boolean isChDown = (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN);
            if (isChUp || isChDown) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    String fn = isChUp
                        ? "if(window.onAndroidChannelUp) window.onAndroidChannelUp();"
                        : "if(window.onAndroidChannelDown) window.onAndroidChannelDown();";
                    webView.evaluateJavascript(fn, null);
                }
                return true;
            }
            int digit = -1;
            if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
                digit = keyCode - KeyEvent.KEYCODE_0;
            } else if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
                digit = keyCode - KeyEvent.KEYCODE_NUMPAD_0;
            }
            if (digit >= 0) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    webView.evaluateJavascript("if(window.onAndroidDigit) window.onAndroidDigit('" + digit + "');", null);
                }
                return true;
            }
            String mediaAction = null;
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) mediaAction = "play_pause";
            else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) mediaAction = "play";
            else if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) mediaAction = "pause";
            else if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                    || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    || keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD
                    || keyCode == KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD) mediaAction = "rewind";
            else if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
                    || keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD
                    || keyCode == KeyEvent.KEYCODE_MEDIA_STEP_FORWARD) mediaAction = "forward";
            else if (keyCode == KeyEvent.KEYCODE_MEDIA_RECORD
                    || keyCode == KeyEvent.KEYCODE_MEDIA_STOP
                    || keyCode == KeyEvent.KEYCODE_PROG_RED) mediaAction = "live";
            if (mediaAction != null) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    boolean isSeek = "rewind".equals(mediaAction) || "forward".equals(mediaAction);
                    long now = System.currentTimeMillis();
                    if (event.getRepeatCount() == 0 || (isSeek && (now - lastMediaSeekRepeatMs) >= 320L)) {
                        if (isSeek) lastMediaSeekRepeatMs = now;
                        webView.evaluateJavascript("if(window.onAndroidMediaKey) window.onAndroidMediaKey('" + mediaAction + "');", null);
                    }
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (webView == null) return super.onKeyDown(keyCode, event);

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBackKey();
            return true;
        }

        return super.onKeyDown(keyCode, event);
    }

    private void handleBackKey() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript("window.onAndroidBackPressed ? window.onAndroidBackPressed() : false;", value -> {
            boolean handledInWeb = "true".equalsIgnoreCase(value);
            if (!handledInWeb) {
                long now = System.currentTimeMillis();
                if (now - lastBackPressTime < 2500) {
                    stopNativeHls();
                    finish();
                } else {
                    lastBackPressTime = now;
                    Toast.makeText(MainActivity.this, "Presione Atrás de nuevo para salir de AndyTV", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        safeHideSystemUI();
        if (webView != null) webView.onResume();
        if (exoPlayer != null && exoPlayerView != null && exoPlayerView.getVisibility() == View.VISIBLE) {
            exoPlayer.setPlayWhenReady(true);
            timeshiftHandler.removeCallbacks(timeshiftTicker);
            timeshiftHandler.postDelayed(timeshiftTicker, 1000);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Si entró en modo Picture-in-Picture, NO pausar el video ni el WebView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode()) {
            return;
        }
        timeshiftHandler.removeCallbacks(timeshiftTicker);
        if (exoPlayer != null && exoPlayer.isPlaying()) {
            exoPlayer.setPlayWhenReady(false);
        }
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onDestroy() {
        timeshiftHandler.removeCallbacks(timeshiftTicker);
        if (hlsTimeshiftProxy != null) {
            hlsTimeshiftProxy.shutdown();
            hlsTimeshiftProxy = null;
        }
        dvrExecutor.shutdownNow();
        if (exoPlayer != null) {
            exoPlayer.release();
            exoPlayer = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
