package top.kyarurat.signallab;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.*;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.HttpsURLConnection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Foreground snapshot for a worker thread. Read the default link and cached radio
 * observations independently. Never bind a socket, request a network or change routes. */
@SuppressWarnings("deprecation")
final class NetworkSnapshot {
    private static final int MAX_CELLS=24, MAX_LINK_ITEMS=16;
    private NetworkSnapshot() {}

    static JSONObject read(Context context) {
        JSONObject snapshot=new JSONObject();
        try {
            JSONObject network=new JSONObject().put("available",false).put("transports",new JSONArray())
                    .put("addresses",new JSONArray()).put("dns",new JSONArray())
                    .put("gateways",new JSONArray()).put("routes",new JSONArray());
            JSONObject cells=new JSONObject().put("items",new JSONArray());
            snapshot.put("network",network).put("cells",cells);
            try { network.put("status",link(context,network)); }
            catch(SecurityException denied) { network.put("status","permission"); }
            catch(RuntimeException unavailable) { network.put("status","error"); }
            try { cells.put("status",radio(context,cells)); }
            catch(SecurityException denied) { cells.put("status","permission"); }
            catch(UnsupportedOperationException unsupported) { cells.put("status","unavailable"); }
            catch(RuntimeException unavailable) { cells.put("status","error"); }
        } catch(JSONException invalid) { /* Return the observations already collected. */ }
        return snapshot;
    }

    private static void text(JSONObject row,String key,String value) throws JSONException {
        if(value==null)return;
        String clean=value.replaceAll("\\p{Cntrl}","").trim();
        if(!clean.isEmpty())row.put(key,clean.substring(0,Math.min(64,clean.length())));
    }

    private static String link(Context context,JSONObject out) throws JSONException {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        if(cm==null)return "unavailable";
        Network active=cm.getActiveNetwork();
        if(active==null)return "offline";
        NetworkCapabilities caps=cm.getNetworkCapabilities(active);
        LinkProperties props=cm.getLinkProperties(active);
        if(!active.equals(cm.getActiveNetwork()))return "changed";
        out.put("available",true);
        if(caps!=null) {
            JSONArray types=out.getJSONArray("transports");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))types.put("WIFI");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))types.put("CELLULAR");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))types.put("ETHERNET");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))types.put("VPN");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH))types.put("BLUETOOTH");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE))types.put("WIFI_AWARE");
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_LOWPAN))types.put("LOWPAN");
            if(Build.VERSION.SDK_INT>=31 && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB))types.put("USB");
            if(Build.VERSION.SDK_INT>=35 && caps.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE))types.put("SATELLITE");
            out.put("validated",caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    .put("metered",!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
        }
        if(props==null)return "unavailable";
        text(out,"iface",props.getInterfaceName());
        if(Build.VERSION.SDK_INT>=29 && props.getMtu()>0)out.put("mtu",props.getMtu());
        JSONArray addresses=out.getJSONArray("addresses"), dns=out.getJSONArray("dns");
        for(LinkAddress address:props.getLinkAddresses()) {
            if(addresses.length()>=MAX_LINK_ITEMS)break;
            addresses.put(address.getAddress().getHostAddress()+"/"+address.getPrefixLength());
        }
        for(InetAddress server:props.getDnsServers()) {
            if(dns.length()>=MAX_LINK_ITEMS)break;
            dns.put(server.getHostAddress());
        }
        JSONArray routes=out.getJSONArray("routes");
        Set<String> gateways=new LinkedHashSet<>();
        for(RouteInfo route:props.getRoutes()) {
            InetAddress next=route.getGateway();
            String hop=next==null || next.isAnyLocalAddress()?null:next.getHostAddress();
            if(route.isDefaultRoute() && hop!=null && gateways.size()<MAX_LINK_ITEMS)gateways.add(hop);
            if(routes.length()<MAX_LINK_ITEMS && route.getDestination()!=null)
                routes.put(route.getDestination().toString()+(hop==null?"":" via "+hop));
        }
        for(String gateway:gateways)out.getJSONArray("gateways").put(gateway);
        return caps==null?"unavailable":"ok";
    }

    private static String radio(Context context,JSONObject out) throws JSONException {
        TelephonyManager tm=context.getSystemService(TelephonyManager.class);
        if(tm==null || !context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
            return "unavailable";
        if(context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED)
            return "permission";
        try { text(out,"operator",tm.getNetworkOperatorName()); }
        catch(RuntimeException ignored) { /* Other radio data may still be accessible. */ }
        List<CellInfo> observations=tm.getAllCellInfo();
        if(observations==null)return "unavailable";
        JSONArray items=out.getJSONArray("items");
        Set<String> serving=new LinkedHashSet<>();
        // Keep the registered cells first, including on dual-radio devices.
        for(boolean registered:new boolean[]{true,false}) {
            for(CellInfo info:observations) {
                if(items.length()>=MAX_CELLS)break;
                if(info==null || info.isRegistered()!=registered)continue;
                try {
                    JSONObject row=cell(info);
                    if(row==null)continue;
                    items.put(row);
                    if(registered)serving.add(row.getString("type"));
                } catch(RuntimeException ignored) { /* Ignore a malformed modem entry. */ }
            }
        }
        if(!serving.isEmpty())out.put("radio",String.join("/",serving));
        return items.length()>0?"ok":"empty";
    }

    private static void number(JSONObject row,String key,int value) throws JSONException {
        if(value>=0 && value!=Integer.MAX_VALUE)row.put(key,String.valueOf(value));
    }

    private static void identity(JSONObject row,String type,long id,int area,String mcc,String mnc) throws JSONException {
        row.put("type",type);
        if(id>=0 && id!=Long.MAX_VALUE && ("NR".equals(type) || id!=Integer.MAX_VALUE))
            row.put("id",String.valueOf(id));
        number(row,"area",area);
        text(row,"mcc",mcc);
        text(row,"mnc",mnc);
    }

    // Use the technology-specific getters. Generic CellInfo getters require API 30.
    private static JSONObject cell(CellInfo info) throws JSONException {
        JSONObject row=new JSONObject().put("registered",info.isRegistered());
        int dbm;
        if(Build.VERSION.SDK_INT>=29 && info instanceof CellInfoNr) {
            CellInfoNr nr=(CellInfoNr)info;
            CellIdentityNr c=(CellIdentityNr)nr.getCellIdentity();
            identity(row,"NR",c.getNci(),c.getTac(),c.getMccString(),c.getMncString());
            number(row,"pci",c.getPci());
            dbm=nr.getCellSignalStrength().getDbm();
        } else if(info instanceof CellInfoLte) {
            CellInfoLte lte=(CellInfoLte)info;
            CellIdentityLte c=lte.getCellIdentity();
            identity(row,"LTE",c.getCi(),c.getTac(),c.getMccString(),c.getMncString());
            number(row,"pci",c.getPci());
            dbm=lte.getCellSignalStrength().getDbm();
        } else if(info instanceof CellInfoGsm) {
            CellInfoGsm gsm=(CellInfoGsm)info;
            CellIdentityGsm c=gsm.getCellIdentity();
            identity(row,"GSM",c.getCid(),c.getLac(),c.getMccString(),c.getMncString());
            dbm=gsm.getCellSignalStrength().getDbm();
        } else if(info instanceof CellInfoWcdma) {
            CellInfoWcdma wcdma=(CellInfoWcdma)info;
            CellIdentityWcdma c=wcdma.getCellIdentity();
            identity(row,"WCDMA",c.getCid(),c.getLac(),c.getMccString(),c.getMncString());
            number(row,"psc",c.getPsc());
            dbm=wcdma.getCellSignalStrength().getDbm();
        } else if(Build.VERSION.SDK_INT>=29 && info instanceof CellInfoTdscdma) {
            CellInfoTdscdma td=(CellInfoTdscdma)info;
            CellIdentityTdscdma c=td.getCellIdentity();
            identity(row,"TD-SCDMA",c.getCid(),c.getLac(),c.getMccString(),c.getMncString());
            number(row,"cpid",c.getCpid());
            dbm=td.getCellSignalStrength().getDbm();
        } else if(info instanceof CellInfoCdma) {
            CellInfoCdma cdma=(CellInfoCdma)info;
            CellIdentityCdma c=cdma.getCellIdentity();
            identity(row,"CDMA",c.getBasestationId(),c.getNetworkId(),null,null);
            number(row,"sid",c.getSystemId());
            dbm=cdma.getCellSignalStrength().getDbm();
        } else return null;
        if(dbm<0 && dbm>=-200)row.put("dbm",dbm);
        long timestamp=Build.VERSION.SDK_INT>=30?info.getTimestampMillis():info.getTimeStamp()/1_000_000L;
        long now=SystemClock.elapsedRealtime();
        if(timestamp>0 && timestamp<=now)row.put("ageMs",now-timestamp);
        return row;
    }

    /** Optional, foreground-only lookup after explicit consent. No snapshot fields are sent. */
    static void queryPublicIp(JSONObject snapshot) {
        JSONObject network=snapshot.optJSONObject("network");
        if(network==null)return;
        String status="error";
        HttpsURLConnection connection=null;
        network.remove("publicIp");
        try {
            if(!network.optBoolean("available")) {
                status="offline";
                return;
            }
            if(Thread.currentThread().isInterrupted())return;
            connection=(HttpsURLConnection)new URL("https://api64.ipify.org?format=json").openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept","application/json");
            if(connection.getResponseCode()!=200)return;
            byte[] buffer=new byte[512];
            int size=0;
            try(InputStream in=connection.getInputStream()) {
                while(size<buffer.length) {
                    int n=in.read(buffer,size,buffer.length-size);
                    if(n<0)break;
                    size+=n;
                }
            }
            status="invalid";
            if(size==0 || size==buffer.length)return;
            String ip=new JSONObject(new String(buffer,0,size,StandardCharsets.UTF_8)).optString("ip","");
            if(ip.length()>45 || !ip.matches("[0-9a-fA-F:.]+") || !InetAddresses.isNumericAddress(ip))return;
            InetAddress parsed=InetAddresses.parseNumericAddress(ip);
            if(parsed.isAnyLocalAddress() || parsed.isLoopbackAddress() || parsed.isSiteLocalAddress()
                    || parsed.isLinkLocalAddress() || parsed.isMulticastAddress())return;
            network.put("publicIp",ip);
            status="ok";
        } catch(SocketTimeoutException timeout) {
            status="timeout";
        } catch(IOException|JSONException|RuntimeException ignored) {
            // Query failure must leave the locally observed link and cells intact.
        } finally {
            if(connection!=null)connection.disconnect();
            try { network.put("publicIpStatus",status); } catch(JSONException ignored) {}
        }
    }
}
