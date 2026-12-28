package top.kyarurat.signallab;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Restart a controller from preference values, including partial and interrupted writes. */
final class RecoveryCheck {
    private static final int BOOT=7;
    private static final long NOW=9000;
    private static int checks;
    private static void expect(boolean value,String label) {
        if(!value)throw new AssertionError(label);
        checks++;
    }
    private static JSONObject active(int lat)throws Exception {
        JSONObject cfg=new JSONObject(PanelProvider.DEFAULTS);
        cfg.getJSONObject("gps").put("on",true).put("lat",lat).put("fallback",true)
            .put("motion",new JSONObject("{mode:'drift',radius:5,intervalMs:1000,periodMs:10000,focus:2,seed:19,start:1000}"));
        cfg.getJSONObject("wifi").put("on",true).put("ssid","测试网络");
        return cfg;
    }
    private static Map<String,Object> valid()throws Exception {
        Map<String,Object> p=new HashMap<>();
        p.put("config",active(10).toString());
        p.put("profiles",new AppProfiles().applyGps("app.a",active(20).getJSONObject("gps"))
            .bind("app.b",active(30).put("slot",4)).serialize());
        p.put("profile.editor","app.a");
        p.put("mockMarker",true);
        p.put("motion.boot",BOOT);
        p.put("revision",17L);
        return p;
    }
    private static SavedConfig load(Map<String,Object> p)throws Exception {
        return new SavedConfig(p,true,true,BOOT,NOW);
    }
    private static JSONObject gps(SavedConfig saved,String name)throws Exception {
        return saved.profiles.effective(name,saved.config,false).getJSONObject("gps");
    }
    private static void checkOrigins(SavedConfig saved,long start)throws Exception {
        for(String app:new String[]{"","app.a","app.b"}) {
            JSONObject motion=gps(saved,app).getJSONObject("motion");
            expect(motion.getLong("start")==start && motion.getLong("seed")==19,"motion origin "+app);
        }
    }
    private static void settings()throws Exception {
        Map<String,Object> p=valid();
        SavedConfig saved=load(p);
        expect(!saved.changed && saved.revision==17 && saved.mockMarker && saved.editor.equals("app.a"),"valid metadata");
        expect(saved.config.toString().equals(p.get("config")) && saved.profiles.serialize().equals(p.get("profiles")),
            "valid values should not be rewritten");
        checkOrigins(saved,1000);
        SavedConfig legacy=new SavedConfig(p,false,false,BOOT,NOW);
        expect(legacy.editor.isEmpty() && !legacy.profiles.has("app.a") && !gps(legacy,"").getBoolean("fallback"),
            "unsupported features disabled");

        for(Object broken:new Object[]{"{","[]",42}) {
            p=valid();
            p.put("config",broken);
            saved=load(p);
            expect(saved.changed && !gps(saved,"").getBoolean("on") && gps(saved,"app.a").getInt("lat")==20,
                "lost shared configuration should spare profiles");
            p=valid();
            p.put("profiles",broken);
            saved=load(p);
            expect(saved.changed && !saved.profiles.has("app.a") && gps(saved,"").getInt("lat")==10,
                "lost profiles should spare shared configuration");
        }
        p=valid();
        p.put("revision","17");
        p.put("mockMarker",42);
        p.put("profile.editor",false);
        p.put("motion.boot","7");
        saved=load(p);
        expect(saved.changed && saved.revision==1 && saved.editor.isEmpty() && saved.mockMarker,"wrong preference types");
        p.put("revision",Long.MAX_VALUE);
        expect(load(p).revision==1,"revision overflow");

        JSONObject cfg=active(10).put("slot",1).put("wifiList",true)
            .put("replay",new JSONObject("{gps:true,connection:true,wifi:true}"));
        cfg.getJSONObject("wifi").put("rssi","-80");
        p=valid();
        p.put("config",cfg.toString());
        JSONObject profiles=new JSONObject((String)p.get("profiles")).put("invalid",false);
        profiles.getJSONObject("app.b").getJSONObject("snapshot").getJSONObject("gps").put("lat",98);
        p.put("profiles",profiles.toString());
        saved=load(p);
        JSONObject replay=saved.config.getJSONObject("replay");
        expect(saved.changed && !saved.config.getJSONObject("wifi").getBoolean("on") && !saved.config.has("wifiList")
            && !replay.getBoolean("wifi") && !replay.getBoolean("connection") && replay.getBoolean("gps"),
            "disable only the corrupt channel and its replay flags");
        expect(!saved.profiles.has("invalid") && gps(saved,"app.a").getInt("lat")==20,"preserve healthy binding");
        expect(saved.profiles.slot("app.b")==4 && !gps(saved,"app.b").getBoolean("on")
            && saved.profiles.effective("app.b",saved.config,false).getJSONObject("wifi").getBoolean("on"),
            "keep snapshot binding and other valid channels");
        for(Object bad:new Object[]{"4",4.5,11,0}){
            p=valid();
            p.put("config",active(10).put("slot",bad).put("wifiList",true).toString());
            profiles=new JSONObject((String)p.get("profiles"));
            profiles.getJSONObject("app.b").getJSONObject("snapshot").put("slot",bad);
            p.put("profiles",profiles.toString());
            saved=load(p);
            expect(!saved.config.has("slot") && !saved.config.has("wifiList") && saved.profiles.slot("app.b")==0,
                    "invalid slot cannot alias another snapshot");
            expect("follow".equals(saved.profiles.mode("app.b")) && gps(saved,"app.b").getBoolean("on")
                    && gps(saved,"app.b").getInt("lat")==10,"invalid snapshot must follow shared GPS");
        }
    }

    private static void brokenBindings()throws Exception {
        Map<String,Object> p=valid();
        JSONObject profiles=new JSONObject((String)p.get("profiles"));
        profiles.put("app.c",new JSONObject().put("snapshot",JSONObject.NULL));
        profiles.put("app.d",new JSONObject().put("snapshot","bad").put("gps",active(91).getJSONObject("gps")));
        for(boolean on:new boolean[]{true,false}){
            profiles.put(on?"app.e":"app.f",new JSONObject().put("snapshot",new JSONObject())
                    .put("gps",active(40).getJSONObject("gps").put("on",on)));
        }
        p.put("profiles",profiles.toString());
        SavedConfig saved=load(p);
        expect(saved.changed && !saved.profiles.has("app.c") && !saved.profiles.has("app.d"),
                "remove unusable bindings and persist the repair");
        for(boolean on:new boolean[]{true,false}){
            String app=on?"app.e":"app.f";
            expect("location".equals(saved.profiles.mode(app)) && gps(saved,app).getBoolean("on")==on
                    && gps(saved,app).getInt("lat")==40,"keep explicit GPS setting "+on);
        }
        p.put("profiles",saved.profiles.serialize());
        p.put("config",active(50).toString());
        saved=load(p);
        expect(!saved.changed && gps(saved,"app.c").getInt("lat")==50 && gps(saved,"app.d").getInt("lat")==50
                && gps(saved,"app.a").getInt("lat")==20 && saved.profiles.slot("app.b")==4,
                "after restart only the repaired followers pick up the shared GPS change");
    }

    private static void captureAndMotion()throws Exception {
        Map<String,Object> p=valid();
        p.put("capture.started",6000L);
        for(Object broken:new Object[]{"{","{on:true}",false}) {
            p.put("capture.gps",broken);
            SavedConfig saved=load(p);
            expect(saved.changed && gps(saved,"").getInt("lat")==10,"ignore damaged capture backup");
            checkOrigins(saved,1000);
        }
        p.put("capture.gps",active(40).getJSONObject("gps").toString());
        SavedConfig resumed=load(p);
        expect(resumed.changed && gps(resumed,"").getInt("lat")==40,"restore paused GPS");
        checkOrigins(resumed,4000);
        p.put("motion.boot",BOOT-1);
        checkOrigins(load(p),0);
        p.put("capture.started",NOW+100);
        p.put("motion.boot",BOOT);
        checkOrigins(load(p),1000);

        for(String key:new String[]{"start","seed","mode","radius","periodMs","focus"}) {
            JSONObject cfg=active(10);
            JSONObject motion=cfg.getJSONObject("gps").getJSONObject("motion");
            if("start".equals(key))motion.remove(key);
            else if("seed".equals(key) || "mode".equals(key))motion.put(key,"bad");
            else motion.put(key,-1);
            p=valid();
            p.put("config",cfg.toString());
            p.put("motion.boot",BOOT-1);
            SavedConfig saved=load(p);
            expect(saved.changed && !gps(saved,"").has("motion") && gps(saved,"").getInt("lat")==10
                && gps(saved,"app.a").getJSONObject("motion").getLong("start")==0,"recover motion "+key);
        }
        JSONObject gps=active(10).getJSONObject("gps"),motion=gps.getJSONObject("motion");
        motion.remove("start");
        expect(MotionModel.shift(gps,50,false) && motion.getLong("start")==50,"shift missing origin");
        motion.put("start",Long.MAX_VALUE);
        expect(MotionModel.shift(gps,1,false) && motion.getLong("start")==0,"shift overflow");
        for(int invalid:new int[]{0,-1,Integer.MIN_VALUE}){
            motion.put("intervalMs",invalid).put("periodMs",invalid);
            MotionModel model=MotionModel.from(gps);
            expect(model.intervalMs>0 && model.periodMs>0 && Double.isFinite(model.sample(NOW).lat),
                    "a malformed remote frame cannot cause division by zero");
        }
        for(String key:new String[]{"start","seed"}){
            JSONObject cfg=active(10);
            cfg.getJSONObject("gps").getJSONObject("motion").put(key,-0.5);
            p=valid();
            p.put("config",cfg.toString());
            expect(!gps(load(p),"").has("motion"),"invalid saved activation "+key);
        }
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    private static void slots()throws Exception {
        SharedPreferences store=new SharedPreferences();
        store.put(Environments.key(1),"{");
        store.put(Environments.key(2),"{data:[]}");
        // Android throws ClassCastException for a preference written with a different type.
        ((Map)store).put(Environments.key(3),17);
        store.put(Environments.key(4),"{data:{}}");
        String record="{name:'good',savedAt:50,data:{gps:{lat:40,lon:20,accuracy:10}}}";
        store.put(Environments.key(9),record);
        for(int i=1;i<=3;i++)expect(Environments.localDetails(store,i,1).has("error"),"bad slot "+i);
        JSONObject summary=Environments.describe(store,9);
        JSONArray slots=summary.getJSONArray("slots");
        expect(slots.length()==2 && slots.getJSONObject(0).getLong("savedAt")==0,"missing optional metadata");
        expect("good".equals(summary.getString("activeName")) && slots.getJSONObject(1).getInt("slot")==9
            && Environments.localDetails(store,9,1).getJSONObject("data").getJSONObject("gps").getInt("lat")==40
            && record.equals(store.get(Environments.key(9))),"damaged slots do not alter others");
    }

    private static String encode(String plain) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }
    private static void rejected(String body,boolean shell)throws Exception {
        try { PanelRequest.decode(body,shell); }
        catch(IllegalArgumentException | CharacterCodingException expected) { checks++; return; }
        throw new AssertionError("accepted malformed or oversized request");
    }
    private static void requests()throws Exception {
        final int limit=16*1024;
        expect(!PanelRequest.valid(null),"null body");
        rejected(null,false);
        rejected(null,true);
        rejected("!",true);
        rejected("_w",true); // 0xff is not UTF-8.
        for(String unit:new String[]{"x","中"}) {
            StringBuilder body=new StringBuilder("{\"op\":\"apply\",\"name\":\"");
            int remaining=limit-body.length()-2;
            int width=unit.getBytes(StandardCharsets.UTF_8).length;
            for(int n=0;n<remaining/width;n++)body.append(unit);
            for(int n=0;n<remaining%width;n++)body.append('x');
            String plain=body.append("\"}").toString(),encoded=encode(plain);
            expect(plain.getBytes(StandardCharsets.UTF_8).length==limit && encoded.length()==21846 && !encoded.contains("="),
                "exact unpadded request size");
            expect(PanelRequest.valid(plain) && plain.equals(PanelRequest.decode(plain,false))
                && plain.equals(PanelRequest.decode(encoded,true)),"both bridges accept 16 KiB "+unit);
            String tooLong=plain+" ";
            expect(!PanelRequest.valid(tooLong),"one extra UTF-8 byte "+unit);
            rejected(tooLong,false);
            rejected(encode(tooLong),true);
        }
    }

    public static void main(String[] args)throws Exception {
        settings();
        brokenBindings();
        captureAndMotion();
        slots();
        requests();
        System.out.println("PASS "+checks+" saved configuration, snapshot recovery and request checks");
    }
}
