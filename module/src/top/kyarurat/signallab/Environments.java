package top.kyarurat.signallab;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.*;

/** A short-lived foreground capture, separate from the 10 private persistent slots.
 * Never accepts measurements from a hooked process or from the web API. */
final class Environments {
    private static String ticket;
    private static long deadline, capturedAt;
    private static JSONObject pending;
    private static synchronized void expire(){
        if(SystemClock.elapsedRealtime()>=deadline){ticket=null;pending=null;}
    }
    static synchronized String begin(){
        expire();
        if(ticket!=null)return null;
        pending=null;
        ticket=UUID.randomUUID().toString();
        deadline=SystemClock.elapsedRealtime()+120000;
        return ticket;
    }
    static synchronized boolean valid(String value){
        expire();
        return ticket!=null && ticket.equals(value);
    }
    static synchronized boolean hasTicket(){
        expire();
        return ticket!=null;
    }
    static synchronized void finish(String value,JSONObject data){
        if(!valid(value))return;
        ticket=null;
        pending=data;
        capturedAt=System.currentTimeMillis();
        deadline=SystemClock.elapsedRealtime()+300000;
    }
    static synchronized JSONObject snapshot(long time){
        expire();
        if(capturedAt!=time || pending==null || (!pending.has("gps") && !pending.has("connection")
            && count(pending,"wifi")==0 && count(pending,"ble")==0))return null;
        return pending;
    }
    static synchronized void consume(JSONObject data){ if(pending==data)pending=null; }
    static String key(int slot){return "environment."+slot;}
    static JSONObject read(SharedPreferences prefs,int slot)throws JSONException{
        String stored=prefs.getString(key(slot),null);
        return stored==null?null:new JSONObject(stored);
    }
    static int count(JSONObject data,String k){
        JSONArray list=data.optJSONArray(k);
        return list==null?0:list.length();
    }
    private static JSONObject summary(JSONObject data)throws JSONException{
        return new JSONObject().put("gps",data.has("gps")).put("connection",data.has("connection"))
            .put("wifi",count(data,"wifi")).put("ble",count(data,"ble"));
    }
    static JSONObject describe(SharedPreferences prefs,int active)throws JSONException{
        JSONArray list=new JSONArray();
        String name="";
        for(int i=1;i<=10;i++){
            JSONObject record=read(prefs,i);
            if(record==null)continue;
            list.put(summary(record.getJSONObject("data")).put("slot",i).put("name",record.getString("name"))
                    .put("savedAt",record.getLong("savedAt")));
            if(i==active)name=record.getString("name");
        }
        synchronized(Environments.class){
            expire();
            return new JSONObject().put("slots",list).put("active",active).put("activeName",name)
                .put("capturing",ticket!=null).put("draft",pending==null?JSONObject.NULL:
                    summary(pending).put("capturedAt",capturedAt));
        }
    }
    // Keep representatives in the editable fields. The full lists stay in private
    // storage and are sent only to the selected app while the slot is active.
    static JSONObject config(int slot,JSONObject data)throws JSONException{
        JSONObject cfg=new JSONObject(PanelProvider.DEFAULTS);
        cfg.put("slot",slot);
        if(data.has("gps")){
            JSONObject g=data.getJSONObject("gps");
            cfg.getJSONObject("gps").put("on",true).put("fallback",true)
                .put("lat",g.getDouble("lat")).put("lon",g.getDouble("lon"))
                .put("accuracy",Math.min(10000,Math.max(0.1,g.getDouble("accuracy"))));
        }
        for(String channel:new String[]{"wifi","ble"}){
            boolean wlan="wifi".equals(channel);
            JSONObject row=wlan?data.optJSONObject("connection"):null;
            if(row==null && count(data,channel)>0)row=data.getJSONArray(channel).getJSONObject(0);
            if(row==null)continue;
            String k=wlan?"ssid":"name", addr=wlan?"bssid":"address", name=row.optString(k,"");
            if(name.trim().isEmpty() || name.matches("(?s).*\\p{Cntrl}.*") || name.getBytes(StandardCharsets.UTF_8).length>32)
                name=wlan?"隐藏网络":"未命名设备";
            cfg.getJSONObject(channel).put("on",true).put(k,name)
                .put(addr,row.getString(addr)).put("rssi",row.getInt("rssi"));
            cfg.put(channel+"List",true);
        }
        return cfg;
    }
    static void retainLists(JSONObject old,JSONObject edited)throws JSONException{
        int active=old.optInt("slot");
        if(active==0)return;
        for(String channel:new String[]{"wifi","ble"}){
            if(old.optBoolean(channel+"List") && old.getJSONObject(channel).toString().equals(edited.getJSONObject(channel).toString())){
                edited.put("slot",active).put(channel+"List",true);
            }
        }
        if(old.getJSONObject("gps").getBoolean("on") &&
            old.getJSONObject("gps").toString().equals(edited.getJSONObject("gps").toString()))edited.put("slot",active);
    }
    static String wireConfig(SharedPreferences prefs,JSONObject saved,boolean mockMarker)throws JSONException{
        // Edited but disabled channels stay in the controller. A scoped app may
        // inspect the whole IPC payload, including fields its hooks never use.
        JSONObject config=new JSONObject(PanelProvider.DEFAULTS);
        for(String channel:new String[]{"gps","wifi","ble"}){
            JSONObject values=saved.getJSONObject(channel);
            if(!values.getBoolean("on"))continue;
            config.put(channel,values);
            if(saved.optBoolean(channel+"List"))config.put(channel+"List",true);
        }
        // Marker policy is global, never part of a channel or a captured/manual record.
        config.put("mockMarker",mockMarker);
        if(!config.optBoolean("wifiList")&&!config.optBoolean("bleList"))return config.toString();
        int slot=saved.optInt("slot");
        if(slot==0)return config.toString();
        JSONObject record=read(prefs,slot);
        if(record==null)return config.toString();
        JSONObject env=new JSONObject(), data=record.getJSONObject("data");
        if(config.optBoolean("wifiList")){
            env.put("wifi",data.optJSONArray("wifi"));
            env.put("connection",data.optJSONObject("connection"));
        }
        if(config.optBoolean("bleList"))env.put("ble",data.optJSONArray("ble"));
        return config.put("environment",env).toString();
    }
}
