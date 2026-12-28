package top.kyarurat.signallab;

import android.app.Application;
import android.app.Instrumentation;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.os.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** Runs in a scoped app. No radio scans, socket, disk writes or IPC on a getter's thread. */
final class Hooks {
    private static final Uri ENDPOINT=Uri.parse("content://top.kyarurat.signallab.control/session");
    private static final AtomicBoolean started=new AtomicBoolean();
    private static volatile Frame current;
    interface StartupSource { SharedPreferences open(String group); }
    static StartupSource startup;
    private static final String[] GROUPS={"gps","wifi","ble"};
    private static final String[] TITLES={"纬度","经度","精度 m","可见卫星","SSID","BSSID","dBm","扫描","名称","地址","dBm"};

    static final class Frame {
        final long revision;
        final int permissions;
        final MotionModel motion;
        private final ArrayDeque<Sample> samples=new ArrayDeque<>();
        private static final class Sample extends WeakReference<Location> {
            final long stamp;
            final MotionModel.Fix fix;
            Sample(Location source,long stamp,MotionModel.Fix fix){
                super(source);this.stamp=stamp;this.fix=fix;
            }
        }
        final RadioReadings radio;
        volatile long until;
        final String[] raw=new String[TITLES.length], out=new String[TITLES.length];
        final long[] times=new long[TITLES.length];
        final boolean[] dirty=new boolean[3];
        final Object[] overrides=new Object[TITLES.length];
        final int limit;
        final String wifiName;
        final boolean fallback;
        final boolean mockMarker;
        final EnvironmentReplay replay;
        final boolean wifiList,bleList,hasConnection;
        final int frequency;
        private String syntheticSource;
        Frame(long rev,String data,int mask)throws JSONException{
            revision=rev;
            permissions=mask;
            JSONObject c=new JSONObject(data),g=c.getJSONObject("gps"),w=c.getJSONObject("wifi"),b=c.getJSONObject("ble");
            motion=g.getBoolean("on")?MotionModel.from(g):null;
            if(g.getBoolean("on")){
                overrides[0]=g.getDouble("lat"); overrides[1]=g.getDouble("lon");
                overrides[2]=(float)g.getDouble("accuracy");
            }
            limit=g.getBoolean("on")?g.optInt("satelliteLimit",0):0;
            fallback=g.getBoolean("on")&&g.optBoolean("fallback",false);
            mockMarker=c.optBoolean("mockMarker",true);
            JSONObject env=c.optJSONObject("environment");
            radio=env==null?null:new RadioReadings(env);
            replay=env==null?null:new EnvironmentReplay(env);
            wifiList=replay!=null && c.optBoolean("wifiList") && w.getBoolean("on");
            bleList=replay!=null && c.optBoolean("bleList") && b.getBoolean("on");
            JSONObject connection=wifiList?env.optJSONObject("connection"):null;
            hasConnection=connection!=null;
            frequency=hasConnection?connection.optInt("frequency",0):0;
            wifiName=w.getString("ssid");
            if(w.getBoolean("on")){
                overrides[4]="\""+wifiName+"\""; overrides[5]=w.getString("bssid"); overrides[6]=w.getInt("rssi");
            }
            if(b.getBoolean("on")){
                overrides[8]=b.getString("name"); overrides[9]=b.getString("address"); overrides[10]=b.getInt("rssi");
            }
        }
        // Location has mutable value-based equality. Use identity plus the fix
        // timestamp so reading latitude and longitude across a tick stays atomic.
        synchronized MotionModel.Fix read(Location location){
            long stamp=location.getElapsedRealtimeNanos();
            for(Iterator<Sample> it=samples.iterator();it.hasNext();){
                Sample s=it.next();
                Location held=s.get();
                if(held==null || (held==location && stamp!=s.stamp))it.remove();
                else if(held==location)return s.fix;
            }
            MotionModel.Fix fix=motion.sample(SystemClock.elapsedRealtime());
            if(samples.size()>=128)samples.removeFirst();
            samples.addLast(new Sample(location,stamp,fix));
            return fix;
        }
        synchronized void note(int i,Object before,Object after){
            if(i<3 && syntheticSource!=null){
                syntheticSource=null;
                Arrays.fill(times,0,3,0);
            }
            times[i]=SystemClock.elapsedRealtime();
            raw[i]=clip(before);
            out[i]=clip(after);
            dirty[i/4]=true;
        }
        synchronized void synthetic(String provider,String route,MotionModel.Fix fix){
            syntheticSource=provider.toUpperCase(Locale.ROOT)+" · "+route;
            long now=SystemClock.elapsedRealtime();
            for(int i=0;i<3;i++){
                raw[i]="—";
                out[i]=i==0?clip(fix.lat):i==1?clip(fix.lon):clip(overrides[i]);
                times[i]=now;
            }
            dirty[0]=true;
        }
        private static String clip(Object value){
            if(value==null)return "—";
            String s=value.toString().replace('\r',' ').replace('\n',' ');
            return s.length()>160?s.substring(0,160):s;
        }
        synchronized Bundle drain(){
            Bundle b=new Bundle();
            b.putLong("rev",revision);
            long now=SystemClock.elapsedRealtime();
            for(int k=0;k<3;k++){
                if(!dirty[k]) continue;
                StringBuilder src=new StringBuilder(), dst=new StringBuilder();
                if(k==0 && syntheticSource!=null && now-times[0]<=8000){
                    src.append("暂无新定位");
                    dst.append("模拟 · ").append(syntheticSource);
                }
                for(int i=4*k;i<Math.min(TITLES.length,4*k+4);i++){
                    if(raw[i]==null||now-times[i]>8000) continue;
                    if(src.length()!=0){ src.append('\n'); dst.append('\n'); }
                    src.append(TITLES[i]).append("  ").append(raw[i]);
                    dst.append(TITLES[i]).append("  ").append(out[i]);
                }
                if(src.length()>0){
                    b.putString(GROUPS[k]+"Raw",src.toString());
                    b.putString(GROUPS[k]+"Out",dst.toString());
                }
                dirty[k]=false;
            }
            return b;
        }
    }
    private static Frame active(){
        Frame f=current;
        return f!=null&&SystemClock.uptimeMillis()<f.until?f:null;
    }
    static RadioReadings radio(){
        Frame frame=active();
        return frame==null?null:frame.radio;
    }
    static Frame fallback(){
        Frame f=active();
        return f!=null&&f.fallback?f:null;
    }
    // The framework supplies read-only, process-local preference mirrors. Only the
    // modern entry installs this source. No calls to the signal controller on attach.
    private static final class Sync implements Runnable {
        // The legacy build has no libxposed classes. Only absorb known framework errors.
        private static void checkFailure(Throwable failure){
            if(failure instanceof Error && !(failure instanceof LinkageError) &&
                    !XposedBridge.frameworkError((Error)failure))throw (Error)failure;
        }
        final Context ctx;
        final String pkg;
        final Handler worker;
        final StartupConfig.Gate gate=new StartupConfig.Gate();
        String group,encoded;
        SharedPreferences store,control;
        StartupConfig cached;
        int boot=-1,allowed=-1;
        long nextOpen,initialWatch;

        Sync(Context ctx,String pkg,Handler worker){
            this.ctx=ctx;
            this.pkg=pkg;
            this.worker=worker;
        }
        private boolean open(){
            if(startup==null)return false;
            if(store!=null && control!=null)return true;
            long now=SystemClock.elapsedRealtime();
            if(now<nextOpen)return false;
            nextOpen=now+10000;
            try{
                int uid=android.os.Process.myUid();
                if(!ScopeSessions.eligible(pkg,uid) || ctx.getApplicationInfo().uid!=uid)return false;
                group=StartupConfig.group(pkg,uid,ctx.getPackageManager().getPackageInfo(pkg,0).firstInstallTime);
                SharedPreferences frames=startup.open(group);
                if(frames==null)return false;
                SharedPreferences pulses=startup.open(StartupConfig.CONTROL);
                if(pulses==null)return false;
                // A timestamp saved before the app launched can outlive a stopped panel.
                // Wait for the panel's next heartbeat instead of waking it up ourselves.
                initialWatch=pulses.getLong(StartupConfig.WATCH,0);
                boot=android.provider.Settings.Global.getInt(ctx.getContentResolver(),
                        android.provider.Settings.Global.BOOT_COUNT,-1);
                store=frames;
                control=pulses;
                return true;
            }catch(Throwable unavailable){checkFailure(unavailable);return false;}
        }
        private Frame frame(long revision,String cfg,int mask)throws JSONException{
            Frame f=current;
            if(f==null || f.revision!=revision || f.permissions!=mask)f=new Frame(revision,cfg,mask);
            // Handler delays use uptime. Deep sleep must not spend the refresh window.
            f.until=SystemClock.uptimeMillis()+3500;
            return f;
        }
        private Frame fromFramework(){
            if(!open())return null;
            try{
                String value=store.getString(StartupConfig.FRAME,null);
                if(value==null || value.isEmpty()){cached=null;encoded=null;return null;}
                int mask=(ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                        ==PackageManager.PERMISSION_GRANTED?1:0) |
                        (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_NETWORK_STATE)
                        ==PackageManager.PERMISSION_GRANTED?2:0);
                if(!value.equals(encoded) || mask!=allowed){
                    cached=StartupConfig.decode(value,group,mask,boot);
                    encoded=value;
                    allowed=mask;
                }
                if(gate.accept(cached))return frame(cached.revision,cached.wire,cached.permissions);
            }catch(Throwable unavailable){checkFailure(unavailable); /* use normal live sync */ }
            return null;
        }
        private boolean watching(){
            try{
                long since=control.getLong(StartupConfig.WATCH,0);
                return StartupConfig.watching(initialWatch,since,SystemClock.elapsedRealtime());
            }
            catch(RuntimeException | Error unavailable){checkFailure(unavailable);return true;}
        }
        private Frame refresh(){
            Frame local=fromFramework();
            if(local!=null && !cached.temporary && !watching())return local;
            Frame prev=current;
            Bundle b;
            try{
                b=ctx.getContentResolver().call(ENDPOINT,"sync",pkg,prev==null?null:prev.drain());
            }catch(RuntimeException unavailable){return local;}
            if(b!=null && b.getBoolean("denied",false)){gate.reject();return null;}
            if(b==null || b.getBoolean("waiting",false))return local;
            try{
                String cfg=b.getString("cfg");
                if(cfg!=null){
                    long rev=b.getLong("rev");
                    Frame live=frame(rev,cfg,b.getInt("permissions",0));
                    gate.live(rev);
                    return live;
                }
            }catch(Exception invalid){ /* fail closed */ }
            gate.reject();
            return null;
        }
        @Override public void run(){
            try{current=refresh();}catch(RuntimeException | Error failure){checkFailure(failure);current=null;}
            if(Build.VERSION.SDK_INT>=31){
                try{LocationFallback.tick();}catch(RuntimeException | Error failure){checkFailure(failure);}
            }
            worker.postDelayed(this,current==null?1000:750);
        }
    }
    private static void start(Context ctx,String pkg){
        if(!started.compareAndSet(false,true))return;
        HandlerThread h=new HandlerThread("SignalLabSync",android.os.Process.THREAD_PRIORITY_BACKGROUND);
        h.start();
        Handler handler=new Handler(h.getLooper());
        if(Build.VERSION.SDK_INT>=31)LocationFallback.start(ctx,handler);
        Sync sync=new Sync(ctx,pkg,handler);
        // Finish this read before the app's providers and Application.onCreate.
        current=sync.fromFramework();
        handler.post(sync);
    }
    // Only return different addresses for BLE scan objects, not all paired devices.
    private static final ArrayDeque<WeakReference<Object>> scanned=new ArrayDeque<>();
    private static synchronized boolean seen(Object obj,boolean add){
        for(Iterator<WeakReference<Object>> it=scanned.iterator();it.hasNext();){
            Object ref=it.next().get();
            if(ref==null)it.remove(); else if(ref==obj)return true;
        }
        if(add){if(scanned.size()>=128)scanned.removeFirst();scanned.addLast(new WeakReference<>(obj));}
        return false;
    }
    private static void hook(Class<?> type,String method,XC_MethodHook callback){
        try{XposedBridge.hookAllMethods(type,method,callback);}
        catch(Throwable ignored){ XposedBridge.log("SignalLab unavailable: "+type.getSimpleName()+"."+method); }
    }
    private static void getter(Class<?> cls,String method,int field){
        hook(cls,method,new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                Frame f=active();
                if(f==null||p.hasThrowable()||p.args.length!=0)return;
                if(p.thisObject instanceof BluetoothDevice){
                    if(!seen(p.thisObject,false))return;
                    // The app may have cached a device before this frame became active.
                    // Bind it from its original address so getName/getAddress also map.
                    if(f.bleList)f.replay.rememberDevice((BluetoothDevice)p.thisObject);
                }
                if(p.thisObject instanceof Location){
                    // A synthetic fix is a timestamped snapshot. Never rewrite its fields
                    // retroactively, or record it as a real reading when a client inspects it.
                    if(Build.VERSION.SDK_INT>=31 && LocationFallback.simulated((Location)p.thisObject))return;
                    String provider=((Location)p.thisObject).getProvider();
                    if(!("gps".equals(provider)||"network".equals(provider)||"fused".equals(provider)||"passive".equals(provider)))return;
                }
                Object before=p.getResult(), override=f.overrides[field];
                if(field<2 && f.motion!=null && !"fixed".equals(f.motion.mode)){
                    MotionModel.Fix fix=f.read((Location)p.thisObject);
                    override=field==0?fix.lat:fix.lon;
                }
                if(field>=8 && f.bleList)override=f.replay.bleValue(field,p.thisObject,before);
                if(f.wifiList&&!f.hasConnection&&p.thisObject instanceof WifiInfo)override=null;
                if(field==3&&f.limit>0)override=Math.min(f.limit,(Integer)before);
                if(override!=null)p.setResult(override);
                f.note(field,before,p.getResult());
            }
        });
    }

    private static void wifiScan(){
        hook(WifiManager.class,"getScanResults",new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                Frame f=active();
                if(f==null||p.hasThrowable()||!(p.getResult() instanceof List))return;
                List<?> list=(List<?>)p.getResult();
                android.net.wifi.ScanResult first=null;
                for(Object item:list)if(item instanceof android.net.wifi.ScanResult){
                    first=(android.net.wifi.ScanResult)item;
                    break;
                }
                if(first==null){f.note(7,"0 个热点","0 个热点");return;}
                String text=list.size()+" 个 · "+first.SSID+" · "+first.BSSID+" · "+first.level+" dBm";
                String out=text;
                if(f.wifiList){
                    if(f.replay.wifiSummary()!=null){
                        p.setResult(f.replay.wifiScans());
                        out=f.replay.wifiSummary();
                    }
                }else if(f.overrides[4]!=null){
                    android.net.wifi.ScanResult item=new android.net.wifi.ScanResult(first);
                    item.SSID=f.wifiName;
                    item.BSSID=(String)f.overrides[5];
                    item.level=(Integer)f.overrides[6];
                    if(Build.VERSION.SDK_INT>=33) {
                        try{XposedHelpers.setObjectField(item,"wifiSsid",WifiSsid.fromBytes(f.wifiName.getBytes(StandardCharsets.UTF_8)));}
                        catch(Throwable ignored){}
                    }
                    p.setResult(new ArrayList<>(Collections.singletonList(item)));
                    out="1 个 · "+item.SSID+" · "+item.BSSID+" · "+item.level+" dBm";
                }
                f.note(7,text,out);
            }
        });
    }
    static void attached(String target,Application app){
        if(app!=null && target.equals(app.getPackageName()) && eligible(target))start(app,target);
    }
    private static boolean eligible(String target){
        return ScopeSessions.eligible(target,android.os.Process.myUid());
    }
    static void install(String target){
        if(!eligible(target))return;
        if(Build.VERSION.SDK_INT>=31){
            try{LocationFallback.install();}
            catch(Throwable incompatible){XposedBridge.log("SignalLab: location listener API unavailable");}
        }
        hook(Application.class,"attach",new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                Application app=(Application)p.thisObject;
                if(target.equals(app.getPackageName()))start(app,target);
            }
        });
        hook(Instrumentation.class,"callApplicationOnCreate",new XC_MethodHook(){
            @Override protected void beforeHookedMethod(MethodHookParam p){
                if(p.args.length!=1 || !(p.args[0] instanceof Application))return;
                Application app=(Application)p.args[0];
                if(target.equals(app.getPackageName()))start(app,target);
            }
        });
        getter(Location.class,"getLatitude",0);
        getter(Location.class,"getLongitude",1);
        getter(Location.class,"getAccuracy",2);
        getter(GnssStatus.class,"getSatelliteCount",3);
        getter(WifiInfo.class,"getSSID",4);
        getter(WifiInfo.class,"getBSSID",5);
        getter(WifiInfo.class,"getRssi",6);
        hook(WifiInfo.class,"getFrequency",new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                Frame f=active();
                if(f!=null && f.frequency>0 && !p.hasThrowable() && p.args.length==0)p.setResult(f.frequency);
            }
        });
        wifiScan();
        RadioHooks.install();
        hook(ScanResult.class,"getDevice",new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable()||p.getResult()==null)return;
                // Remember every object returned by a scan, even while no frame is
                // active, because apps often keep the device and read it later.
                seen(p.getResult(),true);
                Frame f=active();
                if(f!=null&&f.bleList)f.replay.remember((ScanResult)p.thisObject,(BluetoothDevice)p.getResult());
            }
        });
        hook(ScanResult.class,"getScanRecord",new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                Frame f=active();
                if(f!=null&&f.bleList&&!p.hasThrowable())f.replay.remember((ScanResult)p.thisObject,null);
            }
        });
        getter(ScanRecord.class,"getDeviceName",8);
        getter(BluetoothDevice.class,"getName",8);
        getter(BluetoothDevice.class,"getAddress",9);
        getter(ScanResult.class,"getRssi",10);
    }
}
