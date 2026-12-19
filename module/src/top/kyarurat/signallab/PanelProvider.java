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
    private String pkg;
    private JSONObject config;
    private long revision,lastSeen,lastGrant,confirmed;
    private String wire;
    static boolean validTicket(String ticket){return Environments.valid(ticket);}
    static void finishCapture(String ticket,JSONObject data){Environments.finish(ticket,data);}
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
        pkg=selected(c);
        try {
            config=new JSONObject(prefs(c).getString("config",DEFAULTS));
            JSONObject gps=config.getJSONObject("gps");
            if(Build.VERSION.SDK_INT<31 || !gps.has("fallback"))gps.put("fallback",false);
        }
        catch(JSONException e){return false;}
        revision=prefs(c).getLong("revision",1);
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
        if(!edit.putString("config",data.toString()).putString("pkg",next)
             .putLong("revision",revision+1).commit()) throw new Exception("commit");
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

    private JSONObject admin(JSONObject req) throws Exception{
        PackageManager pm=getContext().getPackageManager();
        String op=req.getString("op"), next=req.optString("pkg","");
        SharedPreferences store=prefs(getContext());
        String ticket=null;
        if("apps".equals(op)) return apps();
        if("select".equals(op)){
            ApplicationInfo app=pm.getApplicationInfo(next,0);
            if(!eligible(app)||pm.getLaunchIntentForPackage(next)==null) return error("请选择普通可启动应用");
            if(!next.equals(pkg)) save(next,new JSONObject(DEFAULTS));
            else share(getContext(),next);
        } else if(!"state".equals(op)){
            if(!pkg.equals(next)) return error("当前应用已改变，请重新选择");
            if(req.has("revision") && req.getLong("revision")!=revision)
                return error("另一端已更新设置，请撤销旧草稿后重试");
            if("apply".equals(op)){
                JSONObject data=validate(req.getJSONObject("config"));
                Environments.retainLists(config,data);
                save(pkg,data);
            }
            else if("reset".equals(op)) save(pkg,new JSONObject(DEFAULTS));
            else if("launch".equals(op)) return new JSONObject().put("pkg",pkg).put("ok",true);
            else if("capture".equals(op)){
                ticket=Environments.begin();
                if(ticket==null)return error("已有采集正在进行，请查看手机");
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
                    else save(pkg,Environments.config(slot,record.getJSONObject("data")));
                }
            }
            else return error("操作不支持");
        }
        String label=pkg;
        try {label=pm.getApplicationInfo(pkg,0).loadLabel(pm).toString();} catch(Exception ignored){}
        long now=SystemClock.elapsedRealtime();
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
        return new JSONObject().put("pkg",pkg).put("label",label).put("config",config)
            .put("supportsFallback",Build.VERSION.SDK_INT>=31)
            .put("env",Environments.describe(store,config.optInt("slot"))).put("ticket",ticket)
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
        if(wire==null)wire=Environments.wireConfig(prefs(getContext()),config);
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
            if("probeStatus".equals(method)){
                try {
                    PackageManager pm=getContext().getPackageManager();
                    if(uid==pm.getApplicationInfo(DEMO,0).uid &&
                        pm.checkSignatures(uid,android.os.Process.myUid())==PackageManager.SIGNATURE_MATCH){
                        boolean selected=DEMO.equals(pkg), online=selected&&lastSeen>0&&SystemClock.elapsedRealtime()-lastSeen<4000;
                        JSONObject gps=config.getJSONObject("gps");
                        result.putBoolean("selected",selected);
                        result.putBoolean("enabled",selected&&gps.optBoolean("on"));
                        result.putBoolean("fallback",selected&&gps.optBoolean("fallback"));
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
