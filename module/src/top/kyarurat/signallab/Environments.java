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
        String stored=prefs.getString(key(slot),null);
        return stored==null?null:new JSONObject(stored);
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
            .put("hasNetwork",hasNetwork(data)).put("networkAvailable",net!=null&&net.optBoolean("available"))
            .put("networkType",networkType(net))
            .put("networkStatus",net==null?"":net.optString("status"))
            .put("hasIp",net!=null && count(net,"addresses")>0)
            .put("hasDns",net!=null && count(net,"dns")>0)
            .put("hasLink",hasLink(net))
            .put("hasPublicIp",net!=null && net.has("publicIp"))
            .put("publicIpStatus",net==null?"":net.optString("publicIpStatus"));
    }
    private static final String[] REPLAY_KEYS={"cells","transport","ip","publicIp","dns","link","full"};
    static JSONObject replay(JSONObject config)throws JSONException{
        JSONObject flags=config.optJSONObject("replay");
        JSONObject selected=new JSONObject();
        for(String key:REPLAY_KEYS)selected.put(key,flags!=null && flags.optBoolean(key));
        return selected;
    }
    static void setReplay(JSONObject config,JSONObject data,JSONObject options)throws JSONException{
        if(options==null)options=new JSONObject();
        for(String key:REPLAY_KEYS){
            if(options.has(key)&&!(options.opt(key) instanceof Boolean))throw new JSONException(key);
        }
        // A client must explicitly request the full snapshot. Preserve older
        // panels' defaults instead of silently broadening their data access.
        boolean all=options.optBoolean("full");
        JSONObject net=data.optJSONObject("network");
        boolean network=hasNetwork(data);
        JSONObject flags=new JSONObject()
            .put("full",all)
            .put("cells",(all || options.optBoolean("cells",true)) && cellCount(data)>0)
            .put("transport",(all || options.optBoolean("transport",true)) && network)
            .put("ip",(all || options.optBoolean("ip")) && network && count(net,"addresses")>0)
            .put("publicIp",(all || options.optBoolean("publicIp")) && network && net.has("publicIp"))
            .put("dns",(all || options.optBoolean("dns")) && network && count(net,"dns")>0)
            .put("link",(all || options.optBoolean("link")) && network && hasLink(net));
        config.put("replay",flags);
    }
    // Used only after the provider has authenticated the selected, same-signer probe.
    static JSONObject probeSnapshot(SharedPreferences prefs,JSONObject config,long revision)throws JSONException{
        int slot=config.optInt("slot");
        JSONObject record=slot==0?null:read(prefs,slot);
        JSONObject result=new JSONObject().put("slot",record==null?0:slot).put("revision",revision)
            .put("replay",replay(config));
        if(record!=null){
            JSONObject data=record.getJSONObject("data");
            if(result.getJSONObject("replay").optBoolean("full")){
                result.put("snapshot",data).put("name",record.optString("name"))
                    .put("capturedAt",record.optLong("capturedAt")).put("savedAt",record.optLong("savedAt"));
            }else{
                result.put("snapshot",new JSONObject().put("cells",data.optJSONObject("cells"))
                    .put("network",data.optJSONObject("network")));
            }
        }
        return result;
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
                .put("capturing",ticket!=null).put("captureId",ticket==null?JSONObject.NULL:captureId)
                .put("draft",pending==null?JSONObject.NULL:
                    summary(pending).put("capturedAt",capturedAt).put("captureId",draftId));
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
        JSONObject flags=old.optJSONObject("replay");
        if(flags!=null){
            boolean keep=edited.has("slot");
            for(String key:REPLAY_KEYS)keep|=flags.optBoolean(key);
            if(keep)edited.put("slot",active).put("replay",flags);
        }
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
