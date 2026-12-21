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
    static final String DEFAULTS="{gps:{on:false},wifi:{on:false},ble:{on:false}}";
    static JSONObject error(String text) throws JSONException{return new JSONObject().put("error",text);}
}

/** The project and the phone do not need any credentials for this test. */
final class SnapshotCheck {
    private static int checks;
    private static void expect(boolean ok,String reason){
        if(!ok)throw new AssertionError(reason);
        checks++;
    }
    public static void main(String[] args)throws Exception{
        SharedPreferences store=new SharedPreferences();
        JSONObject data=new JSONObject("{gps:{lat:10,lon:20,accuracy:5,provider:'gps'},"
            +"wifi:[{ssid:'lab',bssid:'02:00:00:00:00:11',rssi:-48,frequency:2412}],"
            +"ble:[{name:'test',address:'02:00:00:00:00:22',rssi:-51}],"
            +"cells:{status:'ok',items:[{type:'LTE',id:'1',area:'2'}]},"
            +"network:{available:true,status:'ok',transports:['WIFI'],addresses:['192.0.2.7/24'],"
            +"publicIp:'203.0.113.1',dns:['192.0.2.53'],gateways:['192.0.2.1'],routes:['192.0.2.0/24'],"
            +"metered:false,mtu:1500,iface:'test0'}}");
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
        expect(summary.getBoolean("hasLink") && summary.getBoolean("hasDns") &&
            summary.getBoolean("hasPublicIp") && !summary.has("data") && !summary.has("network"),"summary");
        String[] keys={"cells","transport","ip","publicIp","dns","link"};
        for(int mask=0;mask<64;mask++){
            JSONObject opts=new JSONObject();
            for(int i=0;i<keys.length;i++)opts.put(keys[i],(mask&(1<<i))!=0);
            JSONObject config=Environments.config(1,data);
            Environments.setReplay(config,data,opts);
            JSONObject reply=Environments.probeSnapshot(store,config,9);
            JSONObject partial=reply.getJSONObject("snapshot");
            expect(!partial.has("gps") && !partial.has("wifi") && !partial.has("ble"),"partial scope");
            for(String key:keys)expect(reply.getJSONObject("replay").getBoolean(key)==opts.getBoolean(key),key);
        }
        JSONObject cfg=Environments.config(1,data);
        Environments.setReplay(cfg,data,null);
        JSONObject legacy=Environments.replay(cfg);
        expect(legacy.getBoolean("cells") && legacy.getBoolean("transport") &&
            !legacy.getBoolean("ip") && !legacy.getBoolean("dns") && !legacy.getBoolean("full"),"legacy defaults");
        JSONObject all=new JSONObject("{full:true,ip:false}");
        Environments.setReplay(cfg,data,all);
        JSONObject full=Environments.probeSnapshot(store,cfg,10);
        expect(full.getJSONObject("snapshot").toString().equals(data.toString()),"complete snapshot");
        for(String key:keys)expect(full.getJSONObject("replay").getBoolean(key),key);
        JSONObject wire=new JSONObject(Environments.wireConfig(store,cfg,true)).getJSONObject("environment");
        expect(!wire.has("network") && !wire.has("cells") && wire.has("wifi") && wire.has("ble"),"target data scope");
        JSONObject changed=new JSONObject(PanelProvider.DEFAULTS);
        changed.getJSONObject("gps").put("lat",1);
        Environments.retainLists(cfg,changed);
        expect(changed.getInt("slot")==1 && Environments.replay(changed).getBoolean("full"),"retain slot");
        JSONObject empty=new JSONObject("{network:{status:'offline',available:false,transports:[]}}");
        Environments.setReplay(cfg,empty,all);
        JSONObject flags=Environments.replay(cfg);
        for(String key:keys)expect(flags.getBoolean(key)==key.equals("transport"),"offline "+key);
        Environments.setReplay(cfg,new JSONObject(),all);
        for(String key:keys)expect(!Environments.replay(cfg).getBoolean(key),"legacy slot "+key);
        try {
            Environments.setReplay(cfg,data,new JSONObject("{full:'yes'}"));
            throw new AssertionError("malformed flag accepted");
        }catch(JSONException ok){checks++;}
        System.out.println("PASS "+checks+" snapshot assertions including 64 group combinations, full, offline and old slots");
    }
}
