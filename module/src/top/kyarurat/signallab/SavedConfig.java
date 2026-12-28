package top.kyarurat.signallab;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Decode independent preferences before exposing controller state. */
final class SavedConfig {
    final JSONObject config;
    final AppProfiles profiles;
    final String editor;
    final long revision;
    final boolean mockMarker;
    boolean changed;

    SavedConfig(Map<String,?> values,boolean scoped,boolean canFallback,int boot,long now)throws JSONException{
        long version=read(values,"revision",1L);
        revision=version>0 && version<Long.MAX_VALUE-1?version:1;
        changed|=revision!=version;
        config=parse(read(values,"config",PanelProvider.DEFAULTS),PanelProvider.DEFAULTS);
        JSONObject gps=config.optJSONObject("gps");
        mockMarker=read(values,"mockMarker",gps==null || gps.optBoolean("mockMarker",true));
        if(gps!=null && gps.has("mockMarker")){gps.remove("mockMarker");changed=true;}
        repair(config,canFallback,false);

        JSONObject entries=scoped?parse(read(values,"profiles","{}"),"{}"):new JSONObject();
        for(Iterator<?> it=entries.keys();it.hasNext();){
            String name=(String)it.next();
            JSONObject record=entries.optJSONObject(name);
            if(record==null){it.remove();changed=true;continue;}
            JSONObject snapshot=record.optJSONObject("snapshot");
            if(snapshot!=null && validSlot(snapshot))
                repair(snapshot,canFallback,false);
            else{
                if(record.has("snapshot")){
                    record.remove("snapshot");
                    changed=true;
                    // A lost binding should follow shared GPS unless an explicit override survives.
                    try{channel("gps",record.getJSONObject("gps"));}
                    catch(JSONException invalid){it.remove();continue;}
                }
                repair(record,canFallback,true);
            }
        }
        AppProfiles restored=new AppProfiles(entries.toString());
        editor=scoped?read(values,"profile.editor",""):"";

        // A malformed capture backup must not replace a valid GPS channel.
        String pending=read(values,"capture.gps","");
        long pause=read(values,"capture.started",0L);
        boolean reboot=read(values,"motion.boot",boot)!=boot;
        if(values.containsKey("capture.gps") || values.containsKey("capture.started") || reboot)changed=true;
        boolean resumed=false;
        if(!pending.isEmpty()){
            try{
                JSONObject paused=new JSONObject(pending);
                channel("gps",paused);
                config.put("gps",paused);
                repair(config,canFallback,true);
                resumed=true;
            }catch(JSONException corrupt){ /* retain the last valid channel */ }
        }
        if(reboot || (resumed && pause>0 && pause<=now)){
            long delta=reboot?0:now-pause;
            MotionModel.shift(config.getJSONObject("gps"),delta,reboot);
            restored=restored.shiftMotion(delta,reboot);
        }
        profiles=restored;
    }

    @SuppressWarnings("unchecked")
    private <T> T read(Map<String,?> values,String key,T fallback){
        if(!values.containsKey(key))return fallback;
        Object value=values.get(key);
        if(fallback.getClass().isInstance(value))return (T)value;
        changed=true;
        return fallback;
    }

    private JSONObject parse(String raw,String fallback)throws JSONException{
        try{return new JSONObject(raw);}
        catch(JSONException corrupt){changed=true;return new JSONObject(fallback);}
    }

    private static boolean validSlot(JSONObject cfg){
        try{num(cfg,"slot",1,10,true);return true;}
        catch(JSONException invalid){return false;}
    }

    private void repair(JSONObject cfg,boolean canFallback,boolean gpsOnly)throws JSONException{
        for(String key:new String[]{"gps","wifi","ble"}){
            if(gpsOnly && !"gps".equals(key))continue;
            try{channel(key,cfg.getJSONObject(key));}
            catch(JSONException corrupt){
                cfg.put(key,new JSONObject(PanelProvider.DEFAULTS).getJSONObject(key));
                cfg.remove(key+"List");
                JSONObject replay=cfg.optJSONObject("replay");
                if(replay!=null){
                    replay.put(key,false);
                    if("wifi".equals(key))replay.put("connection",false);
                }
                changed=true;
            }
        }
        JSONObject gps=cfg.getJSONObject("gps");
        if(!gps.has("fallback") || (!canFallback && gps.optBoolean("fallback"))){
            gps.put("fallback",false);
            changed=true;
        }
        if(gps.has("motion")){
            JSONObject motion=gps.optJSONObject("motion");
            try{
                if(motion==null)throw new JSONException("motion");
                num(motion,"seed",0,(1L<<52)-1,true);
                num(motion,"start",0,(1L<<53)-1,true);
                MotionModel.options(motion);
            }catch(JSONException corrupt){gps.remove("motion");changed=true;}
        }
        if(cfg.has("replay") && cfg.optJSONObject("replay")==null){cfg.remove("replay");changed=true;}
        if(cfg.has("slot") && !validSlot(cfg)){
            for(String key:new String[]{"slot","replay","replayVersion","wifiList","bleList"})cfg.remove(key);
            changed=true;
        }
    }

    static double num(JSONObject j,String k,double min,double max,boolean integer) throws JSONException {
        Object v=j.get(k);
        if(!(v instanceof Number)) throw new JSONException(k);
        double x=((Number)v).doubleValue();
        if(!(x>=min && x<=max) || (integer && x!=Math.rint(x))) throw new JSONException(k);
        return x;
    }

    static JSONObject validate(JSONObject src)throws JSONException{
        JSONObject clean=new JSONObject();
        for(String key:new String[]{"gps","wifi","ble"})clean.put(key,channel(key,src.getJSONObject(key)));
        return clean;
    }
    private static JSONObject channel(String key,JSONObject in)throws JSONException{
        JSONObject out=new JSONObject();
        if(!(in.get("on") instanceof Boolean)) throw new JSONException("on");
        out.put("on",in.getBoolean("on"));
        if("gps".equals(key)){
            if(in.has("fallback") && !(in.get("fallback") instanceof Boolean))throw new JSONException("fallback");
            out.put("lat",num(in,"lat",-90,90,false)).put("lon",num(in,"lon",-180,180,false))
               .put("accuracy",num(in,"accuracy",0.1,10000,false))
               .put("satelliteLimit",in.has("satelliteLimit")?(int)num(in,"satelliteLimit",0,128,true):0)
               .put("fallback",in.optBoolean("fallback",false));
        } else {
            String n="wifi".equals(key)?"ssid":"name", a="wifi".equals(key)?"bssid":"address";
            if(!(in.get(n) instanceof String) || !(in.get(a) instanceof String))throw new JSONException(key);
            String name=in.getString(n), addr=in.getString(a).toUpperCase(Locale.ROOT);
            if(!addr.matches("[A-F0-9]{2}(:[A-F0-9]{2}){5}") || name.trim().isEmpty()
              || name.getBytes(StandardCharsets.UTF_8).length>32 || name.matches("(?s).*\\p{Cntrl}.*"))
                throw new JSONException(key);
            out.put(n,name).put(a,addr).put("rssi",(int)num(in,"rssi",-127,-1,true));
        }
        return out;
    }
}
