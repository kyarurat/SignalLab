package top.kyarurat.signallab;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A saved activation has one seed and one monotonic time origin. No process needs
 * to store a mutable walk, send ticks over IPC, or keep an Activity running.
 * All callers sample the same point for the same elapsed time, even after gaps.
 */
final class MotionModel {
    static final double EARTH_METERS=6371008.8;
    final String mode;
    final double radius,centerLat,centerLon;
    final int intervalMs,periodMs,focus;
    final long start;
    private final long seed;
    private final Point offset;
    private volatile Fix cached;

    static final class Fix {
        final double lat,lon,meters;
        final long tick;
        Fix(double lat,double lon,double meters,long tick){
            this.lat=lat;this.lon=lon;this.meters=meters;this.tick=tick;
        }
    }
    private static final class Point {
        final double north,east;
        Point(double n,double e){north=n;east=e;}
    }
    private static final Point CENTER=new Point(0,0);

    private static double number(JSONObject v,String key,double min,double max,double fallback,boolean integer)
            throws JSONException{
        if(!v.has(key))return fallback;
        Object field=v.get(key);
        if(!(field instanceof Number))throw new JSONException(key);
        double n=((Number)field).doubleValue();
        if(!(n>=min && n<=max) || (integer && n!=Math.rint(n)))throw new JSONException(key);
        return n;
    }
    // Do not accept time origins or seeds supplied by an editor. A new activation,
    // new center or new settings start a path. Editing unrelated channels does not.
    static void configure(JSONObject gps,JSONObject options,JSONObject previous,long now)throws JSONException{
        gps.remove("motion");
        if(options==null)return;
        JSONObject clean=options(options);
        String mode=clean.getString("mode");
        // Keep legacy/default fixed configurations byte-compatible.
        if("fixed".equals(mode))return;
        JSONObject old=previous==null?null:previous.optJSONObject("motion");
        boolean keep=old!=null && gps.optBoolean("on") && previous.optBoolean("on") &&
                gps.getDouble("lat")==previous.getDouble("lat") && gps.getDouble("lon")==previous.getDouble("lon") &&
                mode.equals(old.optString("mode")) && old.has("seed") && old.has("start");
        for(String key:new String[]{"radius","intervalMs","periodMs","focus"})
            keep=keep && old.optDouble(key)==clean.getDouble(key);
        // Keep all integers exactly representable by the Web editor, including the seed.
        clean.put("seed",keep?old.getLong("seed"):ThreadLocalRandom.current().nextLong(1L<<52))
             .put("start",keep?old.getLong("start"):now);
        gps.put("motion",clean);
    }

    static JSONObject options(JSONObject options)throws JSONException{
        String mode=options.getString("mode");
        if(!"fixed".equals(mode) && !"offset".equals(mode) && !"drift".equals(mode))
            throw new JSONException("mode");
        return new JSONObject().put("mode",mode)
            .put("radius",number(options,"radius",0.1,1000,5,false))
            .put("intervalMs",(int)number(options,"intervalMs",500,60000,1000,true))
            .put("periodMs",(int)number(options,"periodMs",2000,120000,10000,true))
            .put("focus",(int)number(options,"focus",0,3,2,true));
    }

    static boolean shift(JSONObject gps,long delta,boolean reboot)throws JSONException{
        JSONObject o=gps.optJSONObject("motion");
        if(o==null || !gps.optBoolean("on") || (!reboot && !"drift".equals(o.optString("mode"))))return false;
        long start=Math.max(0,o.optLong("start",0));
        o.put("start",reboot || delta<0 || start>Long.MAX_VALUE-delta?0L:start+delta);
        return true;
    }

    static MotionModel from(JSONObject gps)throws JSONException{return new MotionModel(gps);}
    private MotionModel(JSONObject gps)throws JSONException{
        centerLat=gps.getDouble("lat");centerLon=gps.getDouble("lon");
        JSONObject o=gps.optJSONObject("motion");
        if(o==null)o=new JSONObject();
        mode=o.optString("mode","fixed");
        double r=o.optDouble("radius",5);
        radius=r>=0.1 && r<=1000?r:5;
        int interval=o.optInt("intervalMs",1000),period=o.optInt("periodMs",10000),bias=o.optInt("focus",2);
        intervalMs=interval>=500 && interval<=60000?interval:1000;
        periodMs=period>=2000 && period<=120000?period:10000;
        focus=bias>=0 && bias<=3?bias:2;
        start=Math.max(0,o.optLong("start",0));
        seed=o.optLong("seed",0);
        offset="offset".equals(mode)?target(1):null;
    }

    private Point target(long index){
        if(index==0)return CENTER;
        // The square root produces a uniform area density in a disc. Higher
        // powers bias destinations toward its center. Never accumulate error.
        Random rng=new Random(seed+index*0x9e3779b97f4a7c15L);
        double angle=rng.nextDouble()*(2*Math.PI);
        double power=focus==0?0.5:focus==1?0.75:focus==2?1.0:1.5;
        double r=radius*Math.pow(rng.nextDouble(),power);
        return new Point(r*Math.cos(angle),r*Math.sin(angle));
    }
    private Point position(long elapsed){
        if(offset!=null)return offset;
        if(!"drift".equals(mode))return CENTER;
        long segment=elapsed/periodMs;
        double u=(elapsed%periodMs)/(double)periodMs;
        double mix=u*u*(3-2*u);
        Point a=target(segment),b=target(segment+1);
        return new Point(a.north+(b.north-a.north)*mix,a.east+(b.east-a.east)*mix);
    }

    Fix sample(long elapsedMs){
        long tick=Math.max(0,elapsedMs-start)/intervalMs;
        Fix previous=cached;
        if(previous!=null && previous.tick==tick)return previous;
        Point p=position(tick*intervalMs);
        double meters=Math.hypot(p.north,p.east);
        Fix next;
        if(meters==0)next=new Fix(centerLat,centerLon,0,tick);
        else{
            // Rotate the unit vector toward the local tangent. atan2 stays
            // defined near both poles and we wrap at the antimeridian.
            double phi=Math.toRadians(centerLat),arc=meters/EARTH_METERS;
            double axial=Math.cos(arc),scale=Math.sin(arc)/meters;
            double x=Math.cos(phi)*axial-Math.sin(phi)*p.north*scale;
            double y=p.east*scale;
            double z=Math.sin(phi)*axial+Math.cos(phi)*p.north*scale;
            double lat=Math.toDegrees(Math.atan2(z,Math.hypot(x,y)));
            double lon=centerLon+Math.toDegrees(Math.atan2(y,x));
            if(lon>180)lon-=360;
            if(lon< -180)lon+=360;
            next=new Fix(lat,lon,meters,tick);
        }
        cached=next;
        return next;
    }

    static JSONObject describe(JSONObject gps,long now)throws JSONException{
        if(!gps.getBoolean("on"))return null;
        MotionModel m=from(gps);
        Fix f=m.sample(now);
        return new JSONObject().put("mode",m.mode).put("centerLat",m.centerLat).put("centerLon",m.centerLon)
            .put("radius","fixed".equals(m.mode)?0:m.radius).put("intervalMs",m.intervalMs)
            .put("periodMs",m.periodMs).put("focus",m.focus).put("start",m.start)
            .put("lat",f.lat).put("lon",f.lon).put("meters",f.meters).put("tick",f.tick)
            .put("fallback",gps.optBoolean("fallback"));
    }
}
