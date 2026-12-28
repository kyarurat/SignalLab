package top.kyarurat.signallab;

import java.util.*;

/** Deterministic monotonic timestamps, package names, PIDs and app UIDs. */
final class ScopeSessionsCheck {
    private static final String A="example.alpha", B="example.beta", C="example.gamma";
    private static final int UA=10101, UB=10102, UC=10103;
    private static int checks;

    private static void check(boolean condition,String message){
        checks++;
        if(!condition)throw new AssertionError(message);
    }
    private static Map<String,Integer> pair(){
        Map<String,Integer> entries=new LinkedHashMap<>();
        entries.put(B,UB);
        entries.put(A,UA);
        return entries;
    }
    private static void membership(){
        ScopeSessions s=new ScopeSessions();
        check(!s.ready(100) && !s.accepts(A,UA,100),"no grant before first refresh");
        check(!s.accepts(null,UA,100),"missing package");
        for(String name:new String[]{null,"","android","com.android.systemui","top.kyarurat.signallab",
                "example..alpha",".example","example.","example.1alpha","example.a:process","example.a\n"})
            check(!ScopeSessions.eligible(name,UA),"unsafe package accepted");
        for(int uid:new int[]{-1,0,1000,9999,20000,29999,90000,98999,99001,100101,120000,199999})
            check(!ScopeSessions.eligible(A,uid),"invalid UID accepted");
        check(ScopeSessions.eligible(A,10000) && ScopeSessions.eligible(A,19999),"app UID edges");
        Map<String,Integer> members=pair();
        members.put("com.android.systemui",UC);
        members.put("example.daemon",1000);
        s.replace(members,100);
        members.clear();
        check(s.ready(100) && !s.ready(99),"scope time window");
        check(new ArrayList<>(s.names(100)).equals(Arrays.asList(A,B)),"filtered, sorted package snapshot");
        s.names(100).clear();
        check(s.accepts(A,UA,100) && s.accepts(B,UB,100),"each member has its own UID");
        check(!s.accepts(A,UB,100) && !s.accepts(B,UA,100),"cross-package UID substitution");
        check(!s.accepts(A,100000+UA,100) && !s.accepts(C,UA,100),"wrong profile or package");
        check(!s.accepts(null,UA,100),"null package after refresh");
        s.replace(Collections.singletonMap(A,100000+UA),110);
        check(s.accepts(A,100000+UA,110) && !s.accepts(A,UA,110),"profile UID is compared in full");
    }
    private static void pause(){
        ScopeSessions s=new ScopeSessions();
        s.replace(pair(),100);
        final long revision=18;
        check(s.allAcknowledged(revision,100),"no live clients to delay capture");
        s.seen(A,10,110,revision-1);
        s.seen(A,11,111,revision);
        s.seen(B,20,112,revision-1);
        s.seen(B,21,113,revision);
        check(s.count(113)==2 && s.last(A)==111 && s.last(B)==113,"clients counted by package");
        check(!s.acknowledged(A,revision,113) && !s.acknowledged(B,revision,113),"second process cannot mask first");
        check(!s.allAcknowledged(revision,113),"pause must wait");
        check(s.syncedCount(revision,113)==0,"unconfirmed processes are not synced");
        s.seen(A,10,114,revision);
        check(s.acknowledged(A,revision,114) && !s.allAcknowledged(revision,114),"all packages must confirm");
        check(s.syncedCount(revision,114)==1,"count fully confirmed packages only");
        s.seen(B,20,115,revision+1);
        check(!s.allAcknowledged(revision,115),"another revision is not an acknowledgement");
        s.seen(B,20,116,revision);
        check(s.syncedCount(revision,116)==2 && s.syncedCount(revision+1,116)==0,"revision-scoped count");
        check(s.allAcknowledged(revision,116) && !s.allAcknowledged(revision+1,116),"all four PIDs confirm the same pause");
        s.seen(A,12,117,-1);
        check(!s.allAcknowledged(revision,117),"new unconfirmed process delays capture");
        s.seen(A,12,118,revision);
        s.seen(B,21,119,-1);
        check(!s.allAcknowledged(revision,119),"PID reuse does not inherit its earlier acknowledgement");
        s.seen(B,20,4000,revision);
        check(!s.allAcknowledged(revision,4118),"stale process still inside 4 s window");
        check(s.allAcknowledged(revision,4119) && s.count(4119)==1,"expired process ceases to block");
        check(s.online(B,7999) && !s.online(B,8000),"exact process lifetime boundary");
        check(s.allAcknowledged(revision+1,8000),"all clients offline");
    }
    private static void revocation(){
        ScopeSessions s=new ScopeSessions();
        s.replace(pair(),100);
        s.seen(A,10,110,7);
        s.seen(B,20,111,6);
        s.replace(pair(),120);
        check(s.matches(pair(),121) && !s.matches(null,121) &&
              !s.matches(Collections.singletonMap(A,UA),121),"only unchanged live membership preserves sync status");
        check(!s.matches(pair(),12120),"expired membership needs another synchronization");
        check(s.count(120)==2 && !s.allAcknowledged(7,120),"refresh must retain pending clients");
        Map<String,Integer> switched=new HashMap<>();
        switched.put(A,UA);
        switched.put(C,UC);
        s.replace(switched,130);
        check(s.accepts(A,UA,130) && s.accepts(C,UC,130) && !s.accepts(B,UB,130),"switch package set");
        check(s.count(130)==1 && s.online(A,130) && s.last(B)==0 && s.last(C)==0,"revoked package state removed");
        check(s.allAcknowledged(7,130),"revoked client cannot block");
        s.seen(C,20,135,7);
        switched.put(A,10151);
        s.replace(switched,140);
        check(!s.accepts(A,UA,140) && s.accepts(A,10151,140),"reinstalled package has a new UID");
        check(s.last(A)==0 && s.last(C)==135,"UID change invalidates only its own PIDs");
        s.clear();
        check(s.count(141)==0 && s.accepts(C,UC,141),"controller reset only drops observations");
        s.seen(A,10,142,8);
        s.replace(Collections.emptyMap(),150);
        check(s.ready(150) && s.names(150).isEmpty() && s.last(A)==0,"connected with empty scope");
        s.replace(pair(),160);
        s.seen(B,21,161,8);
        s.replace(null,162);
        check(!s.ready(162) && !s.accepts(B,UB,162) && s.names(162).isEmpty(),"disconnect denies immediately");
        check(s.last(B)==0 && s.count(162)==0,"disconnect clears client state");
        s.replace(pair(),163);
        check(s.accepts(B,UB,163) && s.last(B)==0,"reconnect starts with no PIDs");
    }
    private static void timeout(){
        ScopeSessions s=new ScopeSessions();
        s.replace(pair(),200);
        s.seen(A,10,12190,4);
        check(s.ready(12199) && s.accepts(A,UA,12199),"fresh scope until its deadline");
        check(!s.ready(12200) && !s.accepts(A,UA,12200) && !s.accepts(B,UB,12200)
                && s.names(12200).isEmpty(),"TTL denies even with recent process traffic");
        s.replace(pair(),12200);
        check(s.accepts(A,UA,12200) && s.last(A)==0,"expired grants cannot carry client state forward");
        s.seen(B,20,12205,8);
        s.replace(pair(),12210);
        check(s.last(B)==12205 && s.accepts(B,UB,24209) && !s.accepts(B,UB,24210),"fresh refresh renews TTL");
        s.replace(pair(),10);
        check(s.last(B)==0 && !s.accepts(A,UA,9),"clock rollback starts a fresh session");
    }
    private static void missingPackages(){
        ScopeSessions s=new ScopeSessions();
        Map<String,Integer> present=Collections.singletonMap(A,UA);
        Set<String> b=Collections.singleton(B),c=Collections.singleton(C);
        Set<String> both=new HashSet<>(Arrays.asList(B,C));
        check(s.replace(present,b,0).equals(b),"initial miss is protected even at clock zero");
        check(s.replace(present,both,4000).equals(both),"each package has its own interval");
        check(s.replace(present,both,8000).equals(both),"repeat miss is not enough");
        check(s.replace(present,both,12000).equals(c),"only the older miss has expired");
        check(s.replace(present,both,16000).isEmpty(),"expired misses stay expired");
        s.replace(pair(),17000);
        check(s.replace(present,b,18000).equals(b),"a successful lookup resets the interval");
        s.replace(null,22000);
        check(s.replace(present,b,30000).equals(b),"service interruption invalidates earlier misses");
        check(s.replace(present,b,50000).equals(b),"a long gap is not continuous evidence");
        check(s.replace(present,b,1000).equals(b),"clock rollback restarts the interval");
        s.replace(present,Collections.emptySet(),8000);
        check(s.replace(present,b,13000).equals(b),"leaving the scope or a different lookup error resets misses");
        check(s.accepts(A,UA,13000) && !s.accepts(B,UB,13000),"no live access granted by the grace period");
    }
    public static void main(String[] args){
        membership();
        pause();
        revocation();
        timeout();
        missingPackages();
        System.out.println("PASS "+checks+" scope checks covering UIDs, processes, revocation, timeout and pause acknowledgements");
    }
}
