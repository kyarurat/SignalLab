package top.kyarurat.signallab;

import java.util.*;
import org.json.*;

/**
 * A binding is either a GPS override on the shared defaults, or the editable
 * configuration of one slot. Radio lists are always resolved from private storage.
 * All changes return a new value for use in the controller's atomic preference commit.
 */
final class AppProfiles {
    private final JSONObject entries;
    AppProfiles(){entries=new JSONObject();}
    AppProfiles(String serialized)throws JSONException{entries=new JSONObject(serialized);}
    String serialize(){return entries.toString();}
    boolean has(String name){return name!=null && entries.optJSONObject(name)!=null;}
    private AppProfiles copy()throws JSONException{return new AppProfiles(serialize());}
    private static JSONObject cloneJson(JSONObject data)throws JSONException{return new JSONObject(data.toString());}
    private List<String> names(){
        ArrayList<String> result=new ArrayList<>();
        for(Iterator<?> keys=entries.keys();keys.hasNext();)result.add((String)keys.next());
        Collections.sort(result);
        return result;
    }
    private JSONObject bound(String name){
        JSONObject record=entries.optJSONObject(name);
        return record==null?null:record.optJSONObject("snapshot");
    }
    int slot(String name){
        JSONObject cfg=bound(name);
        return cfg==null?0:cfg.optInt("slot");
    }
    String mode(String name){
        if(name==null || name.isEmpty())return "shared";
        if(!has(name))return "follow";
        return bound(name)!=null?"snapshot":"location";
    }
    private static void gps(JSONObject config,JSONObject override)throws JSONException{
        config.put("gps",cloneJson(override));
        JSONObject flags=config.optJSONObject("replay");
        if(flags!=null)flags.put("gps",false);
    }
    JSONObject effective(String name,JSONObject shared,boolean pause)throws JSONException{
        JSONObject active=bound(name);
        if(active==null)active=shared;
        boolean override=has(name) && bound(name)==null;
        if(!override && !pause)return active;
        JSONObject cfg=cloneJson(active);
        if(override)gps(cfg,entries.getJSONObject(name).getJSONObject("gps"));
        if(pause){
            cfg.getJSONObject("gps").put("on",false);
            if(cfg.has("replay"))cfg.getJSONObject("replay").put("gps",false);
        }
        return cfg;
    }
    AppProfiles applyGps(String name,JSONObject value)throws JSONException{
        if(name.isEmpty())throw new JSONException("missing profile");
        AppProfiles changed=copy();
        JSONObject snapshot=changed.bound(name);
        if(snapshot!=null){
            if(Environments.sameSource(snapshot.getJSONObject("gps"),value))snapshot.put("gps",cloneJson(value));
            else gps(snapshot,value);
        }
        else changed.entries.put(name,new JSONObject().put("gps",cloneJson(value)));
        return changed;
    }
    AppProfiles shiftMotion(long delta,boolean reboot)throws JSONException{
        AppProfiles next=copy();
        for(String name:next.names()){
            JSONObject active=next.bound(name);
            if(active==null)active=next.entries.getJSONObject(name);
            MotionModel.shift(active.getJSONObject("gps"),delta,reboot);
        }
        return next;
    }
    AppProfiles bind(String name,JSONObject slotConfig)throws JSONException{
        if(name.isEmpty() || slotConfig.optInt("slot")<1 || slotConfig.optInt("slot")>10)
            throw new JSONException("invalid slot");
        AppProfiles changed=copy();
        changed.entries.put(name,new JSONObject().put("snapshot",cloneJson(slotConfig)));
        return changed;
    }
    AppProfiles follow(String name)throws JSONException{
        AppProfiles changed=copy();
        changed.entries.remove(name);
        return changed;
    }
    AppProfiles withoutSlot(int number)throws JSONException{
        if(number<1 || number>10)throw new JSONException("invalid slot");
        AppProfiles changed=copy();
        for(String name:names())if(slot(name)==number)changed.entries.remove(name);
        return changed;
    }
    boolean anyGps(JSONObject shared)throws JSONException{
        if(shared.getJSONObject("gps").optBoolean("on"))return true;
        for(String name:names()){
            JSONObject snapshot=bound(name);
            if((snapshot==null?entries.getJSONObject(name):snapshot).getJSONObject("gps").optBoolean("on"))
                return true;
        }
        return false;
    }
    JSONObject summary(String editor,JSONObject shared)throws JSONException{
        JSONArray bindings=new JSONArray();
        for(String name:names())bindings.put(new JSONObject().put("pkg",name)
            .put("mode",mode(name)).put("slot",slot(name)));
        return new JSONObject().put("editPkg",editor).put("mode",mode(editor)).put("bindings",bindings)
            .put("sharedSlot",shared.optInt("slot")).put("anyGps",anyGps(shared));
    }
}
