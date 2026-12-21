package top.kyarurat.signallab;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** Generated strings exercise the local format check only. Nothing contacts AMap. */
final class AmapSettingsCheck {
    private static int checked;
    private static void check(String label,boolean condition) {
        if(!condition)throw new AssertionError(label);
        checked++;
    }
    private static void reject(Context c,String input,boolean enable,boolean mapEnable) throws Exception {
        try { AmapSettings.save(c,input,enable,mapEnable); }
        catch(IllegalArgumentException expected) { checked++;return; }
        throw new AssertionError("accepted invalid input");
    }
    private static boolean access(Context c,String location,String map) {
        return AmapSettings.enabled(c)==(location!=null) && AmapSettings.mapEnabled(c)==(map!=null)
                && Objects.equals(location,AmapSettings.keyIfEnabled(c))
                && Objects.equals(map,AmapSettings.keyIfMapEnabled(c));
    }
    private static String sample(){return UUID.randomUUID().toString().replace("-","");}

    public static void main(String[] args) throws Exception {
        Context c=new Context();
        String one=sample(),two=sample();
        check("default off",!AmapSettings.hasKey(c) && access(c,null,null));
        reject(c,"",true,false);
        reject(c,"",false,true);
        reject(c,"short",false,false);
        reject(c,"@".repeat(32),true,true);

        AmapSettings.save(c," "+one+" ",false,false);
        check("saved but disabled",AmapSettings.hasKey(c) && access(c,null,null));
        check("no plaintext",!c.settings.data.toString().contains(one));
        String first=c.settings.getString("encrypted",null);
        AmapSettings.save(c,"",true,false);
        check("location only",access(c,one,null));
        AmapSettings.save(c,"",false,true);
        check("map only",access(c,null,one));
        AmapSettings.save(c,"",true,true);
        check("both",access(c,one,one));
        c.settings.data.remove("mapEnabled");
        check("legacy location consent never enables map",access(c,one,null));
        AmapSettings.save(c," ",false,false);
        check("disable and retain",AmapSettings.hasKey(c) && access(c,null,null)
                && first.equals(c.settings.getString("encrypted",null)));
        AmapSettings.save(c,one,false,true);
        check("fresh encryption",first!=null && !first.equals(c.settings.getString("encrypted",null)));
        AmapSettings.save(c,two,true,true);
        check("replacement",access(c,two,two));

        KeyStore.keys.clear();
        check("lost wrapping key",AmapSettings.keyIfMapEnabled(c)==null && !AmapSettings.hasKey(c)
                && !c.settings.getBoolean("enabled",true) && !c.settings.getBoolean("mapEnabled",true)
                && KeyStore.keys.isEmpty());
        reject(c,"",true,true);
        AmapSettings.save(c,one,true,true);
        c.settings.data.put("encrypted","incomplete");
        check("invalid record",access(c,null,null) && !c.settings.getBoolean("mapEnabled",true));
        AmapSettings.save(c,one,true,true);
        c.settings.data.remove("encrypted");
        check("missing record",access(c,null,null) && !c.settings.getBoolean("enabled",true)
                && !c.settings.getBoolean("mapEnabled",true));
        AmapSettings.save(c,one,true,true);
        c.settings.failCommit=true;
        try { AmapSettings.save(c,two,true,true);throw new AssertionError("unreported commit failure"); }
        catch(IOException expected) { check("disabled after failed save",access(c,null,null)); }
        c.settings.failCommit=false;
        AmapSettings.save(c,one,true,true);
        AmapSettings.clear(c);
        check("delete both records",!AmapSettings.hasKey(c) && access(c,null,null)
                && KeyStore.keys.isEmpty() && c.settings.data.isEmpty());
        System.out.println("PASS "+checked+" AmapSettings checks (host JCE, in-memory Android test doubles)");
    }
}
