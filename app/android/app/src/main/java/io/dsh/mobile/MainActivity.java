package io.dsh.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.widget.Toast;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import java.lang.reflect.Method;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import com.getcapacitor.WebViewListener;

public class MainActivity extends BridgeActivity {

    private static final String CHANNEL_ID = "dsh_events";
    private static final int STATUS_NOTIF_ID = 100;
    private static final long POLL_MS = 2000;
    // consecutive identical turnStatus reads (2s apart) → treat as finished
    private static final int FREEZE_LIMIT = 4;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long lastErrorToastAt = 0L;
    private String lastStatusText = "";
    private boolean wasActive = false;   // saw a turnStatus while running
    private String lastActiveText = "";  // latest non-empty turnStatus text
    private int freezeStreak = 0;        // consecutive identical reads → run ended

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SecureStorePlugin.class);
        registerPlugin(QrScannerPlugin.class);
        registerPlugin(AuthBridgePlugin.class);
        super.onCreate(savedInstanceState);

        disableWebViewOverscroll();
        installConnectionMonitor();
        keepNavigationsInApp();
        padBelowStatusBarOnLegacyAndroid();
    }

    /**
     * Upstream flaw fix: Capacitor's default BridgeWebViewClient hands every
     * user/JS-initiated navigation to a host outside server.allowNavigation to
     * the external browser (Bridge.launchIntent -> ACTION_VIEW). Paired remote
     * hosts are dynamic and never in that static list, so the first in-page
     * navigation/redirect on the remote DSH harness page escapes to Chrome.
     * Keep all http/https navigations inside this WebView. Security is
     * unchanged: the plugin bridge stays origin-gated to the local shell
     * (addWebMessageListener + allowedOriginRules), so remote pages still
     * cannot reach SecureStore/AuthBridge/QrScanner. Non-http schemes
     * (tel:, mailto:, intent:...) keep Capacitor's original external handling.
     */
    private void keepNavigationsInApp() {
        try {
            getBridge().getWebView().setWebViewClient(new BridgeWebViewClient(getBridge()) {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    String scheme = request.getUrl().getScheme();
                    if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                        return false; // load in-app
                    }
                    return super.shouldOverrideUrlLoading(view, request);
                }
            });
        } catch (Exception ignored) {
        }
    }

    /**
     * Capacitor's SystemBars plugin only pads the WebView below the status bar
     * when SDK_INT >= VANILLA_ICE_CREAM (API 35) — see SystemBars.java line 226.
     * On older Android (and on OPPO/ColorOS, where the page still renders under
     * the floating clock), the WebView parent gets NO top padding, so the top-left
     * conversation-list toggle sits under the status bar and the system layer
     * swallows the tap — the "clock is in the way" symptom.
     *
     * This adds the status-bar height as top padding ONLY when:
     *   - SDK_INT < 35, so we never fight SystemBars' own insets listener (which
     *     would re-apply its own padding on every layout pass on newer Android), and
     *   - the parent's top padding is still 0, so we never double-pad if something
     *     else already handled it.
     * Dependency-free (getSystemStatusBar, present on every version) and no
     * manifest/shortcut change, so it cannot repeat the v2 regression.
     */
    private void padBelowStatusBarOnLegacyAndroid() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    View parent = (View) getBridge().getWebView().getParent();
                    if (parent == null || parent.getPaddingTop() > 0) {
                        return; // already padded by something else
                    }
                    int top = 0;
                    try {
                        // getSystemStatusBar() is gone from the SDK 36 compile
                        // surface but still exists at runtime on the older Android
                        // where this branch runs, so resolve it reflectively.
                        Object res = getResources();
                        Method m = res.getClass().getMethod("getSystemStatusBar");
                        Object sb = m.invoke(res);
                        if (sb != null) {
                            Rect b = ((Drawable) sb).getBounds();
                            top = b.height();
                        }
                    } catch (Exception ignored) {
                    }
                    if (top > 0) {
                        parent.setPadding(0, top, 0, parent.getPaddingBottom());
                    }
                } catch (Exception ignored) {
                }
            }
        }, 800);
    }

    /**
     * Disable the WebView-level overscroll "stretch" effect. With Android 15
     * enforcing edge-to-edge (targetSdk 36), the status bar floats ABOVE the
     * WebView content. On OPPO/ColorOS especially, scrolling past the top of
     * the message list yanks the whole page view (including position:fixed
     * headers — conversation list / background tasks) up into the status-bar
     * region, where the system layer swallows taps. Killing overscroll removes
     * that page-level translation at the source.
     */
    private void disableWebViewOverscroll() {
        try {
            getBridge().getWebView().post(() -> {
                try {
                    android.webkit.WebView wv = getBridge().getWebView();
                    wv.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
                    // Belt-and-braces: also stop nested/fling scroll chaining.
                    wv.setNestedScrollingEnabled(false);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    /**
     * Native status poller: while a remote harness is open (full-page
     * navigation), periodically inject a snippet into the DSH page to read its
     * OWN rendered turn-status text (.Md3f7G_turnStatus, e.g. "Deep diving...
     * 1分45秒" shown above the composer). Surfacing that exact string as a
     * persistent notification keeps the phone in sync with the harness UI —
     * no clock/state guessing on our side.
     */
    private final Runnable statusPoller = new Runnable() {
        @Override
        public void run() {
            try {
                if (AuthBridgePlugin.isRemote()) {
                    WebView wv = getBridge().getWebView();
                    wv.post(() -> wv.evaluateJavascript(
                            "(function(){" +
                            // Guard: stop overscroll chaining ONLY on elements
                            // that actually scroll (the DSH message list lives in
                            // a hash-named container like wSkVaW_scrollBody).
                            // Overscrolling past its end translates the whole
                            // page view and drags fixed headers under the
                            // floating status bar (OPPO edge-to-edge). We mark
                            // the real scrollers with data-dsh-osc and apply
                            // overscroll-behavior:contain to just those — never
                            // a wildcard rule and never repeated style-node
                            // churn (re-inserting <style> every 2s forces full
                            // style recalc and janks scrolling). React rebuilds
                            // nodes, so an idempotent fan-out + a throttled
                            // rescan on scroll keeps marking fresh elements.
                            "if(!window.__dshOscReady){" +
                            "window.__dshOscReady=1;" +
                            "var old=document.getElementById('dsh-osc-guard');if(old&&!old.getAttribute('data-dsh-v2'))old.remove();" +
                            "var css=document.createElement('style');css.id='dsh-osc-guard';css.setAttribute('data-dsh-v2','1');" +
                            "css.textContent='[data-dsh-osc]{overscroll-behavior:contain!important;}';" +
                            "(document.head||document.documentElement).appendChild(css);" +
                            "var mark=function(){var n=0;document.querySelectorAll('*').forEach(function(el){" +
                            "if(el.scrollHeight>el.clientHeight+4&&!el.hasAttribute('data-dsh-osc')){el.setAttribute('data-dsh-osc','1');n++;}});return n;};" +
                            "window.__dshOscMark=mark;" +
                            "var throttle=null;document.addEventListener('scroll',function(){" +
                            "if(throttle)return;throttle=setTimeout(function(){throttle=null;mark();},600);" +
                            "},{passive:true,capture:true});" +
                            "mark();" +
                            "}" +
                            "var e=document.querySelector('[class*=\"turnStatus\"]:not([class*=\"Clock\"])');" +
                            "var s=e?e.textContent.trim():'';" +
                            "return JSON.stringify({s:s});})()",
                            value -> {
                                android.util.Log.d("dsh-status", "poller callback: " + value);
                                if (value != null && !"null".equals(value) && !value.isEmpty()) {
                                    try {
                                        String json = value;
                                        if (json.startsWith("\"") && json.endsWith("\"")) {
                                            json = json.substring(1, json.length() - 1);
                                            json = json.replace("\\\"", "\"").replace("\\\\", "\\");
                                        }
                                        org.json.JSONObject o = new org.json.JSONObject(json);
                                        String statusText = o.optString("s", "");
                                        android.util.Log.d("dsh-status", "poller read: '" + statusText + "'");

                                        if (!statusText.isEmpty()) {
                                            if (statusText.equals(lastStatusText)) {
                                                // Same text again → DSH stopped ticking
                                                // (finished/paused). Transition to done
                                                // after a short stable window.
                                                freezeStreak++;
                                                if (wasActive && freezeStreak >= FREEZE_LIMIT) {
                                                    wasActive = false;
                                                    showStatus("DSH 已完成", "本次用时 " + elapsedFrom(lastActiveText));
                                                }
                                            } else {
                                                // text still advancing → actively working.
                                                wasActive = true;
                                                freezeStreak = 0;
                                                lastActiveText = statusText;
                                                showStatus("DSH 进行中", statusText);
                                            }
                                            lastStatusText = statusText;
                                        } else if (wasActive) {
                                            // turnStatus element gone → the run finished.
                                            wasActive = false;
                                            freezeStreak = 0;
                                            lastStatusText = "";
                                            showStatus("DSH 已完成", "本次用时 " + elapsedFrom(lastActiveText));
                                        }
                                    } catch (Exception ex) {
                                        android.util.Log.w("dsh-status", "poller parse failed: " + ex + " raw=" + value);
                                    }
                                }
                            }));
                }
            } catch (Exception ignored) {
            } finally {
                mainHandler.postDelayed(this, POLL_MS);
            }
        }
    };

    private void showStatus(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "DSH 状态", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Agent 任务状态与审批/提问通知");
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_popup_sync)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setColor(0xFF4176E6)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
            nm.notify(STATUS_NOTIF_ID, n);
        } catch (Exception ignored) {
        }
    }

    /**
     * Extract the elapsed-time portion from the DSH native turnStatus text,
     * e.g. "Deep diving...1分45秒" → "1分45秒". Falls back to the whole text.
     */
    private String elapsedFrom(String nativeText) {
        if (nativeText == null || nativeText.isEmpty()) return "";
        int idx = nativeText.lastIndexOf("...");
        if (idx >= 0) return nativeText.substring(idx + 3).trim();
        return nativeText;
    }

    /**
     * Native connection monitor: while the WebView shows a remote harness
     * (full-page navigation), network/HTTP failures are surfaced as native
     * toasts so the user always knows the link died, even though the pairing
     * shell's JS isn't running on the remote page. Back still returns to the
     * shell where the user can tap the pairing again to reconnect.
     */
    private void installConnectionMonitor() {
        try {
            getBridge().getWebView().post(() -> {
                try {
                    getBridge().addWebViewListener(new WebViewListener() {
                        @Override
                        public void onReceivedError(WebView webView) {
                            showError("DSH connection lost — check network, then press Back and reconnect");
                        }

                        @Override
                        public void onReceivedHttpError(WebView webView) {
                            showError("DSH request failed (HTTP) — press Back and reconnect");
                        }

                        @Override
                        public boolean onRenderProcessGone(WebView webView, RenderProcessGoneDetail detail) {
                            showError("DSH view crashed — press Back and reopen");
                            return false;
                        }
                    });
                    // Start the status poller once bridge is up.
                    mainHandler.post(statusPoller);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void showError(String message) {
        if (!AuthBridgePlugin.isRemote()) return; // only noisy while remote
        long now = System.currentTimeMillis();
        if (now - lastErrorToastAt < 5000) return; // throttle
        lastErrorToastAt = now;
        mainHandler.post(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    /**
     * Native-app back behaviour: while the WebView is showing a remote
     * harness (full-page navigation via AuthBridgePlugin.open), the back
     * button returns to the pairing-list shell instead of exiting the app.
     * Capacitor 8 handles back in the JS layer for its own pages; for the
     * remote page there is no JS bridge, so we intercept here.
     */
    @Override
    public void onBackPressed() {
        if (AuthBridgePlugin.isRemote()) {
            AuthBridgePlugin.setRemote(false);
            getBridge().getWebView().post(() ->
                    getBridge().getWebView().loadUrl(getBridge().getLocalUrl()));
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(statusPoller);
        super.onDestroy();
    }
}