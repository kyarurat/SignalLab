package top.kyarurat.signallab;

import org.json.JSONException;
import org.json.JSONObject;

final class MotionCheck {
    static int checks;
    static void check(boolean value,String context) {
        if(!value)throw new AssertionError(context);
        checks++;
    }
    static JSONObject center(double lat,double lon)throws Exception{
        return new JSONObject(PanelProvider.DEFAULTS).getJSONObject("gps").put("on",true).put("lat",lat).put("lon",lon);
    }
    static JSONObject options(String mode)throws Exception{
        return new JSONObject().put("mode",mode);
    }
    static JSONObject copy(JSONObject a)throws Exception{return new JSONObject(a.toString());}
    static double meters(double a,double b,MotionModel.Fix f){
        double x=Math.sin(Math.toRadians(f.lat-a)*.5),y=Math.sin(Math.toRadians(f.lon-b)*.5);
        double d=x*x+Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(f.lat))*y*y;
        return 2*6371008.8*Math.asin(Math.sqrt(d));
    }
    static void invalid(JSONObject args)throws Exception{
        try{MotionModel.configure(center(0,0),args,null,0);}
        catch(JSONException expected){checks++;return;}
        throw new AssertionError("accepted invalid options: "+args);
    }
    static void same(MotionModel.Fix a,MotionModel.Fix b){
        check(a.lat==b.lat && a.lon==b.lon && a.meters==b.meters,"simultaneous reads");
    }
    static void geometry()throws Exception{
        for(double lat:new double[]{0,39.9,89.999999,-89.999999,-90,90}){
            for(double radius:new double[]{.1,5,1000}){
                for(int focus=0;focus<4;focus++){
                    double lon=lat>0?179.999999:-179.999999;
                    JSONObject gps=center(lat,lon);
                    MotionModel.configure(gps,options("drift").put("focus",focus).put("radius",radius)
                            .put("intervalMs",500).put("periodMs",10000),null,700);
                    gps.getJSONObject("motion").put("seed",1234567);
                    MotionModel a=MotionModel.from(gps),b=MotionModel.from(copy(gps));
                    MotionModel.Fix prev=a.sample(700);
                    check(prev.lat==lat && prev.lon==lon,"starts at the anchor");
                    for(int t=0;t<=1000;t++){
                        long now=700+t*500L;
                        MotionModel.Fix f=a.sample(now);
                        double d=meters(lat,lon,f);
                        check(d<=radius+.000001 && Math.abs(d-f.meters)<.000001,"great circle bound");
                        check(f.tick==t && Math.abs(f.lat)<=90 && Math.abs(f.lon)<=180,"valid coordinates");
                        // Smoothstep's maximum derivative is 1.5, endpoints at most two radii apart.
                        check(meters(prev.lat,prev.lon,f)<=radius*3/20+.000001,"continuous path");
                        same(f,b.sample(now+499));
                        prev=f;
                    }
                    same(a.sample(123456789000L),b.sample(123456789000L));
                }
            }
        }
    }
    static void lifecycle()throws Exception{
        JSONObject g=center(23,110);
        MotionModel old=MotionModel.from(g);
        check("fixed".equals(old.mode) && old.sample(20000).meters==0,"old fixed");
        JSONObject opts=options("offset").put("seed",-123).put("start",-1);
        MotionModel.configure(g,opts,null,1700);
        check(g.getJSONObject("motion").getLong("start")==1700 &&
            g.getJSONObject("motion").getLong("seed")>=0,"client clock and seed ignored");
        MotionModel a=MotionModel.from(g);
        check(a.intervalMs==1000 && a.radius==5 && a.periodMs==10000 && a.focus==2,"defaults");
        same(a.sample(1700),MotionModel.from(copy(g)).sample(32000400));
        JSONObject edit=copy(g).put("accuracy",45);
        MotionModel.configure(edit,opts,g,9999);
        same(a.sample(9999),MotionModel.from(edit).sample(9999));
        edit.put("on",false);
        check(MotionModel.describe(edit,10000)==null,"disabled");
        MotionModel.configure(g,opts,edit,22000);
        check(MotionModel.from(g).start==22000,"reactivation");
        MotionModel.shift(g,0,true);
        check(MotionModel.from(g).start==0,"offset reboot");
        MotionModel.configure(g,options("drift"),null,10000);
        MotionModel.Fix before=MotionModel.from(g).sample(13515);
        MotionModel.shift(g,12000,false);
        same(before,MotionModel.from(g).sample(25515));
        MotionModel.shift(g,0,true);
        check(MotionModel.from(g).start==0,"new boot");
        MotionModel.configure(g,options("fixed"),null,10);
        check(!g.has("motion"),"fixed legacy form");
        invalid(options("unknown"));
        for(Object[] v:new Object[][]{{"radius",.099},{"radius",1000.1},{"intervalMs",499},{"intervalMs",60001},
            {"intervalMs",500.5},{"periodMs",1999},{"periodMs",120001},{"focus",4},{"focus",-1},
            {"focus",1.2},{"radius","5"},{"radius",JSONObject.NULL}})invalid(options("drift").put((String)v[0],v[1]));
        MotionModel.configure(g,options("drift").put("intervalMs",60000).put("periodMs",120000),null,0);
        check(MotionModel.from(g).sample(59999).meters==0,"maximum period and interval");
    }
    static void profiles()throws Exception{
        SharedPreferences prefs=new SharedPreferences();
        JSONObject data=new JSONObject().put("gps",center(20,110));
        String record=new JSONObject().put("data",data).toString();
        prefs.put(Environments.key(1),record);
        JSONObject shared=Environments.config(1,data,null);
        JSONObject edited=new JSONObject(PanelProvider.DEFAULTS);
        edited.put("gps",copy(shared.getJSONObject("gps")));
        MotionModel.configure(edited.getJSONObject("gps"),options("drift"),null,1000);
        Environments.retainLists(shared,edited);
        check(edited.getInt("slot")==1 && edited.getJSONObject("replay").getBoolean("gps"),"retain shared GPS-only slot");
        AppProfiles p=new AppProfiles().bind("a",shared).applyGps("a",edited.getJSONObject("gps"));
        check(p.effective("a",edited,false).getJSONObject("replay").getBoolean("gps"),"retain bound slot");
        JSONObject second=center(33,116);
        MotionModel.configure(second,options("offset"),null,1234);
        p=p.applyGps("b",second);
        MotionModel.Fix anchor=MotionModel.from(edited.getJSONObject("gps")).sample(7800);
        for(String name:new String[]{"c","d","a","b"}){
            JSONObject cfg=p.effective(name,edited,false);
            JSONObject sent=new JSONObject(Environments.wireConfig(prefs,cfg,true,true,true)).getJSONObject("gps");
            if(name.equals("b"))check(MotionModel.from(sent).centerLat==33,"independent app");
            else same(anchor,MotionModel.from(sent).sample(7800));
            JSONObject paused=p.effective(name,edited,true);
            JSONObject hidden=new JSONObject(Environments.wireConfig(prefs,paused,true,true,true)).getJSONObject("gps");
            check(!hidden.has("motion") && !hidden.getBoolean("on"),"no motion data while paused");
        }
        AppProfiles restored=new AppProfiles(p.serialize()).shiftMotion(22222,false);
        same(anchor,MotionModel.from(restored.effective("a",shared,false).getJSONObject("gps")).sample(7800+22222));
        check(record.equals(prefs.get(Environments.key(1))),"saved snapshot unchanged");
    }
    public static void main(String[] args)throws Exception{
        geometry();lifecycle();profiles();
        System.out.println("PASS "+checks+" motion checks for radius, poles, date line, smoothness, shared clock, snapshots and activation");
    }
}
