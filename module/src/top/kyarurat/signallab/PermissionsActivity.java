package top.kyarurat.signallab;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Optional, local guidance. Permissions are requested only in response to a tap. */
public final class PermissionsActivity extends Activity {
    private static final int GREEN=0xff006e61, INK=0xff163a38, MUTED=0xff506966, WARN=0xff984b18;
    private static final int LOCATION=101, NEARBY=102;
    private static final String FINE=Manifest.permission.ACCESS_FINE_LOCATION;
    private static final String COARSE=Manifest.permission.ACCESS_COARSE_LOCATION;
    private static final String SCAN=Manifest.permission.BLUETOOTH_SCAN;
    private static final String CONNECT=Manifest.permission.BLUETOOTH_CONNECT;
    private LinearLayout content;
    private TextView summary;
    private Button back;

    private static boolean granted(Context c,String permission) {
        return c.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED;
    }
    private static boolean hasBle(Context c) {
        return c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
    }
    private static boolean nearby(Context c) {
        return Build.VERSION.SDK_INT<31 || !hasBle(c) || (granted(c,SCAN) && granted(c,CONNECT));
    }
    private static boolean locationOn(Context c) {
        try {
            LocationManager lm=c.getSystemService(LocationManager.class);
            return lm!=null && lm.isLocationEnabled();
        } catch(RuntimeException unavailable) { return false; }
    }
    private static boolean networkPermissions(Context c) {
        return granted(c,Manifest.permission.INTERNET) && granted(c,Manifest.permission.ACCESS_NETWORK_STATE)
                && granted(c,Manifest.permission.ACCESS_WIFI_STATE);
    }

    // A user may intentionally have mobile data, WLAN or Bluetooth off. A missing
    // active network cannot tell us whether an OEM firewall blocked this app.
    public static boolean needsAttention(Context c) {
        return !granted(c,FINE) || !nearby(c) || !locationOn(c) || !networkPermissions(c);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Window window=getWindow();
        window.setDecorFitsSystemWindows(false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        LinearLayout page=column();
        page.setBackgroundColor(0xfff4f7f7);
        page.setOnApplyWindowInsetsListener((v,insets)->{
            Insets safe=insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout bar=new LinearLayout(this);
        bar.setPadding(dp(16),dp(8),dp(16),dp(4));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=text("权限检查",22,INK,true);
        title.setAccessibilityHeading(true);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        back=button("先跳过",false,v->finish());
        bar.addView(back);
        page.addView(bar);
        ScrollView scroll=new ScrollView(this);
        LinearLayout body=column();
        body.setPadding(dp(16),dp(4),dp(16),dp(24));
        summary=text("",15,GREEN,true);
        summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(summary);
        body.addView(text("按需开启即可。未授权的项目可能采不到数据，其他功能仍可使用。",14,MUTED,false));
        content=column();
        body.addView(content);
        scroll.addView(body);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(page);
        WindowInsetsController controller=window.getInsetsController();
        if(controller!=null){
            int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light,light);
        }
        page.requestApplyInsets();
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        content.removeAllViews();
        boolean attention=needsAttention(this);
        summary.setText(attention ? "有几项设置需要确认" : "采集所需的权限已就绪");
        summary.setTextColor(attention ? WARN : GREEN);
        back.setText(attention ? "先跳过" : "返回");
        boolean fine=granted(this,FINE);
        row("精确位置",fine ? "已授权" : granted(this,COARSE) ? "仅大致位置" : "未授权",
                "用于前台采集坐标、附近 WLAN 热点和基站信息。请选「使用应用时允许」，并开启精确位置。",
                !fine,fine ? "应用详情" : "去授权",v->authorize(LOCATION,FINE,COARSE));
        boolean ble=hasBle(this);
        if(Build.VERSION.SDK_INT>=31 && ble) {
            boolean allowed=nearby(this);
            row("附近设备",allowed ? "已授权" : "未授权",
                    "用于扫描低功耗蓝牙广播，读取设备名称、地址和信号强度。不会发起配对。",
                    !allowed,allowed ? "应用详情" : "去授权",v->authorize(NEARBY,SCAN,CONNECT));
        }
        boolean enabled=locationOn(this);
        row("系统定位",enabled ? "已开启" : "未开启",
                "定位开关会影响坐标、附近 WLAN 热点和基站的读取。",
                !enabled,enabled ? "定位设置" : "去开启",v->open(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        if(ble) {
            String state="状态未知";
            if(Build.VERSION.SDK_INT>=31 && !granted(this,CONNECT))state="授权后可查看";
            else try {
                BluetoothManager manager=getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter=manager==null ? null : manager.getAdapter();
                if(adapter!=null)state=adapter.isEnabled() ? "已开启" : "已关闭";
            } catch(RuntimeException ignored) {}
            row("蓝牙",state,"需要把附近蓝牙广播存入快照时再开启。",
                    false,"蓝牙设置",v->open(Settings.ACTION_BLUETOOTH_SETTINGS));
        }
        if(getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI)) {
            String state="状态未知";
            try {
                WifiManager manager=getApplicationContext().getSystemService(WifiManager.class);
                if(manager!=null)state=manager.isWifiEnabled() ? "已开启" : "已关闭";
            } catch(RuntimeException ignored) {}
            row("WLAN",state,"用于记录当前连接和系统扫描缓存。开启高德定位后，SDK 还可请求刷新附近热点，帮助室内定位。",
                    false,"WLAN 设置",v->open(Settings.ACTION_WIFI_SETTINGS));
        }
        boolean normal=networkPermissions(this);
        row("网络访问",normal ? "普通权限已授予" : "普通权限不完整",
                "读取网络类型、本机 IP 和 DNS。查询公网 IP 或使用高德服务时需要联网。"
                        +"如果 LineageOS 单独限制了信号台联网，请到应用详情的网络设置中检查。离线也能采集其他项目。",
                !normal,"应用详情",v->details());
        LinearLayout info=card();
        info.addView(text("LSPosed 作用域",16,INK,true));
        info.addView(text("要调试其他应用，请在 LSPosed 中启用信号台、勾选目标应用并重启该应用。目标应用的权限需单独设置。",14,MUTED,false));
    }

    private void authorize(int code,String first,String second) {
        String denied=!granted(this,first) ? first : !granted(this,second) ? second : null;
        // shouldShowRequestPermissionRationale is also false before the first request.
        if(denied==null || (getSharedPreferences("permission_guide",MODE_PRIVATE).getBoolean(denied,false)
                && !shouldShowRequestPermissionRationale(denied))){
            details();
            return;
        }
        try { requestPermissions(new String[]{first,second},code); }
        catch(RuntimeException unavailable) { details(); }
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if(code!=LOCATION && code!=NEARBY)return;
        android.content.SharedPreferences.Editor edit=getSharedPreferences("permission_guide",MODE_PRIVATE).edit();
        for(int i=0;i<permissions.length && i<results.length;i++)
            edit.putBoolean(permissions[i],results[i]!=PackageManager.PERMISSION_GRANTED);
        edit.apply();
        refresh();
    }
    private void details(){
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package",getPackageName(),null))); }
        catch(RuntimeException unavailable) { open(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS); }
    }
    private void open(String action){
        try { startActivity(new Intent(action)); }
        catch(RuntimeException unavailable) {
            try { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
            catch(RuntimeException missing) { Toast.makeText(this,"请从系统设置中打开对应项目",Toast.LENGTH_LONG).show(); }
        }
    }

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private LinearLayout column(){
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }
    private LinearLayout card(){
        LinearLayout box=column();
        box.setPadding(dp(15),dp(12),dp(15),dp(12));
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(16));
        box.setBackground(bg);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.topMargin=dp(12);
        content.addView(box,params);
        return box;
    }
    private void row(String title,String status,String purpose,boolean missing,String label,View.OnClickListener tap){
        LinearLayout box=card();
        LinearLayout head=new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout name=column();
        TextView heading=text(title,16,INK,true);
        heading.setAccessibilityHeading(true);
        name.addView(heading);
        name.addView(text(status,13,missing ? WARN : GREEN,true));
        head.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        Button action=button(label,missing,tap);
        action.setContentDescription(title+"，"+label);
        head.addView(action);
        box.addView(head);
        box.addView(text(purpose,14,MUTED,false));
    }
    private TextView text(String value,int size,int color,boolean bold){
        TextView view=new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2),1f);
        view.setPadding(0,dp(2),0,dp(2));
        if(bold)view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }
    private Button button(String label,boolean primary,View.OnClickListener tap){
        Button button=new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setTextColor(primary ? Color.WHITE : GREEN);
        button.setBackgroundTintList(ColorStateList.valueOf(primary ? GREEN : 0xffe9f4f2));
        button.setFilterTouchesWhenObscured(true);
        button.setOnClickListener(tap);
        return button;
    }
}
