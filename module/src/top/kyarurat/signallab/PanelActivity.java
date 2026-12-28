package top.kyarurat.signallab;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A self-contained panel. No web server, network access or root shell is needed here. */
public final class PanelActivity extends Activity {
    private static final String PAGE = "file:///android_asset/panel/index.html";
    private static final int SURFACE = 0xfff4f7f7;
    private WebView panel;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable backTimeout;
    private final Object monitor=new Object();
    private final ExecutorService radioReader=Executors.newSingleThreadExecutor();
    private long visibleGeneration,observedAt;
    private boolean foreground,reading;
    private JSONObject latest;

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
        setContentView(root);
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light, light);
        }
        root.requestApplyInsets();

        try {
            openPanel(root);
        } catch (RuntimeException | LinkageError unavailable) {
            showPanelFailure();
            return;
        }
        if (savedInstanceState == null && PermissionsActivity.needsAttention(this)) {
            startActivity(new Intent(this, PermissionsActivity.class));
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
    }

    private void openPanel(FrameLayout root) {
        panel = new WebView(this);
        panel.setBackgroundColor(SURFACE);
        panel.setSaveEnabled(false);
        root.addView(panel, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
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
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view == panel) showPanelFailure();
                return true;
            }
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
    }

    private void showPanelFailure() {
        boolean leaving = backTimeout != null;
        releasePanel();
        if (isFinishing() || isDestroyed()) return;
        if (leaving) {
            finish();
            return;
        }
        // Let the user retry explicitly. A broken WebView must not cause a restart loop.
        LinearLayout fallback = new LinearLayout(this);
        fallback.setBackgroundColor(SURFACE);
        fallback.setOrientation(LinearLayout.VERTICAL);
        fallback.setGravity(Gravity.CENTER);
        TextView message = new TextView(this);
        message.setGravity(Gravity.CENTER);
        message.setTextColor(0xff223737);
        message.setText("面板加载失败。\n请检查系统 WebView 是否已启用或正在更新。");
        fallback.addView(message);
        Button retry = new Button(this);
        retry.setText("重新打开面板");
        retry.setOnClickListener(v -> recreate());
        fallback.addView(retry);
        setContentView(fallback);
    }

    private void releasePanel() {
        cancelBack();
        main.removeCallbacks(wakePanel);
        WebView view = panel;
        panel = null;
        if (view == null) return;
        ViewParent parent = view.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(view);
        // destroy() releases the bridge too. Avoid calling JS APIs on a dead renderer.
        try { view.destroy(); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    // No public IP requests here. Polling only samples the current default link
    // and the system's cell cache, never a host or resolver from a snapshot.
    private String currentRadio(long revision)throws Exception{
        synchronized(monitor){
            if(!foreground)return PanelProvider.error("页面已暂停").toString();
            long age=SystemClock.elapsedRealtime()-observedAt;
            if(!reading && (latest==null || age>=5000)){
                reading=true;
                long generation=visibleGeneration;
                radioReader.execute(()->{
                    JSONObject data=null;
                    try { data=NetworkSnapshot.read(getApplicationContext()); }
                    catch(RuntimeException ignored) {}
                    synchronized(monitor){
                        reading=false;
                        if(!foreground || generation!=visibleGeneration)return;
                        latest=data;
                        observedAt=SystemClock.elapsedRealtime();
                    }
                });
            }
            if(latest==null || age>=15000)return new JSONObject().put("pending",true).toString();
            return new JSONObject().put("revision",revision).put("slot",-1).put("name","手机实时读数")
                    .put("capturedAt",System.currentTimeMillis()-age).put("savedAt",0).put("data",latest).toString();
        }
    }

    private final class Bridge {
        @JavascriptInterface public String snapshotDetails(int slot,long revision){
            try{
                synchronized(monitor){
                    if(!foreground || isFinishing() || isDestroyed())return PanelProvider.error("页面已暂停").toString();
                }
                if(slot==-1)return currentRadio(revision);
                return PanelProvider.localDetails(slot,revision).toString();
            }catch(Exception unavailable){
                return PanelProvider.error("无法读取详情，请稍后重试").toString();
            }
        }

        @JavascriptInterface public void openPermissions() {
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !hasWindowFocus()) return;
                startActivity(new Intent(PanelActivity.this, PermissionsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
        }

        // Navigation only. Settings and user input never cross the WebView bridge.
        @JavascriptInterface public void openLocationSettings() {
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !hasWindowFocus()) return;
                try {
                    startActivity(new Intent(PanelActivity.this, LocationSettingsActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
                } catch (RuntimeException unavailable) {
                    Toast.makeText(PanelActivity.this, "无法打开定位设置", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface public void openSimulationMap() {
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !hasWindowFocus()) return;
                try {
                    startActivity(new Intent(PanelActivity.this, SimulationMapActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
                } catch (RuntimeException unavailable) {
                    Toast.makeText(PanelActivity.this, "无法打开模拟位置地图", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface public String request(String body) {
            try {
                if (!PanelProvider.validRequest(body) || isFinishing() || isDestroyed()) {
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
                    case "state": case "apps": case "select": case "apply": case "reset": case "launch": case "refreshScope":
                    case "mark": case "capture": case "captureCancel": case "discard":
                    case "activate": case "store": case "delete":
                    case "editProfile": case "follow": case "resetAll":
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
                        try { runOnUiThread(() -> launchCapture(ticket)); }
                        catch (RuntimeException e) {
                            PanelProvider.abortCapture(ticket);
                            return PanelProvider.error("无法打开采集页面，请重试").toString();
                        }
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

    private void launchCapture(String ticket) {
        if (isFinishing() || isDestroyed()) {
            PanelProvider.abortCapture(ticket);
            return;
        }
        if (!PanelProvider.validTicket(ticket)) return;
        try { startActivity(new Intent(this, CaptureActivity.class).putExtra("ticket", ticket)); }
        catch (RuntimeException e) {
            PanelProvider.abortCapture(ticket);
            Toast.makeText(this, "无法打开采集页面，请重试", Toast.LENGTH_LONG).show();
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
        if (isFinishing() || isDestroyed() || backTimeout != null) return;
        if (panel == null) {
            finish();
            return;
        }
        // A wedged renderer may never deliver the callback.
        Runnable pending = () -> {
            backTimeout = null;
            if (!isFinishing() && !isDestroyed()) finish();
        };
        backTimeout = pending;
        main.postDelayed(pending, 1000);
        try {
            panel.evaluateJavascript("typeof window.onPanelBack==='function' && window.onPanelBack()", handled -> {
                if (backTimeout != pending) return;
                cancelBack();
                if (!"true".equals(handled) && !isFinishing() && !isDestroyed()) finish();
            });
        } catch (RuntimeException | LinkageError unavailable) {
            cancelBack();
            finish();
        }
    }

    private void cancelBack() {
        if (backTimeout != null) main.removeCallbacks(backTimeout);
        backTimeout = null;
    }

    private final Runnable wakePanel = () -> {
        if (panel == null || isFinishing() || isDestroyed()) return;
        try { panel.evaluateJavascript("window.panelWake && window.panelWake()", null); }
        catch (RuntimeException | LinkageError unavailable) { showPanelFailure(); }
    };

    @Override public void onBackPressed() { handleBack(); }
    @Override protected void onPause() {
        synchronized(monitor){
            foreground=false;
            visibleGeneration++;
            latest=null;
        }
        cancelBack();
        main.removeCallbacks(wakePanel);
        if (panel != null) {
            try { panel.onPause(); }
            catch (RuntimeException | LinkageError unavailable) { showPanelFailure(); }
        }
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        synchronized(monitor){foreground=true;}
        if (panel != null) {
            try {
                panel.onResume();
                main.postDelayed(wakePanel, 250);
            } catch (RuntimeException | LinkageError unavailable) { showPanelFailure(); }
        }
    }
    @Override protected void onDestroy() {
        radioReader.shutdownNow();
        releasePanel();
        super.onDestroy();
    }
}
