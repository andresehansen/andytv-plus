package com.mitele.tv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Navegador TV simplificado y desacoplado para abrir portales web interactivos
 * configurados en el Gist BYOL del usuario.
 *
 * Características:
 * - WebView dedicado (separado del WebView principal OTA).
 * - Cursor virtual por D-Pad + modo Scroll + CH+/CH- como scroll de página (sin zapping).
 * - Barra superior minimalista ocultable (MENU o borde superior).
 * - Fullscreen nativo HTML5 (onShowCustomView) + botón de pantalla completa forzada para players.
 * - AdBlock 100% alimentado desde JSON (AdBlockFilter), anti-popups y anti-redirecciones.
 * - Detector pasivo de streams .m3u8 / .mpd con transferencia directa a ExoPlayer nativo.
 */
public class PortalBrowserOverlay extends FrameLayout {

    private static final String TAG = "AndyTV-Portal";

    public interface PortalListener {
        void onTransferToExoPlayer(String title, String streamUrl, String headersJson);
        void onPortalClosed();
        void onRequestHideSystemUI();
    }

    private static final class DetectedStream {
        final String url;
        final Map<String, String> headers;

        DetectedStream(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }

        String toHeadersJson() {
            JSONObject obj = new JSONObject();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    try {
                        if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                            obj.put(e.getKey(), e.getValue());
                        }
                    } catch (Throwable ignored) {}
                }
            }
            return obj.toString();
        }
    }

    private final AdBlockFilter adBlockFilter;
    private final PortalListener listener;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private FrameLayout webContainer;
    private WebView portalWebView;
    private FrameLayout fullscreenContainer;
    private View customFullscreenView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private LinearLayout toolbar;
    private ProgressBar loadingBar;
    private TextView titleView;
    private TextView btnBack;
    private TextView btnHome;
    private TextView btnReload;
    private TextView btnMode;
    private TextView btnFullscreen;
    private TextView btnExoPlayer;
    private TextView btnClose;
    private final List<TextView> toolbarButtons = new ArrayList<>();

    private TextView streamBadgePill;
    private CursorOverlayView cursorView;

    private boolean isOpen = false;
    private boolean cursorMode = true;
    private boolean toolbarVisible = false;
    private boolean forcedVideoFullscreen = false;
    private boolean adblockEnabled = true;
    private int toolbarFocusIndex = 0;

    private float cursorX = 320f;
    private float cursorY = 200f;

    private String portalTitle = "Más Contenido";
    private String homeUrl = "";
    private volatile String currentPageUrl = "";
    private volatile String currentPageHost = "";
    private volatile String activeUserAgent = "";
    private volatile DetectedStream detectedStream = null;
    private String lastAnnouncedStreamUrl = "";

    private final Runnable autoHideToolbarRunnable = () -> {
        if (isOpen && toolbarVisible) {
            setToolbarVisible(false);
        }
    };

    private final Runnable hideStreamPillRunnable = () -> {
        if (streamBadgePill != null) {
            streamBadgePill.setVisibility(View.GONE);
        }
    };

    public PortalBrowserOverlay(Context context, AdBlockFilter adBlockFilter, PortalListener listener) {
        super(context);
        this.adBlockFilter = adBlockFilter;
        this.listener = listener;

        setBackgroundColor(Color.parseColor("#050814"));
        setVisibility(View.GONE);
        setClickable(true);
        setFocusable(true);

        buildUi(context);
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        );
    }

    private GradientDrawable makePillBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(2), strokeColor);
        return gd;
    }

    private TextView createToolbarButton(Context context, String text, Runnable action) {
        TextView btn = new TextView(context);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setPadding(dp(10), dp(6), dp(10), dp(6));
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setBackground(makePillBg(Color.parseColor("#1e293b"), Color.parseColor("#475569"), 8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(0, 0, dp(6), 0);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(v -> action.run());
        toolbarButtons.add(btn);
        return btn;
    }

    private void buildUi(Context context) {
        // 1. Contenedor del WebView dedicado
        webContainer = new FrameLayout(context);
        webContainer.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        addView(webContainer);

        // 2. Barra de carga superior fina
        loadingBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        loadingBar.setMax(100);
        loadingBar.setVisibility(View.GONE);
        LayoutParams barLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.TOP);
        loadingBar.setLayoutParams(barLp);
        addView(loadingBar);

        // 3. Barra superior minimalista ocultable
        toolbar = new LinearLayout(context);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(Color.parseColor("#F00F172A"));
        toolbar.setPadding(dp(16), dp(10), dp(16), dp(10));
        toolbar.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ));

        btnBack = createToolbarButton(context, "⬅ Atrás", () -> {
            if (portalWebView != null && portalWebView.canGoBack()) {
                portalWebView.goBack();
            } else {
                showToast("Ya estás en la página inicial");
            }
            resetToolbarAutoHide();
        });
        btnHome = createToolbarButton(context, "🏠 Inicio", () -> {
            if (portalWebView != null && homeUrl != null && !homeUrl.isEmpty()) {
                clearDetectedStream();
                portalWebView.loadUrl(homeUrl);
            }
            setToolbarVisible(false);
        });
        btnReload = createToolbarButton(context, "🔄 Recargar", () -> {
            if (portalWebView != null) {
                clearDetectedStream();
                portalWebView.reload();
            }
            setToolbarVisible(false);
        });
        btnMode = createToolbarButton(context, "🖱️ Cursor", () -> {
            cursorMode = !cursorMode;
            btnMode.setText(cursorMode ? "🖱️ Cursor" : "↕️ Scroll");
            showToast(cursorMode ? "Modo Cursor D-Pad" : "Modo Scroll D-Pad");
            setToolbarVisible(false);
        });
        btnFullscreen = createToolbarButton(context, "⛶ Full", () -> {
            toggleForcedVideoFullscreen();
            setToolbarVisible(false);
        });
        btnExoPlayer = createToolbarButton(context, "▶ ExoPlayer", this::transferDetectedStreamToExoPlayer);
        btnClose = createToolbarButton(context, "✕ Salir", this::closePortal);

        toolbar.addView(btnBack);
        toolbar.addView(btnHome);
        toolbar.addView(btnReload);
        toolbar.addView(btnMode);
        toolbar.addView(btnFullscreen);
        toolbar.addView(btnExoPlayer);
        toolbar.addView(btnClose);

        titleView = new TextView(context);
        titleView.setTextColor(Color.parseColor("#94a3b8"));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(10), 0, 0, 0);
        titleView.setLayoutParams(titleLp);
        toolbar.addView(titleView);

        toolbar.setVisibility(View.GONE);
        addView(toolbar);

        // 4. Indicador flotante cuando se detecta un stream .m3u8 / .mpd
        streamBadgePill = new TextView(context);
        streamBadgePill.setText("🎬 Stream detectado · MENU → ▶ Ver en ExoPlayer");
        streamBadgePill.setTextColor(Color.WHITE);
        streamBadgePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        streamBadgePill.setPadding(dp(16), dp(9), dp(16), dp(9));
        streamBadgePill.setBackground(makePillBg(Color.parseColor("#E6065F46"), Color.parseColor("#34D399"), 20));
        LayoutParams pillLp = new LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        pillLp.bottomMargin = dp(24);
        streamBadgePill.setLayoutParams(pillLp);
        streamBadgePill.setVisibility(View.GONE);
        streamBadgePill.setOnClickListener(v -> transferDetectedStreamToExoPlayer());
        addView(streamBadgePill);

        // 5. Contenedor para pantalla completa HTML5 real (WebChromeClient.onShowCustomView)
        fullscreenContainer = new FrameLayout(context);
        fullscreenContainer.setBackgroundColor(Color.BLACK);
        fullscreenContainer.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        fullscreenContainer.setVisibility(View.GONE);
        addView(fullscreenContainer);

        // 6. Capa de cursor virtual dibujado encima de todo
        cursorView = new CursorOverlayView(context);
        cursorView.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        addView(cursorView);
    }

    public boolean isOpen() {
        return isOpen;
    }

    @SuppressLint("SetJavaScriptEnabled")
    public void openPortal(String url, String title, String optionsJson) {
        if (url == null || url.trim().isEmpty()) return;
        String cleanUrl = url.trim();
        if (adBlockFilter.isBlockedScheme(cleanUrl)) {
            showToast("URL de portal no permitida");
            return;
        }

        destroyPortalWebView();

        portalTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "Más Contenido";
        homeUrl = cleanUrl;
        currentPageUrl = cleanUrl;
        try {
            Uri parsed = Uri.parse(cleanUrl);
            currentPageHost = parsed.getHost() != null ? parsed.getHost().toLowerCase(Locale.ROOT) : "";
        } catch (Throwable t) {
            currentPageHost = "";
        }

        String customUa = "";
        String customReferer = "";
        adblockEnabled = true;

        if (optionsJson != null && !optionsJson.trim().isEmpty()) {
            try {
                JSONObject opts = new JSONObject(optionsJson);
                customUa = opts.optString("userAgent", "").trim();
                customReferer = opts.optString("referer", "").trim();
                adblockEnabled = opts.optBoolean("adblock", true);
                JSONArray extraDomains = opts.optJSONArray("adblockDomains");
                if (extraDomains != null) {
                    adBlockFilter.setDomainsFromJson(extraDomains.toString());
                }
            } catch (Throwable ignored) {}
        }

        portalWebView = new WebView(getContext());
        portalWebView.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        portalWebView.setBackgroundColor(Color.parseColor("#080c14"));

        WebSettings settings = portalWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        if (!customUa.isEmpty()) {
            settings.setUserAgentString(customUa);
            activeUserAgent = customUa;
        } else {
            String defaultUa = settings.getUserAgentString();
            if (defaultUa != null) {
                String cleanUa = defaultUa.replace("; wv)", ")").replace(" wv ", " ");
                settings.setUserAgentString(cleanUa);
                activeUserAgent = cleanUa;
            }
        }

        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(portalWebView, true);
        } catch (Throwable ignored) {}

        portalWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                Log.d(TAG, "Popup bloqueado en navegador de portales");
                return false;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (loadingBar != null) {
                    if (newProgress >= 100) {
                        loadingBar.setVisibility(View.GONE);
                    } else {
                        loadingBar.setVisibility(View.VISIBLE);
                        loadingBar.setProgress(newProgress);
                    }
                }
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customFullscreenView != null) {
                    if (callback != null) callback.onCustomViewHidden();
                    return;
                }
                customFullscreenView = view;
                customViewCallback = callback;
                fullscreenContainer.removeAllViews();
                fullscreenContainer.addView(view, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ));
                fullscreenContainer.setVisibility(View.VISIBLE);
                setToolbarVisible(false);
                updateCursorVisibility();
                if (listener != null) listener.onRequestHideSystemUI();
            }

            @Override
            public void onHideCustomView() {
                exitCustomFullscreen();
            }
        });

        portalWebView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                String reqUrl = request.getUrl().toString();
                if (adblockEnabled && adBlockFilter.isBlockedUrl(reqUrl)) {
                    return AdBlockFilter.emptyResponse();
                }

                // Sniffer pasivo de streams HLS (.m3u8) y DASH (.mpd) incluso desde iframes
                if (isDetectableStreamUrl(reqUrl)) {
                    captureDetectedStream(reqUrl, request.getRequestHeaders());
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return false;
                String targetUrl = request.getUrl().toString();
                if (adBlockFilter.isBlockedScheme(targetUrl)) {
                    return true;
                }
                if (adblockEnabled && adBlockFilter.isBlockedUrl(targetUrl)) {
                    return true;
                }
                if (request.isForMainFrame()) {
                    if (adblockEnabled && adBlockFilter.isBlockedMainFrameRedirect(targetUrl, currentPageHost, request.hasGesture())) {
                        Log.w(TAG, "Redirección publicitaria bloqueada: " + targetUrl);
                        return true;
                    }
                    currentPageUrl = targetUrl;
                    try {
                        Uri parsed = Uri.parse(targetUrl);
                        if (parsed.getHost() != null) {
                            currentPageHost = parsed.getHost().toLowerCase(Locale.ROOT);
                        }
                    } catch (Throwable ignored) {}
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String loadedUrl) {
                super.onPageFinished(view, loadedUrl);
                if (loadedUrl != null && !loadedUrl.equals("about:blank")) {
                    currentPageUrl = loadedUrl;
                }
                if (titleView != null) {
                    String webTitle = view.getTitle();
                    titleView.setText((webTitle != null && !webTitle.trim().isEmpty()) ? webTitle : portalTitle);
                }
            }
        });

        webContainer.removeAllViews();
        webContainer.addView(portalWebView);

        isOpen = true;
        cursorMode = true;
        forcedVideoFullscreen = false;
        toolbarFocusIndex = 0;
        clearDetectedStream();
        btnMode.setText("🖱️ Cursor");
        titleView.setText(portalTitle);

        setVisibility(View.VISIBLE);
        bringToFront();
        requestFocus();

        post(() -> {
            cursorX = Math.max(dp(40), getWidth() / 2f);
            cursorY = Math.max(dp(40), getHeight() / 2f);
            setToolbarVisible(false);
            updateCursorVisibility();
            if (cursorView != null) cursorView.invalidate();
        });

        if (!customReferer.isEmpty()) {
            Map<String, String> extraHeaders = new HashMap<>();
            extraHeaders.put("Referer", customReferer);
            portalWebView.loadUrl(cleanUrl, extraHeaders);
        } else {
            portalWebView.loadUrl(cleanUrl);
        }

        showToast("Cursor D-Pad · OK clic · 0-9 escribir · CH± scroll · MENÚ barra");
        if (listener != null) listener.onRequestHideSystemUI();
    }

    private boolean isDetectableStreamUrl(String rawUrl) {
        if (rawUrl == null) return false;
        String lower = rawUrl.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        try {
            Uri uri = Uri.parse(lower);
            String path = uri.getPath();
            if (path == null) return false;
            if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".key") || path.endsWith(".vtt")) {
                return false;
            }
            return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".mp4");
        } catch (Throwable ignored) {
            return lower.contains(".m3u8") || lower.contains(".mpd") || lower.contains(".mp4");
        }
    }

    private void captureDetectedStream(String streamUrl, Map<String, String> requestHeaders) {
        Map<String, String> captured = new HashMap<>();
        if (requestHeaders != null) {
            for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || v.trim().isEmpty()) continue;
                if ("referer".equalsIgnoreCase(k)
                        || "origin".equalsIgnoreCase(k)
                        || "user-agent".equalsIgnoreCase(k)
                        || "cookie".equalsIgnoreCase(k)) {
                    captured.put(k, v.trim());
                }
            }
        }
        if (!hasHeaderIgnoreCase(captured, "referer") && currentPageUrl != null && !currentPageUrl.isEmpty()) {
            captured.put("Referer", currentPageUrl);
        }
        if (!hasHeaderIgnoreCase(captured, "user-agent") && activeUserAgent != null && !activeUserAgent.isEmpty()) {
            captured.put("User-Agent", activeUserAgent);
        }
        if (!hasHeaderIgnoreCase(captured, "cookie")) {
            try {
                String cookie = CookieManager.getInstance().getCookie(streamUrl);
                if (cookie != null && !cookie.trim().isEmpty()) {
                    captured.put("Cookie", cookie.trim());
                }
            } catch (Throwable ignored) {}
        }

        detectedStream = new DetectedStream(streamUrl, captured);

        uiHandler.post(() -> {
            if (!isOpen) return;
            updateToolbarStyles();
            if (!streamUrl.equals(lastAnnouncedStreamUrl)) {
                lastAnnouncedStreamUrl = streamUrl;
                if (streamBadgePill != null) {
                    streamBadgePill.setVisibility(View.VISIBLE);
                    uiHandler.removeCallbacks(hideStreamPillRunnable);
                    uiHandler.postDelayed(hideStreamPillRunnable, 7000);
                }
            }
        });
    }

    private boolean hasHeaderIgnoreCase(Map<String, String> map, String keyLower) {
        for (String k : map.keySet()) {
            if (k != null && k.equalsIgnoreCase(keyLower)) return true;
        }
        return false;
    }

    private void clearDetectedStream() {
        detectedStream = null;
        lastAnnouncedStreamUrl = "";
        if (streamBadgePill != null) streamBadgePill.setVisibility(View.GONE);
        updateToolbarStyles();
    }

    private void transferDetectedStreamToExoPlayer() {
        DetectedStream stream = detectedStream;
        if (stream == null) {
            showToast("Todavía no se detectó ningún stream .m3u8 o .mpd");
            return;
        }
        String title = portalTitle;
        String url = stream.url;
        String headersJson = stream.toHeadersJson();
        closePortalInternal(false);
        if (listener != null) {
            listener.onTransferToExoPlayer(title, url, headersJson);
        }
    }

    private void toggleForcedVideoFullscreen() {
        if (portalWebView == null) return;
        if (!forcedVideoFullscreen) {
            String js = "(function(){"
                + "var style=document.getElementById('andytv-fs-style');"
                + "if(!style){style=document.createElement('style');style.id='andytv-fs-style';"
                + "style.textContent='.andytv-forced-fs{position:fixed!important;inset:0!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;border:0!important;margin:0!important;padding:0!important;}';"
                + "document.head&&document.head.appendChild(style);}"
                + "var best=null,bestArea=0;"
                + "var vids=document.querySelectorAll('video,iframe');"
                + "for(var i=0;i<vids.length;i++){var r=vids[i].getBoundingClientRect();var a=r.width*r.height;if(a>bestArea){bestArea=a;best=vids[i];}}"
                + "if(best){best.classList.add('andytv-forced-fs');if(best.tagName==='VIDEO'&&best.play){best.play().catch(function(){});}return true;}"
                + "return false;"
                + "})();";
            portalWebView.evaluateJavascript(js, val -> {
                if ("true".equalsIgnoreCase(val)) {
                    forcedVideoFullscreen = true;
                    updateCursorVisibility();
                    if (listener != null) listener.onRequestHideSystemUI();
                } else {
                    showToast("No se encontró un reproductor para ampliar");
                }
            });
        } else {
            exitForcedVideoFullscreen();
        }
    }

    private void exitForcedVideoFullscreen() {
        forcedVideoFullscreen = false;
        if (portalWebView != null) {
            portalWebView.evaluateJavascript(
                "(function(){var els=document.querySelectorAll('.andytv-forced-fs');for(var i=0;i<els.length;i++){els[i].classList.remove('andytv-forced-fs');}})();",
                null
            );
        }
        updateCursorVisibility();
    }

    private void exitCustomFullscreen() {
        if (customFullscreenView != null) {
            fullscreenContainer.removeAllViews();
            fullscreenContainer.setVisibility(View.GONE);
            customFullscreenView = null;
        }
        if (customViewCallback != null) {
            try { customViewCallback.onCustomViewHidden(); } catch (Throwable ignored) {}
            customViewCallback = null;
        }
        updateCursorVisibility();
        if (listener != null) listener.onRequestHideSystemUI();
    }

    public void closePortal() {
        closePortalInternal(true);
    }

    private void closePortalInternal(boolean notifyClosed) {
        if (!isOpen) return;
        uiHandler.removeCallbacks(autoHideToolbarRunnable);
        uiHandler.removeCallbacks(hideStreamPillRunnable);
        exitCustomFullscreen();
        forcedVideoFullscreen = false;
        isOpen = false;
        toolbarVisible = false;
        clearDetectedStream();
        destroyPortalWebView();
        setVisibility(View.GONE);
        if (notifyClosed && listener != null) {
            listener.onPortalClosed();
        }
    }

    private void destroyPortalWebView() {
        if (portalWebView != null) {
            try {
                portalWebView.stopLoading();
                portalWebView.loadUrl("about:blank");
                portalWebView.onPause();
                webContainer.removeAllViews();
                portalWebView.destroy();
            } catch (Throwable ignored) {}
            portalWebView = null;
        }
    }

    private void setToolbarVisible(boolean visible) {
        toolbarVisible = visible;
        toolbar.setVisibility(visible ? View.VISIBLE : View.GONE);
        uiHandler.removeCallbacks(autoHideToolbarRunnable);
        if (visible) {
            if (detectedStream != null) {
                // Si hay un stream detectado, enfocar rápido el botón ExoPlayer si no estaba navegando
                int exoIdx = toolbarButtons.indexOf(btnExoPlayer);
                if (exoIdx >= 0 && toolbarFocusIndex == 0) {
                    toolbarFocusIndex = exoIdx;
                }
            }
            updateToolbarStyles();
            resetToolbarAutoHide();
        }
        updateCursorVisibility();
    }

    private void resetToolbarAutoHide() {
        uiHandler.removeCallbacks(autoHideToolbarRunnable);
        uiHandler.postDelayed(autoHideToolbarRunnable, 9000);
    }

    private void updateToolbarStyles() {
        for (int i = 0; i < toolbarButtons.size(); i++) {
            TextView btn = toolbarButtons.get(i);
            boolean focused = toolbarVisible && (i == toolbarFocusIndex);
            boolean isExoReady = (btn == btnExoPlayer && detectedStream != null);

            if (focused) {
                btn.setBackground(makePillBg(Color.parseColor("#FACC15"), Color.WHITE, 8));
                btn.setTextColor(Color.BLACK);
            } else if (isExoReady) {
                btn.setBackground(makePillBg(Color.parseColor("#10B981"), Color.parseColor("#6EE7B7"), 8));
                btn.setTextColor(Color.parseColor("#022C22"));
            } else if (btn == btnExoPlayer) {
                btn.setBackground(makePillBg(Color.parseColor("#0F172A"), Color.parseColor("#334155"), 8));
                btn.setTextColor(Color.parseColor("#64748B"));
            } else {
                btn.setBackground(makePillBg(Color.parseColor("#1E293B"), Color.parseColor("#475569"), 8));
                btn.setTextColor(Color.WHITE);
            }
        }
    }

    private void updateCursorVisibility() {
        if (cursorView == null) return;
        boolean show = isOpen && cursorMode && !toolbarVisible && customFullscreenView == null && !forcedVideoFullscreen;
        cursorView.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /**
     * Enruta todas las teclas del control remoto mientras el portal está abierto.
     * Devuelve siempre true para evitar cualquier zapping accidental con los canales normales.
     */
    public boolean handleKeyEvent(KeyEvent event) {
        if (!isOpen || event == null) return false;
        int keyCode = event.getKeyCode();

        // Permitir teclas de volumen del TV sin interferir
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return false;
        }

        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }

        // CH+ / CH- funcionan como scroll de página (NUNCA generan zapping de canales)
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            scrollPortal(0, -dp(240));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            scrollPortal(0, dp(240));
            return true;
        }

        // Teclas numéricas 0-9: escribir en el campo activo del portal (NUNCA disparan zapping en el fondo)
        int digit = -1;
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            digit = keyCode - KeyEvent.KEYCODE_0;
        } else if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            digit = keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        if (digit >= 0) {
            if (!toolbarVisible) {
                injectDigitToFocusedInput(String.valueOf(digit));
            }
            return true;
        }

        // Tecla Borrar (DEL) para corregir dígitos o búsquedas en el portal
        if (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL) {
            if (!toolbarVisible) {
                injectBackspaceToFocusedInput();
            }
            return true;
        }

        // MENU / INFO abre u oculta la barra superior
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO) {
            setToolbarVisible(!toolbarVisible);
            return true;
        }

        // BACK inteligente
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            handleBackKey();
            return true;
        }

        // Si la barra superior está visible, el D-Pad navega los botones de la barra
        if (toolbarVisible) {
            resetToolbarAutoHide();
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                toolbarFocusIndex = (toolbarFocusIndex + 1) % toolbarButtons.size();
                updateToolbarStyles();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                toolbarFocusIndex = (toolbarFocusIndex - 1 + toolbarButtons.size()) % toolbarButtons.size();
                updateToolbarStyles();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                setToolbarVisible(false);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (toolbarFocusIndex >= 0 && toolbarFocusIndex < toolbarButtons.size()) {
                    toolbarButtons.get(toolbarFocusIndex).performClick();
                }
                return true;
            }
            return true;
        }

        // En pantalla completa de video, OK/MENU puede mostrar barra y BACK sale de fullscreen
        if (customFullscreenView != null || forcedVideoFullscreen) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                setToolbarVisible(true);
            }
            return true;
        }

        // Modo Cursor Virtual D-Pad
        if (cursorMode) {
            int repeat = event.getRepeatCount();
            float step = dp(repeat > 8 ? 36 : (repeat > 3 ? 24 : 16));
            int w = Math.max(1, getWidth());
            int h = Math.max(1, getHeight());
            int edgeMargin = dp(48);

            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (cursorY <= dp(18) && (portalWebView == null || portalWebView.getScrollY() <= 4)) {
                    setToolbarVisible(true);
                    return true;
                }
                cursorY = Math.max(dp(12), cursorY - step);
                if (cursorY < edgeMargin) scrollPortal(0, -dp(110));
                cursorView.invalidate();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                cursorY = Math.min(h - dp(12), cursorY + step);
                if (cursorY > h - edgeMargin) scrollPortal(0, dp(110));
                cursorView.invalidate();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                cursorX = Math.max(dp(12), cursorX - step);
                cursorView.invalidate();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                cursorX = Math.min(w - dp(12), cursorX + step);
                cursorView.invalidate();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                dispatchSyntheticTap(cursorX, cursorY);
                return true;
            }
        } else {
            // Modo Scroll directo con D-Pad
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                scrollPortal(0, dp(180));
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (portalWebView != null && portalWebView.getScrollY() <= 4) {
                    setToolbarVisible(true);
                } else {
                    scrollPortal(0, -dp(180));
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                scrollPortal(-dp(120), 0);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                scrollPortal(dp(120), 0);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                setToolbarVisible(true);
                return true;
            }
        }

        return true;
    }

    public void handleBackKey() {
        if (!isOpen) return;
        if (customFullscreenView != null) {
            exitCustomFullscreen();
            return;
        }
        if (forcedVideoFullscreen) {
            exitForcedVideoFullscreen();
            return;
        }
        if (toolbarVisible) {
            setToolbarVisible(false);
            return;
        }
        if (portalWebView != null && portalWebView.canGoBack()) {
            portalWebView.goBack();
            return;
        }
        closePortal();
    }

    private void scrollPortal(int dx, int dy) {
        if (portalWebView == null) return;
        int targetX = Math.max(0, portalWebView.getScrollX() + dx);
        int targetY = Math.max(0, portalWebView.getScrollY() + dy);
        portalWebView.scrollTo(targetX, targetY);
    }

    private void injectDigitToFocusedInput(String digit) {
        if (portalWebView == null || digit == null || digit.length() != 1) return;
        String js = "(function(d){"
            + "var el=document.activeElement;"
            + "var isEditable=function(n){return n&&(n.tagName==='TEXTAREA'||(n.tagName==='INPUT'&&!/^(hidden|checkbox|radio|submit|button|file|image)$/i.test(n.type||'text')));};"
            + "if(!isEditable(el)){"
            + "  var cands=document.querySelectorAll('input[inputmode=\"numeric\"],input[name*=\"captcha\" i],input[id*=\"captcha\" i],input[type=\"search\"],input[type=\"text\"],input[type=\"number\"],textarea');"
            + "  for(var i=0;i<cands.length;i++){var r=cands[i].getBoundingClientRect();if(r.width>10&&r.height>10&&!cands[i].disabled&&!cands[i].readOnly){el=cands[i];break;}}"
            + "}"
            + "if(!isEditable(el))return false;"
            + "el.focus();"
            + "var max=el.maxLength>0?el.maxLength:200;"
            + "var val=String(el.value||'');"
            + "if(val.length>=max)return true;"
            + "el.value=val+d;"
            + "el.dispatchEvent(new Event('input',{bubbles:true}));"
            + "el.dispatchEvent(new Event('change',{bubbles:true}));"
            + "return true;"
            + "})(" + JSONObject.quote(digit) + ");";
        portalWebView.evaluateJavascript(js, null);
    }

    private void injectBackspaceToFocusedInput() {
        if (portalWebView == null) return;
        String js = "(function(){"
            + "var el=document.activeElement;"
            + "var isEditable=function(n){return n&&(n.tagName==='TEXTAREA'||(n.tagName==='INPUT'&&!/^(hidden|checkbox|radio|submit|button|file|image)$/i.test(n.type||'text')));};"
            + "if(!isEditable(el))return false;"
            + "var val=String(el.value||'');"
            + "if(!val.length)return true;"
            + "el.value=val.slice(0,-1);"
            + "el.dispatchEvent(new Event('input',{bubbles:true}));"
            + "el.dispatchEvent(new Event('change',{bubbles:true}));"
            + "return true;"
            + "})();";
        portalWebView.evaluateJavascript(js, null);
    }

    private void dispatchSyntheticTap(float x, float y) {
        if (portalWebView == null) return;
        portalWebView.requestFocus();
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(downTime, downTime + 45, MotionEvent.ACTION_UP, x, y, 0);
        portalWebView.dispatchTouchEvent(down);
        portalWebView.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
        if (cursorView != null) {
            cursorView.triggerClickPulse();
        }
    }

    public void onHostResume() {
        if (portalWebView != null) portalWebView.onResume();
    }

    public void onHostPause() {
        if (portalWebView != null) portalWebView.onPause();
    }

    public void onHostDestroy() {
        closePortalInternal(false);
    }

    private void showToast(String msg) {
        Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show();
    }

    private final class CursorOverlayView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulsePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean clicking = false;

        CursorOverlayView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            fillPaint.setColor(Color.parseColor("#88FACC15"));
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setColor(Color.parseColor("#FACC15"));
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(dp(3));
            pulsePaint.setColor(Color.WHITE);
            pulsePaint.setStyle(Paint.Style.STROKE);
            pulsePaint.setStrokeWidth(dp(2));
        }

        void triggerClickPulse() {
            clicking = true;
            invalidate();
            postDelayed(() -> {
                clicking = false;
                invalidate();
            }, 140);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float radius = dp(clicking ? 14 : 11);
            canvas.drawCircle(cursorX, cursorY, radius, fillPaint);
            canvas.drawCircle(cursorX, cursorY, radius, strokePaint);
            if (clicking) {
                canvas.drawCircle(cursorX, cursorY, dp(19), pulsePaint);
            }
        }
    }
}
