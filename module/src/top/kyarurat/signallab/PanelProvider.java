package top.kyarurat.signallab;
import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** One configuration with a separately selected source of recent readings. */
public final class PanelProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://top.kyarurat.signallab.control/session");
    static final String DEMO = "top.kyarurat.signalprobe";
    static final String PEER = DEMO+".peer";
    static final int B64 = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    static final String DEFAULTS = "{gps:{on:false,lat:31.2304,lon:121.4737,accuracy:10,satelliteLimit:0,fallback:false},"
            + "wifi:{on:false,ssid:'Lab-WiFi',bssid:'02:00:00:00:00:11',rssi:-50},"
            + "ble:{on:false,name:'Lab-BLE',address:'02:00:00:00:00:22',rssi:-60}}";
    private static final long PAUSE_SETTLE_MS=3000, PAUSE_TIMEOUT_MS=30000;
    private String pkg;
    private JSONObject config;
    private AppProfiles profiles=new AppProfiles();
    private String editor="";
    private long revision,lastGrant;
    private final ScopeSessions sessions=new ScopeSessions();
    private Handler scopeWorker;
    private long scopeGeneration;
    private long connectingSince,nextPulse;
    private boolean scopeConfirmed;
    private String cacheState="pending";
    private long publishedGeneration=-1;
    private final StartupConfig.Publisher publisher=new StartupConfig.Publisher();
    private Set<String> unresolvedPackages=Collections.emptySet();
    private final Runnable watchTask=this::signalWatch;
    private Set<String> granted=Collections.emptySet();
    private Map<String,String> scopeLabels=Collections.emptyMap();
    private final Runnable reread=this::refreshMembership;
    private boolean mockMarker=true;
    private JSONObject pausedGps;
    private String pauseId;
    private boolean captureIssued, queryPublicIp;
    private long pauseReadyAt,captureExpires,pauseStarted;
    private int boot;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Runnable timeout;
    private final Map<String,String> wires=new HashMap<>();
    private static volatile PanelProvider instance;
    static JSONObject localDetails(int slot,long revision)throws JSONException{
        PanelProvider p=instance;
        if(p==null)return error("信号台正在启动");
        synchronized(p){
            if(revision!=p.revision)return error("配置已变更，请刷新后重新查看");
            return Environments.localDetails(prefs(p.getContext()),slot,p.revision);
        }
    }
    // In-process map actions share the same lock as Web edits and snapshot capture.
    static JSONObject mapState() throws JSONException {
        PanelProvider p=instance;
        if(p==null)throw new IllegalStateException();
        synchronized(p){
            JSONObject gps=p.effective(p.editor).getJSONObject("gps");
            return new JSONObject().put("pkg",p.mapTarget()).put("revision",p.revision)
                    .put("on",gps.getBoolean("on") && p.pausedGps==null && !p.captureIssued)
                    .put("lat",gps.getDouble("lat")).put("lon",gps.getDouble("lon"))
                    .put("motion",gps.optJSONObject("motion"));
        }
    }

    static boolean applyMapPoint(String target,long expectedRevision,MapPoint point) throws Exception {
        PanelProvider p=instance;
        if(p==null || point==null)return false;
        synchronized(p){
            p.maintainCapture(SystemClock.elapsedRealtime());
            if(!p.mapTarget().equals(target) || p.revision!=expectedRevision || p.pausedGps!=null ||
                    p.captureIssued || !p.effective(p.editor).getJSONObject("gps").getBoolean("on") ||
                    (!p.editor.isEmpty() && !p.sessions.names(SystemClock.elapsedRealtime()).contains(p.editor)))return false;
            // Copy the live configuration, including slot and replay flags. Never edit the saved snapshot.
            JSONObject next=new JSONObject(p.effective(p.editor).toString());
            JSONObject gps=next.getJSONObject("gps");
            if(gps.getDouble("lat")==point.lat && gps.getDouble("lon")==point.lon)return true;
            gps.put("lat",point.lat).put("lon",point.lon);
            MotionModel.configure(gps,gps.optJSONObject("motion"),null,SystemClock.elapsedRealtime());
            if(!next.isNull("replay"))next.getJSONObject("replay").put("gps",false);
            if(p.editor.isEmpty())p.save(p.pkg,next);
            else p.saveProfiles(p.profiles.applyGps(p.editor,gps));
            return true;
        }
    }

    private String mapTarget(){return ScopeSource.SUPPORTED?"@scope:"+editor:pkg;}
    private JSONObject effective(String name)throws JSONException{
        return ScopeSource.SUPPORTED?profiles.effective(name,config,pausedGps!=null):config;
    }
    static boolean validTicket(String ticket){return Environments.valid(ticket);}
    static boolean validRequest(String body){return PanelRequest.valid(body);}
    static boolean requestPublicIp(String ticket){
        PanelProvider provider=instance;
        if(provider==null)return false;
        synchronized(provider){
            return provider.queryPublicIp && Environments.valid(ticket);
        }
    }
    static boolean claimCapture(String ticket){
        PanelProvider provider=instance;
        if(provider==null)return false;
        synchronized(provider){
            if(!Environments.claim(ticket))return false;
            provider.armTimeout(Environments.ticketDeadline());
            return true;
        }
    }
    static void abortCapture(String ticket){
        PanelProvider provider=instance;
        if(provider!=null)synchronized(provider){
            if(Environments.abort(ticket))provider.onCaptureFinished();
        }
    }
    static void finishCapture(String ticket,JSONObject data){
        PanelProvider provider=instance;
        if(provider!=null)synchronized(provider){
            if(Environments.finish(ticket,data))provider.onCaptureFinished();
        }
    }
    private final Map<String,JSONObject> readings = new HashMap<>();
    static SharedPreferences prefs(Context c){ return c.getSharedPreferences("control",0); }
    static String selected(Context c){
        try{return prefs(c).getString("pkg",DEMO);}
        catch(ClassCastException corrupt){return DEMO;}
    }
    static void share(Context c,String target){
        // Grant narrow package visibility. No file operations are implemented.
        try { c.grantUriPermission(target,URI,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch(RuntimeException ignored){}
    }
    public boolean onCreate(){
        Context c=getContext();
        pkg=selected(c);
        SharedPreferences store=prefs(c);
        try {
            boot=android.provider.Settings.Global.getInt(c.getContentResolver(),android.provider.Settings.Global.BOOT_COUNT,0);
            SavedConfig saved=new SavedConfig(store.getAll(),ScopeSource.SUPPORTED,Build.VERSION.SDK_INT>=31,
                    boot,SystemClock.elapsedRealtime());
            config=saved.config;
            profiles=saved.profiles;
            editor=saved.editor;
            mockMarker=saved.mockMarker;
            revision=saved.revision;
            if(Environments.migrate(store,config) || saved.changed){
                long next=revision+1;
                SharedPreferences.Editor change=store.edit().putString("config",config.toString()).putLong("revision",next)
                        .putBoolean("mockMarker",mockMarker).putInt("motion.boot",boot)
                        .remove("capture.gps").remove("capture.started");
                if(ScopeSource.SUPPORTED)change.putString("profiles",profiles.serialize()).putString("profile.editor",editor);
                if(change.commit())revision=next;
            }
        }
        catch(JSONException e){return false;}
        if(ScopeSource.SUPPORTED){
            connectingSince=SystemClock.elapsedRealtime();
            HandlerThread thread=new HandlerThread("SignalLabScope",android.os.Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            scopeWorker=new Handler(thread.getLooper());
            ScopeSource.start(()->{
                synchronized(PanelProvider.this){
                    scopeGeneration++;
                    connectingSince=SystemClock.elapsedRealtime();
                    scopeConfirmed=false;
                    cacheState="pending";
                    sessions.replace(null,SystemClock.elapsedRealtime());
                    readings.clear();
                }
                queueRefresh();
            });
            queueRefresh();
        }else share(c,pkg);
        instance=this;
        return true;
    }
    private void queueRefresh(){
        if(scopeWorker==null)return;
        scopeWorker.removeCallbacks(reread);
        scopeWorker.post(reread);
    }
    private void revoke(String name){
        try{getContext().revokeUriPermission(name,URI,Intent.FLAG_GRANT_READ_URI_PERMISSION);}
        catch(RuntimeException ignored){}
    }
    private void refreshMembership(){
        final long generation;
        synchronized(this){generation=scopeGeneration;}
        Context context=getContext();
        Map<String,Integer> members=null;
        Map<String,StartupConfig.Target> targets=new HashMap<>();
        Set<String> missing=new HashSet<>(),unresolved=new HashSet<>();
        Map<String,String> labels=new TreeMap<>();
        try{
            List<String> names=ScopeSource.read();
            if(names!=null){
                members=new TreeMap<>();
                PackageManager pm=context.getPackageManager();
                for(String name:names){
                    if(name==null || name.isEmpty())continue;
                    try{
                        PackageInfo entry=pm.getPackageInfo(name,0);
                        ApplicationInfo info=entry.applicationInfo;
                        if(info==null){unresolved.add(name);continue;}
                        if(info.enabled && ScopeSessions.eligible(name,info.uid)){
                            targets.put(name,new StartupConfig.Target(name,info.uid,entry.firstInstallTime,permissionMask(pm,name)));
                            members.put(name,info.uid);
                            try{
                                String text=info.loadLabel(pm).toString().trim();
                                if(!text.isEmpty() && text.length()<=80)labels.put(name,text);
                            }catch(RuntimeException ignored){}
                        }
                    }catch(PackageManager.NameNotFoundException absent){
                        // Package replacement can briefly make an in-scope app disappear.
                        missing.add(name);
                    }catch(RuntimeException unavailable){
                        unresolved.add(name);
                    }
                }
            }
        }catch(RuntimeException unavailable){members=null;}
        long now=SystemClock.elapsedRealtime();
        Set<String> current;
        boolean lookupFailed=!unresolved.isEmpty();
        synchronized(this){
            if(generation!=scopeGeneration)return;
            if(!sessions.matches(members,now))cacheState="pending";
            unresolved.addAll(sessions.replace(members,missing,now));
            unresolvedPackages=members==null?Collections.emptySet():unresolved;
            if(members!=null)scopeConfirmed=true;
            scopeLabels=labels;
            current=sessions.names(now);
            if(!current.contains(pkg)){
                readings.clear();
                if(!current.isEmpty() && !unresolvedPackages.contains(pkg) && pausedGps==null && !captureIssued){
                    pkg=current.iterator().next();
                    prefs(context).edit().putString("pkg",pkg).apply();
                }
            }
        }
        for(String name:granted)if(!current.contains(name))revoke(name);
        for(String name:current)if(!granted.contains(name) || now-lastGrant>=30000)share(context,name);
        if(now-lastGrant>=30000)lastGrant=now;
        granted=current;
        if(members!=null)publishStartup(targets.values(),unresolved,lookupFailed,generation);
        if(!scopeWorker.hasCallbacks(reread))scopeWorker.postDelayed(reread,4000);
    }
    // Each foreground poll can renew the pulse. No background timer keeps the controller alive.
    private void watch(long now){
        if(scopeWorker==null || now<nextPulse)return;
        nextPulse=now+StartupConfig.PULSE_MS;
        if(!scopeWorker.hasCallbacks(watchTask))scopeWorker.post(watchTask);
    }
    private void signalWatch(){
        try{
            SharedPreferences control=ScopeSource.preferences(StartupConfig.CONTROL);
            if(control!=null)control.edit().putLong(StartupConfig.WATCH,SystemClock.elapsedRealtime()).commit();
        }catch(RuntimeException | LinkageError unavailable){ /* next poll retries */ }
    }

    private void publishStartup(Collection<StartupConfig.Target> targets,Set<String> unresolved,
                                boolean lookupFailed,long generation){
        final long version;
        synchronized(this){
            if(generation!=scopeGeneration || !sessions.ready(SystemClock.elapsedRealtime()))return;
            version=revision;
        }
        String status;
        try{
            if(publishedGeneration!=generation && ScopeSource.preferences(StartupConfig.CONTROL)==null)
                status="unsupported";
            else{
                if(publishedGeneration!=generation){
                    publisher.reconnect();
                    publishedGeneration=generation;
                }
                boolean written=publishFrames(targets,unresolved,generation,version);
                status=StartupConfig.status(written,lookupFailed,unresolved);
            }
        }catch(RuntimeException | LinkageError unavailable){status="failed";}
        synchronized(this){
            if(generation==scopeGeneration && revision==version)cacheState=status;
        }
    }

    private boolean publishFrames(Collection<StartupConfig.Target> targets,Set<String> unresolved,
                                  long generation,long version){
        SharedPreferences store=prefs(getContext());
        // Never use persisted identifiers for authorization. Only a fresh scope may publish data.
        return publisher.publish(new StartupConfig.Storage(){
            private boolean current(){
                synchronized(PanelProvider.this){
                    return generation==scopeGeneration && version==revision &&
                            sessions.ready(SystemClock.elapsedRealtime());
                }
            }
            public Set<String> cleanup(){
                return new HashSet<>(store.getStringSet("startup.cleanup",Collections.emptySet()));
            }
            public boolean journal(Set<String> groups){
                return current() && store.edit().putStringSet("startup.cleanup",groups).commit();
            }
            public boolean put(String group,String value){
                if(!current())return false;
                try{
                    SharedPreferences remote=ScopeSource.preferences(group);
                    return remote!=null && remote.edit().putString(StartupConfig.FRAME,value).commit();
                }catch(RuntimeException | LinkageError unavailable){return false;}
            }
            public boolean delete(String group){
                if(!current())return false;
                try{ScopeSource.delete(group);return true;}
                catch(RuntimeException | LinkageError unavailable){return false;}
            }
        },targets,unresolved,version,t->{
            final String cfg;
            final boolean paused;
            synchronized(this){
                if(generation!=scopeGeneration || version!=revision ||
                        !sessions.accepts(t.name,t.uid,SystemClock.elapsedRealtime()))throw new JSONException("scope");
                cfg=wire(t.name,t.mask);
                paused=pausedGps!=null;
            }
            return StartupConfig.encode(t.group,version,t.mask,boot,cfg,paused);
        });
    }
    static JSONObject error(String message){
        try{return new JSONObject().put("error",message);} catch(Exception e){return new JSONObject();}
    }
    private boolean eligible(ApplicationInfo a){
        return a!=null && a.enabled && ScopeSessions.eligible(a.packageName,a.uid);
    }
    private JSONObject apps() throws JSONException{
        PackageManager pm=getContext().getPackageManager();
        Intent q=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> seen=new HashSet<>();
        JSONArray list=new JSONArray();
        for(ResolveInfo r:pm.queryIntentActivities(q,0)){
            ApplicationInfo a=r.activityInfo.applicationInfo;
            if(eligible(a) && seen.add(a.packageName))
                list.put(new JSONObject().put("pkg",a.packageName).put("label",a.loadLabel(pm).toString()));
        }
        return new JSONObject().put("apps",list);
    }
    private void save(String next,JSONObject data) throws Exception{
        save(next,data,prefs(getContext()).edit());
    }
    private void save(String next,JSONObject data,SharedPreferences.Editor edit) throws Exception{
        commit(next,data,edit,profiles);
    }
    private void saveProfiles(AppProfiles changed)throws Exception{
        commit(pkg,config,prefs(getContext()).edit(),changed);
    }
    private void commit(String next,JSONObject data,SharedPreferences.Editor edit,AppProfiles changed)throws Exception{
        Context c=getContext();
        if(Build.VERSION.SDK_INT<31)data.getJSONObject("gps").put("fallback",false);
        String old=pkg;
        edit.putString("config",data.toString()).putString("pkg",next)
             .putLong("revision",revision+1).putBoolean("mockMarker",mockMarker);
        edit.putInt("motion.boot",boot);
        if(pausedGps==null)edit.remove("capture.gps").remove("capture.started");
        else edit.putString("capture.gps",pausedGps.toString()).putLong("capture.started",pauseStarted);
        if(ScopeSource.SUPPORTED)edit.putString("profiles",changed.serialize());
        if(!edit.commit()) throw new Exception("commit");
        revision++;
        config=data;
        profiles=changed;
        wires.clear();
        readings.clear();
        if(scopeWorker!=null){
            cacheState="pending";
            queueRefresh();
        }
        if(!next.equals(old)){
            pkg=next;
            if(!ScopeSource.SUPPORTED){sessions.clear();revoke(old);}
        }
        if(!ScopeSource.SUPPORTED)share(c,next);
    }

    private JSONObject pauseState(long now)throws JSONException{
        if(pausedGps==null)return null;
        boolean acknowledged=sessions.allAcknowledged(revision,now);
        boolean ready=pauseId!=null&&acknowledged&&now>=pauseReadyAt;
        long remain=Math.max(0,pauseReadyAt-now);
        String message;
        if(pauseId==null)message="正在重试恢复位置模拟…";
        else if(!acknowledged)message="正在等待在线应用停用位置模拟…";
        else if(!ready)message="位置模拟已停用，等待环境恢复（"+((remain+999)/1000)+" 秒）…";
        else message="环境已恢复，正在开始采集…";
        return new JSONObject().put("active",true).put("captureId",pauseId)
            .put("ready",ready).put("acknowledged",acknowledged)
            .put("secondsRemaining",(remain+999)/1000).put("message",message);
    }

    private void beginCapturePause(String id)throws Exception{
        JSONObject saved=new JSONObject(config.getJSONObject("gps").toString());
        JSONObject next=new JSONObject(config.toString());
        next.put("gps",new JSONObject(saved.toString()).put("on",false));
        pausedGps=saved;
        pauseStarted=SystemClock.elapsedRealtime();
        try{save(pkg,next);}
        catch(Exception failed){pausedGps=null;throw failed;}
        pauseId=id;
        long now=SystemClock.elapsedRealtime();
        pauseReadyAt=now+PAUSE_SETTLE_MS;
        armTimeout(now+PAUSE_TIMEOUT_MS);
    }

    private void restoreSimulation()throws Exception{
        if(pausedGps==null)return;
        JSONObject saved=pausedGps;
        JSONObject restored=new JSONObject(config.toString());
        JSONObject resumed=new JSONObject(saved.toString());
        long delta=Math.max(0,SystemClock.elapsedRealtime()-pauseStarted);
        MotionModel.shift(resumed,delta,false);
        restored.put("gps",resumed);
        AppProfiles shifted=profiles.shiftMotion(delta,false);
        pausedGps=null;
        try{commit(pkg,restored,prefs(getContext()).edit(),shifted);}
        catch(Exception failed){pausedGps=saved;throw failed;}
        pauseReadyAt=0;
    }

    // All ticket transitions and timer callbacks share the provider's call lock.
    // Handler delays use uptime. Recheck elapsed time after sleep and on sync.
    private void armTimeout(long expires){
        if(timeout!=null)handler.removeCallbacks(timeout);
        captureExpires=expires;
        timeout=new Runnable(){
            @Override public void run(){
                synchronized(PanelProvider.this){
                    if(timeout!=this)return;
                    long now=SystemClock.elapsedRealtime();
                    if(now>=captureExpires)maintainCapture(now);
                    else handler.postDelayed(this,Math.min(1000L,captureExpires-now));
                }
            }
        };
        handler.post(timeout);
    }

    private boolean onCaptureFinished(){
        if(timeout!=null)handler.removeCallbacks(timeout);
        timeout=null;
        pauseId=null;
        captureIssued=false;
        queryPublicIp=false;
        try{restoreSimulation();return true;}
        catch(Exception failed){
            armTimeout(SystemClock.elapsedRealtime()+1000);
            return false;
        }
    }

    private void maintainCapture(long now){
        if(timeout==null||now<captureExpires)return;
        if(Environments.hasTicket())armTimeout(Environments.ticketDeadline());
        else onCaptureFinished();
    }

    private JSONObject admin(JSONObject req) throws Exception{
        PackageManager pm=getContext().getPackageManager();
        String op=req.getString("op"), next=req.optString("pkg","");
        SharedPreferences store=prefs(getContext());
        String ticket=null;
        if("apps".equals(op)) return apps();
        long now=SystemClock.elapsedRealtime();
        watch(now);
        if(req.optBoolean("probeOnly") && (!DEMO.equals(pkg) || (ScopeSource.SUPPORTED &&
                !sessions.names(now).equals(Collections.singleton(DEMO)))))
            return error("测试已中止，请只在作用域中保留信号探针并选中它");
        if(req.optBoolean("probeOnly") && (!editor.isEmpty() || profiles.has(DEMO)))
            return error("请先将探针恢复跟随并切换到共享配置");
        if(req.optBoolean("profilesOnly") && !"state".equals(op)){
            if(!ScopeSource.SUPPORTED || !sessions.names(now).containsAll(Arrays.asList(DEMO,PEER)))
                return error("两款测试探针需要同时加入作用域");
            if(!"editProfile".equals(op) && (!(DEMO.equals(editor)||PEER.equals(editor)) ||
                    !("apply".equals(op)||"follow".equals(op)||"activate".equals(op))))
                return error("独立测试不能更改共享配置或其他应用");
        }
        boolean captureOp="capture".equals(op)||"captureCancel".equals(op)||"captureAbort".equals(op);
        if((pausedGps!=null||captureIssued) && !("state".equals(op)||captureOp))
            return error("请先完成或取消当前采集");
        if("editProfile".equals(op)){
            if(!ScopeSource.SUPPORTED || !pkg.equals(next) || req.optLong("revision",-1)!=revision ||
                    !editor.equals(req.optString("expectedEditPkg",editor)))
                return error("编辑对象或配置已改变，请刷新后重试");
            String name=req.getString("editPkg");
            if(!name.isEmpty() && !sessions.names(now).contains(name) && !profiles.has(name))
                return error("应用不在当前作用域");
            if(!store.edit().putString("profile.editor",name).commit())return error("无法切换编辑对象");
            editor=name;
        }else if("refreshScope".equals(op)){
            queueRefresh();
        }else if("select".equals(op) && ScopeSource.SUPPORTED){
            if(!req.optBoolean("scopeMode") || req.optLong("revision",-1)!=revision ||
                    !sessions.names(now).contains(next))return error("作用域或设置已变化，请刷新后重试");
            if(!next.equals(pkg)){
                if(!store.edit().putString("pkg",next).commit())return error("无法切换查看对象");
                pkg=next;
                readings.clear();
            }
        }else if("select".equals(op)){
            if(req.optBoolean("scopeMode"))return error("当前版本只支持单应用");
            ApplicationInfo app=pm.getApplicationInfo(next,0);
            if(!eligible(app)||pm.getLaunchIntentForPackage(next)==null) return error("请选择普通可启动应用");
            if(!next.equals(pkg)) save(next,new JSONObject(DEFAULTS));
            else share(getContext(),next);
        } else if(!"state".equals(op)){
            if(!pkg.equals(next)) return error("当前应用已改变，请重新选择");
            if(!editor.equals(req.optString("editPkg","")) && !"captureAbort".equals(op))
                return error("编辑对象已改变，请刷新后重试");
            if(!editor.isEmpty() && (!req.has("revision") || (!sessions.names(now).contains(editor) &&
                    !("follow".equals(op)||"reset".equals(op)||"captureCancel".equals(op)||"captureAbort".equals(op)))))
                return error("该应用不在作用域，请恢复跟随或切换编辑对象");
            if((captureOp||"discard".equals(op)) && (!(req.opt("revision") instanceof Number)
                    || req.getDouble("revision")!=revision))return error("采集请求已过期，请刷新后重试");
            if(req.has("revision") && req.getLong("revision")!=revision)
                return error("另一端已更新设置，请撤销旧草稿后重试");
            if("apply".equals(op)){
                JSONObject input=req.getJSONObject("config");
                JSONObject data=SavedConfig.validate(input);
                JSONObject source=input.getJSONObject("gps");
                JSONObject prev=editor.isEmpty() || profiles.has(editor)?effective(editor).getJSONObject("gps"):null;
                MotionModel.configure(data.getJSONObject("gps"),source.isNull("motion")?null:source.getJSONObject("motion"),
                    prev,now);
                if(editor.isEmpty()){
                    Environments.retainLists(config,data);
                    save(pkg,data);
                }else{
                    JSONObject gps=data.getJSONObject("gps");
                    if(Build.VERSION.SDK_INT<31)gps.put("fallback",false);
                    saveProfiles(profiles.applyGps(editor,gps));
                }
            }else if("follow".equals(op) || "reset".equals(op)){
                if(!editor.isEmpty())saveProfiles(profiles.follow(editor));
                else if("reset".equals(op))save(pkg,new JSONObject(DEFAULTS));
                else return error("请先选择独立配置");
            }else if("resetAll".equals(op) && ScopeSource.SUPPORTED && req.has("revision")){
                commit(pkg,new JSONObject(DEFAULTS),store.edit(),new AppProfiles());
            }
            else if("mark".equals(op)){
                if(!(req.get("mockMarker") instanceof Boolean))return error("模拟位置标记参数无效");
                boolean previous=mockMarker;
                mockMarker=req.getBoolean("mockMarker");
                try{save(pkg,config);}
                catch(Exception failed){mockMarker=previous;throw failed;}
            }
            else if("launch".equals(op)) return new JSONObject().put("pkg",pkg).put("ok",true);
            else if("capture".equals(op)){
                if(captureIssued)return error("已有采集正在进行，请查看手机");
                String id=req.optString("captureId","");
                if(pausedGps!=null){
                    if(pauseId==null || !pauseId.equals(id) || !Boolean.TRUE.equals(req.opt("pause")))
                        return error("采集请求已过期，请刷新后重试");
                    JSONObject pending=pauseState(now);
                    if(pending==null||!pending.optBoolean("ready"))
                        return error("位置模拟正在暂停，请等待环境恢复");
                    ticket=Environments.begin(id);
                }else{
                    if(!Environments.canReplace(req.optString("replaceCaptureId","")))
                        return error("已有新的采集结果，请检查后再重新采集");
                    if(!req.has("captureId"))id=UUID.randomUUID().toString();
                    else if(!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                        return error("采集编号无效");
                    // Only the original request can opt in. A retry or a late
                    // Activity launch must never enable a public IP lookup.
                    if(req.has("publicIp") && !(req.get("publicIp") instanceof Boolean))
                        return error("公网 IP 选项无效");
                    if(profiles.anyGps(config)){
                        if(!Boolean.TRUE.equals(req.opt("pause")))
                            return error("采集前请确认暂时停用位置模拟");
                        beginCapturePause(id);
                    }else ticket=Environments.begin(id);
                    queryPublicIp=Boolean.TRUE.equals(req.opt("publicIp"));
                }
                if(ticket!=null){
                    captureIssued=true;
                    armTimeout(Environments.ticketDeadline());
                }
            }
            else if("captureCancel".equals(op)){
                if(pauseId==null||!pauseId.equals(req.optString("captureId","")))
                    return error("没有匹配的待取消采集");
                if(captureIssued)return error("采集已经开始，请在手机上取消");
                if(!onCaptureFinished())return error("正在重试恢复位置模拟");
            }
            else if("captureAbort".equals(op)){
                if(!Environments.abort(req.optString("ticket","")))return error("启动票据已失效或已使用");
                if(!onCaptureFinished())return error("正在重试恢复位置模拟");
            }
            else if("discard".equals(op)){
                long time=(long)SavedConfig.num(req,"capturedAt",0,Long.MAX_VALUE,true);
                if(!Environments.discard(req.optString("captureId",""),time))
                    return error("采集结果已变化，未丢弃任何读数");
            }
            else if("store".equals(op)||"activate".equals(op)||"delete".equals(op)){
                int slot=(int)SavedConfig.num(req,"slot",1,10,true);
                String key=Environments.key(slot);
                boolean current=config.optInt("slot")==slot;
                if("store".equals(op)){
                    String name=req.getString("name").trim();
                    if(name.isEmpty()||name.length()>24||name.matches("(?s).*\\p{Cntrl}.*"))return error("名称需为 1 到 24 个字");
                    JSONObject captured=Environments.snapshot(req.getLong("capturedAt"));
                    if(captured==null)return error("没有可保存的近期读数，请重新采集");
                    JSONObject record=new JSONObject().put("name",name).put("savedAt",System.currentTimeMillis())
                        .put("capturedAt",req.getLong("capturedAt")).put("data",captured);
                    commit(pkg,current?new JSONObject(DEFAULTS):config,store.edit().putString(key,record.toString()),
                        profiles.withoutSlot(slot));
                    Environments.consume(captured);
                }else{
                    JSONObject record=Environments.read(store,slot);
                    if(record==null)return error("该槽位为空");
                    if("delete".equals(op))commit(pkg,current?new JSONObject(DEFAULTS):config,store.edit().remove(key),
                        profiles.withoutSlot(slot));
                    else {
                        JSONObject data=record.getJSONObject("data");
                        JSONObject opts=req.isNull("replay")?null:req.getJSONObject("replay");
                        JSONObject nextConfig=Environments.config(slot,data,opts);
                        JSONObject gps=nextConfig.getJSONObject("gps");
                        if(gps.optBoolean("on") && !req.isNull("motion"))
                            MotionModel.configure(gps,req.getJSONObject("motion"),null,now);
                        if(editor.isEmpty())save(pkg,nextConfig);
                        else saveProfiles(profiles.bind(editor,nextConfig));
                    }
                }
            }
            else return error("操作不支持");
        }
        String label=pkg;
        try {label=pm.getApplicationInfo(pkg,0).loadLabel(pm).toString();} catch(Exception ignored){}
        now=SystemClock.elapsedRealtime();
        // A target APK update can revoke the URI grant while the panel is still running.
        long lastSeen=sessions.last(pkg);
        if (!ScopeSource.SUPPORTED && (lastSeen==0 || now-lastSeen>=4000) && now-lastGrant>8000) {
            share(getContext(),pkg);
            lastGrant=now;
        }
        JSONObject values=new JSONObject();
        for(Map.Entry<String,JSONObject> pair:readings.entrySet()){
            JSONObject line=pair.getValue();
            long age=now-line.getLong("at");
            if(age<=60000) values.put(pair.getKey(),new JSONObject().put("ageMs",age)
                .put("raw",line.getString("raw")).put("out",line.getString("out")));
        }
        JSONObject pendingPause=pauseState(now);
        Set<String> names=sessions.names(now);
        String phase=sessions.ready(now)?"ready":!scopeConfirmed && now-connectingSince<5000?"connecting":"offline";
        String scopeError=ScopeSource.SUPPORTED?(sessions.ready(now)?"":"connecting".equals(phase)?
                "正在连接 LSPosed…":"暂时无法读取作用域，正在自动重试。"):
                "传统版只支持单应用。作用域共享需要安装现代版。";
        JSONObject displayed=effective(editor);
        return new JSONObject().put("pkg",pkg).put("label",label).put("config",displayed)
            .put("motion",MotionModel.describe(displayed.getJSONObject("gps"),now))
            .put("motionVersion",1)
            .put("profile",ScopeSource.SUPPORTED?profiles.summary(editor,config):null)
            .put("scopeMode",ScopeSource.SUPPORTED).put("scopePackages",new JSONArray(names))
            .put("scopePhase",ScopeSource.SUPPORTED?phase:null)
            .put("scopeCache",ScopeSource.SUPPORTED?cacheState:null)
            .put("scopeLabels",sessions.ready(now)?new JSONObject(scopeLabels):new JSONObject())
            .put("scopeCount",names.size()).put("scopeOnline",sessions.count(now)).put("scopeError",scopeError)
            .put("scopeSynced",sessions.syncedCount(revision,now))
            .put("probeSynced",req.optBoolean("coldCheck")?
                    sessions.ready(now) && names.contains(DEMO) && sessions.online(DEMO,now) &&
                    sessions.acknowledged(DEMO,revision,now):null)
            .put("mockMarker",mockMarker)
            .put("capturePause",pendingPause==null?JSONObject.NULL:pendingPause)
            .put("captureProtocol",2)
            .put("supportsFallback",Build.VERSION.SDK_INT>=31)
            .put("env",Environments.describe(store,displayed.optInt("slot"))
                .put("replayVersion",Environments.REPLAY_VERSION).put("replay",Environments.replay(displayed)))
            .put("ticket",ticket)
            .put("revision",revision).put("ageMs",lastSeen==0?-1:now-lastSeen)
            .put("online",sessions.online(pkg,now)).put("readings",values);
    }
    private boolean included(String name,int uid,long now){
        return ScopeSource.SUPPORTED?sessions.accepts(name,uid,now):pkg.equals(name);
    }
    private void exchange(int uid,int pid,String requested,Bundle extra,Bundle result) throws Exception{
        long now=SystemClock.elapsedRealtime();
        PackageManager pm=getContext().getPackageManager();
        if(ScopeSource.SUPPORTED && (!sessions.ready(now) || unresolvedPackages.contains(requested))){
            result.putBoolean("waiting",true);
            return;
        }
        if(!included(requested,uid,now) || uid!=pm.getApplicationInfo(requested,0).uid){
            result.putBoolean("denied",true);
            return;
        }
        long ack=extra==null?-1:extra.getLong("rev",-1);
        sessions.seen(requested,pid,now,ack);
        if(pkg.equals(requested) && extra!=null && ack==revision){
            for(String key:new String[]{"gps","wifi","ble"}){
                String raw=extra.getString(key+"Raw"), out=extra.getString(key+"Out");
                if(raw!=null && out!=null && raw.length()<=1500 && out.length()<=1500)
                    readings.put(key,new JSONObject().put("raw",raw).put("out",out).put("at",now));
            }
        }
        int mask=permissionMask(pm,requested);
        result.putInt("permissions",mask);
        result.putString("cfg",wire(requested,mask));
        result.putLong("rev",revision);
    }
    private static int permissionMask(PackageManager pm,String requested){
        boolean cells=pm.checkPermission(android.Manifest.permission.ACCESS_FINE_LOCATION,requested)==PackageManager.PERMISSION_GRANTED;
        boolean network=pm.checkPermission(android.Manifest.permission.ACCESS_NETWORK_STATE,requested)==PackageManager.PERMISSION_GRANTED;
        return (cells?1:0)|(network?2:0);
    }
    private String wire(String requested,int mask)throws JSONException{
        String key=(profiles.has(requested)?requested:"")+"#"+mask;
        String wire=wires.get(key);
        if(wire==null){
            wire=Environments.wireConfig(prefs(getContext()),effective(requested),mockMarker,(mask&1)!=0,(mask&2)!=0);
            wires.put(key,wire);
        }
        return wire;
    }
    private String trustedProbe(int uid){
        PackageManager pm=getContext().getPackageManager();
        if(pm.checkSignatures(uid,android.os.Process.myUid())!=PackageManager.SIGNATURE_MATCH)return null;
        for(String name:new String[]{DEMO,PEER}){
            try{if(uid==pm.getApplicationInfo(name,0).uid)return name;}
            catch(PackageManager.NameNotFoundException ignored){}
        }
        return null;
    }
    // This is a comparison from a separate, unmodified process. Do not hold the
    // controller lock over system service calls or return stale data after a switch.
    @Override public Bundle call(String method,String arg,Bundle extra){
        if(!"probeLive".equals(method))return dispatch(method,arg,extra);
        Bundle result=new Bundle();
        int uid=Binder.getCallingUid();
        long token=Binder.clearCallingIdentity();
        try{
            long rev;
            String name=trustedProbe(uid);
            synchronized(this){
                if(name==null || !included(name,uid,SystemClock.elapsedRealtime()))return result;
                rev=revision;
            }
            JSONObject live=NetworkSnapshot.read(getContext());
            synchronized(this){
                if(live!=null && rev==revision && included(name,uid,SystemClock.elapsedRealtime()))
                    result.putString("json",live.put("revision",rev).toString());
            }
        }catch(Exception unavailable){}finally{Binder.restoreCallingIdentity(token);}
        return result;
    }
    private synchronized Bundle dispatch(String method,String arg,Bundle extra){
        int uid=Binder.getCallingUid();
        int pid=Binder.getCallingPid();
        boolean shell="admin".equals(method) && (uid==2000||uid==0);
        boolean local="ui".equals(method) && uid==android.os.Process.myUid();
        Bundle result=new Bundle();
        long token=Binder.clearCallingIdentity();
        try{
            maintainCapture(SystemClock.elapsedRealtime());
            if("probeStatus".equals(method)||"probeSnapshot".equals(method)){
                try {
                    String name=trustedProbe(uid);
                    if(name!=null){
                        long now=SystemClock.elapsedRealtime();
                        watch(now);
                        boolean selected=included(name,uid,now), online=selected&&sessions.online(name,now);
                        boolean confirmed=online && sessions.acknowledged(name,revision,now);
                        JSONObject resolved=effective(name);
                        String mode=ScopeSource.SUPPORTED?profiles.mode(name):"shared";
                        if("probeSnapshot".equals(method)){
                            if(selected)result.putString("json",
                                Environments.probeSnapshot(prefs(getContext()),resolved,revision)
                                    .put("profileMode",mode).put("sharedSlot",config.optInt("slot"))
                                    .put("confirmed",confirmed).toString());
                            return result;
                        }
                        JSONObject gps=resolved.getJSONObject("gps");
                        if(selected){
                            result.putLong("revision",revision);
                            result.putString("profileMode",mode);
                            result.putInt("slot",resolved.optInt("slot"));
                            result.putInt("sharedSlot",config.optInt("slot"));
                            if(gps.optBoolean("on") && getContext().getPackageManager().checkPermission(
                                    android.Manifest.permission.ACCESS_FINE_LOCATION,name)==PackageManager.PERMISSION_GRANTED)
                                result.putString("motion",MotionModel.describe(gps,now).toString());
                        }
                        result.putBoolean("selected",selected);
                        result.putBoolean("scopeMode",ScopeSource.SUPPORTED);
                        result.putBoolean("scopeReady",sessions.ready(now));
                        result.putBoolean("enabled",selected&&gps.optBoolean("on"));
                        result.putBoolean("fallback",selected&&gps.optBoolean("fallback"));
                        result.putBoolean("mockMarker",mockMarker);
                        result.putBoolean("connected",online);
                        result.putBoolean("confirmed",confirmed);
                    }
                }catch(Exception ignored){}
            } else if("sync".equals(method)){
                try{exchange(uid,pid,arg,extra,result);}
                catch(PackageManager.NameNotFoundException missing){result.putBoolean("denied",true);}
                catch(Exception unavailable){result.putBoolean("waiting",true);}
            } else if(local||shell){
                JSONObject answer;
                try{
                    String json=PanelRequest.decode(arg,shell);
                    answer=admin(new JSONObject(json));
                } catch(PackageManager.NameNotFoundException e){ answer=error("未安装该应用"); }
                  catch(Exception e){answer=error("无法应用，请检查输入与设备状态");}
                if(shell) result.putString("data",Base64.encodeToString(answer.toString().getBytes(StandardCharsets.UTF_8),B64));
                else result.putString("json",answer.toString());
            }
            return result;
        } finally { Binder.restoreCallingIdentity(token); }
    }
    public Cursor query(Uri u,String[] p,String w,String[] a,String s){return null;}
    public String getType(Uri u){return null;}
    public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    public int update(Uri u,ContentValues v,String w,String[] a){return 0;}
    public int delete(Uri u,String w,String[] a){return 0;}
}
