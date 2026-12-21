package top.kyarurat.signallab;

import android.content.Context;
import android.content.SharedPreferences;
import com.amap.api.location.AMapLocationClient;
import com.amap.api.maps.MapsInitializer;

/** Remember which SDK consent calls actually ran, independently of the encrypted credential. */
final class AmapConsent {
    private static SharedPreferences used(Context c){
        return c.getSharedPreferences("amap_consent",Context.MODE_PRIVATE);
    }
    static synchronized void location(Context app){
        AMapLocationClient.updatePrivacyShow(app,true,true);
        AMapLocationClient.updatePrivacyAgree(app,true);
        used(app).edit().putBoolean("location",true).apply();
    }
    static synchronized void map(Context app){
        MapsInitializer.updatePrivacyShow(app,true,true);
        MapsInitializer.updatePrivacyAgree(app,true);
        used(app).edit().putBoolean("map",true).apply();
    }
    static synchronized void withdrawUnused(Context app,boolean location,boolean map){
        SharedPreferences flags=used(app);
        if(!location && flags.getBoolean("location",false)){
            try {
                AMapLocationClient.updatePrivacyAgree(app,false);
                flags.edit().remove("location").apply();
            } catch(RuntimeException | LinkageError ignored){}
        }
        if(!map && flags.getBoolean("map",false)){
            try {
                MapsInitializer.updatePrivacyAgree(app,false);
                flags.edit().remove("map").apply();
            } catch(RuntimeException | LinkageError ignored){}
        }
    }
}
