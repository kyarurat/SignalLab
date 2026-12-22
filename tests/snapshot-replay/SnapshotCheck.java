package top.kyarurat.signallab;

import java.util.HashMap;
import org.json.JSONException;
import org.json.JSONObject;

final class SharedPreferences extends HashMap<String,String> {
    String getString(String key,String fallback){return getOrDefault(key,fallback);}
}
final class SystemClock {
    static long time=10;
    static long elapsedRealtime(){return time;}
}
final class PanelProvider {
    static final String DEFAULTS="{gps:{on:false,lat:0,lon:0,accuracy:10,satelliteLimit:0,fallback:false},"
        +"wifi:{on:false,ssid:'default',bssid:'02:00:00:00:00:44',rssi:-50},"
        +"ble:{on:false,name:'default',address:'02:00:00:00:00:55',rssi:-60}}";
    static JSONObject error(String text) throws JSONException{return new JSONObject().put("error",text);}
}

/** Exercises the real configuration model with synthetic snapshots and in-memory preferences. */
final class SnapshotCheck {
    private static final String[] KEYS={"gps","connection","wifi","ble","cells","operator","transport","metered","ip"};
    private static final int GPS=1, CONNECTION=2, WIFI=4, BLE=8, CELLS=16, OPERATOR=32, TRANSPORT=64, METERED=128, IP=256;
    private static final int BASIC=GPS|CONNECTION|WIFI|BLE|CELLS, ALL=(1<<KEYS.length)-1;
    private static int checks;
    private static void expect(boolean ok,String reason){
        if(!ok)throw new AssertionError(reason);
        checks++;
    }
    private static JSONObject sample()throws Exception{
        return new JSONObject("{gps:{lat:10,lon:20,accuracy:5,provider:'gps'},"
            +"connection:{ssid:'connected',bssid:'02:00:00:00:00:33',rssi:-44,frequency:5180},"
            +"wifi:[{ssid:'nearby',bssid:'02:00:00:00:00:11',rssi:-48,frequency:2412}],"
            +"ble:[{name:'example',address:'02:00:00:00:00:22',rssi:-51}],"
            +"cells:{status:'ok',operator:'Example',items:[{type:'LTE',id:'1',area:'2',pci:'8',"
            +"dbm:-75,registered:true,mcc:'001',mnc:'01',ageMs:123}]},"
            +"network:{available:true,validated:true,status:'ok',transports:['WIFI','VPN','UNKNOWN'],"
            +"addresses:['192.0.2.7/24','2001:db8::7/64'],publicIp:'203.0.113.1',publicIpStatus:'ok',"
            +"dns:['192.0.2.53'],gateways:['192.0.2.1'],routes:['192.0.2.0/24'],"
            +"metered:false,mtu:1500,iface:'test0'}}");
    }
    private static JSONObject options(int mask)throws Exception{
        JSONObject opts=new JSONObject().put("version",2);
        for(int i=0;i<KEYS.length;i++)opts.put(KEYS[i],(mask&(1<<i))!=0);
        return opts;
    }
    private static void flags(JSONObject values,int mask)throws Exception{
        expect(values.length()==KEYS.length,"only selectable fields");
        for(int i=0;i<KEYS.length;i++)
            expect(values.get(KEYS[i]).equals((mask&(1<<i))!=0),"flag "+KEYS[i]+" for mask "+mask);
    }
    private static JSONObject wire(SharedPreferences store,JSONObject cfg,int permissions)throws Exception{
        return new JSONObject(Environments.wireConfig(store,cfg,true,(permissions&1)!=0,(permissions&2)!=0));
    }
    private static void setup(SharedPreferences store,JSONObject data)throws Exception{
        String ticket=Environments.begin("test");
        expect(Environments.claim(ticket) && Environments.finish(ticket,data),"draft setup");
        JSONObject draft=Environments.localDetails(store,0,5);
        expect(draft.getJSONObject("data").toString().equals(data.toString()),"draft contents");
        store.put(Environments.key(1),draft.put("name","test").put("savedAt",100).toString());
        JSONObject saved=Environments.localDetails(store,1,6);
        expect(saved.getInt("slot")==1 && saved.getLong("revision")==6,"correct detail version");
        SystemClock.time+=300001;
        expect(Environments.localDetails(store,0,6).has("error"),"expired draft");
        expect(Environments.localDetails(store,2,6).has("error"),"empty slot");
        expect(Environments.localDetails(store,11,6).has("error"),"invalid slot");
        JSONObject summary=Environments.describe(store,1).getJSONArray("slots").getJSONObject(0);
        for(String field:new String[]{"hasOperator","hasTransport","hasMetered","hasIp","hasLink","hasDns","hasPublicIp"})
            expect(summary.getBoolean(field),"summary "+field);
        for(String field:new String[]{"data","network","addresses","iface","operator","dns","gateways","routes","publicIp","items"})
            expect(!summary.has(field),"private summary field "+field);
    }
    // A selected app can inspect the entire wire payload. Check each omitted group,
    // not only the values read by the hooks, including both radio permissions independently.
    private static void checkWire(int mask,int permissions,JSONObject payload)throws Exception{
        String phase=" mask="+mask+" permissions="+permissions;
        boolean gps=(mask&GPS)!=0, connection=(mask&CONNECTION)!=0, wifi=(mask&WIFI)!=0, ble=(mask&BLE)!=0;
        boolean cells=(permissions&1)!=0 && (mask&CELLS)!=0;
        boolean operator=(permissions&1)!=0 && (mask&OPERATOR)!=0;
        boolean transport=(permissions&2)!=0 && (mask&TRANSPORT)!=0;
        boolean metered=(permissions&2)!=0 && (mask&METERED)!=0;
        boolean ip=(permissions&2)!=0 && (mask&IP)!=0;
        expect(!payload.has("replay") && !payload.has("snapshot") && !payload.has("slot"),"target metadata"+phase);
        JSONObject location=payload.getJSONObject("gps");
        expect(location.getBoolean("on")==gps && location.getBoolean("fallback")==gps,"location"+phase);
        expect(location.getDouble("lat")== (gps?10:0) && location.getDouble("lon")== (gps?20:0),"position"+phase);
        JSONObject wlan=payload.getJSONObject("wifi");
        expect(wlan.getBoolean("on")== (connection||wifi) && payload.optBoolean("wifiList")== (connection||wifi),
            "WLAN enabled"+phase);
        if(connection||wifi)expect(wlan.getString("ssid").equals(connection?"connected":"nearby"),"WLAN representative"+phase);
        else expect(wlan.getString("ssid").equals("default"),"disabled WLAN"+phase);
        expect(payload.getJSONObject("ble").getBoolean("on")==ble && payload.optBoolean("bleList")==ble,"BLE"+phase);
        expect(payload.getJSONObject("ble").getString("name").equals(ble?"example":"default"),"BLE representative"+phase);
        JSONObject env=payload.optJSONObject("environment");
        if(env==null)env=new JSONObject();
        boolean[] expected={connection,wifi,ble,cells||operator,operator,transport,metered,ip};
        String[] fields={"connection","wifi","ble","cells","operator","transports","metered","addresses"};
        int count=0;
        for(int i=0;i<fields.length;i++){
            expect(env.has(fields[i])==expected[i],"wire "+fields[i]+phase);
            if(expected[i])count++;
        }
        expect(env.length()==count,"no extra network or snapshot data"+phase);
        if(connection)expect(env.getJSONObject("connection").getString("ssid").equals("connected"),"connected WLAN"+phase);
        if(wifi)expect(env.getJSONArray("wifi").getJSONObject(0).getString("ssid").equals("nearby"),"scan list"+phase);
        if(ble)expect(env.getJSONArray("ble").getJSONObject(0).getString("name").equals("example"),"BLE entries"+phase);
        if(cells||operator){
            JSONObject row=env.getJSONArray("cells").getJSONObject(0);
            expect("LTE".equals(row.getString("type")) && !row.has("ageMs"),"cell fields"+phase);
            for(String field:new String[]{"id","area","pci","dbm"})expect(row.has(field)==cells,"base field "+field+phase);
            for(String field:new String[]{"mcc","mnc","registered"})expect(row.has(field)==operator,"operator field "+field+phase);
            if(cells)expect(row.getInt("dbm")==-75 && row.getInt("id")==1,"cell values"+phase);
            if(operator)expect(env.getString("operator").equals("Example") && row.getString("mnc").equals("01"),"operator values"+phase);
        }
        if(transport)expect(env.getJSONArray("transports").length()==1 &&
            "WIFI".equals(env.getJSONArray("transports").getString(0)),"omit VPN and unknown transports"+phase);
        if(metered)expect(!env.getBoolean("metered"),"explicit unmetered"+phase);
        if(ip)expect(env.getJSONArray("addresses").length()==2,"both address families"+phase);
    }
    private static void matrix(SharedPreferences store,JSONObject data)throws Exception{
        String original=data.toString(),saved=store.get(Environments.key(1));
        for(int mask=0;mask<=ALL;mask++){
            JSONObject cfg=Environments.config(1,data,options(mask));
            flags(Environments.replay(cfg),mask);
            JSONObject reply=Environments.probeSnapshot(store,cfg,9);
            expect(reply.getInt("replayVersion")==2 && reply.getLong("revision")==9 && reply.getInt("slot")==1,"probe protocol");
            flags(reply.getJSONObject("replay"),mask);
            expect(reply.getJSONObject("snapshot").toString().equals(original),"probe original alongside selected fields");
            String before=cfg.toString();
            for(int permissions=0;permissions<4;permissions++)checkWire(mask,permissions,wire(store,cfg,permissions));
            expect(before.equals(cfg.toString()),"permission changes must not edit selection");
        }
        expect(original.equals(data.toString()) && saved.equals(store.get(Environments.key(1))),"source immutable");
    }
    private static void compatibility(SharedPreferences store,JSONObject data)throws Exception{
        JSONObject legacyOptions=new JSONObject("{full:true,transport:true,ip:true,publicIp:true,dns:true,link:true}");
        for(JSONObject opts:new JSONObject[]{null,new JSONObject(),legacyOptions,new JSONObject("{version:2}")})
            flags(Environments.replay(Environments.config(1,data,opts)),BASIC);
        for(String invalid:new String[]{"{version:'2'}","{version:3}","{version:2.1}","{ip:'yes'}",
                "{version:2,cells:1}","{version:2,operator:null}","{version:2,transport:'true'}"}){
            reject(data,new JSONObject(invalid));
        }
        for(String key:new String[]{"dns","link","publicIp","routes","available","validated","full","extra"})
            reject(data,options(BASIC).put(key,true));
        JSONObject previous=Environments.config(1,data,options(BASIC));
        previous.remove("replayVersion");
        previous.put("replay",legacyOptions);
        flags(Environments.replay(previous),0);
        expect(Environments.migrate(store,previous),"old selection migrated");
        flags(Environments.replay(previous),GPS|CONNECTION|WIFI|BLE);
        checkWire(GPS|CONNECTION|WIFI|BLE,3,wire(store,previous,3));
        expect(!Environments.migrate(store,previous),"migration idempotent");
        JSONObject current=Environments.config(1,data,options(OPERATOR|IP));
        expect(!Environments.migrate(store,current),"current selection retained");
        flags(Environments.replay(current),OPERATOR|IP);
        JSONObject idle=new JSONObject(PanelProvider.DEFAULTS);
        expect(!Environments.migrate(store,idle) && !wire(store,idle,3).has("environment"),"idle remains idle");
    }
    private static void reject(JSONObject data,JSONObject opts)throws Exception{
        try{
            Environments.config(1,data,opts);
            throw new AssertionError("accepted invalid request "+opts);
        }catch(JSONException expected){checks++;}
    }
    private static void switching(SharedPreferences store,JSONObject data)throws Exception{
        JSONObject cfg=Environments.config(1,data,options(ALL));
        JSONObject manual=new JSONObject(PanelProvider.DEFAULTS);
        for(String channel:new String[]{"gps","wifi","ble"})manual.put(channel,new JSONObject(cfg.getJSONObject(channel).toString()));
        manual.getJSONObject("gps").put("lat",3);
        Environments.retainLists(cfg,manual);
        flags(Environments.replay(manual),ALL&~GPS);
        expect(manual.optBoolean("wifiList") && manual.optBoolean("bleList"),"location edits keep both lists");
        manual.remove("wifiList");
        manual.getJSONObject("wifi").put("ssid","custom");
        Environments.retainLists(cfg,manual);
        flags(Environments.replay(manual),ALL&~(GPS|WIFI|CONNECTION));
        JSONObject editedWire=wire(store,manual,3);
        expect(editedWire.getJSONObject("wifi").getString("ssid").equals("custom") &&
            !editedWire.getJSONObject("environment").has("connection") &&
            !editedWire.getJSONObject("environment").has("wifi"),"manual WLAN drops both stored WLAN sources");
        JSONObject edit=new JSONObject(PanelProvider.DEFAULTS);
        edit.getJSONObject("gps").put("lat",1);
        Environments.retainLists(cfg,edit);
        int keep=ALL&~(GPS|CONNECTION|WIFI|BLE);
        flags(Environments.replay(edit),keep);
        checkWire(keep,3,wire(store,edit,3));
        JSONObject only=new JSONObject("{cells:{operator:'Example',items:[]},network:{status:'offline',available:false,"
            +"transports:['WIFI'],metered:true,addresses:['192.0.2.9/24'],dns:['192.0.2.54']}}");
        store.put(Environments.key(2),new JSONObject().put("data",only).put("name","second")
            .put("capturedAt",20).put("savedAt",21).toString());
        JSONObject next=Environments.config(2,only,options(ALL));
        flags(Environments.replay(next),OPERATOR);
        JSONObject second=Environments.describe(store,2).getJSONArray("slots").getJSONObject(1);
        expect(!second.getBoolean("hasIp") && !second.getBoolean("hasMetered") &&
            !second.getBoolean("hasTransport") && second.getBoolean("hasOperator"),"unavailable network summary");
        JSONObject env=wire(store,next,3).getJSONObject("environment");
        expect("Example".equals(env.getString("operator")) && !env.has("addresses") && !env.has("transports")
            && !env.has("wifi") && !env.has("ble") && !env.has("metered"),"offline slot after full selection");
        store.remove(Environments.key(2));
        expect(!wire(store,next,3).has("environment") && Environments.probeSnapshot(store,next,8).getInt("slot")==0,"deleted slot");
        JSONObject empty=new JSONObject("{network:{available:true,status:'ok',validated:true,transports:['VPN'],"
            +"dns:['192.0.2.53'],iface:'test0',publicIp:'203.0.113.1',mtu:1500}}");
        flags(Environments.replay(Environments.config(2,empty,options(ALL))),0);
        flags(Environments.replay(Environments.config(2,new JSONObject(),options(ALL))),0);
        flags(Environments.replay(Environments.config(2,new JSONObject("{cells:{items:[{type:'GSM',mcc:'001'}]}}"),
            options(ALL))),CELLS|OPERATOR);
        JSONObject back=Environments.config(1,data,null);
        flags(Environments.replay(back),BASIC);
        checkWire(BASIC,3,wire(store,back,3));
    }
    private static final String A="test.app.a", B="test.app.b", C="test.app.c";
    private static void profileWire(SharedPreferences store,AppProfiles profiles,String pkg,JSONObject shared,
            int slot,int mask,int lat,int lon,String ssid)throws Exception{
        JSONObject cfg=profiles.effective(pkg,shared,false);
        JSONObject probe=Environments.probeSnapshot(store,cfg,17);
        expect(cfg.optInt("slot")==slot && probe.getInt("slot")==slot,"effective slot "+pkg);
        flags(probe.getJSONObject("replay"),mask);
        JSONObject payload=wire(store,cfg,3),gps=payload.getJSONObject("gps");
        expect(gps.getBoolean("on")==(lat!=0) && gps.getDouble("lat")==lat && gps.getDouble("lon")==lon,
            "effective coordinates "+pkg);
        expect(payload.getBoolean("mockMarker") && !payload.has("profile") && !payload.has("slot")
            && !payload.has("bindings"),"profile metadata stays private");
        if(slot==0){
            expect(!payload.has("environment") && !probe.has("snapshot"),"no old slot or radio lists "+pkg);
            return;
        }
        JSONObject env=payload.getJSONObject("environment");
        expect(ssid.equals(env.getJSONArray("wifi").getJSONObject(0).getString("ssid")),"scan source "+pkg);
        expect(env.has("operator")==((mask&OPERATOR)!=0) && env.has("metered")==((mask&METERED)!=0),
            "advanced groups belong to one profile "+pkg);
        expect(probe.getJSONObject("snapshot").getJSONObject("gps").getInt("lat")== (slot==1?10:30),
            "probe snapshot remains original after GPS override "+pkg);
    }
    private static void profiles(SharedPreferences store,JSONObject data)throws Exception{
        JSONObject other=sample();
        other.getJSONObject("gps").put("lat",30).put("lon",40);
        other.getJSONArray("wifi").getJSONObject(0).put("ssid","other");
        store.put(Environments.key(2),new JSONObject().put("data",other).put("name","second")
            .put("capturedAt",20).put("savedAt",21).toString());
        HashMap<String,String> original=new HashMap<>(store);
        int firstMask=BASIC|OPERATOR,secondMask=GPS|WIFI|METERED;
        JSONObject idle=new JSONObject(PanelProvider.DEFAULTS);
        JSONObject first=Environments.config(1,data,options(firstMask));
        JSONObject second=Environments.config(2,other,options(secondMask));
        String originalFirst=first.toString(),originalSecond=second.toString();
        AppProfiles empty=new AppProfiles();
        expect("shared".equals(empty.mode("")) && "follow".equals(empty.mode(A)) && !empty.has(A),
            "editing shared or an unbound package");
        expect(!empty.anyGps(idle) && empty.anyGps(first),"shared GPS contributes to capture pause");
        profileWire(store,empty,A,first,1,firstMask,10,20,"nearby");

        JSONObject point=new JSONObject(first.getJSONObject("gps").toString()).put("lat",11).put("lon",22);
        AppProfiles location=empty.applyGps(A,point);
        point.put("lat",33).put("lon",44);
        expect(!empty.has(A) && "location".equals(location.mode(A)) && location.slot(A)==0 && location.anyGps(idle),
            "independent GPS alone requires pause and owns no slot");
        profileWire(store,location,A,first,1,firstMask&~GPS,11,22,"nearby");
        profileWire(store,location,B,first,1,firstMask,10,20,"nearby");
        profileWire(store,location,A,second,2,secondMask&~GPS,11,22,"other");
        profileWire(store,location,A,idle,0,0,11,22,null);
        AppProfiles off=location.applyGps(A,idle.getJSONObject("gps"));
        expect(!off.anyGps(idle),"disabled GPS does not require pause");
        profileWire(store,off,A,first,1,firstMask&~GPS,0,0,"nearby");

        JSONObject supplied=new JSONObject(originalSecond);
        AppProfiles bound=location.bind(B,supplied).bind(A,first);
        supplied.getJSONObject("gps").put("lat",88);
        expect(bound.anyGps(idle) && "snapshot".equals(bound.mode(A)) && "snapshot".equals(bound.mode(B)),
            "binding replaces location and enables capture pause");
        profileWire(store,bound,A,idle,1,firstMask,10,20,"nearby");
        profileWire(store,bound,B,idle,2,secondMask,30,40,"other");
        String saved=bound.serialize();
        AppProfiles edited=bound.applyGps(B,point);
        expect("snapshot".equals(edited.mode(B)) && edited.slot(B)==2,"point edit keeps bound slot");
        AppProfiles restored=new AppProfiles(edited.serialize());
        JSONObject summary=restored.summary(B,first);
        expect(summary.getString("editPkg").equals(B) && summary.getString("mode").equals("snapshot") &&
            summary.getInt("sharedSlot")==1 && summary.getBoolean("anyGps"),"restored editor summary");
        expect(summary.getJSONArray("bindings").length()==2,"both bindings restored");
        for(int i=0;i<2;i++){
            JSONObject item=summary.getJSONArray("bindings").getJSONObject(i);
            expect(item.length()==3 && item.getString("pkg").equals(i==0?A:B) &&
                item.getString("mode").equals("snapshot") && item.getInt("slot")==i+1,"summary without raw signal data");
        }
        profileWire(store,restored,A,idle,1,firstMask,10,20,"nearby");
        profileWire(store,restored,B,idle,2,secondMask&~GPS,33,44,"other");
        profileWire(store,restored,C,idle,0,0,0,0,null);
        profileWire(store,restored.follow(B),B,first,1,firstMask,10,20,"nearby");
        profileWire(store,restored.follow(A),B,first,2,secondMask&~GPS,33,44,"other");

        AppProfiles mixed=restored.applyGps(C,point);
        String beforePause=mixed.serialize();
        for(String pkg:new String[]{"",A,B,C,"test.app.follower"}){
            JSONObject active=mixed.effective(pkg,first,false),paused=mixed.effective(pkg,first,true);
            expect(!paused.getJSONObject("gps").getBoolean("on") && !Environments.replay(paused).getBoolean("gps"),
                "pause all location sources "+pkg);
            JSONObject wirePaused=wire(store,paused,3);
            expect(wirePaused.getJSONObject("gps").getDouble("lat")==0 && wirePaused.getJSONObject("environment")
                .toString().equals(wire(store,active,3).getJSONObject("environment").toString()),"GPS-only pause "+pkg);
            expect(mixed.effective(pkg,first,false).getJSONObject("gps").getBoolean("on"),"resume "+pkg);
        }
        expect(beforePause.equals(mixed.serialize()),"pause and resume do not modify storage");
        expect(original.equals(store) && originalFirst.equals(first.toString()) && originalSecond.equals(second.toString())
            && saved.equals(bound.serialize()),"slot records, shared values and all prior bindings unchanged");

        // Both store and delete call withoutSlot before publishing the changed preferences.
        AppProfiles sharedSlot=mixed.bind("test.app.d",first);
        AppProfiles deleted=sharedSlot.withoutSlot(1);
        store.remove(Environments.key(1));
        expect(!deleted.has(A) && !deleted.has("test.app.d") && sharedSlot.has(A),"release every deleted-slot binding");
        profileWire(store,deleted,A,idle,0,0,0,0,null);
        profileWire(store,deleted,B,idle,2,secondMask&~GPS,33,44,"other");
        profileWire(store,deleted,C,idle,0,0,33,44,null);
        AppProfiles replaced=deleted.withoutSlot(2);
        store.put(Environments.key(2),original.get(Environments.key(1)));
        expect(!replaced.has(B) && replaced.has(C) && deleted.has(B),"overwrite releases only its own bindings");
        profileWire(store,replaced,B,idle,0,0,0,0,null);
        profileWire(store,replaced,C,idle,0,0,33,44,null);
    }
    public static void main(String[] args)throws Exception{
        SharedPreferences store=new SharedPreferences();
        JSONObject data=sample();
        setup(store,data);
        matrix(store,data);
        compatibility(store,data);
        switching(store,data);
        profiles(store,data);
        System.out.println("PASS "+checks+" snapshot assertions including 512 selections, 4 permission combinations, migration, switching and per-app profiles");
    }
}
