package top.kyarurat.signallab;

import java.util.*;
import org.json.*;

/** Cold-start handoff without a running controller, Android device or LSPosed process. */
final class StartupCheck {
    private static final String APP="example.alpha";
    private static final int UID=10101, BOOT=8;
    private static final long INSTALL=1700000000123L;
    private static final String A=StartupConfig.group(APP,UID,INSTALL);
    private static final String B=StartupConfig.group("example.beta",10102,INSTALL);
    private static int checks;

    private static void check(boolean ok,String reason){
        if(!ok)throw new AssertionError(reason);
        checks++;
    }
    private static void invalid(String pkg,int uid,long installed){
        try{
            StartupConfig.group(pkg,uid,installed);
            throw new AssertionError("unsafe group for "+pkg+" uid="+uid);
        }catch(IllegalArgumentException expected){checks++;}
    }
    private static String frame(String group,long version)throws Exception{
        return StartupConfig.encode(group,version,0,BOOT,PanelProvider.DEFAULTS);
    }
    private static void identity()throws Exception{
        String encoded=frame(A,7);
        check(!StartupConfig.decode(encoded,A,3,BOOT).temporary,"normal configuration can run independently");
        String paused=StartupConfig.encode(A,8,0,BOOT,PanelProvider.DEFAULTS,true);
        check(StartupConfig.decode(paused,A,3,BOOT+1).temporary,"capture pause must trigger live recovery");
        check(StartupConfig.decode(null,A,3,BOOT)==null && StartupConfig.decode("",A,3,BOOT)==null,
                "no frame on first install or after explicit cleanup");
        for(String group:new String[]{StartupConfig.group("example.beta",UID,INSTALL),
                StartupConfig.group(APP,UID+1,INSTALL),StartupConfig.group(APP,UID+100000,INSTALL),
                StartupConfig.group(APP,UID,INSTALL+1)})
            check(StartupConfig.decode(encoded,group,3,BOOT)==null,"different package, UID, user or installation");
        invalid(APP,1000,INSTALL);
        invalid(APP,99001,INSTALL);
        invalid("com.android.systemui",UID,INSTALL);
        invalid("top.kyarurat.signallab",UID,INSTALL);
        invalid(APP,UID,0);
        check(StartupConfig.decode(frame(A,0),A,3,BOOT)==null,"invalid revision");
        String unknownMask=StartupConfig.encode(A,1,4,BOOT,PanelProvider.DEFAULTS);
        check(StartupConfig.decode(unknownMask,A,3,BOOT)==null,"unknown permission bits");
        String oversized=new String(new char[StartupConfig.MAX_CHARS+1]).replace('\0','x');
        check(StartupConfig.decode(oversized,A,3,BOOT)==null,"reject large inputs before parsing");
        try{
            StartupConfig.encode(A,1,3,BOOT,oversized);
            throw new AssertionError("accepted oversized frame");
        }catch(JSONException expected){checks++;}
    }

    private static void filteredFrame()throws Exception{
        SharedPreferences store=new SharedPreferences();
        JSONObject data=new JSONObject("{gps:{lat:11,lon:22,accuracy:5},"
                +"cells:{status:'ok',operator:'Test',items:[{type:'LTE',id:'123',mcc:'001',mnc:'01'}]},"
                +"network:{available:true,status:'ok',transports:['WIFI'],metered:false,"
                +"addresses:['192.0.2.7/24'],dns:['PRIVATE_DNS'],publicIp:'PRIVATE_IP'}}");
        store.put(Environments.key(1),new JSONObject("{name:'PRIVATE_NAME'}").put("data",data).toString());
        store.put(Environments.key(2),"PRIVATE_OTHER_SLOT");
        store.put("profiles","PRIVATE_PROFILES");
        store.put("amap.key","PRIVATE_KEY");
        JSONObject config=Environments.config(1,data,
                new JSONObject("{version:2,operator:true,transport:true,metered:true,ip:true}"));
        config.getJSONObject("wifi").put("ssid","PRIVATE_DISABLED");
        JSONObject gps=config.getJSONObject("gps");
        MotionModel.configure(gps,new JSONObject("{mode:'drift',radius:5}"),null,50000);
        for(int saved=0;saved<=3;saved++){
            String wire=Environments.wireConfig(store,config,true,(saved&1)!=0,(saved&2)!=0);
            String encoded=StartupConfig.encode(A,11,saved,BOOT,wire);
            check(!encoded.contains("PRIVATE_"),"private settings must not reach the framework");
            for(int allowed=0;allowed<=3;allowed++){
                int mask=saved & allowed;
                StartupConfig entry=StartupConfig.decode(encoded,A,allowed,BOOT);
                check(entry.revision==11 && entry.permissions==mask,"no cached permission escalation");
                JSONObject cfg=new JSONObject(entry.wire),env=cfg.getJSONObject("environment");
                check(cfg.getBoolean("mockMarker") && cfg.getJSONObject("gps").getDouble("lon")==22,
                        "unrelated channels remain usable");
                for(String key:new String[]{"cells","operator"})
                    check(env.has(key)==((mask&1)!=0),"cell permission filters "+key);
                for(String key:new String[]{"transports","metered","addresses"})
                    check(env.has(key)==((mask&2)!=0),"network permission filters "+key);
                check(cfg.getJSONObject("gps").getJSONObject("motion").getLong("start")==50000,
                        "same boot keeps the drift time origin");
            }
            StartupConfig reboot=StartupConfig.decode(encoded,A,3,BOOT+1);
            JSONObject motion=new JSONObject(reboot.wire).getJSONObject("gps").getJSONObject("motion");
            check(motion.getLong("start")==0 && motion.getLong("seed")==gps.getJSONObject("motion").getLong("seed"),
                    "new boot resets drift time, not the active path");
        }
    }

    private static void gateAndWatch()throws Exception{
        StartupConfig.Gate gate=new StartupConfig.Gate();
        StartupConfig old=StartupConfig.decode(frame(A,8),A,0,BOOT);
        StartupConfig fresh=StartupConfig.decode(frame(A,9),A,0,BOOT);
        ScopeSessions sessions=new ScopeSessions();
        check(!gate.accept(null) && gate.accept(old),"valid frame on cold start");
        check(!sessions.accepts(APP,UID,100),"cold start does not authorize provider calls");
        sessions.replace(Collections.singletonMap(APP,UID),101);
        check(sessions.accepts(APP,UID,101),"live membership");
        gate.live(9);
        sessions.replace(null,102);
        check(!sessions.accepts(APP,UID,102) && gate.accept(fresh) && !gate.accept(old),
                "disconnect retains only current startup data, no provider grant");
        gate.reject();
        check(!gate.accept(StartupConfig.decode(frame(A,10),A,0,BOOT)),"refusal overrides even newer cache");
        gate.live(9);
        check(gate.accept(fresh) && !gate.accept(old),"live approval restores only current data");
        StartupConfig.Gate cold=new StartupConfig.Gate();
        check(cold.accept(fresh) && !cold.accept(old),"late callbacks cannot undo newer startup data");
        long start=10000,end=start+StartupConfig.WATCH_MS;
        check(!StartupConfig.watching(0,0,1) && !StartupConfig.watching(0,start,start-1),"unset or future watch");
        check(!StartupConfig.watching(start,start,start+1),"persisted heartbeat cannot wake a stopped panel");
        check(StartupConfig.watching(start,start+StartupConfig.PULSE_MS,start+StartupConfig.PULSE_MS),
                "first new pulse reconnects the app");
        check(StartupConfig.watching(0,start,start) && StartupConfig.watching(0,start,end-1),"active watch window");
        check(!StartupConfig.watching(0,start,end) && !StartupConfig.watching(0,start,end+1),"watch expires");
    }

    private static final class Store implements StartupConfig.Storage {
        Set<String> keys=Collections.emptySet();
        final Map<String,String> remote=new HashMap<>();
        int writes,reads,encodes;
        boolean failJournal;
        boolean lookupFailed;
        String status;
        String failGroup,failDelete,failEncode;
        final Set<String> removed=new HashSet<>(),unresolved=new HashSet<>();
        StartupConfig.Publisher publisher=new StartupConfig.Publisher();
        public Set<String> cleanup(){reads++;return new HashSet<>(keys);}
        public boolean journal(Set<String> groups){
            if(failJournal)return false;
            keys=new HashSet<>(groups);
            return true;
        }
        public boolean put(String group,String value){
            check(keys.contains(group),"persist cleanup key before writing");
            writes++;
            if(group.equals(failGroup))return false;
            if(value.isEmpty())remote.remove(group);
            else remote.put(group,value);
            return true;
        }
        public boolean delete(String group){
            check(!remote.containsKey(group),"notify before delete");
            if(group.equals(failDelete))return false;
            removed.add(group);
            return true;
        }
        boolean send(long version,StartupConfig.Target... targets){
            boolean written=publisher.publish(this,Arrays.asList(targets),unresolved,version,t->{
                encodes++;
                if(t.group.equals(failEncode))throw new JSONException("oversize");
                return StartupConfig.encode(t.group,version,t.mask,BOOT,PanelProvider.DEFAULTS);
            });
            status=StartupConfig.status(written,lookupFailed,unresolved);
            return "ready".equals(status);
        }
    }
    private static void publish()throws Exception{
        Store s=new Store();
        StartupConfig.Target a=new StartupConfig.Target(APP,UID,INSTALL,0);
        StartupConfig.Target b=new StartupConfig.Target("example.beta",10102,INSTALL,0);
        check(s.send(4) && s.writes==0,"empty initial scope");
        s.failJournal=true;
        check(!s.send(4,a,b) && s.writes==0,"no untracked frame if journal fails");
        s.failJournal=false;
        s.failGroup=B;
        check(!s.send(4,a,b) && s.remote.containsKey(A) && !s.remote.containsKey(B),
                "partial failure is not reported as success");
        s.failGroup=null;
        check(s.send(4,a,b) && s.writes==3 && frame(B,4).equals(s.remote.get(B)),"retry only failed frame");
        int reads=s.reads,encodes=s.encodes;
        check(s.send(4,b,a) && s.writes==3 && s.encodes==encodes && s.reads==reads,
                "stable scope avoids serialization and journal reads");
        s.publisher.reconnect();
        check(s.send(4,a,b) && s.writes==5,"reconnect republishes after losing remote state");
        s.failGroup=A;
        check(!s.send(5,a,b),"replacement failed");
        s.failGroup=null;
        check(s.send(5,a,b) && frame(A,5).equals(s.remote.get(A)),"failed revision is retried");
        s.failEncode=B;
        check(!s.send(6,a,b) && frame(B,5).equals(s.remote.get(B)) && frame(A,6).equals(s.remote.get(A)),
                "failed encoding preserves previous frame and updates other apps");
        s.failEncode=null;
        encodes=s.encodes;
        check(s.send(6,a,b) && s.encodes==encodes+1 && frame(B,6).equals(s.remote.get(B)),"retry encoder");
        StartupConfig.Target more=new StartupConfig.Target(APP,UID,INSTALL,3);
        check(s.send(6,more,b) && s.encodes==encodes+2 && StartupConfig.decode(s.remote.get(A),A,3,BOOT).permissions==3,
                "permission-only change invalidates one frame");
        check(s.send(6,a,b) && frame(A,6).equals(s.remote.get(A)),"revocation invalidates the same revision");
        s.failGroup=A;
        check(!s.send(6,b) && s.keys.contains(A),"failed removal stays journaled");
        s.failGroup=null;
        s.publisher=new StartupConfig.Publisher();
        s.failDelete=A;
        check(!s.send(6,b) && s.keys.contains(A) && !s.remote.containsKey(A),"failed delete stays journaled");
        s.failDelete=null;
        check(s.send(6,b) && s.removed.contains(A) && s.keys.equals(Collections.singleton(B)),
                "new instance completes revoked group cleanup");
        s.failJournal=true;
        check(!s.send(6) && s.remote.isEmpty() && s.keys.contains(B),"failed journal trim is not confirmed");
        s.failJournal=false;
        s.publisher=new StartupConfig.Publisher();
        check(s.send(6) && s.keys.isEmpty() && s.remote.isEmpty(),"empty scope clears all groups after restart");

        // Unknown identity for a package still listed by the service is not a revocation.
        s=new Store();
        StartupConfig.Target c=new StartupConfig.Target("other.example.beta",10103,INSTALL,0);
        check(s.send(7,a,b,c),"prepare scope");
        s.unresolved.add(b.name);
        s.keys.add(StartupConfig.CONTROL);
        s.keys.add("signallab_v1_0_1_not.valid");
        check(!s.send(8,a) && s.removed.equals(Collections.singleton(c.group)) &&
                frame(A,8).equals(s.remote.get(A)) && frame(B,7).equals(s.remote.get(B)),
                "transient lookup failure protects only the exact package, malformed keys are ignored");
        s.unresolved.clear();
        StartupConfig.Target reinstall=new StartupConfig.Target(b.name,b.uid,INSTALL+1,0);
        check(s.send(8,a,reinstall) && s.removed.contains(B) && s.remote.containsKey(reinstall.group),
                "new installation replaces old group");
    }
    private static void missingPackages()throws Exception{
        Store s=new Store();
        ScopeSessions sessions=new ScopeSessions();
        StartupConfig.Target a=new StartupConfig.Target(APP,UID,INSTALL,0);
        StartupConfig.Target b=new StartupConfig.Target("example.beta",10102,INSTALL,0);
        Map<String,Integer> installed=Collections.singletonMap(a.name,a.uid);
        Set<String> missing=Collections.singleton(b.name);
        check(s.send(10,a,b),"prepare installed apps");
        for(long now:new long[]{100,101,200,4100,8100,12099,12100,16100}){
            s.unresolved.clear();
            s.unresolved.addAll(sessions.replace(installed,missing,now));
            check(!sessions.accepts(b.name,b.uid,now),"missing app has no live access during grace");
            int reads=s.reads,encodes=s.encodes;
            boolean synced=s.send(11,a);
            check(frame(A,11).equals(s.remote.get(A)),"other apps still receive changes");
            if(now<12100){
                check(!synced && "pending".equals(s.status) && frame(B,10).equals(s.remote.get(B)) && s.removed.isEmpty(),
                        "rapid refresh and short package updates preserve the cold frame");
            }else{
                check(synced && !s.remote.containsKey(B) && s.removed.contains(B) && !s.keys.contains(B),
                        "stale scope entry stops blocking publication and releases the old group");
                if(now>12100)check(s.reads==reads && s.encodes==encodes,"stale package no longer defeats caching");
            }
        }
        check(s.send(11,a,b) && frame(B,11).equals(s.remote.get(B)),"returning app gets a fresh frame");
        s.unresolved.add(b.name);
        s.lookupFailed=true;
        for(int i=0;i<6;i++){
            check(!s.send(12,a) && "failed".equals(s.status) && frame(B,11).equals(s.remote.get(B)),
                    "an ordinary lookup failure never means uninstalled");
        }
        s.lookupFailed=false;
        s.failGroup=A;
        check(!s.send(13,a) && "failed".equals(s.status),"grace period cannot hide a storage failure");
        s.failGroup=null;
        check(!s.send(13,a) && "pending".equals(s.status),"after retry only the missing app is pending");
        s.unresolved.clear();
        check(s.send(13,a,b) && frame(B,13).equals(s.remote.get(B)),"hot update recovers before cleanup");
    }
    public static void main(String[] args)throws Exception{
        identity();
        filteredFrame();
        gateAndWatch();
        publish();
        missingPackages();
        System.out.println("PASS "+checks+" startup checks covering isolation, permissions, drift, watch and publisher retries");
    }
}
