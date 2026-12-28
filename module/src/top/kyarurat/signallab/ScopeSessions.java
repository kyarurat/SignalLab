package top.kyarurat.signallab;

import java.util.*;

/** In-memory routing. All access is serialized by PanelProvider. Never persist a scope grant. */
final class ScopeSessions {
    private static final long TTL=12000, LIVE=4000, MISSING_GRACE_MS=12000;
    private static final class Client {
        long seen,ack=-1;
    }
    private final Map<String,Map<Integer,Client>> clients=new HashMap<>();
    private final Map<String,Integer> members=new TreeMap<>();
    private final Map<String,Long> missingSince=new HashMap<>();
    private long updated=-1;
    private boolean connected;
    static boolean eligible(String name,int uid){
        return name!=null && name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
            && uid>=0 && uid%100000>=10000 && uid%100000<20000
            && !"top.kyarurat.signallab".equals(name) && !"com.android.systemui".equals(name);
    }
    void replace(Map<String,Integer> next,long now){
        replace(next,Collections.emptySet(),now);
    }
    // Only consecutive NameNotFound results count. Clearing or losing the scope,
    // another lookup error, or seeing the package again starts a new window.
    Set<String> replace(Map<String,Integer> next,Set<String> missing,long now){
        if(next==null || !ready(now)){
            clients.clear();
            missingSince.clear();
        }
        connected=next!=null;
        if(next==null)next=Collections.emptyMap();
        for(String name:members.keySet())if(!Objects.equals(members.get(name),next.get(name)))clients.remove(name);
        members.clear();
        for(Map.Entry<String,Integer> e:next.entrySet())
            if(eligible(e.getKey(),e.getValue()))members.put(e.getKey(),e.getValue());
        updated=now;
        missingSince.keySet().retainAll(missing);
        if(!connected || missing.isEmpty())return Collections.emptySet();
        Set<String> pending=new HashSet<>();
        for(String name:missing){
            long first=missingSince.computeIfAbsent(name,k->now);
            if(now-first<MISSING_GRACE_MS)pending.add(name);
        }
        return pending;
    }
    boolean ready(long now){return connected && updated>=0 && now>=updated && now-updated<TTL;}
    boolean matches(Map<String,Integer> next,long now){return ready(now) && members.equals(next);}
    boolean accepts(String name,int uid,long now){
        return name!=null && ready(now) && Integer.valueOf(uid).equals(members.get(name));
    }
    Set<String> names(long now){
        return ready(now)?new TreeSet<>(members.keySet()):Collections.emptySet();
    }
    void seen(String name,int pid,long now,long ack){
        Map<Integer,Client> processes=clients.computeIfAbsent(name,k->new HashMap<>());
        processes.values().removeIf(c->now-c.seen>=LIVE);
        Client c=processes.computeIfAbsent(pid,k->new Client());
        c.seen=now;
        c.ack=ack;
    }
    long last(String name){
        long last=0;
        Map<Integer,Client> items=clients.get(name);
        if(items!=null)for(Client c:items.values())last=Math.max(last,c.seen);
        return last;
    }
    boolean online(String name,long now){long last=last(name);return last>0 && now-last<LIVE;}
    int count(long now){
        int n=0;
        for(String name:clients.keySet())if(online(name,now))n++;
        return n;
    }
    boolean acknowledged(String name,long revision,long now){
        Map<Integer,Client> entries=clients.get(name);
        if(entries!=null)for(Client c:entries.values())if(now-c.seen<LIVE && c.ack!=revision)return false;
        return true;
    }
    boolean allAcknowledged(long revision,long now){
        for(String name:clients.keySet())if(!acknowledged(name,revision,now))return false;
        return true;
    }
    int syncedCount(long revision,long now){
        if(!ready(now))return 0;
        int n=0;
        for(String name:members.keySet())if(online(name,now) && acknowledged(name,revision,now))n++;
        return n;
    }
    void clear(){clients.clear();}
}
