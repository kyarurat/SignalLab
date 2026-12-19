package top.kyarurat.signallab;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanSettings;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Collect only in the foreground, in the controller process, independently of the target app. */
@SuppressWarnings("deprecation")
public final class CaptureActivity extends Activity {
    private static final int REQUEST=701, DURATION=12000, MAX_AGE=120000, LIMIT=64;
    private static final int INK=0xff17333c, MUTED=0xff50676e, GREEN=0xff006d5b;
    private static final Pattern MAC=Pattern.compile("[0-9A-F]{2}(:[0-9A-F]{2}){5}");
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Map<String,Signal> wifi=new HashMap<>(), ble=new HashMap<>();
    private String ticket;
    private boolean waiting, resumed, active, ended;
    private long start, nextWifi;
    private LocationManager lm;
    private WifiManager wm;
    private BluetoothLeScanner scanner;
    private Signal connection;
    private Fix best;
    private String noFix="等待位置", noWifi="暂无近期热点", noBle="等待附近广播";
    private TextView timer, position, networks, devices;
    private ProgressBar progress;
    private Button done;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ticket=getIntent().getStringExtra("ticket");
        if (ticket==null || !PanelProvider.validTicket(ticket)) {
            ended=true;
            finish();
            return;
        }
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildView();
        ArrayList<String> ask=new ArrayList<>();
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            ask.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            ask.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT>=31) {
            if (!granted(Manifest.permission.BLUETOOTH_SCAN)) ask.add(Manifest.permission.BLUETOOTH_SCAN);
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) ask.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!ask.isEmpty()) {
            waiting=true;
            try { requestPermissions(ask.toArray(new String[0]),REQUEST); }
            catch(RuntimeException ex) { complete(false); }
        }
    }
    private boolean granted(String p) { return checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED; }
    private boolean canScanBle() {
        return Build.VERSION.SDK_INT>=31
                ? granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
                : granted(Manifest.permission.ACCESS_FINE_LOCATION);
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] results) {
        super.onRequestPermissionsResult(code,names,results);
        if (code==REQUEST) {
            waiting=false;
            if (results.length==0) complete(false);
            else beginIfReady();
        }
    }
    @Override protected void onResume() {
        super.onResume();
        resumed=true;
        beginIfReady();
    }
    private void beginIfReady() {
        if (!resumed || waiting || ended || active) return;
        boolean fine=granted(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean location=fine || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!PanelProvider.validTicket(ticket) || (!location && !canScanBle())) {
            complete(false);
            return;
        }
        active=true;
        start=SystemClock.elapsedRealtime();
        lm=getSystemService(LocationManager.class);
        wm=getApplicationContext().getSystemService(WifiManager.class);
        if (location && lm!=null) {
            try {
                if (!lm.isLocationEnabled()) noFix="系统定位已关闭";
                else {
                    if (fine) subscribe("gps");
                    subscribe("network");
                    subscribe("fused");
                }
            } catch(RuntimeException ex) { noFix="定位不可用"; }
        } else noFix="未获定位权限";
        if (!fine) noWifi="未获精确定位权限";
        if (canScanBle()) startBle(); else noBle="未获扫描权限";
        tick.run();
    }
    @Override protected void onPause() {
        resumed=false;
        if (active) complete(false);
        super.onPause();
    }
    @Override protected void onDestroy() {
        if (!ended) complete(false);
        super.onDestroy();
    }
    private final Runnable tick=new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (!PanelProvider.validTicket(ticket)) { complete(false); return; }
            long now=SystemClock.elapsedRealtime();
            int elapsed=(int)Math.min(DURATION,now-start);
            if (now>=nextWifi || elapsed>=DURATION) {
                readWifi();
                nextWifi=now+4000;
            }
            prune();
            if (elapsed>=DURATION) { complete(true); return; }
            timer.setText("采集中，剩余 "+((DURATION-elapsed+999)/1000)+" 秒");
            progress.setProgress(elapsed);
            position.setText("位置     "+(best==null ? noFix : "已获取 1 个位置"));
            networks.setText("WLAN     "+(connection==null ? "" : "已连接  ·  ")
                    +(wifi.isEmpty() ? noWifi : wifi.size()+" 个热点"));
            devices.setText("蓝牙     "+(ble.isEmpty() ? noBle : ble.size()+" 个广播设备"));
            done.setEnabled(best!=null || connection!=null || !wifi.isEmpty() || !ble.isEmpty());
            main.postDelayed(this,Math.min(300,DURATION-elapsed));
        }
    };

    private static final class Fix {
        final double lat,lon;
        final float accuracy;
        final String provider;
        final long time,elapsed;
        Fix(Location l) {
            provider=l.getProvider(); lat=l.getLatitude(); lon=l.getLongitude();
            accuracy=l.getAccuracy(); time=l.getTime(); elapsed=l.getElapsedRealtimeNanos()/1000000L;
        }
        boolean valid() {
            long age=System.currentTimeMillis()-time;
            return ("gps".equals(provider) || "network".equals(provider) || "fused".equals(provider))
                    && lat>=-90 && lat<=90 && lon>=-180 && lon<=180 && accuracy>0
                    && Float.isFinite(accuracy) && age>=-2000 && age<=MAX_AGE && fresh(elapsed);
        }
        // Prefer accuracy unless a significant age difference offsets it.
        double cost(long now) { return accuracy+Math.max(0,now-elapsed)/1000.0; }
        JSONObject json() throws JSONException {
            return new JSONObject().put("lat",lat).put("lon",lon).put("accuracy",accuracy)
                    .put("provider",provider).put("time",time);
        }
    }
    private void subscribe(String provider) {
        try {
            if(!lm.isProviderEnabled(provider)) return;
            lm.requestLocationUpdates(provider,1000,0,locations,Looper.getMainLooper());
            consider(lm.getLastKnownLocation(provider));
        } catch (RuntimeException ignored) { }
    }
    private final LocationListener locations=this::consider;
    private void consider(Location value) {
        if(!active || value==null || !value.hasAccuracy()) return;
        try {
            if(Build.VERSION.SDK_INT>=31 ? value.isMock() : value.isFromMockProvider()) return;
            Bundle extras=value.getExtras();
            if(extras!=null && extras.getBoolean("top.kyarurat.signallab.synthetic",false)) return;
            Fix fix=new Fix(value);
            long now=SystemClock.elapsedRealtime();
            if (fix.valid() && (best==null || !best.valid() || fix.cost(now)<=best.cost(now))) best=fix;
        } catch (RuntimeException ignored) { }
    }
    private static boolean fresh(long elapsed) {
        long age=SystemClock.elapsedRealtime()-elapsed;
        return elapsed>0 && age>=-2000 && age<=MAX_AGE;
    }

    private static final class Signal {
        final String address;
        String name;
        final int rssi,frequency;
        final long elapsed;
        Signal(String mac,String label,int strength,int mhz,long timestamp) {
            address=mac==null ? "" : mac.toUpperCase(Locale.ROOT);
            name=label==null || WifiManager.UNKNOWN_SSID.equals(label) ? "" : label;
            rssi=strength; frequency=mhz; elapsed=timestamp;
        }
        boolean valid() {
            return MAC.matcher(address).matches() && !"00:00:00:00:00:00".equals(address)
                    && !"FF:FF:FF:FF:FF:FF".equals(address) && !"02:00:00:00:00:00".equals(address)
                    && rssi>=-127 && rssi<0 && fresh(elapsed);
        }
        JSONObject json(boolean wlan) throws JSONException {
            JSONObject obj=new JSONObject().put(wlan?"ssid":"name",name)
                    .put(wlan?"bssid":"address",address).put("rssi",rssi);
            if(wlan) obj.put("frequency",frequency);
            return obj;
        }
    }
    private static void remember(Map<String,Signal> data,Signal next) {
        if(!next.valid()) return;
        Signal old=data.get(next.address);
        if (old!=null && old.valid()) {
            if(old.rssi>next.rssi) {
                if (old.name.isEmpty()) old.name=next.name;
                return;
            }
            if(next.name.isEmpty()) next.name=old.name;
        }
        data.put(next.address,next);
        if(data.size()>LIMIT) {
            Signal weakest=null;
            for(Signal sample:data.values())
                if(weakest==null || sample.rssi<weakest.rssi) weakest=sample;
            if(weakest!=null) data.remove(weakest.address);
        }
    }
    private void prune() {
        if(best!=null && !best.valid()) best=null;
        if(connection!=null && !connection.valid()) connection=null;
        wifi.values().removeIf(s->!fresh(s.elapsed));
        ble.values().removeIf(s->!fresh(s.elapsed));
    }
    private void readWifi() {
        if(wm==null || !granted(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        try {
            if(!wm.isWifiEnabled()) { noWifi="WLAN 已关闭"; connection=null; return; }
            noWifi="暂无近期热点";
            WifiInfo info=wm.getConnectionInfo();
            connection=null;
            if (info!=null && info.getFrequency()>0) {
                String ssid=info.getSSID();
                if (ssid!=null && ssid.length()>=2 && ssid.startsWith("\"") && ssid.endsWith("\""))
                    ssid=ssid.substring(1,ssid.length()-1);
                Signal linked=new Signal(info.getBSSID(),ssid,info.getRssi(),info.getFrequency(),
                        SystemClock.elapsedRealtime());
                if(linked.valid()) connection=linked;
            }
        } catch (RuntimeException ignored) { }
        // System cache only. Do not change Wi-Fi state or force a scan.
        try {
            for (ScanResult r:wm.getScanResults()) if(r!=null && r.frequency>0)
                remember(wifi,new Signal(r.BSSID,r.SSID,r.level,r.frequency,r.timestamp/1000L));
        } catch (RuntimeException ex) { noWifi="扫描缓存不可用"; }
    }

    private void startBle() {
        try {
            BluetoothManager manager=getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter=manager==null ? null : manager.getAdapter();
            if(adapter==null || !adapter.isEnabled()) { noBle="蓝牙已关闭"; return; }
            scanner=adapter.getBluetoothLeScanner();
            if(scanner==null) { noBle="蓝牙扫描不可用"; return; }
            ScanSettings settings=new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build();
            scanner.startScan(null,settings,callback);
        } catch(RuntimeException ex) { noBle="扫描不可用"; }
    }
    private final ScanCallback callback=new ScanCallback() {
        @Override public void onScanResult(int type,android.bluetooth.le.ScanResult r) {
            if(!active || r==null || r.getDevice()==null) return;
            try {
                ScanRecord record=r.getScanRecord();
                String label=record==null ? null : record.getDeviceName();
                remember(ble,new Signal(r.getDevice().getAddress(),label,r.getRssi(),0,
                        r.getTimestampNanos()/1000000L));
            } catch (RuntimeException ignored) { }
        }
        @Override public void onBatchScanResults(List<android.bluetooth.le.ScanResult> results) {
            if (results!=null) for(android.bluetooth.le.ScanResult r:results) onScanResult(0,r);
        }
        @Override public void onScanFailed(int errorCode) { if (active) noBle="本次扫描未成功"; }
    };
    private static JSONArray sorted(Map<String,Signal> source,boolean wlan) throws JSONException {
        ArrayList<Signal> items=new ArrayList<>(source.values());
        items.sort(Comparator.comparingInt((Signal s)->s.rssi).reversed().thenComparing(s->s.address));
        JSONArray list=new JSONArray();
        for(Signal item:items) list.put(item.json(wlan));
        return list;
    }
    private void complete(boolean success) {
        if(ended) return;
        ended=true;
        active=false;
        main.removeCallbacks(tick);
        if(lm!=null) try { lm.removeUpdates(locations); } catch(RuntimeException ignored) { }
        if(scanner!=null) try { scanner.stopScan(callback); } catch(RuntimeException ignored) { }
        JSONObject data=null;
        if(success && PanelProvider.validTicket(ticket)) {
            prune();
            try {
                JSONObject result=new JSONObject().put("wifi",sorted(wifi,true)).put("ble",sorted(ble,false));
                if(best!=null) result.put("gps",best.json());
                if(connection!=null) result.put("connection",connection.json(true));
                data=result;
            } catch (JSONException ignored) { }
        }
        best=null; connection=null; wifi.clear(); ble.clear();
        try { PanelProvider.finishCapture(ticket,data); }
        finally { if (!isFinishing() && !isDestroyed()) finish(); }
    }

    private int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }
    private TextView line(LinearLayout parent,String message,int size,int color,boolean bold) {
        TextView view=new TextView(this);
        view.setText(message); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0,dp(8),0,dp(8));
        parent.addView(view,new LinearLayout.LayoutParams(-1,-2));
        return view;
    }
    private void buildView() {
        getWindow().setDecorFitsSystemWindows(false);
        ScrollView page=new ScrollView(this);
        page.setBackgroundColor(0xfff4f7f7);
        page.setFillViewport(true);
        page.setOnApplyWindowInsetsListener((view,insets)->{
            Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            int pad=dp(24);
            view.setPadding(safe.left+pad,safe.top+pad,safe.right+pad,safe.bottom+pad);
            return insets;
        });
        LinearLayout layout=new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(layout);
        line(layout,"信号台   /   环境采集",14,GREEN,true);
        timer=line(layout,"等待授权",25,INK,true);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progress.setMax(DURATION);
        progress.setProgressTintList(ColorStateList.valueOf(GREEN));
        layout.addView(progress,new LinearLayout.LayoutParams(-1,dp(22)));
        LinearLayout card=new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18),dp(12),dp(18),dp(12));
        GradientDrawable panel=new GradientDrawable();
        panel.setCornerRadius(dp(16)); panel.setColor(0xffffffff);
        card.setBackground(panel);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.setMargins(0,dp(16),0,dp(12));
        layout.addView(card,lp);
        position=line(card,"位置",16,INK,true);
        networks=line(card,"WLAN",16,INK,true);
        devices=line(card,"蓝牙",16,INK,true);
        line(layout,"读取最近两分钟内的系统位置和 WLAN 缓存，并监听附近蓝牙广播。无定位结果时仍可保存无线环境。离开此页将取消采集。",14,MUTED,false);
        LinearLayout actions=new LinearLayout(this);
        Button cancel=new Button(this);
        cancel.setText("取消"); cancel.setOnClickListener(v->complete(false));
        actions.addView(cancel,new LinearLayout.LayoutParams(0,dp(56),1));
        done=new Button(this);
        done.setText("提前完成"); done.setTextColor(0xffffffff);
        done.setBackgroundTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},
                new int[]{GREEN,0xff758b88}));
        done.setEnabled(false); done.setOnClickListener(v->complete(true));
        actions.addView(done,new LinearLayout.LayoutParams(0,dp(56),1));
        layout.addView(actions);
        setContentView(page);
        WindowInsetsController controller=getWindow().getInsetsController();
        if(controller!=null) {
            int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    |WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light,light);
        }
    }
}
