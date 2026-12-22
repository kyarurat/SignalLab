package top.kyarurat.signallab;

import android.net.InetAddresses;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.util.*;
import org.json.*;

/**
 * Only objects actually returned to the app are eligible. References are by identity:
 * Android's network and radio objects have value-based equals/hashCode implementations,
 * some of which themselves call getters. Each configuration has its own associations.
 */
final class RadioReadings {
    static final class Associations<V> {
        private static final class Key extends WeakReference<Object> {
            final int hash;
            Key(Object obj,ReferenceQueue<Object> q){super(obj,q);hash=System.identityHashCode(obj);}
            @Override public int hashCode(){return hash;}
            @Override public boolean equals(Object other){
                if(this==other)return true;
                Object obj=get();
                return obj!=null && other instanceof Key && obj==((Key)other).get();
            }
        }
        private final ReferenceQueue<Object> queue=new ReferenceQueue<>();
        private final Map<Key,V> map=new HashMap<>();
        synchronized void put(Object obj,V value){
            if(obj==null)return;
            for(Object stale;(stale=queue.poll())!=null;)map.remove(stale);
            if(value==null)map.remove(new Key(obj,null));
            else map.put(new Key(obj,queue),value);
        }
        synchronized V get(Object obj){
            return obj==null || map.isEmpty()?null:map.get(new Key(obj,null));
        }
        synchronized void clear(){map.clear();}
    }

    final Associations<JSONObject> cells=new Associations<>();
    final Associations<Object> defaults=new Associations<>();
    final Associations<Boolean> capabilities=new Associations<>(),links=new Associations<>();
    final Associations<Prefix> addresses=new Associations<>();
    private final Map<String,List<JSONObject>> byType=new HashMap<>();
    private final Map<Integer,List<Prefix>> byFamily=new HashMap<>();
    final Set<String> transports=new HashSet<>();
    final Boolean metered;
    final String operator,plmn;

    RadioReadings(JSONObject env){
        operator=env.optString("operator","");
        String registered="";
        JSONArray rows=env.optJSONArray("cells");
        for(int i=0;rows!=null && i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            if(row==null)continue;
            byType.computeIfAbsent(row.optString("type"),k->new ArrayList<>()).add(row);
            if(registered.isEmpty() && row.optBoolean("registered"))registered=plmn(row);
        }
        plmn=registered;
        metered=env.opt("metered") instanceof Boolean?(Boolean)env.opt("metered"):null;
        JSONArray types=env.optJSONArray("transports");
        for(int i=0;types!=null && i<types.length();i++)transports.add(types.optString(i));
        JSONArray ips=env.optJSONArray("addresses");
        for(int i=0;ips!=null && i<ips.length();i++){
            Prefix p=Prefix.parse(ips.optString(i));
            if(p!=null)byFamily.computeIfAbsent(family(p.address),k->new ArrayList<>()).add(p);
        }
    }
    boolean hasCells(){return !byType.isEmpty();}
    boolean hasIp(){return !byFamily.isEmpty();}
    boolean hasCaps(){return metered!=null || !transports.isEmpty();}
    boolean hasNetwork(){return hasCaps() || hasIp();}
    synchronized void defaultNetwork(Object manager,Object network){
        if(!Objects.equals(network,defaults.get(manager))){
            capabilities.clear();
            links.clear();
            addresses.clear();
            defaults.put(manager,network);
        }
    }
    JSONObject cell(String type,int index){
        List<JSONObject> rows=byType.get(type);
        return rows==null || index>=rows.size()?null:rows.get(index);
    }
    static String plmn(JSONObject row){
        String mcc=row.optString("mcc"),mnc=row.optString("mnc");
        return mcc.matches("[0-9]{3}") && mnc.matches("[0-9]{2,3}")?mcc+mnc:"";
    }
    // Nulls, unavailable sentinels, permission exceptions and redacted strings stay untouched.
    static Object field(JSONObject row,String key,Object raw){
        if(row==null || raw==null)return raw;
        if("plmn".equals(key)){
            String value=plmn(row);
            return value.isEmpty() || raw.toString().isEmpty()?raw:value;
        }
        if(!row.has(key) || row.isNull(key))return raw;
        if(raw instanceof String){
            String code=row.optString(key);
            if(((String)raw).isEmpty() || !code.matches("mcc".equals(key)?"[0-9]{3}":"[0-9]{2,3}"))return raw;
            return code;
        }
        if(!(raw instanceof Number))return raw;
        long before=((Number)raw).longValue(), value=row.optLong(key,Long.MAX_VALUE);
        if("dbm".equals(key))
            return before<0 && before>=-200 && value<0 && value>=-200?Integer.valueOf((int)value):raw;
        if(before<0 || value<0 || before==Long.MAX_VALUE || value==Long.MAX_VALUE)return raw;
        if(raw instanceof Long)return Long.valueOf(value);
        if(before==Integer.MAX_VALUE || value>=Integer.MAX_VALUE)return raw;
        return Integer.valueOf((int)value);
    }

    static final class Prefix {
        final InetAddress address;
        final int prefix;
        Prefix(InetAddress address,int prefix){this.address=address;this.prefix=prefix;}
        static Prefix parse(String text){
            int slash=text.lastIndexOf('/');
            if(slash<=0)return null;
            try{
                int zone=text.indexOf('%');
                // Only numeric literals. Never perform a name lookup or reuse a saved interface scope.
                InetAddress a=InetAddresses.parseNumericAddress(text.substring(0,zone<0?slash:zone));
                int n=Integer.parseInt(text.substring(slash+1));
                if(n<0 || n>a.getAddress().length*8 || family(a)<0)return null;
                return new Prefix(a,n);
            }catch(IllegalArgumentException|IndexOutOfBoundsException invalid){return null;}
        }
    }
    static int family(InetAddress a){
        if(a==null || a.isLoopbackAddress() || a.isMulticastAddress() || a.isAnyLocalAddress())return -1;
        return a.getAddress().length+(a.isLinkLocalAddress()?1:0);
    }
    Prefix address(int family,int index){
        List<Prefix> rows=byFamily.get(family);
        return rows==null || index>=rows.size()?null:rows.get(index);
    }
}
