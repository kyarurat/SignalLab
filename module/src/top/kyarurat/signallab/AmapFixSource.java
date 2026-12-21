package top.kyarurat.signallab;

import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.amap.api.location.AMapLocation;
import com.amap.api.location.AMapLocationClient;
import com.amap.api.location.AMapLocationClientOption;
import com.amap.api.location.AMapLocationListener;

/** One foreground fix. Keep vendor extras, diagnostics and credentials out of snapshots. */
final class AmapFixSource implements AMapLocationListener {
    interface Result { void accept(Location point,String status); }
    private final Handler main=new Handler(Looper.getMainLooper());
    private AMapLocationClient client;
    private Result sink;

    void start(Context app,String key,Result result) {
        sink=result;
        try {
            AmapConsent.location(app);
            AMapLocationClient.setApiKey(key);
            AMapLocationClientOption.setLocationProtocol(AMapLocationClientOption.AMapLocationProtocol.HTTPS);
            client=new AMapLocationClient(app);
            AMapLocationClientOption options=new AMapLocationClientOption();
            options.setLocationMode(AMapLocationClientOption.AMapLocationMode.Hight_Accuracy);
            options.setOnceLocation(true);
            options.setNeedAddress(false);
            AMapLocationClientOption.setOpenAlwaysScanWifi(false);
            options.setOffset(false);
            options.setLocationCacheEnable(false);
            options.setMockEnable(false);
            options.setHttpTimeOut(9000);
            client.setLocationOption(options);
            client.setLocationListener(this);
            client.startLocation();
        } catch(Exception | LinkageError unavailable) {
            finish(null,"初始化失败，请检查高德设置");
        }
    }

    @Override public void onLocationChanged(AMapLocation value) {
        main.post(()->{
            if(sink==null)return;
            try {
                if(value==null){finish(null,"未返回位置");return;}
                int error=value.getErrorCode();
                if(error!=0){
                    String reason=error==AMapLocation.ERROR_CODE_FAILURE_AUTH?"鉴权失败，请核对 Key、包名和 SHA1":
                            error==AMapLocation.ERROR_CODE_FAILURE_CONNECTION?"联网失败":"定位失败";
                    finish(null,reason+"（"+error+"）");
                    return;
                }
                if(value.isMock() || value.isFromMockProvider() || value.isFixLastLocation()){
                    finish(null,"已忽略模拟或补偿位置");return;
                }
                if(!AMapLocation.COORD_TYPE_WGS84.equalsIgnoreCase(value.getCoordType())){
                    finish(null,"坐标系与系统不同，已跳过");return;
                }
                Location point=new Location("amap");
                point.setLatitude(value.getLatitude());
                point.setLongitude(value.getLongitude());
                point.setAccuracy(value.getAccuracy());
                point.setTime(value.getTime());
                // A network fix may have UTC time only. Preserve its actual age.
                long elapsed=value.getElapsedRealtimeNanos();
                if(elapsed<=0){
                    long age=System.currentTimeMillis()-value.getTime();
                    if(age < -2000 || age > 120000){finish(null,"位置时间无效");return;}
                    elapsed=SystemClock.elapsedRealtimeNanos()-age*1000000L;
                }
                point.setElapsedRealtimeNanos(elapsed);
                finish(point,"已返回位置");
            } catch(RuntimeException | LinkageError invalid){ finish(null,"无法读取位置"); }
        });
    }

    private void finish(Location point,String status) {
        Result result=sink;
        stop();
        if(result!=null)result.accept(point,status);
    }

    void stop() {
        sink=null;
        AMapLocationClient current=client;
        client=null;
        if(current==null)return;
        try { current.unRegisterLocationListener(this); } catch(RuntimeException | LinkageError ignored) {}
        try { current.stopLocation(); } catch(RuntimeException | LinkageError ignored) {}
        try { current.onDestroy(); } catch(RuntimeException | LinkageError ignored) {}
    }
}
