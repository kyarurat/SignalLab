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

/** The local UI and adb shell administer one session. Only its target UID can publish samples. */
public final class PanelProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://top.kyarurat.signallab.control/session");
    static final String DEMO = "top.kyarurat.signalprobe";
    static final int B64 = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    static final String DEFAULTS = "{gps:{on:false,lat:31.2304,lon:121.4737,accuracy:10,satelliteLimit:0,fallback:false},"
            + "wifi:{on:false,ssid:'Lab-WiFi',bssid:'02:00:00:00:00:11',rssi:-50},"
            + "ble:{on:false,name:'Lab-BLE',address:'02:00:00:00:00:22',rssi:-60}}";
    private static final long PAUSE_SETTLE_MS=3000, PAUSE_TIMEOUT_MS=30000;
    private String pkg;
    private JSONObject config;
    private long revision,lastSeen,lastGrant,confirmed;
    private boolean mockMarker=true;
    private JSONObject pausedGps;
    private String pauseId;
    private boolean captureIssued, queryPublicIp;
    private long pauseReadyAt,captureExpires;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Runnable timeout;
    private String wire;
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
            JSONObject gps=p.config.getJSONObject("gps");
            return new JSONObject().put("pkg",p.pkg).put("revision",p.revision)
                    .put("on",gps.getBoolean("on") && p.pausedGps==null && !p.captureIssued)
                    .put("lat",gps.getDouble("lat")).put("lon",gps.getDouble("lon"));
        }
    }

    static boolean applyMapPoint(String target,long expectedRevision,MapPoint point) throws Exception {
        PanelProvider p=instance;
        if(p==null || point==null)return false;
        synchronized(p){
            p.maintainCapture(SystemClock.elapsedRealtime());
            if(!p.pkg.equals(target) || p.revision!=expectedRevision || p.pausedGps!=null ||
                    p.captureIssued || !p.config.getJSONObject("gps").getBoolean("on"))return false;
            // Copy the live configuration, including slot and replay flags. Never edit the saved snapshot.
            JSONObject next=new JSONObject(p.config.toString());
            JSONObject gps=next.getJSONObject("gps");
            if(gps.getDouble("lat")==point.lat && gps.getDouble("lon")==point.lon)return true;
            gps.put("lat",point.lat).put("lon",point.lon);
            p.save(p.pkg,next);
            return true;
        }
    }

    static boolean validTicket(String ticket){return Environments.valid(ticket);}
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
    static String selected(Context c){ return prefs(c).getString("pkg",DEMO); }
    static void share(Context c,String target){
        // Grant narrow package visibility. No file operations are implemented.
        try { c.grantUriPermission(target,URI,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch(RuntimeException ignored){}
    }
    public boolean onCreate(){
        Context c=getContext();
        instance=this;
        pkg=selected(c);
        SharedPreferences store=prefs(c);
        revision=store.getLong("revision",1);
        mockMarker=store.getBoolean("mockMarker",true);
        try {
            config=new JSONObject(store.getString("config",DEFAULTS));
            JSONObject gps=config.getJSONObject("gps");
            if(Build.VERSION.SDK_INT<31 || !gps.has("fallback"))gps.put("fallback",false);
            // Migrate the former per-channel field to the global preference.
            if(!store.contains("mockMarker") && gps.has("mockMarker"))
                mockMarker=gps.optBoolean("mockMarker",true);
            gps.remove("mockMarker");
            // A process death during a paused capture must not leave simulation disabled.
            String pending=store.getString("capture.gps","");
            if(!pending.isEmpty()){
                config.put("gps",new JSONObject(pending));
                long next=revision+1;
                if(store.edit().putString("config",config.toString()).putLong("revision",next)
                        .remove("capture.gps").commit()) revision=next;
            }
        }
        catch(JSONException e){return false;}
        share(c,pkg);
        return true;
    }
    static JSONObject error(String message){
        try{return new JSONObject().put("error",message);} catch(Exception e){return new JSONObject();}
    }
    private static double num(JSONObject j,String k,double min,double max,boolean integer) throws JSONException {
        Object v=j.get(k);
        if(!(v instanceof Number)) throw new JSONException(k);
        double x=((Number)v).doubleValue();
        if(!(x>=min && x<=max) || (integer && x!=Math.rint(x))) throw new JSONException(k);
        return x;
    }
    private static JSONObject validate(JSONObject src) throws JSONException {
        JSONObject clean=new JSONObject();
        for(String key:new String[]{"gps","wifi","ble"}){
            JSONObject in=src.getJSONObject(key), out=new JSONObject();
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
                String name=in.getString(n), addr=in.getString(a).toUpperCase(Locale.ROOT);
                if(!addr.matches("[A-F0-9]{2}(:[A-F0-9]{2}){5}") || name.trim().isEmpty()
                  || name.getBytes(StandardCharsets.UTF_8).length>32 || name.matches("(?s).*\\p{Cntrl}.*"))
                    throw new JSONException(key);
                out.put(n,name).put(a,addr).put("rssi",(int)num(in,"rssi",-127,-1,true));
            }
            clean.put(key,out);
        }
        return clean;
    }
    private boolean eligible(ApplicationInfo a){
        return a.uid>=10000 && !a.packageName.equals(getContext().getPackageName())
             && !a.packageName.equals("com.android.systemui") && a.enabled;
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
        Context c=getContext();
        if(Build.VERSION.SDK_INT<31)data.getJSONObject("gps").put("fallback",false);
        String old=pkg;
        edit.putString("config",data.toString()).putString("pkg",next)
             .putLong("revision",revision+1).putBoolean("mockMarker",mockMarker);
        if(pausedGps==null)edit.remove("capture.gps");
        else edit.putString("capture.gps",pausedGps.toString());
        if(!edit.commit()) throw new Exception("commit");
        revision++;
        config=data;
        wire=null;
        readings.clear();
        if(!next.equals(old)){
            pkg=next;
            lastSeen=0;
            try{c.revokeUriPermission(old,URI,Intent.FLAG_GRANT_READ_URI_PERMISSION);}
            catch(RuntimeException ignored){}
        }
        share(c,next);
    }

    private boolean online(long now){return lastSeen!=0&&now-lastSeen<4000;}

    private JSONObject pauseState(long now)throws JSONException{
        if(pausedGps==null)return null;
        boolean acknowledged=!online(now)||confirmed==revision;
        boolean ready=pauseId!=null&&acknowledged&&now>=pauseReadyAt;
        long remain=Math.max(0,pauseReadyAt-now);
        String message;
        if(pauseId==null)message="正在重试恢复位置模拟…";
        else if(!acknowledged)message="正在等待目标应用停用位置模拟…";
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
        restored.put("gps",saved);
        pausedGps=null;
        try{save(pkg,restored);}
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
        boolean captureOp="capture".equals(op)||"captureCancel".equals(op)||"captureAbort".equals(op);
        if((pausedGps!=null||captureIssued) && !("state".equals(op)||captureOp))
            return error("请先完成或取消当前采集");
        if("select".equals(op)){
            ApplicationInfo app=pm.getApplicationInfo(next,0);
            if(!eligible(app)||pm.getLaunchIntentForPackage(next)==null) return error("请选择普通可启动应用");
            if(!next.equals(pkg)) save(next,new JSONObject(DEFAULTS));
            else share(getContext(),next);
        } else if(!"state".equals(op)){
            if(!pkg.equals(next)) return error("当前应用已改变，请重新选择");
            if((captureOp||"discard".equals(op)) && (!(req.opt("revision") instanceof Number)
                    || req.getDouble("revision")!=revision))return error("采集请求已过期，请刷新后重试");
            if(req.has("revision") && req.getLong("revision")!=revision)
                return error("另一端已更新设置，请撤销旧草稿后重试");
            if("apply".equals(op)){
                JSONObject data=validate(req.getJSONObject("config"));
                Environments.retainLists(config,data);
                save(pkg,data);
            }
            else if("reset".equals(op)) save(pkg,new JSONObject(DEFAULTS));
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
                    if(config.getJSONObject("gps").getBoolean("on")){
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
                long time=(long)num(req,"capturedAt",0,Long.MAX_VALUE,true);
                if(!Environments.discard(req.optString("captureId",""),time))
                    return error("采集结果已变化，未丢弃任何读数");
            }
            else if("store".equals(op)||"activate".equals(op)||"delete".equals(op)){
                int slot=(int)num(req,"slot",1,10,true);
                String key=Environments.key(slot);
                boolean current=config.optInt("slot")==slot;
                if("store".equals(op)){
                    String name=req.getString("name").trim();
                    if(name.isEmpty()||name.length()>24||name.matches("(?s).*\\p{Cntrl}.*"))return error("名称需为 1 到 24 个字");
                    JSONObject captured=Environments.snapshot(req.getLong("capturedAt"));
                    if(captured==null)return error("没有可保存的近期读数，请重新采集");
                    JSONObject record=new JSONObject().put("name",name).put("savedAt",System.currentTimeMillis())
                        .put("capturedAt",req.getLong("capturedAt")).put("data",captured);
                    save(pkg,current?new JSONObject(DEFAULTS):config,store.edit().putString(key,record.toString()));
                    Environments.consume(captured);
                }else{
                    JSONObject record=Environments.read(store,slot);
                    if(record==null)return error("该槽位为空");
                    if("delete".equals(op))save(pkg,current?new JSONObject(DEFAULTS):config,store.edit().remove(key));
                    else {
                        JSONObject data=record.getJSONObject("data");
                        JSONObject nextConfig=Environments.config(slot,data);
                        if(DEMO.equals(pkg)){
                            JSONObject opts=req.has("replay")?req.getJSONObject("replay"):null;
                            Environments.setReplay(nextConfig,data,opts);
                        } else if(req.has("replay"))return error("基站和网络回放仅支持信号探针");
                        save(pkg,nextConfig);
                    }
                }
            }
            else return error("操作不支持");
        }
        String label=pkg;
        try {label=pm.getApplicationInfo(pkg,0).loadLabel(pm).toString();} catch(Exception ignored){}
        now=SystemClock.elapsedRealtime();
        // A target APK update can revoke the URI grant while the panel is still running.
        if ((lastSeen==0 || now-lastSeen>=4000) && now-lastGrant>8000) {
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
        return new JSONObject().put("pkg",pkg).put("label",label).put("config",config)
            .put("mockMarker",mockMarker)
            .put("capturePause",pendingPause==null?JSONObject.NULL:pendingPause)
            .put("captureProtocol",2)
            .put("supportsFallback",Build.VERSION.SDK_INT>=31)
            .put("env",Environments.describe(store,config.optInt("slot")).put("replay",Environments.replay(config)))
            .put("ticket",ticket)
            .put("revision",revision).put("ageMs",lastSeen==0?-1:now-lastSeen)
            .put("online",lastSeen!=0&&now-lastSeen<4000).put("readings",values);
    }
    private void exchange(int uid,String requested,Bundle extra,Bundle result) throws Exception{
        if(!pkg.equals(requested) || uid!=getContext().getPackageManager().getApplicationInfo(pkg,0).uid) return;
        lastSeen=SystemClock.elapsedRealtime();
        if(extra!=null && extra.getLong("rev",-1)==revision){
            confirmed=revision;
            for(String key:new String[]{"gps","wifi","ble"}){
                String raw=extra.getString(key+"Raw"), out=extra.getString(key+"Out");
                if(raw!=null && out!=null && raw.length()<=1500 && out.length()<=1500)
                    readings.put(key,new JSONObject().put("raw",raw).put("out",out).put("at",lastSeen));
            }
        }
        if(wire==null)wire=Environments.wireConfig(prefs(getContext()),config,mockMarker);
        result.putString("cfg",wire);
        result.putLong("rev",revision);
    }
    @Override public synchronized Bundle call(String method,String arg,Bundle extra){
        int uid=Binder.getCallingUid();
        boolean shell="admin".equals(method) && (uid==2000||uid==0);
        boolean local="ui".equals(method) && uid==android.os.Process.myUid();
        Bundle result=new Bundle();
        long token=Binder.clearCallingIdentity();
        try{
            maintainCapture(SystemClock.elapsedRealtime());
            if("probeStatus".equals(method)||"probeSnapshot".equals(method)){
                try {
                    PackageManager pm=getContext().getPackageManager();
                    if(uid==pm.getApplicationInfo(DEMO,0).uid &&
                        pm.checkSignatures(uid,android.os.Process.myUid())==PackageManager.SIGNATURE_MATCH){
                        boolean selected=DEMO.equals(pkg), online=selected&&lastSeen>0&&SystemClock.elapsedRealtime()-lastSeen<4000;
                        if("probeSnapshot".equals(method)){
                            if(selected)result.putString("json",
                                Environments.probeSnapshot(prefs(getContext()),config,revision).toString());
                            return result;
                        }
                        JSONObject gps=config.getJSONObject("gps");
                        result.putBoolean("selected",selected);
                        result.putBoolean("enabled",selected&&gps.optBoolean("on"));
                        result.putBoolean("fallback",selected&&gps.optBoolean("fallback"));
                        result.putBoolean("mockMarker",mockMarker);
                        result.putBoolean("connected",online);
                        result.putBoolean("confirmed",online&&confirmed==revision);
                    }
                }catch(Exception ignored){}
            } else if("sync".equals(method)){
                try{exchange(uid,arg,extra,result);} catch(Exception ignored){}
            } else if(local||shell){
                JSONObject answer;
                try{
                    if(arg==null||arg.length()>16000) throw new JSONException("size");
                    String json=shell?new String(Base64.decode(arg,B64),StandardCharsets.UTF_8):arg;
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
