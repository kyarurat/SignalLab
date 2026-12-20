package top.kyarurat.signallab;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;

/** A self-contained panel. No web server, network access or root shell is needed here. */
public final class PanelActivity extends Activity {
    private static final String PAGE = "file:///android_asset/panel/index.html";
    private static final int SURFACE = 0xfff4f7f7;
    private WebView panel;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setDecorFitsSystemWindows(false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        window.setNavigationBarContrastEnforced(false);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(SURFACE);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        panel = new WebView(this);
        panel.setBackgroundColor(SURFACE);
        panel.setSaveEnabled(false);
        root.addView(panel, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        setContentView(root);
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light, light);
        }
        root.requestApplyInsets();

        WebSettings settings = panel.getSettings();
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setBlockNetworkLoads(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setJavaScriptEnabled(true);
        panel.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }
            // Android loads file:///android_asset/ from the APK before this callback.
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }
        });
        panel.addJavascriptInterface(new Bridge(), "Signal");
        panel.loadUrl(PAGE);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
    }

    private final class Bridge {
        @JavascriptInterface public String request(String body) {
            try {
                if (body == null || body.length() > 16384 || isFinishing() || isDestroyed()) {
                    return PanelProvider.error("请求已失效").toString();
                }
                JSONObject request = new JSONObject(body);
                String op = request.getString("op");
                if ("manager".equals(op)) {
                    if (!launch("org.lsposed.manager")) {
                        return PanelProvider.error("未找到独立管理器，可能是寄生版").toString();
                    }
                    return new JSONObject().put("ok", true).toString();
                }
                switch (op) {
                    case "state": case "apps": case "select": case "apply": case "reset": case "launch":
                    case "mark": case "capture": case "captureCancel": case "activate": case "store": case "delete":
                        break;
                    default:
                        return PanelProvider.error("不支持此操作").toString();
                }
                Bundle reply = getContentResolver().call(PanelProvider.URI, "ui", body, null);
                String json = reply == null ? null : reply.getString("json");
                if (json == null) return PanelProvider.error("未收到模块响应").toString();
                if ("capture".equals(op)) {
                    JSONObject data = new JSONObject(json);
                    String ticket = data.optString("ticket", "");
                    if (!ticket.isEmpty()) {
                        data.remove("ticket");
                        runOnUiThread(() -> {
                            try { startActivity(new Intent(PanelActivity.this, CaptureActivity.class).putExtra("ticket", ticket)); }
                            catch (RuntimeException e) { PanelProvider.finishCapture(ticket,null); }
                        });
                    }
                    return data.toString();
                }
                if ("launch".equals(op)) {
                    JSONObject result = new JSONObject(json);
                    if (!result.optBoolean("ok")) return json;
                    String pkg = result.getString("pkg");
                    if (!pkg.equals(request.getString("pkg")) || !launch(pkg)) {
                        return PanelProvider.error("无法打开该应用，请确认应用已安装且有启动入口").toString();
                    }
                }
                return json;
            } catch (Exception e) {
                return PanelProvider.error("操作失败，请重试或重新打开信号台").toString();
            }
        }
    }

    private boolean launch(String packageName) {
        Intent launcher = getPackageManager().getLaunchIntentForPackage(packageName);
        if (launcher == null) return false;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try { startActivity(launcher); }
            catch (RuntimeException e) {
                Toast.makeText(this, "无法打开，请从应用列表或系统通知启动", Toast.LENGTH_LONG).show();
            }
        });
        return true;
    }

    private void handleBack() {
        if (panel == null) return;
        panel.evaluateJavascript("typeof window.onPanelBack==='function' && window.onPanelBack()", handled -> {
            if (!"true".equals(handled) && !isFinishing() && !isDestroyed()) finish();
        });
    }

    @Override public void onBackPressed() { handleBack(); }
    @Override protected void onPause() {
        if (panel != null) panel.onPause();
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        if (panel != null) {
            panel.onResume();
            panel.postDelayed(() -> {
                if (panel != null) panel.evaluateJavascript("window.panelWake && window.panelWake()",null);
            },250);
        }
    }
    @Override protected void onDestroy() {
        if (panel != null) {
            panel.removeJavascriptInterface("Signal");
            ((ViewGroup) panel.getParent()).removeView(panel);
            panel.destroy();
            panel = null;
        }
        super.onDestroy();
    }
}
