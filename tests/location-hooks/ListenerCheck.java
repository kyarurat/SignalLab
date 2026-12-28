import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.Executor;

/** Production listener lifecycle, with a deterministic clock and fake Android delivery. */
class ListenerCheck {
    private static final long WAIT_MS=1500;
    private static final List<WeakReference<Stream>> streams=new ArrayList<>();
    static class SystemClock {
        static long now;
        static long elapsedRealtime(){return now;}
    }
    static class LocationRequest {
        int max;
        LocationRequest(int count){max=count;}
        int getMaxUpdates(){return max;}
        long getDurationMillis(){return Long.MAX_VALUE;}
        long getIntervalMillis(){return 1000;}
        long getMinUpdateIntervalMillis(){return 1000;}
        float getMinUpdateDistanceMeters(){return 0;}
    }
    static class Location {
        long getElapsedRealtimeNanos(){return SystemClock.now*1000000L;}
        static void distanceBetween(double a,double b,double c,double d,float[] out){}
    }
    static class Bundle {}
    interface LocationListener {
        void onLocationChanged(Location loc);
        default void onLocationChanged(List<Location> batch){batch.forEach(this::onLocationChanged);}
        default void onStatusChanged(String p,int status,Bundle e){}
        default void onProviderEnabled(String p){}
        default void onProviderDisabled(String p){}
        default void onFlushComplete(int id){}
    }
    static class LocationManager {
        final Set<LocationListener> removed=new HashSet<>();
        void removeUpdates(LocationListener listener){removed.add(listener);}
    }
    static class MotionModel {
        static class Fix {double lat,lon;}
        Fix sample(long now){return new Fix();}
    }
    static class Hooks {
        static class Frame {MotionModel motion=new MotionModel();}
        static Frame fallback(){return new Frame();}
    }
    static class XC_MethodHook {
        static class MethodHookParam {
            Object thisObject;
            Object[] args;
            boolean failed;
            boolean hasThrowable(){return failed;}
        }
        protected void beforeHookedMethod(MethodHookParam p){}
        protected void afterHookedMethod(MethodHookParam p){}
    }
    static class XposedHelpers {
        static final Map<String,XC_MethodHook> callbacks=new HashMap<>();
        static void findAndHookMethod(Class<?> cls,String name,Object... args){
            callbacks.put(name,(XC_MethodHook)args[args.length-1]);
        }
    }
    static boolean supported(String p){return "gps".equals(p)||"network".equals(p);}
    static boolean permitted(LocationManager manager,String provider){return true;}
    static Location fix(Hooks.Frame f,String provider,String route){return new Location();}

    // PRODUCTION_METHODS

    static final LocationManager manager=new LocationManager();
    static final Executor direct=Runnable::run;
    static int checks;
    static void check(boolean condition,String message){
        if(!condition)throw new AssertionError(message);
        checks++;
    }
    static class Listener implements LocationListener {
        int count;
        boolean stop;
        @Override public void onLocationChanged(Location l){
            count++;
            if(stop)remove(this);
        }
    }
    static XC_MethodHook.MethodHookParam before(String name,Object... args){
        XC_MethodHook.MethodHookParam p=new XC_MethodHook.MethodHookParam();
        p.thisObject=manager;
        p.args=args;
        XposedHelpers.callbacks.get(name).beforeHookedMethod(p);
        return p;
    }
    static XC_MethodHook.MethodHookParam begin(Listener app,String provider,int max,Executor executor){
        return before("requestLocationUpdates",provider,new LocationRequest(max),executor,app);
    }
    static Stream end(XC_MethodHook.MethodHookParam p,boolean failed){
        p.failed=failed;
        XposedHelpers.callbacks.get("requestLocationUpdates").afterHookedMethod(p);
        return (Stream)p.args[3];
    }
    static void remove(Listener target){before("removeUpdates",target);}
    static Object flush(Listener target,String provider){return before("requestFlush",provider,target,1).args[1];}
    static void advance(){SystemClock.now+=8000;tick();}
    static void immediate(){
        Listener app=new Listener();
        var request=begin(app,"gps",1,direct);
        Stream stream=(Stream)request.args[3];
        advance();
        check(app.count==0,"pending request must not generate deliveries");
        stream.onLocationChanged(new Location());
        end(request,false);
        stream.onLocationChanged(new Location());
        advance();
        check(app.count==1 && manager.removed.contains(stream),"immediate fix consumes maxUpdates=1");
        check(flush(app,"gps")==app,"exhausted request not resurrected");

        app=new Listener();
        app.stop=true;
        request=begin(app,"gps",5,direct);
        stream=(Stream)request.args[3];
        stream.onLocationChanged(new Location());
        end(request,false);
        advance();
        check(app.count==1 && flush(app,"gps")==app,"remove from inside first callback");
        check(manager.removed.contains(stream),"cancelled while registering releases transport");
        request=begin(app,"gps",5,direct);
        remove(app);
        stream=end(request,false);
        stream.onLocationChanged(new Location());
        advance();
        check(app.count==1 && manager.removed.contains(stream),"remove before original returns");
    }
    static void providers(){
        Listener app=new Listener();
        Stream gps=end(begin(app,"gps",4,direct),false);
        Stream network=end(begin(app,"network",4,direct),false);
        check(gps!=network && flush(app,"gps")==gps && flush(app,"network")==network,"separate providers");
        advance();
        check(app.count==2,"one delivery per provider");
        remove(app);
        gps.onLocationChanged(new Location());
        network.onLocationChanged(new Location());
        advance();
        check(app.count==2 && manager.removed.containsAll(List.of(gps,network)),"remove all providers");
    }
    static void replace(){
        Listener app=new Listener();
        List<Runnable> queue=new ArrayList<>();
        Stream first=end(begin(app,"gps",5,queue::add),false);
        advance();
        check(queue.size()==1,"queued once");
        Stream second=end(begin(app,"gps",2,direct),false);
        check(second==first,"same provider retains transport");
        advance();
        queue.remove(0).run();
        check(app.count==1,"old queued task cannot dispatch into replacement");
        second.onLocationChanged(List.of(new Location(),new Location()));
        advance();
        check(app.count==2 && flush(app,"gps")==app,"remaining budget limits real batch");

        Stream pending=end(begin(app,"gps",3,queue::add),false);
        advance();
        remove(app);
        queue.remove(0).run();
        check(app.count==2 && manager.removed.contains(pending),"queued task ignored after removal");
    }
    static void failure(){
        Listener app=new Listener();
        Stream failed=end(begin(app,"gps",5,direct),true);
        failed.onLocationChanged(new Location());
        advance();
        check(app.count==0 && flush(app,"gps")==app,"first registration failure leaves no request");
        Stream first=end(begin(app,"gps",2,direct),false);
        first.onLocationChanged(new Location());
        end(begin(app,"gps",5,direct),true);
        check(flush(app,"gps")==first,"failed replacement retains transport");
        advance();
        advance();
        check(app.count==2 && manager.removed.contains(first),"failed replacement preserves old budget");

        var earlier=begin(app,"gps",2,direct);
        var later=begin(app,"gps",3,direct);
        end(earlier,true);
        end(later,true);
        check(flush(app,"gps")==app,"overlapping failures cannot resurrect either registration");
        earlier=begin(app,"gps",2,direct);
        later=begin(app,"gps",1,direct);
        end(later,false);
        end(earlier,false);
        advance();
        advance();
        check(app.count==3 && flush(app,"gps")==app,"late completion cannot renew budget");
    }
    public static void main(String[] args){
        install();
        immediate();
        providers();
        replace();
        failure();
        System.out.println("PASS "+checks+" location listener lifecycle checks");
    }
}
