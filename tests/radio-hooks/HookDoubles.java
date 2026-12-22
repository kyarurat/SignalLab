package top.kyarurat.signallab;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import org.json.JSONObject;

// Hooks.radio() is the boundary between the synchronizer's expiry timer and these callbacks.
final class Hooks {
    static RadioReadings frame;
    static boolean expired;
    static RadioReadings radio(){return expired?null:frame;}
    static void load(JSONObject data){expired=false;frame=new RadioReadings(data);}
}

class XC_MethodHook {
    static final class MethodHookParam {
        Object thisObject, result;
        Object[] args;
        boolean denied;
        boolean hasThrowable(){return denied;}
        Object getResult(){return result;}
        void setResult(Object value){
            if(denied)throw new AssertionError("permission failure replaced");
            result=value;
        }
    }
    protected void afterHookedMethod(MethodHookParam p){}
}

final class XposedBridge {
    static final Map<Class<?>,Map<String,XC_MethodHook>> installed=new HashMap<>();
    static int failures;
    static String missing;
    static void log(String text){failures++;}
    static void hookAllMethods(Class<?> type,String name,XC_MethodHook callback){
        if(name.equals(missing))throw new NoSuchMethodError(name);
        if(installed.computeIfAbsent(type,k->new HashMap<>()).put(name,callback)!=null)
            throw new AssertionError("duplicate registration "+name);
    }
    static Object invoke(boolean denied,Object owner,String name,Object raw,Object... args){
        Map<String,XC_MethodHook> methods=installed.get(owner.getClass());
        if(methods==null || !methods.containsKey(name))throw new AssertionError(owner.getClass()+"."+name);
        XC_MethodHook.MethodHookParam p=new XC_MethodHook.MethodHookParam();
        p.thisObject=owner;
        p.result=raw;
        p.denied=denied;
        p.args=args;
        methods.get(name).afterHookedMethod(p);
        return p.result;
    }
    static Object read(Object owner,String name,Object raw,Object... args){
        return invoke(false,owner,name,raw,args);
    }
}

// Deliberately equal objects expose accidentally value-keyed association tables.
class EqualValue {
    @Override public final boolean equals(Object other){return other!=null && getClass()==other.getClass();}
    @Override public final int hashCode(){return 1;}
}
class TelephonyManager {}
class CellInfoLte extends EqualValue {}
class CellInfoGsm extends EqualValue {}
class CellInfoNr extends EqualValue {}
class CellInfoWcdma extends EqualValue {}
class CellInfoCdma extends EqualValue {}
class CellInfoTdscdma extends EqualValue {}
class CellIdentityLte extends EqualValue {}
class CellIdentityGsm extends EqualValue {}
class CellIdentityNr extends EqualValue {}
class CellIdentityWcdma extends EqualValue {}
class CellIdentityCdma extends EqualValue {}
class CellIdentityTdscdma extends EqualValue {}
class CellSignalStrengthLte extends EqualValue {}
class CellSignalStrengthGsm extends EqualValue {}
class CellSignalStrengthNr extends EqualValue {}
class CellSignalStrengthWcdma extends EqualValue {}
class CellSignalStrengthCdma extends EqualValue {}
class CellSignalStrengthTdscdma extends EqualValue {}
class ConnectivityManager extends EqualValue {}
class NetworkCapabilities extends EqualValue {
    static final int TRANSPORT_CELLULAR=0, TRANSPORT_WIFI=1, TRANSPORT_BLUETOOTH=2,
            TRANSPORT_ETHERNET=3, TRANSPORT_VPN=4, TRANSPORT_WIFI_AWARE=5, TRANSPORT_LOWPAN=6,
            TRANSPORT_USB=8, TRANSPORT_SATELLITE=10;
    static final int NET_CAPABILITY_NOT_METERED=11, NET_CAPABILITY_INTERNET=12, NET_CAPABILITY_VALIDATED=16;
}
class LinkProperties extends EqualValue {}
class LinkAddress extends EqualValue {
    final InetAddress raw;
    final int prefix;
    LinkAddress(String ip,int bits){raw=InetAddresses.parseNumericAddress(ip);prefix=bits;}
    InetAddress getAddress(){return (InetAddress)XposedBridge.read(this,"getAddress",raw);}
    int getPrefixLength(){return (Integer)XposedBridge.read(this,"getPrefixLength",prefix);}
}

// Fixed numeric examples only. Even deliberately malformed test data cannot trigger DNS.
final class InetAddresses {
    static InetAddress parseNumericAddress(String text){
        String[] parts=text.split("[:.]",-1);
        try{
            if(text.indexOf(':')<0 && parts.length==4){
                byte[] bytes=new byte[4];
                for(int i=0;i<4;i++){
                    int octet=Integer.parseInt(parts[i]);
                    if(octet<0 || octet>255)throw new IllegalArgumentException();
                    bytes[i]=(byte)octet;
                }
                return InetAddress.getByAddress(bytes);
            }
            byte[] bytes=new byte[16];
            if(text.startsWith("2001:db8::")){
                bytes[0]=0x20;bytes[1]=1;bytes[2]=0x0d;bytes[3]=(byte)0xb8;
            }else if(text.startsWith("fe80::")){
                bytes[0]=(byte)0xfe;bytes[1]=(byte)0x80;
            }else throw new IllegalArgumentException("unknown numeric fixture");
            bytes[15]=(byte)Integer.parseInt(parts[parts.length-1],16);
            return InetAddress.getByAddress(bytes);
        }catch(UnknownHostException malformed){throw new IllegalArgumentException(malformed);}
    }
}
