package top.kyarurat.signallab;

import java.util.*;
import org.json.*;

/** Framework cache of effective, already-filtered data. Never an authority for provider calls. */
final class StartupConfig {
    static final String CONTROL="signallab_live_v1", FRAME="frame", WATCH="watch_elapsed";
    static final long WATCH_MS=12000, PULSE_MS=1000;
    static final int MAX_CHARS=128*1024;
    final long revision;
    final int permissions;
    final String wire;
    final boolean temporary;

    private StartupConfig(long revision,int permissions,String wire,boolean temporary){
        this.revision=revision;
        this.permissions=permissions;
        this.wire=wire;
        this.temporary=temporary;
    }

    // Bind an entry to this installation and Android user. Groups are not an ACL.
    static String group(String pkg,int uid,long installed){
        if(!ScopeSessions.eligible(pkg,uid) || installed<=0)throw new IllegalArgumentException();
        return "signallab_v1_"+uid+"_"+installed+"_"+pkg;
    }

    static String encode(String group,long revision,int permissions,int boot,String wire)throws JSONException{
        return encode(group,revision,permissions,boot,wire,false);
    }
    static String encode(String group,long revision,int permissions,int boot,String wire,boolean temporary)throws JSONException{
        String value=new JSONObject().put("group",group).put("rev",revision).put("permissions",permissions)
                .put("boot",boot).put("temporary",temporary).put("cfg",wire).toString();
        if(value.length()>MAX_CHARS)throw new JSONException("startup payload too large");
        return value;
    }

    static StartupConfig decode(String value,String group,int allowed,int boot)throws JSONException{
        if(value==null || value.isEmpty() || value.length()>MAX_CHARS)return null;
        JSONObject entry=new JSONObject(value);
        long revision=entry.getLong("rev");
        int saved=entry.getInt("permissions");
        if(!entry.getString("group").equals(group) || revision<1 || (saved & ~3)!=0)return null;
        int mask=saved & allowed;
        JSONObject cfg=new JSONObject(entry.getString("cfg"));
        JSONObject env=cfg.optJSONObject("environment");
        if(env!=null){
            if((mask&1)==0){env.remove("cells");env.remove("operator");}
            if((mask&2)==0){env.remove("transports");env.remove("metered");env.remove("addresses");}
        }
        if(boot>=0 && boot!=entry.getInt("boot"))MotionModel.shift(cfg.getJSONObject("gps"),0,true);
        // A paused capture needs the live provider to finish or recover after a process death.
        return new StartupConfig(revision,mask,cfg.toString(),entry.optBoolean("temporary"));
    }

    static boolean watching(long initial,long since,long now){
        // A pulse persisted before the app attached may outlive a stopped controller.
        return since!=initial && since>0 && now>=since && now-since<WATCH_MS;
    }

    /** An explicit refusal or a newer live revision outranks any delayed preference callback. */
    static final class Gate {
        private boolean denied;
        private long floor;
        void reject(){denied=true;}
        void live(long revision){denied=false;floor=revision;}
        boolean accept(StartupConfig candidate){
            if(denied || candidate==null || candidate.revision<floor)return false;
            floor=candidate.revision;
            return true;
        }
    }

    // The journal is private, but a malformed entry must never delete an unrelated group.
    private static String packageOf(String key){
        if(key==null || !key.startsWith("signallab_v1_"))return null;
        String[] parts=key.split("_",5);
        if(parts.length!=5)return null;
        try{
            String pkg=parts[4];
            return key.equals(group(pkg,Integer.parseInt(parts[2]),Long.parseLong(parts[3])))?pkg:null;
        }catch(IllegalArgumentException malformed){return null;}
    }

    static final class Target {
        final String name,group;
        final int uid,mask;
        Target(String name,int uid,long installed,int mask){
            this.name=name;
            this.uid=uid;
            this.group=group(name,uid,installed);
            this.mask=mask;
        }
    }

    interface Encoder {String encode(Target target)throws JSONException;}
    interface Storage {
        Set<String> cleanup();
        boolean journal(Set<String> groups);
        boolean put(String group,String value);
        boolean delete(String group);
    }

    static String status(boolean written,boolean lookupFailed,Set<String> unresolved){
        if(!written || lookupFailed)return "failed";
        return unresolved.isEmpty()?"ready":"pending";
    }

    /** One writer on the scope worker. Persist cleanup keys before publishing, never scope grants. */
    static final class Publisher {
        // A revision fixes the wire data, but package identity and grants can change independently.
        private final Map<String,Integer> confirmed=new HashMap<>();
        private long revision=-1;
        private boolean complete;
        void reconnect(){confirmed.clear();complete=false;}
        boolean publish(Storage storage,Collection<Target> targets,Set<String> unresolved,
                        long version,Encoder encoder){
            if(revision!=version){reconnect();revision=version;}
            Set<String> desired=new HashSet<>();
            boolean unchanged=complete && unresolved.isEmpty() && targets.size()==confirmed.size();
            for(Target t:targets){
                desired.add(t.group);
                unchanged&=Integer.valueOf(t.mask).equals(confirmed.get(t.group));
            }
            if(unchanged)return true;
            complete=false;
            Set<String> previous=storage.cleanup();
            Set<String> pending=new HashSet<>(previous);
            if(pending.addAll(desired) && !storage.journal(new HashSet<>(pending)))return false;
            // Report storage errors independently of packages still being resolved.
            boolean ok=true;
            for(String group:previous){
                if(desired.contains(group))continue;
                String pkg=packageOf(group);
                if(pkg==null){pending.remove(group);continue;}
                if(unresolved.contains(pkg))continue;
                confirmed.remove(group);
                // Notify running processes before removing the now-obsolete preference group.
                if(storage.put(group,"") && storage.delete(group))pending.remove(group);
                else ok=false;
            }
            if(!pending.containsAll(previous) && !storage.journal(pending))ok=false;
            for(Target t:targets){
                if(Integer.valueOf(t.mask).equals(confirmed.get(t.group)))continue;
                // Keep the previous frame until a replacement can actually be encoded.
                confirmed.remove(t.group);
                try{
                    if(storage.put(t.group,encoder.encode(t)))confirmed.put(t.group,t.mask);
                    else ok=false;
                }catch(JSONException | RuntimeException unavailable){ok=false;}
            }
            complete=ok && unresolved.isEmpty();
            return ok;
        }
    }
}
