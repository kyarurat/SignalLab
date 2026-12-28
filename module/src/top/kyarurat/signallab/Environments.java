package top.kyarurat.signallab;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.*;

/** A short-lived foreground capture, separate from the 10 private persistent slots.
 * Never accepts measurements from a hooked process or from the web API. */
final class Environments {
    // The public ID identifies a request/draft. Only the private one-use ticket
    // can start an Activity or roll back a launch that failed before onCreate.
    private static String ticket, captureId, draftId;
    private static boolean claimed;
    private static long ticketExpires, draftExpires, capturedAt;
    private static JSONObject pending;
    private static synchronized void expire(){
        long now=SystemClock.elapsedRealtime();
        if(now>=ticketExpires)ticket=null;
        if(now>=draftExpires)pending=null;
    }
    static synchronized boolean canReplace(String id){
        expire();
        return pending==null || draftId.equals(id);
    }
    static synchronized String begin(String id){
        expire();
        if(ticket!=null)return null;
        captureId=id;
        claimed=false;
        ticket=UUID.randomUUID().toString();
        ticketExpires=SystemClock.elapsedRealtime()+12000;
        return ticket;
    }
    static synchronized long ticketDeadline(){return ticketExpires;}
    static synchronized boolean claim(String value){
        if(!valid(value)||claimed)return false;
        claimed=true;
        pending=null;
        ticketExpires=SystemClock.elapsedRealtime()+120000;
        return true;
    }
    static synchronized boolean abort(String value){
        if(!valid(value)||claimed)return false;
        ticket=null;
        return true;
    }
    static synchronized boolean valid(String value){
        expire();
        return ticket!=null && ticket.equals(value);
    }
    static synchronized boolean hasTicket(){
        expire();
        return ticket!=null;
    }
    static synchronized boolean finish(String value,JSONObject data){
        if(!valid(value)||!claimed)return false;
        ticket=null;
        pending=data;
        draftId=captureId;
        capturedAt=System.currentTimeMillis();
        draftExpires=SystemClock.elapsedRealtime()+300000;
        return true;
    }
    static synchronized boolean discard(String id,long time){
        expire();
        if(pending==null || !draftId.equals(id) || capturedAt!=time)return false;
        pending=null;
        return true;
    }
    static synchronized JSONObject snapshot(long time){
        expire();
        if(capturedAt!=time || pending==null || (!pending.has("gps") && !pending.has("connection")
            && count(pending,"wifi")==0 && count(pending,"ble")==0
            && !hasNetwork(pending) && cellCount(pending)==0))return null;
        return pending;
    }
    static synchronized void consume(JSONObject data){ if(pending==data)pending=null; }
    static String key(int slot){return "environment."+slot;}
    static JSONObject read(SharedPreferences prefs,int slot)throws JSONException{
        try{
            String stored=prefs.getString(key(slot),null);
            if(stored==null)return null;
            JSONObject record=new JSONObject(stored);
            return record.optJSONObject("data")==null?null:record;
        }catch(ClassCastException | JSONException corrupt){return null;}
    }
    // Invoked only from the foreground, packaged Android panel. Keep the full record
    // out of state(), the PC API, shell replies and the normal target sync.
    static synchronized JSONObject localDetails(SharedPreferences prefs,int slot,long revision)throws JSONException{
        expire();
        if(slot<0 || slot>10)return PanelProvider.error("没有这个槽位");
        JSONObject record;
        if(slot==0){
            if(pending==null)return PanelProvider.error("采集结果已过期，请重新采集");
            record=new JSONObject().put("name","本次采集").put("capturedAt",capturedAt)
                    .put("savedAt",0).put("data",pending);
        }else{
            record=read(prefs,slot);
            if(record==null)return PanelProvider.error("这个槽位已经清空");
        }
        return record.put("revision",revision).put("slot",slot);
    }
    static int count(JSONObject data,String k){
        JSONArray list=data.optJSONArray(k);
        return list==null?0:list.length();
    }
    private static boolean hasNetwork(JSONObject data){
        JSONObject net=data.optJSONObject("network");
        if(net==null)return false;
        String status=net.optString("status","");
        return "ok".equals(status)||"offline".equals(status);
    }
    private static int cellCount(JSONObject data){
        JSONObject cells=data.optJSONObject("cells");
        return cells==null?0:count(cells,"items");
    }
    static String networkType(JSONObject net){
        JSONArray types=net==null?null:net.optJSONArray("transports");
        StringBuilder label=new StringBuilder();
        if(types!=null)for(int i=0;i<types.length();i++){
            if(i>0)label.append('+');
            label.append(types.optString(i));
        }
        return label.toString();
    }
    private static boolean hasLink(JSONObject net){
        return net!=null && (!net.optString("iface").isEmpty() || net.optInt("mtu")>0 ||
                count(net,"gateways")>0 || count(net,"routes")>0);
    }
    // Regular polling returns only counts, categories and flags.
    private static JSONObject summary(JSONObject data)throws JSONException{
        JSONObject net=data.optJSONObject("network"), cells=data.optJSONObject("cells");
        JSONObject gps=data.optJSONObject("gps");
        return new JSONObject().put("gps",data.has("gps")).put("connection",data.has("connection"))
            .put("gpsSource",gps==null?"":gps.optString("provider"))
            .put("gpsNote",data.optString("gpsNote"))
            .put("wifi",count(data,"wifi")).put("ble",count(data,"ble"))
            .put("cells",cellCount(data)).put("cellStatus",cells==null?"":cells.optString("status"))
            .put("hasOperator",hasOperator(cells)).put("hasTransport",hasTransport(net))
            .put("hasMetered",online(net) && net.opt("metered") instanceof Boolean)
            .put("hasNetwork",hasNetwork(data)).put("networkAvailable",net!=null&&net.optBoolean("available"))
            .put("networkType",networkType(net))
            .put("networkStatus",net==null?"":net.optString("status"))
            .put("hasIp",online(net) && count(net,"addresses")>0)
            .put("hasDns",net!=null && count(net,"dns")>0)
            .put("hasLink",hasLink(net))
            .put("hasPublicIp",net!=null && net.has("publicIp"))
            .put("publicIpStatus",net==null?"":net.optString("publicIpStatus"));
    }
    static final int REPLAY_VERSION=2;
    private static final String[] BASIC={"gps","connection","wifi","ble","cells"};
    private static final String[] ADVANCED={"operator","transport","metered","ip"};
    private static boolean hasOperator(JSONObject cells){
        if(cells==null)return false;
        if(!cells.optString("operator").isEmpty())return true;
        JSONArray rows=cells.optJSONArray("items");
        for(int i=0;rows!=null && i<rows.length();i++){
            JSONObject item=rows.optJSONObject(i);
            if(item!=null && (!item.optString("mcc").isEmpty() || !item.optString("mnc").isEmpty()))return true;
        }
        return false;
    }
    private static boolean online(JSONObject net){
        return net!=null && "ok".equals(net.optString("status")) && net.optBoolean("available");
    }
    private static boolean transport(String name){
        return name.matches("WIFI|CELLULAR|ETHERNET|BLUETOOTH|WIFI_AWARE|LOWPAN|USB|SATELLITE");
    }
    private static boolean hasTransport(JSONObject net){
        if(!online(net))return false;
        JSONArray types=net.optJSONArray("transports");
        for(int i=0;types!=null && i<types.length();i++)
            if(transport(types.optString(i)))return true;
        return false;
    }

    // Never interpret pre-v2 "full" or network flags as permission to change an app's API readings.
    static JSONObject replay(JSONObject config)throws JSONException{
        boolean current=config.optInt("replayVersion")==REPLAY_VERSION;
        JSONObject flags=current?config.optJSONObject("replay"):null;
        JSONObject selected=new JSONObject();
        for(String key:BASIC)selected.put(key,flags!=null && flags.optBoolean(key));
        for(String key:ADVANCED)selected.put(key,flags!=null && flags.optBoolean(key));
        return selected;
    }
    private static boolean allowed(String key,String[] group){
        for(String item:group)if(item.equals(key))return true;
        return false;
    }
    private static JSONObject selection(JSONObject data,JSONObject options)throws JSONException{
        boolean current=options!=null && options.has("version");
        if(current){
            Object version=options.get("version");
            if(!(version instanceof Number) || ((Number)version).doubleValue()!=REPLAY_VERSION)
                throw new JSONException("version");
            java.util.Iterator<?> keys=options.keys();
            while(keys.hasNext()){
                String key=(String)keys.next();
                if("version".equals(key))continue;
                if(!(allowed(key,BASIC)||allowed(key,ADVANCED)) || !(options.get(key) instanceof Boolean))
                    throw new JSONException(key);
            }
        } else {
            if(options!=null)for(java.util.Iterator<?> it=options.keys();it.hasNext();)
                if(!(options.get((String)it.next()) instanceof Boolean))throw new JSONException("flag");
            options=new JSONObject();
        }
        JSONObject net=data.optJSONObject("network");
        JSONObject flags=new JSONObject()
            .put("gps",data.has("gps")).put("connection",data.has("connection"))
            .put("wifi",count(data,"wifi")>0).put("ble",count(data,"ble")>0)
            .put("cells",cellCount(data)>0)
            .put("operator",hasOperator(data.optJSONObject("cells")))
            .put("transport",hasTransport(net))
            .put("metered",online(net) && net.opt("metered") instanceof Boolean)
            .put("ip",online(net) && count(net,"addresses")>0);
        for(String key:BASIC)if(!options.optBoolean(key,true))flags.put(key,false);
        for(String key:ADVANCED)if(!current || !options.optBoolean(key))flags.put(key,false);
        return flags;
    }

    // Show the private record separately from what the probe actually reads through Android APIs.
    static JSONObject probeSnapshot(SharedPreferences prefs,JSONObject config,long revision)throws JSONException{
        int slot=config.optInt("slot");
        JSONObject record=slot==0?null:read(prefs,slot);
        JSONObject result=new JSONObject().put("slot",record==null?0:slot).put("revision",revision)
            .put("replayVersion",REPLAY_VERSION).put("replay",replay(config));
        if(record!=null)result.put("snapshot",record.getJSONObject("data")).put("name",record.optString("name"))
            .put("capturedAt",record.optLong("capturedAt")).put("savedAt",record.optLong("savedAt"));
        return result;
    }
    static JSONObject describe(SharedPreferences prefs,int active)throws JSONException{
        JSONArray list=new JSONArray();
        String name="";
        for(int i=1;i<=10;i++){
            JSONObject record=read(prefs,i);
            if(record==null)continue;
            list.put(summary(record.getJSONObject("data")).put("slot",i).put("name",record.optString("name"))
                    .put("savedAt",record.optLong("savedAt")));
            if(i==active)name=record.optString("name");
        }
        synchronized(Environments.class){
            expire();
            return new JSONObject().put("slots",list).put("active",active).put("activeName",name)
                .put("capturing",ticket!=null).put("captureId",ticket==null?JSONObject.NULL:captureId)
                .put("draft",pending==null?JSONObject.NULL:
                    summary(pending).put("capturedAt",capturedAt).put("captureId",draftId));
        }
    }
    // Keep representatives in the editable fields. The full lists stay in private
    // storage and are sent only to the selected app while the slot is active.
    static JSONObject config(int slot,JSONObject data,JSONObject options)throws JSONException{
        JSONObject cfg=new JSONObject(PanelProvider.DEFAULTS);
        JSONObject flags=selection(data,options);
        cfg.put("slot",slot).put("replayVersion",REPLAY_VERSION).put("replay",flags);
        if(flags.getBoolean("gps")){
            JSONObject g=data.getJSONObject("gps");
            cfg.getJSONObject("gps").put("on",true).put("fallback",true)
                .put("lat",g.getDouble("lat")).put("lon",g.getDouble("lon"))
                .put("accuracy",Math.min(10000,Math.max(0.1,g.getDouble("accuracy"))));
        }
        for(String channel:new String[]{"wifi","ble"}){
            boolean wlan="wifi".equals(channel);
            JSONObject row=wlan && flags.getBoolean("connection") ? data.optJSONObject("connection"):null;
            if(row==null && flags.getBoolean(channel))row=data.getJSONArray(channel).getJSONObject(0);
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
    // Movement is a playback option. Changing it alone keeps the slot's center.
    static boolean sameSource(JSONObject a,JSONObject b)throws JSONException{
        return a.getBoolean("on")==b.getBoolean("on") && a.getDouble("lat")==b.getDouble("lat") &&
            a.getDouble("lon")==b.getDouble("lon") && a.getDouble("accuracy")==b.getDouble("accuracy") &&
            a.optBoolean("fallback")==b.optBoolean("fallback") && a.optInt("satelliteLimit")==b.optInt("satelliteLimit");
    }
    static void retainLists(JSONObject old,JSONObject edited)throws JSONException{
        int active=old.optInt("slot");
        if(active==0)return;
        for(String channel:new String[]{"wifi","ble"}){
            if(old.optBoolean(channel+"List") && old.getJSONObject(channel).toString().equals(edited.getJSONObject(channel).toString())){
                edited.put("slot",active).put(channel+"List",true);
            }
        }
        boolean sameGps=sameSource(old.getJSONObject("gps"),edited.getJSONObject("gps"));
        if(old.getJSONObject("gps").getBoolean("on") && sameGps)edited.put("slot",active);
        if(old.optInt("replayVersion")==REPLAY_VERSION){
            JSONObject flags=replay(old);
            if(!edited.optBoolean("wifiList"))flags.put("wifi",false).put("connection",false);
            if(!edited.optBoolean("bleList"))flags.put("ble",false);
            if(!sameGps)flags.put("gps",false);
            boolean keep=edited.has("slot") || flags.optBoolean("cells");
            for(String key:ADVANCED)keep|=flags.optBoolean(key);
            if(keep)edited.put("slot",active).put("replayVersion",REPLAY_VERSION).put("replay",flags);
        }
    }
    // Older active snapshot configs may have probe-only flags. Preserve their existing three channels.
    static boolean migrate(SharedPreferences prefs,JSONObject saved)throws JSONException{
        int slot=saved.optInt("slot");
        if(slot==0 || saved.optInt("replayVersion")==REPLAY_VERSION)return false;
        JSONObject record=read(prefs,slot);
        if(record==null)return false;
        JSONObject flags=selection(record.getJSONObject("data"),new JSONObject().put("version",REPLAY_VERSION)
            .put("gps",saved.getJSONObject("gps").optBoolean("on"))
            .put("wifi",saved.optBoolean("wifiList")).put("connection",saved.optBoolean("wifiList"))
            .put("ble",saved.optBoolean("bleList")).put("cells",false));
        saved.put("replay",flags).put("replayVersion",REPLAY_VERSION);
        return true;
    }
    static String wireConfig(SharedPreferences prefs,JSONObject saved,boolean mockMarker,
                             boolean allowCells,boolean allowNetwork)throws JSONException{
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
        int slot=saved.optInt("slot");
        if(slot==0)return config.toString();
        JSONObject record=read(prefs,slot);
        if(record==null)return config.toString();
        JSONObject env=new JSONObject(), data=record.getJSONObject("data");
        JSONObject flags=replay(saved);
        if(config.optBoolean("wifiList")){
            if(flags.optBoolean("wifi"))env.put("wifi",data.optJSONArray("wifi"));
            if(flags.optBoolean("connection"))env.put("connection",data.optJSONObject("connection"));
        }
        if(config.optBoolean("bleList") && flags.optBoolean("ble"))env.put("ble",data.optJSONArray("ble"));
        JSONObject radio=data.optJSONObject("cells"), net=data.optJSONObject("network");
        boolean cells=flags.optBoolean("cells"), operator=flags.optBoolean("operator");
        if(allowCells && radio!=null && (cells || operator)){
            JSONArray rows=radio.optJSONArray("items"), selected=new JSONArray();
            for(int i=0;rows!=null && i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                JSONObject dst=new JSONObject().put("type",row.optString("type"));
                if(cells)for(String k:new String[]{"id","area","pci","psc","cpid","sid","dbm"})
                    if(row.has(k))dst.put(k,row.get(k));
                if(operator){
                    for(String k:new String[]{"mcc","mnc","registered"})if(row.has(k))dst.put(k,row.get(k));
                }
                selected.put(dst);
            }
            env.put("cells",selected);
            if(operator && radio.has("operator"))env.put("operator",radio.get("operator"));
        }
        if(allowNetwork && online(net)){
            if(flags.optBoolean("transport")){
                JSONArray types=net.getJSONArray("transports"), selected=new JSONArray();
                for(int i=0;i<types.length();i++)if(transport(types.optString(i)))selected.put(types.get(i));
                env.put("transports",selected);
            }
            if(flags.optBoolean("metered"))env.put("metered",net.getBoolean("metered"));
            if(flags.optBoolean("ip"))env.put("addresses",net.getJSONArray("addresses"));
        }
        return config.put("environment",env).toString();
    }
}
