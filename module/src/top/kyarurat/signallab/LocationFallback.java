package top.kyarurat.signallab;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.*;
import android.os.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * In-process fallback for the API 31+ LocationManager listener path. Android still
 * creates every real request; permission, AppOps, process state and background
 * location access are checked again before a synthetic fix is delivered. Never
 * registers a system test provider.
 */
@SuppressWarnings("deprecation")
final class LocationFallback {
    static final String TAG="top.kyarurat.signallab.synthetic";
    private static final long WAIT_MS=1500;
    private static final int OWN_LIMIT=256;
    private static final List<WeakReference<Stream>> streams=new ArrayList<>();
    private static final List<WeakReference<Location>> own=new ArrayList<>();
    private static final WeakHashMap<CancellationSignal,List<CancellationSignal>> cancelLinks=new WeakHashMap<>();
    private static volatile Handler worker;
    private static volatile Context application;

    static void start(Context context,Handler handler){
        application=context;
        worker=handler;
    }
    static boolean simulated(Location l){
        if(l==null)return false;
        // Hidden pairs are still known by identity inside this process, without
        // putting anything in the Location that the target application can inspect.
        synchronized(own){
            for(Iterator<WeakReference<Location>> it=own.iterator();it.hasNext();){
                Location value=it.next().get();
                if(value==null)it.remove(); else if(value==l)return true;
            }
        }
        try { return l.isMock() && l.getExtras()!=null && l.getExtras().getBoolean(TAG,false); }
        catch(RuntimeException invalid){return false;}
    }
    private static void remember(Location l){
        synchronized(own){
            own.removeIf(ref->ref.get()==null);
            // List.removeFirst/addLast were added in API 35. This module also runs on API 31–34.
            if(own.size()>=OWN_LIMIT)own.remove(0);
            own.add(new WeakReference<>(l));
        }
    }
    private static boolean supported(String provider){
        return "gps".equals(provider)||"network".equals(provider)||"fused".equals(provider);
    }
    private static boolean foregroundLike(){
        try {
            ActivityManager.RunningAppProcessInfo state=new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(state);
            int importance=state.importance;
            return importance<=ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                    || importance==ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
        } catch(RuntimeException|LinkageError unknown){return false;}
    }
    private static boolean permitted(LocationManager manager,String provider){
        Context app=application;
        if(app==null || !supported(provider))return false;
        try {
            boolean fine=app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;
            boolean coarse=app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED;
            if(!manager.isLocationEnabled() || !manager.isProviderEnabled(provider))return false;
            AppOpsManager ops=app.getSystemService(AppOpsManager.class);
            if(ops==null)return false;
            int uid=android.os.Process.myUid();
            String pkg=app.getPackageName();
            int fineMode=ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_FINE_LOCATION,uid,pkg);
            int coarseMode=ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_COARSE_LOCATION,uid,pkg);
            boolean background=app.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)==PackageManager.PERMISSION_GRANTED;
            return LocationAccess.allowed(provider,fine,coarse,fineMode,coarseMode,foregroundLike(),
                    background,app.getApplicationInfo().targetSdkVersion);
        } catch(RuntimeException denied){return false;}
    }
    private static Location fix(Hooks.Frame frame,String provider,String route){
        Location loc=new Location(provider);
        long stamp=SystemClock.elapsedRealtimeNanos();
        MotionModel.Fix point=frame.motion.sample(stamp/1000000L);
        loc.setLatitude(point.lat);
        loc.setLongitude(point.lon);
        loc.setAccuracy((Float)frame.overrides[2]);
        loc.setTime(System.currentTimeMillis());
        loc.setElapsedRealtimeNanos(stamp);
        loc.setMock(frame.mockMarker);
        if(frame.mockMarker){
            Bundle flags=new Bundle();
            flags.putBoolean(TAG,true);
            loc.setExtras(flags);
        } else loc.setExtras(null);
        remember(loc);
        frame.synthetic(provider,route,point);
        return loc;
    }

    /** Forward cancellation by hooking cancel(), without replacing the caller's listener. */
    private static void cancelFor(CancellationSignal caller){
        List<CancellationSignal> copy;
        synchronized(cancelLinks){
            List<CancellationSignal> linked=cancelLinks.remove(caller);
            if(linked==null || linked.isEmpty())return;
            copy=new ArrayList<>(linked);
        }
        for(CancellationSignal request:copy) try{request.cancel();}catch(RuntimeException ignored){ }
    }
    private static void watch(CancellationSignal caller,CancellationSignal system){
        if(caller==null)return;
        synchronized(cancelLinks){
            List<CancellationSignal> linked=cancelLinks.get(caller);
            if(linked==null){linked=new ArrayList<>();cancelLinks.put(caller,linked);}
            linked.add(system);
        }
        if(caller.isCanceled())cancelFor(caller);
    }
    private static void unwatch(CancellationSignal caller,CancellationSignal system){
        if(caller==null)return;
        synchronized(cancelLinks){
            List<CancellationSignal> linked=cancelLinks.get(caller);
            if(linked==null)return;
            linked.remove(system);
            if(linked.isEmpty())cancelLinks.remove(caller);
        }
    }

    /** Also runs while the first configuration is loading. The original registrations
     * must survive switching the feature on and off without restarting the app. */
    static void tick(){
        List<Registration> copy=new ArrayList<>();
        synchronized(streams) {
            Iterator<WeakReference<Stream>> it=streams.iterator();
            while(it.hasNext()){
                Stream stream=it.next().get();
                if(stream==null||stream.current==null)it.remove();
                else if(stream.current.ready)copy.add(stream.current);
            }
        }
        for(Registration registration:copy)registration.pump();
    }
    private static Stream lookup(LocationListener listener,String provider){
        synchronized(streams){
            for(WeakReference<Stream> ref:streams){
                Stream s=ref.get();
                if(s!=null&&s.current!=null&&s.target==listener&&s.provider.equals(provider))return s;
            }
        }
        return null;
    }
    // Android replaces requests by (listener, provider). Preserve that transport identity
    // even across re-registration. Only the request state and its queued work change.
    private static final class Stream implements LocationListener {
        final LocationListener target;
        final String provider;
        volatile Registration current;
        Stream(LocationListener listener,String provider){
            target=listener;this.provider=provider;
        }
        @Override public void onLocationChanged(Location l){
            Registration r=current;
            if(r!=null)r.receive(l,null);
        }
        @Override public void onLocationChanged(List<Location> list){
            Registration r=current;
            if(r!=null)r.receive(null,list);
        }
        @Override public void onStatusChanged(String p,int status,Bundle e){if(current!=null)target.onStatusChanged(p,status,e);}
        @Override public void onProviderEnabled(String p){if(current!=null)target.onProviderEnabled(p);}
        @Override public void onProviderDisabled(String p){if(current!=null)target.onProviderDisabled(p);}
        @Override public void onFlushComplete(int id){if(current!=null)target.onFlushComplete(id);}
    }
    private static final class Registration {
        final Stream stream;
        final LocationManager manager;
        private final Executor executor;
        private final long interval,expires;
        private final float distance;
        // Guarded by streams. Previous is held only while a replacement might fail.
        private Registration previous;
        private boolean ready,failed;
        private long nextAt;
        private int left;
        private double lastLat,lastLon;
        private boolean delivered,queued;
        Registration(Stream stream,LocationManager lm,Executor ex,LocationRequest request){
            this.stream=stream;
            manager=lm;
            long now=SystemClock.elapsedRealtime();
            executor=ex;
            interval=Math.max(1000,Math.max(request.getIntervalMillis(),request.getMinUpdateIntervalMillis()));
            long duration=request.getDurationMillis();
            expires=duration>=Long.MAX_VALUE-now?Long.MAX_VALUE:now+duration;
            distance=request.getMinUpdateDistanceMeters();
            left=request.getMaxUpdates();
            nextAt=now+WAIT_MS;
        }
        private void unregister(){
            try{manager.removeUpdates(stream);}catch(RuntimeException ignored){}
        }
        private void finish(){
            synchronized(streams){
                if(stream.current!=this)return;
                stream.current=null;
                if(!ready)return; // registration hook will clean up after the OS call
            }
            unregister();
        }
        void receive(Location single,List<Location> batch){
            int n=batch==null?1:batch.size();
            boolean done;
            synchronized(this){
                if(stream.current!=this || n==0 || left<=0)return;
                long lastReal=SystemClock.elapsedRealtime();
                long gap=interval>Long.MAX_VALUE/2?Long.MAX_VALUE:Math.max(3500,interval*2);
                nextAt=gap>=Long.MAX_VALUE-lastReal?Long.MAX_VALUE:lastReal+gap;
                // Count real fixes even if an immediate callback beats the registration return.
                n=Math.min(n,left);
                left-=n;
                done=left==0;
            }
            try{
                if(stream.current!=this)return;
                if(batch==null)stream.target.onLocationChanged(single);
                else stream.target.onLocationChanged(n==batch.size()?batch:new ArrayList<>(batch.subList(0,n)));
            }finally{if(done)finish();}
        }
        private boolean due(long now,Hooks.Frame f){
            if(stream.current!=this || left<=0 || now<nextAt || now>=expires || f==null || interval==Long.MAX_VALUE)return false;
            if(delivered && distance>0){
                float[] delta=new float[1];
                MotionModel.Fix point=f.motion.sample(now);
                Location.distanceBetween(lastLat,lastLon,point.lat,point.lon,delta);
                if(delta[0]<distance)return false;
            }
            return true;
        }
        void pump(){
            long now=SystemClock.elapsedRealtime();
            if(now>=expires){finish();return;}
            synchronized(this){
                if(queued || !due(now,Hooks.fallback()))return;
                queued=true;
            }
            try{executor.execute(this::send);}
            catch(RuntimeException stopped){synchronized(this){queued=false;}}
        }
        private void send(){
            boolean done;
            Location loc;
            synchronized(this){
                queued=false;
                Hooks.Frame f=Hooks.fallback();
                long now=SystemClock.elapsedRealtime();
                if(!due(now,f)||!permitted(manager,stream.provider)||stream.current!=this)return;
                loc=fix(f,stream.provider,"监听");
                nextAt=interval>=Long.MAX_VALUE-now?Long.MAX_VALUE:now+interval;
                MotionModel.Fix point=f.motion.sample(loc.getElapsedRealtimeNanos()/1000000L);
                lastLat=point.lat;
                lastLon=point.lon;
                delivered=true;
                done=--left==0;
            }
            // Never hold the registry or request lock while calling application code.
            try{if(stream.current==this)stream.target.onLocationChanged(loc);}
            finally{if(done)finish();}
        }
    }

    private static final class OneFix implements Consumer<Location>, Runnable {
        private final AtomicReference<Consumer<Location>> receiver;
        private final CancellationSignal cancellation;
        final CancellationSignal systemRequest=new CancellationSignal();
        private final Executor executor;
        private final LocationManager manager;
        private final String provider;
        OneFix(LocationManager lm,String p,CancellationSignal signal,Executor ex,Consumer<Location> consumer){
            receiver=new AtomicReference<>(consumer);
            cancellation=signal;executor=ex;manager=lm;provider=p;
            if(signal!=null)watch(signal,systemRequest);
        }
        boolean cancelled(){return cancellation!=null && cancellation.isCanceled();}
        void discard(){
            receiver.set(null);
            unwatch(cancellation,systemRequest);
            try{systemRequest.cancel();}catch(RuntimeException ignored){ }
        }
        @Override public void accept(Location actual){
            // Called through the app's executor by the OS.
            Consumer<Location> target=receiver.getAndSet(null);
            unwatch(cancellation,systemRequest);
            if(target==null || cancelled())return;
            Hooks.Frame f=Hooks.fallback();
            if(actual==null && f!=null && permitted(manager,provider))actual=fix(f,provider,"单次");
            target.accept(actual);
        }
        @Override public void run(){
            if(cancelled()){discard();return;}
            if(receiver.get()==null||Hooks.fallback()==null)return;
            try {
                executor.execute(()->{
                    if(cancelled()){discard();return;}
                    Hooks.Frame f=Hooks.fallback();
                    if(f==null || receiver.get()==null || !permitted(manager,provider))return;
                    Consumer<Location> dest=receiver.getAndSet(null);
                    if(dest==null)return;
                    // Stop waiting for the OS fix, without cancelling the caller's token.
                    unwatch(cancellation,systemRequest);
                    try{systemRequest.cancel();}catch(RuntimeException ignored){}
                    if(!cancelled())dest.accept(fix(f,provider,"单次"));
                });
            } catch(RuntimeException stopped){ /* rejected executor, leave real call intact */ }
        }
    }

    static void install(){
        // Handle the final public overload only. The looper and single-update forms
        // delegate here, so each listener gets only one synthetic update per period.
        XposedHelpers.findAndHookMethod(LocationManager.class,"requestLocationUpdates",
            String.class,LocationRequest.class,Executor.class,LocationListener.class,new XC_MethodHook(){
                private final Map<MethodHookParam,Registration> pending=new WeakHashMap<>();
                @Override protected void beforeHookedMethod(MethodHookParam p){
                    String provider=(String)p.args[0];
                    LocationListener target=(LocationListener)p.args[3];
                    if(!supported(provider)||target==null||target instanceof Stream||p.args[1]==null||p.args[2]==null)return;
                    synchronized(streams){
                        Stream s=lookup(target,provider);
                        if(s==null){
                            s=new Stream(target,provider);
                            streams.add(new WeakReference<>(s));
                        }
                        Registration r=new Registration(s,(LocationManager)p.thisObject,
                                (Executor)p.args[2],(LocationRequest)p.args[1]);
                        pending.put(p,r);
                        r.previous=s.current;
                        s.current=r;
                        p.args[3]=s;
                    }
                }
                @Override protected void afterHookedMethod(MethodHookParam p){
                    Registration r;
                    synchronized(streams){
                        r=pending.remove(p);
                        if(r==null)return;
                        Stream s=r.stream;
                        if(p.hasThrowable()){
                            r.failed=true;
                            while(s.current!=null && s.current.failed)s.current=s.current.previous;
                            return;
                        }
                        r.previous=null;
                        r.ready=true;
                        if(s.current!=null)return;
                    }
                    // An immediate callback spent the budget or removed the listener during registration.
                    r.unregister();
                }
            });
        XposedHelpers.findAndHookMethod(LocationManager.class,"removeUpdates",LocationListener.class,new XC_MethodHook(){
            @Override protected void beforeHookedMethod(MethodHookParam p){
                if(p.args[0] instanceof Stream)return;
                List<Registration> removed=new ArrayList<>();
                synchronized(streams){
                    for(WeakReference<Stream> ref:streams){
                        Stream s=ref.get();
                        if(s!=null && s.current!=null && s.target==p.args[0]){
                            removed.add(s.current);
                            s.current=null;
                        }
                    }
                }
                for(Registration r:removed)r.unregister();
            }
        });
        XposedHelpers.findAndHookMethod(LocationManager.class,"requestFlush",String.class,
            LocationListener.class,int.class,new XC_MethodHook(){
                @Override protected void beforeHookedMethod(MethodHookParam p){
                    Stream s=lookup((LocationListener)p.args[1],(String)p.args[0]);
                    if(s!=null)p.args[1]=s;
                }
            });
        XposedHelpers.findAndHookMethod(LocationManager.class,"getLastKnownLocation",String.class,new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam p){
                if(p.hasThrowable())return;
                Location old=(Location)p.getResult();
                if(old!=null && SystemClock.elapsedRealtimeNanos()-old.getElapsedRealtimeNanos()<30_000_000_000L)return;
                Hooks.Frame f=Hooks.fallback();
                String provider=(String)p.args[0];
                if(f!=null&&permitted((LocationManager)p.thisObject,provider))p.setResult(fix(f,provider,"缓存查询"));
            }
        });
        installSingleRequest();
    }

    private static void installSingleRequest(){
        // Never replace the caller's cancellation token without a working forwarding hook.
        XC_MethodHook.Unhook forwarding=null;
        try {
            forwarding=XposedHelpers.findAndHookMethod(CancellationSignal.class,"cancel",new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam p){
                    cancelFor((CancellationSignal)p.thisObject);
                }
            });
            if(forwarding!=null && hookCurrentLocation()!=null)return;
        } catch(Throwable unavailable){
            // The stream and last-known-location hooks are independent of this pair.
        }
        if(forwarding!=null)forwarding.unhook();
        XposedBridge.log("SignalLab: single-fix hooks unavailable, using system getCurrentLocation");
    }

    private static XC_MethodHook.Unhook hookCurrentLocation(){
        return XposedHelpers.findAndHookMethod(LocationManager.class,"getCurrentLocation",String.class,
            LocationRequest.class,CancellationSignal.class,Executor.class,Consumer.class,new XC_MethodHook(){
                @SuppressWarnings("unchecked")
                @Override protected void beforeHookedMethod(MethodHookParam p){
                    String provider=(String)p.args[0];
                    if(!supported(provider)||p.args[4]==null || p.args[3]==null)return;
                    OneFix one=new OneFix((LocationManager)p.thisObject,provider,(CancellationSignal)p.args[2],
                        (Executor)p.args[3],(Consumer<Location>)p.args[4]);
                    p.args[2]=one.systemRequest;
                    p.args[4]=one;
                }
                @Override protected void afterHookedMethod(MethodHookParam p){
                    if(!(p.args[4] instanceof OneFix))return;
                    OneFix one=(OneFix)p.args[4];
                    if(p.hasThrowable())one.discard();
                    else if(worker!=null)worker.postDelayed(one,WAIT_MS);
                }
            });
    }
}
