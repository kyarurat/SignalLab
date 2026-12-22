package top.kyarurat.signallab;

import android.net.*;
import android.telephony.*;
import java.net.InetAddress;
import java.util.*;
import org.json.JSONObject;

/** Read-only API observations in the current application. No binder or radio calls from getters. */
final class RadioHooks {
    private RadioHooks(){}
    private interface Read {
        Object value(RadioReadings frame,Object owner,Object[] args,Object result);
    }
    private static void after(Class<?> type,String name,int arity,Read read){
        try{
            XposedBridge.hookAllMethods(type,name,new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam p){
                    RadioReadings frame=Hooks.radio();
                    if(frame==null || p.hasThrowable() || p.args.length!=arity)return;
                    Object raw=p.getResult();
                    try{
                        Object out=read.value(frame,p.thisObject,p.args,raw);
                        if(raw!=null && out!=null && out!=raw)p.setResult(out);
                    }catch(RuntimeException | LinkageError incompatible){
                        // A vendor API or an unrecognized result must keep its original value.
                    }
                }
            });
        }catch(Throwable unavailable){
            XposedBridge.log("SignalLab unavailable: "+type.getSimpleName()+"."+name);
        }
    }

    private static String type(Object cell){
        if(cell instanceof CellInfoLte)return "LTE";
        if(cell instanceof CellInfoNr)return "NR";
        if(cell instanceof CellInfoGsm)return "GSM";
        if(cell instanceof CellInfoWcdma)return "WCDMA";
        if(cell instanceof CellInfoTdscdma)return "TD-SCDMA";
        if(cell instanceof CellInfoCdma)return "CDMA";
        return "";
    }
    private static void field(Class<?> type,String getter,String key){
        after(type,getter,0,(f,obj,args,value)->RadioReadings.field(f.cells.get(obj),key,value));
    }
    private static void technology(Class<?> info,Class<?> identity,Class<?> strength,
                                   String id,String area,String extra,String key){
        Read bind=(f,obj,args,value)->{
            if(value!=null && f.hasCells())f.cells.put(value,f.cells.get(obj));
            return value;
        };
        after(info,"getCellIdentity",0,bind);
        after(info,"getCellSignalStrength",0,bind);
        field(identity,id,"id");
        field(identity,area,"area");
        if(extra!=null)field(identity,extra,key);
        field(strength,"getDbm","dbm");
        if(info==CellInfoCdma.class)return;
        field(identity,"getMccString","mcc");
        field(identity,"getMncString","mnc");
        field(identity,"getMobileNetworkOperator","plmn");
        if(info!=CellInfoNr.class && info!=CellInfoTdscdma.class){
            field(identity,"getMcc","mcc");
            field(identity,"getMnc","mnc");
        }
    }
    private static void radio(){
        after(TelephonyManager.class,"getAllCellInfo",0,(f,obj,args,value)->{
            if(!f.hasCells() || !(value instanceof List))return value;
            Map<String,Integer> used=new HashMap<>();
            for(Object cell:(List<?>)value){
                String t=type(cell);
                int index=used.getOrDefault(t,0);
                f.cells.put(cell,f.cell(t,index));
                used.put(t,index+1);
            }
            return value;
        });
        after(TelephonyManager.class,"getNetworkOperatorName",0,(f,obj,args,raw)->
            raw instanceof String && !((String)raw).trim().isEmpty() && !f.operator.isEmpty()?f.operator:raw);
        after(TelephonyManager.class,"getNetworkOperator",0,(f,obj,args,raw)->
            raw instanceof String && ((String)raw).matches("[0-9]{5,6}") && !f.plmn.isEmpty()?f.plmn:raw);
        technology(CellInfoLte.class,CellIdentityLte.class,CellSignalStrengthLte.class,
            "getCi","getTac","getPci","pci");
        technology(CellInfoNr.class,CellIdentityNr.class,CellSignalStrengthNr.class,
            "getNci","getTac","getPci","pci");
        technology(CellInfoGsm.class,CellIdentityGsm.class,CellSignalStrengthGsm.class,
            "getCid","getLac",null,null);
        technology(CellInfoWcdma.class,CellIdentityWcdma.class,CellSignalStrengthWcdma.class,
            "getCid","getLac","getPsc","psc");
        technology(CellInfoTdscdma.class,CellIdentityTdscdma.class,CellSignalStrengthTdscdma.class,
            "getCid","getLac","getCpid","cpid");
        technology(CellInfoCdma.class,CellIdentityCdma.class,CellSignalStrengthCdma.class,
            "getBasestationId","getNetworkId","getSystemId","sid");
    }

    // Never change VPN, validation, network presence or a Network handle. Only tag the
    // capability and link objects returned for the app's observed default Network.
    private static String transport(int type){
        switch(type){
            case NetworkCapabilities.TRANSPORT_WIFI:return "WIFI";
            case NetworkCapabilities.TRANSPORT_CELLULAR:return "CELLULAR";
            case NetworkCapabilities.TRANSPORT_ETHERNET:return "ETHERNET";
            case NetworkCapabilities.TRANSPORT_BLUETOOTH:return "BLUETOOTH";
            case NetworkCapabilities.TRANSPORT_WIFI_AWARE:return "WIFI_AWARE";
            case NetworkCapabilities.TRANSPORT_LOWPAN:return "LOWPAN";
            case NetworkCapabilities.TRANSPORT_USB:return "USB";
            case NetworkCapabilities.TRANSPORT_SATELLITE:return "SATELLITE";
            default:return null;
        }
    }
    private static void network(){
        after(ConnectivityManager.class,"getActiveNetwork",0,(f,obj,args,raw)->{
            if(f.hasNetwork())f.defaultNetwork(obj,raw);
            return raw;
        });
        after(ConnectivityManager.class,"getNetworkCapabilities",1,(f,obj,args,raw)->{
            if(f.hasCaps() && raw!=null)
                f.capabilities.put(raw,args[0]!=null && args[0].equals(f.defaults.get(obj))?Boolean.TRUE:null);
            return raw;
        });
        after(NetworkCapabilities.class,"hasTransport",1,(f,obj,args,raw)->{
            if(f.transports.isEmpty() || f.capabilities.get(obj)==null)return raw;
            String name=transport((Integer)args[0]);
            return name==null?raw:Boolean.valueOf(f.transports.contains(name));
        });
        after(NetworkCapabilities.class,"hasCapability",1,(f,obj,args,raw)->{
            if(f.metered==null || (Integer)args[0]!=NetworkCapabilities.NET_CAPABILITY_NOT_METERED ||
                f.capabilities.get(obj)==null)return raw;
            return Boolean.valueOf(!f.metered);
        });
        after(ConnectivityManager.class,"isActiveNetworkMetered",0,(f,obj,args,raw)->
            f.metered!=null && f.defaults.get(obj)!=null?f.metered:raw);
        after(ConnectivityManager.class,"getLinkProperties",1,(f,obj,args,raw)->{
            if(f.hasIp() && raw!=null)
                f.links.put(raw,args[0]!=null && args[0].equals(f.defaults.get(obj))?Boolean.TRUE:null);
            return raw;
        });
        after(LinkProperties.class,"getLinkAddresses",0,(f,obj,args,raw)->{
            if(!f.hasIp() || !(raw instanceof List))return raw;
            boolean active=f.links.get(obj)!=null;
            Map<Integer,Integer> used=new HashMap<>();
            for(Object item:(List<?>)raw){
                if(!(item instanceof LinkAddress))continue;
                if(!active){f.addresses.put(item,null);continue;}
                InetAddress address=((LinkAddress)item).getAddress();
                int family=RadioReadings.family(address);
                if(family<0)continue;
                int i=used.getOrDefault(family,0);
                f.addresses.put(item,f.address(family,i));
                used.put(family,i+1);
            }
            return raw;
        });
        after(LinkAddress.class,"getAddress",0,(f,obj,args,raw)->{
            RadioReadings.Prefix p=f.addresses.get(obj);
            return p==null?raw:p.address;
        });
        after(LinkAddress.class,"getPrefixLength",0,(f,obj,args,raw)->{
            RadioReadings.Prefix p=f.addresses.get(obj);
            return p==null?raw:Integer.valueOf(p.prefix);
        });
    }
    static void install(){
        try{radio();}catch(LinkageError unavailable){XposedBridge.log("SignalLab: missing radio APIs");}
        try{network();}catch(LinkageError unavailable){XposedBridge.log("SignalLab: missing link APIs");}
    }
}
