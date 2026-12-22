package top.kyarurat.signallab;

import java.util.*;
import org.json.*;
import static top.kyarurat.signallab.NetworkCapabilities.*;
import static top.kyarurat.signallab.XposedBridge.*;

/** Drive the actual post-call handlers, including nested calls from LinkAddress getters. */
final class RadioHookCheck {
    private static int checks;
    private static void check(boolean condition,String what){
        checks++;
        if(!condition)throw new AssertionError(what);
    }
    private static JSONObject data(Object... pairs)throws JSONException{
        JSONObject object=new JSONObject();
        for(int i=0;i<pairs.length;i+=2)object.put((String)pairs[i],pairs[i+1]);
        return object;
    }
    private static void expect(Object owner,String method,Object raw,Object expected,Object... args){
        Object out=read(owner,method,raw,args);
        check(Objects.equals(out,expected),owner.getClass().getSimpleName()+"."+method+": "+out+" != "+expected);
    }
    private static void only(Class<?> type,String... names){
        check(installed.get(type).keySet().equals(new HashSet<>(Arrays.asList(names))),type+" hook scope");
    }
    private static void registration(){
        missing="getNci";
        RadioHooks.install();
        check(failures==1 && installed.containsKey(LinkAddress.class),"missing getter must not abort later hooks");
        installed.clear();
        missing=null;
        RadioHooks.install();
        check(failures==1,"all methods available");
        only(TelephonyManager.class,"getAllCellInfo","getNetworkOperatorName","getNetworkOperator");
        only(ConnectivityManager.class,"getActiveNetwork","getNetworkCapabilities","getLinkProperties","isActiveNetworkMetered");
        only(NetworkCapabilities.class,"hasTransport","hasCapability");
        only(LinkProperties.class,"getLinkAddresses");
        only(LinkAddress.class,"getAddress","getPrefixLength");
    }
    private static void cells()throws Exception{
        TelephonyManager tm=new TelephonyManager();
        // Repeated LTE rows deliberately compare equal in the platform doubles.
        Object[] info={new CellInfoLte(),new CellInfoNr(),new CellInfoGsm(),new CellInfoWcdma(),
                new CellInfoTdscdma(),new CellInfoCdma(),new CellInfoLte(),new CellInfoLte()};
        Object[] ids={new CellIdentityLte(),new CellIdentityNr(),new CellIdentityGsm(),new CellIdentityWcdma(),
                new CellIdentityTdscdma(),new CellIdentityCdma(),new CellIdentityLte(),new CellIdentityLte()};
        Object[] strength={new CellSignalStrengthLte(),new CellSignalStrengthNr(),new CellSignalStrengthGsm(),
                new CellSignalStrengthWcdma(),new CellSignalStrengthTdscdma(),new CellSignalStrengthCdma(),
                new CellSignalStrengthLte(),new CellSignalStrengthLte()};
        String[] types={"LTE","NR","GSM","WCDMA","TD-SCDMA","CDMA","LTE"};
        String[] id={"getCi","getNci","getCid","getCid","getCid","getBasestationId","getCi"};
        String[] area={"getTac","getTac","getLac","getLac","getLac","getNetworkId","getTac"};
        String[] extra={"getPci","getPci",null,"getPsc","getCpid","getSystemId","getPci"};
        String[] key={"pci","pci",null,"psc","cpid","sid","pci"};
        JSONArray rows=new JSONArray();
        for(int i:new int[]{5,0,2,4,6,3,1}){
            JSONObject row=data("type",types[i],"id",String.valueOf(i==1?4300000000L:100+i),"area",200+i,
                    "dbm",-81-i,"registered",i==0);
            if(key[i]!=null)row.put(key[i],300+i);
            if(i!=5)row.put("mcc","001").put("mnc",i==0?"02":"003");
            rows.put(row);
        }
        JSONObject env=data("operator","Example","cells",rows);
        Hooks.load(env);
        expect(tm,"getNetworkOperatorName","Local","Example");
        expect(tm,"getNetworkOperatorName","","");
        expect(tm,"getNetworkOperatorName",null,null);
        expect(tm,"getNetworkOperator","12345","00102");
        expect(tm,"getNetworkOperator","***","***");
        expect(tm,"getNetworkOperatorName","Local","Local",0); // Unrelated overload.
        List<Object> original=Arrays.asList(info);
        invoke(true,tm,"getAllCellInfo",original);
        read(info[0],"getCellIdentity",ids[0]);
        expect(ids[0],"getCi",2,2);
        check(read(tm,"getAllCellInfo",original)==original,"cell list replaced");
        for(int i=0;i<info.length;i++){
            check(read(info[i],"getCellIdentity",ids[i])==ids[i],"identity object replaced");
            check(read(info[i],"getCellSignalStrength",strength[i])==strength[i],"strength object replaced");
        }
        for(int i=0;i<types.length;i++){
            if(i==1)expect(ids[i],id[i],4L,4300000000L);
            else expect(ids[i],id[i],4,100+i);
            expect(ids[i],area[i],5,200+i);
            if(extra[i]!=null)expect(ids[i],extra[i],6,300+i);
            expect(strength[i],"getDbm",-52,-81-i);
            if(i!=5){
                expect(ids[i],"getMccString","999","001");
                expect(ids[i],"getMncString","99",i==0?"02":"003");
                expect(ids[i],"getMobileNetworkOperator","99999",i==0?"00102":"001003");
            }
        }
        expect(ids[0],"getMcc",999,1);
        expect(ids[0],"getMnc",99,2);
        expect(ids[7],"getCi",4,4);
        expect(strength[7],"getDbm",-52,-52);
        expect(new CellIdentityLte(),"getCi",4,4);
        expect(ids[0],"getCi",Integer.MAX_VALUE,Integer.MAX_VALUE);
        expect(ids[0],"getMccString","","");
        expect(ids[0],"getMncString",null,null);
        expect(ids[1],"getNci",Long.MAX_VALUE,Long.MAX_VALUE);
        expect(ids[2],"getCid",-1,-1);
        expect(strength[0],"getDbm",Integer.MAX_VALUE,Integer.MAX_VALUE);
        invoke(true,ids[0],"getCi",4);
        Hooks.expired=true;
        expect(ids[0],"getCi",4,4);
        expect(tm,"getNetworkOperatorName","Local","Local");

        for(boolean operator:new boolean[]{true,false}){
            JSONObject item=operator ? data("type","LTE","mcc","001","mnc","03","registered",false)
                    : data("type","LTE","id","88","dbm",-60);
            Hooks.load(data("cells",new JSONArray().put(item)));
            expect(ids[0],"getCi",4,4); // New snapshot cannot inherit previous object associations.
            read(tm,"getAllCellInfo",original);
            read(info[0],"getCellIdentity",ids[0]);
            read(info[0],"getCellSignalStrength",strength[0]);
            expect(ids[0],"getCi",4,operator?4:88);
            expect(strength[0],"getDbm",-52,operator?-52:-60);
            expect(ids[0],"getMncString","45",operator?"03":"45");
            expect(tm,"getNetworkOperator","12345","12345"); // No registered PLMN.
            read(info[7],"getCellIdentity",ids[0]);
            expect(ids[0],"getCi",4,4);
            expect(ids[0],"getMncString","45","45");
        }
    }
    private static void capabilities()throws Exception{
        ConnectivityManager cm=new ConnectivityManager();
        NetworkCapabilities cap=new NetworkCapabilities();
        Object net=new String("default");
        for(int mask=0;mask<6;mask++){
            boolean transport=(mask&1)!=0, selected=mask>=2, metered=mask>=4;
            JSONObject env=data();
            if(transport)env.put("transports",new JSONArray().put("CELLULAR"));
            if(selected)env.put("metered",metered);
            Hooks.load(env);
            read(cm,"getNetworkCapabilities",cap,net);
            expect(cap,"hasTransport",true,true,TRANSPORT_WIFI);
            expect(cm,"isActiveNetworkMetered",!metered,!metered);
            check(read(cm,"getActiveNetwork",net)==net,"default Network handle replaced");
            // Android permits equal Network handles, but capabilities are tracked by identity.
            read(cm,"getNetworkCapabilities",cap,new String("default"));
            expect(cap,"hasTransport",true,!transport,TRANSPORT_WIFI);
            expect(cap,"hasTransport",false,transport,TRANSPORT_CELLULAR);
            expect(cap,"hasTransport",true,true,TRANSPORT_VPN);
            expect(cap,"hasTransport",false,false,TRANSPORT_VPN);
            expect(cap,"hasTransport",true,true,1234);
            expect(cap,"hasTransport",true,true,"vendor");
            expect(cap,"hasCapability",true,true,NET_CAPABILITY_INTERNET);
            expect(cap,"hasCapability",false,false,NET_CAPABILITY_VALIDATED);
            expect(cap,"hasCapability",true,true,NET_CAPABILITY_VALIDATED);
            expect(cap,"hasCapability",metered,selected?!metered:metered,NET_CAPABILITY_NOT_METERED);
            expect(cm,"isActiveNetworkMetered",!metered,selected?metered:!metered);
            expect(new NetworkCapabilities(),"hasTransport",true,true,TRANSPORT_WIFI);
            NetworkCapabilities other=new NetworkCapabilities();
            read(new ConnectivityManager(),"getNetworkCapabilities",other,net);
            expect(other,"hasTransport",true,true,TRANSPORT_WIFI);
            read(cm,"getNetworkCapabilities",cap,"aux");
            expect(cap,"hasTransport",true,true,TRANSPORT_WIFI);
            read(cm,"getNetworkCapabilities",cap,net);
            Hooks.expired=true;
            expect(cap,"hasTransport",true,true,TRANSPORT_WIFI);
            expect(cm,"isActiveNetworkMetered",!metered,!metered);
            Hooks.expired=false;
            read(cm,"getActiveNetwork","other");
            expect(cap,"hasTransport",true,true,TRANSPORT_WIFI);
            read(cm,"getNetworkCapabilities",cap,"other");
            expect(cm,"getActiveNetwork",null,null);
            expect(cm,"isActiveNetworkMetered",!metered,!metered);
            expect(cap,"hasCapability",metered,metered,NET_CAPABILITY_NOT_METERED);
        }
    }
    private static void original(LinkAddress item){
        check(item.getAddress()==item.raw && item.getPrefixLength()==item.prefix,"unexpected address replay");
    }
    private static void address(LinkAddress item,String ip,int bits){
        check(item.getAddress().equals(InetAddresses.parseNumericAddress(ip)) &&
                item.getPrefixLength()==bits,"address or prefix mismatch for "+ip);
    }
    private static void addresses()throws Exception{
        ConnectivityManager cm=new ConnectivityManager();
        LinkProperties link=new LinkProperties(), other=new LinkProperties();
        JSONArray saved=new JSONArray();
        for(String cidr:new String[]{"bad.invalid/24","127.0.0.1/8","0.0.0.0/0","224.0.0.1/24","192.0.2.3/33",
                "2001:db8::4/129","2001:db8::5/60","198.51.100.8/25","fe80::a%saved/64",
                "169.254.1.8/16","203.0.113.8/26"})saved.put(cidr);
        Hooks.load(data("addresses",saved));
        LinkAddress v4=new LinkAddress("192.0.2.5",24), v6=new LinkAddress("2001:db8::1",64),
                zone=new LinkAddress("fe80::1",16), local=new LinkAddress("169.254.1.1",24),
                next=new LinkAddress("192.0.2.6",24), extra=new LinkAddress("192.0.2.7",24),
                loop=new LinkAddress("127.0.0.1",8);
        List<?> addresses=Arrays.asList(zone,v4,loop,local,v6,next,extra);
        read(cm,"getLinkProperties",link,"main");
        read(link,"getLinkAddresses",addresses);
        original(v4);
        read(cm,"getActiveNetwork","main");
        read(cm,"getLinkProperties",other,"aux");
        read(other,"getLinkAddresses",addresses);
        original(v4);
        read(cm,"getLinkProperties",link,"main");
        check(read(link,"getLinkAddresses",addresses)==addresses,"link list replaced");
        address(v4,"198.51.100.8",25);
        address(next,"203.0.113.8",26);
        address(v6,"2001:db8::5",60);
        address(local,"169.254.1.8",16);
        address(zone,"fe80::a",64);
        original(loop);
        original(extra);
        original(new LinkAddress("192.0.2.5",24));
        Hooks.expired=true;
        original(v4);
        original(v6);
        Hooks.expired=false;
        read(other,"getLinkAddresses",Collections.singletonList(v4));
        original(v4); // Address object re-used by a non-default link.
        read(link,"getLinkAddresses",addresses);
        address(v4,"198.51.100.8",25);
        read(cm,"getActiveNetwork","next");
        original(v4);
        original(zone);
        read(link,"getLinkAddresses",addresses);
        original(v4);
        read(cm,"getLinkProperties",link,"next");
        read(link,"getLinkAddresses",addresses);
        address(v6,"2001:db8::5",60);
        read(cm,"getActiveNetwork",null);
        original(v6);
        Hooks.load(data());
        read(cm,"getActiveNetwork","next");
        read(cm,"getLinkProperties",link,"next");
        read(link,"getLinkAddresses",addresses);
        original(v4);
    }
    public static void main(String[] args)throws Exception{
        registration();
        cells();
        capabilities();
        addresses();
        System.out.println("PASS "+checks+" radio hook checks covering six cell types, operator, default network, VPN, metering, addresses and expiry");
    }
}
