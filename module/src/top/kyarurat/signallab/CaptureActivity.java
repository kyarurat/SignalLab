package top.kyarurat.signallab;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanSettings;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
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
    private static final int DURATION=12000, MAX_AGE=120000, LIMIT=64;
    private static final int INK=0xff17333c, MUTED=0xff50676e, GREEN=0xff006d5b;
    private static final Pattern MAC=Pattern.compile("[0-9A-F]{2}(:[0-9A-F]{2}){5}");
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Map<String,Signal> wifi=new HashMap<>(), ble=new HashMap<>();
    private String ticket;
    private boolean resumed, active, ended;
    private long start, nextWifi;
    private LocationManager lm;
    private WifiManager wm;
    private BluetoothLeScanner scanner;
    private Signal connection;
    private Fix best;
    private int duration=DURATION, providers;
    private String noFix="没有可用的定位服务", noWifi="暂无近期热点", noBle="等待附近广播";
    private String amapStatus="";
    private AmapFixSource amap;
    private TextView timer, position, networks, devices, radio, link;
    private Thread snapshotReader;
    private JSONObject linkData, cellData;
    private boolean checkingIp;
    private ProgressBar progress;
    private Button done,extend;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ticket=readTicket(getIntent());
        if (ticket==null || !PanelProvider.claimCapture(ticket)) {
            ended=true;
            finish();
            return;
        }
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildView();
    }
    // The ADB entry point is exported. Treat unreadable extras as an absent ticket.
    private static String readTicket(Intent intent) {
        try { return intent==null ? null : intent.getStringExtra("ticket"); }
        catch(RuntimeException invalid) { return null; }
    }
    private boolean granted(String p) { return checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED; }
    private boolean canScanBle() {
        return Build.VERSION.SDK_INT>=31
                ? granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
                : granted(Manifest.permission.ACCESS_FINE_LOCATION);
    }
    @Override protected void onResume() {
        super.onResume();
        resumed=true;
        beginIfReady();
    }
    private void beginIfReady() {
        if (!resumed || ended || active) return;
        boolean fine=granted(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean location=fine || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!PanelProvider.validTicket(ticket)) {
            complete(false);
            return;
        }
        active=true;
        start=SystemClock.elapsedRealtime();
        readSnapshot();
        lm=getSystemService(LocationManager.class);
        wm=getApplicationContext().getSystemService(WifiManager.class);
        if (location && lm!=null) {
            try {
                if (!lm.isLocationEnabled()) noFix="系统定位已关闭";
                else {
                    if (fine) subscribe("gps");
                    subscribe("network");
                    subscribe("fused");
                    if(fine)startAmap();
                    else if(AmapSettings.enabled(this))amapStatus="需要精确定位权限";
                }
            } catch(RuntimeException ex) { noFix="定位不可用"; }
        } else noFix="未获定位权限";
        if (!fine) noWifi="未获精确定位权限";
        if (canScanBle()) startBle(); else noBle="未获扫描权限";
        tick.run();
    }
    private void startAmap() {
        String key=AmapSettings.keyIfEnabled(this);
        if(key==null)return;
        amapStatus="正在请求一次定位";
        amap=new AmapFixSource();
        amap.start(getApplicationContext(),key,(point,status)->{
            if(!active)return;
            amapStatus=point!=null && !consider(point)?"位置过期或精度无效":status;
        });
    }
    private Network defaultNetwork() {
        try { return getSystemService(ConnectivityManager.class).getActiveNetwork(); }
        catch(RuntimeException unavailable) { return null; }
    }
    private void readSnapshot() {
        final boolean lookup=PanelProvider.requestPublicIp(ticket);
        checkingIp=lookup;
        snapshotReader=new Thread(()->collectNetwork(lookup),"SnapshotReader");
        snapshotReader.start();
    }
    private void collectNetwork(boolean lookup) {
        String status="error", address=null;
        try {
            Network before=defaultNetwork();
            JSONObject observation=NetworkSnapshot.read(getApplicationContext());
            JSONObject net=observation.optJSONObject("network");
            JSONObject cells=observation.optJSONObject("cells");
            boolean query=lookup && net!=null;
            boolean available=query && net.optBoolean("available");
            // Hand off both objects. Only the main thread may touch them from here on.
            main.post(()->{
                if(!active)return;
                linkData=net;
                cellData=cells;
            });
            if(!query || Thread.currentThread().isInterrupted())return;
            if(before==null)status="offline";
            else if(!before.equals(defaultNetwork()))status="changed";
            else {
                JSONObject answer=new JSONObject().put("available",available);
                NetworkSnapshot.queryPublicIp(new JSONObject().put("network",answer));
                status=before.equals(defaultNetwork())?answer.optString("publicIpStatus","error"):"changed";
                if("ok".equals(status))address=answer.getString("publicIp");
            }
        } catch(JSONException | RuntimeException unavailable) {
            status="error";
        } finally {
            if(lookup){
                String result=status, ip=address;
                main.post(()->{
                    checkingIp=false;
                    if(!active || linkData==null)return;
                    try {
                        linkData.put("publicIpStatus",result);
                        if(ip!=null)linkData.put("publicIp",ip);
                    } catch(JSONException ignored) {}
                });
            }
        }
    }
    private void showSnapshot() {
        if(cellData!=null){
            String status=cellData.optString("status");
            int cells=Environments.count(cellData,"items");
            String summary=cells>0?cells+" 个小区":"permission".equals(status)?"需要精确定位权限":
                    "empty".equals(status)?"未收到小区信息":"当前不可用";
            radio.setText("基站     "+summary);
        }
        if(linkData!=null){
            String type=Environments.networkType(linkData);
            String summary="offline".equals(linkData.optString("status"))?"信号台没有可用网络":
                    type.isEmpty()?"当前不可用":type+" · "+Environments.count(linkData,"addresses")+" 个地址";
            if(checkingIp)summary+=" · 查询公网 IP 中";
            else if(linkData.has("publicIpStatus"))summary+=linkData.has("publicIp")?" · 已查到公网 IP":" · 未查到公网 IP";
            link.setText("网络     "+summary);
        }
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
            int elapsed=(int)Math.min(duration,now-start);
            if (now>=nextWifi || elapsed>=duration) {
                readWifi();
                nextWifi=now+4000;
            }
            prune();
            if (elapsed>=duration) { complete(true); return; }
            timer.setText("采集中，剩余 "+((duration-elapsed+999)/1000)+" 秒");
            progress.setProgress(elapsed);
            String fix=best==null?noFix:best.source()+" · 精度约 "+Math.round(best.accuracy)+" 米";
            position.setText("位置     "+fix+(amapStatus.isEmpty()?"":"\n高德     "+amapStatus));
            extend.setVisibility(best==null && providers>0 && duration==DURATION
                    ?android.view.View.VISIBLE:android.view.View.GONE);
            networks.setText("WLAN     "+(connection==null ? "" : "已连接  ·  ")
                    +(wifi.isEmpty() ? noWifi : wifi.size()+" 个热点"));
            devices.setText("蓝牙     "+(ble.isEmpty() ? noBle : ble.size()+" 个广播设备"));
            showSnapshot();
            done.setEnabled(!checkingIp && (linkData!=null || best!=null || connection!=null || !wifi.isEmpty() || !ble.isEmpty()));
            main.postDelayed(this,Math.min(300,duration-elapsed));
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
            return ("gps".equals(provider) || "network".equals(provider) || "fused".equals(provider) || "amap".equals(provider))
                    && lat>=-90 && lat<=90 && lon>=-180 && lon<=180 && accuracy>0
                    && Float.isFinite(accuracy) && age>=-2000 && age<=MAX_AGE && fresh(elapsed);
        }
        String source() {
            return "amap".equals(provider)?"高德定位":"gps".equals(provider)?"卫星定位":
                    "network".equals(provider)?"网络定位":"融合定位";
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
            if(++providers==1)noFix="暂无近期坐标，正等待系统定位";
            consider(lm.getLastKnownLocation(provider));
        } catch (RuntimeException ignored) { }
    }
    private final LocationListener locations=this::consider;
    private boolean consider(Location value) {
        if(!active || value==null)return false;
        try {
            Bundle extras=value.getExtras();
            if((Build.VERSION.SDK_INT>=31 ? value.isMock() : value.isFromMockProvider()) ||
                    (extras!=null && extras.getBoolean("top.kyarurat.signallab.synthetic",false))){
                noFix="已忽略模拟位置，等待真实坐标";
                return false;
            }
            Fix fix=new Fix(value);
            if(!value.hasAccuracy() || !fix.valid()){
                if(!"amap".equals(fix.provider))noFix="已有坐标过期或精度无效，等待更新";
                return false;
            }
            long now=SystemClock.elapsedRealtime();
            if (best==null || !best.valid() || fix.cost(now)<=best.cost(now)) best=fix;
            return true;
        } catch (RuntimeException ignored) {return false;}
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
        if(snapshotReader!=null)snapshotReader.interrupt();
        main.removeCallbacks(tick);
        if(amap!=null)amap.stop();
        if(lm!=null) try { lm.removeUpdates(locations); } catch(RuntimeException ignored) { }
        if(scanner!=null) try { scanner.stopScan(callback); } catch(RuntimeException ignored) { }
        JSONObject data=null;
        if(success && PanelProvider.validTicket(ticket)) {
            prune();
            try {
                JSONObject result=new JSONObject().put("wifi",sorted(wifi,true)).put("ble",sorted(ble,false));
                if(best!=null) result.put("gps",best.json());
                else if(!amapStatus.isEmpty())result.put("gpsNote","高德"+(
                        "正在请求一次定位".equals(amapStatus)?"尚未返回坐标":amapStatus));
                else result.put("gpsNote",noFix.startsWith("暂无近期")?"系统未返回近期坐标":noFix);
                if(connection!=null) result.put("connection",connection.json(true));
                if(linkData!=null){
                    if(checkingIp)linkData.put("publicIpStatus","timeout");
                    result.put("network",linkData);
                }
                if(cellData!=null)result.put("cells",cellData);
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
        line(layout,"信号台   /   环境快照",14,GREEN,true);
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
        radio=line(card,"基站     正在读取",16,INK,true);
        link=line(card,"网络     正在读取",16,INK,true);
        line(layout,"读取最近两分钟的位置和 WLAN 缓存、附近蓝牙广播、系统可见的小区和当前网络。没有定位或 SIM 卡也能保存快照。离开此页会取消采集。",14,MUTED,false);
        extend=new Button(this);
        extend.setText("再等 30 秒");
        extend.setTextColor(GREEN);
        extend.setVisibility(android.view.View.GONE);
        extend.setOnClickListener(v->{
            if(!active || duration!=DURATION)return;
            duration+=30000;
            progress.setMax(duration);
            extend.setVisibility(android.view.View.GONE);
        });
        layout.addView(extend,new LinearLayout.LayoutParams(-1,dp(52)));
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
