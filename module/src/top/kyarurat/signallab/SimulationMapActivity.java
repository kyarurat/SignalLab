package top.kyarurat.signallab;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.CoordinateConverter;
import com.amap.api.maps.MapView;
import com.amap.api.maps.MapsInitializer;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.CameraPosition;
import java.util.Locale;
import org.json.JSONObject;

/** Preview a map tap locally. Only explicit confirmation updates the active GPS configuration. */
public final class SimulationMapActivity extends Activity {
    private static final int GREEN=0xff006d5b, INK=0xff17333c, ORANGE=0xffb24b0a;
    private TextView point,info;
    private Button settings,center,cancel,apply;
    private LinearLayout actions;
    private FrameLayout canvas;
    private MapView view;
    private AMap map;
    private LatLng display,preview;
    private MapPoint current,selected;
    private String target;
    private long revision=-1;
    private View pin;
    private boolean running,loaded;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes=(prefs,name)->{
        // SharedPreferences can notify inline during a provider commit.
        if(running && ("revision".equals(name)||name==null))canvas.post(()->{
            if(running)refresh();
        });
    };
    private final Runnable timeout=()->{
        if(view!=null && !loaded)info.setText("地图尚未加载，请检查联网、Key 和签名。");
    };

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xfff4f7f7);
        page.setOnApplyWindowInsetsListener((v,insets)->{
            Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout bar=new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8),dp(8),dp(8),0);
        page.addView(bar);
        button(bar,"返回",v->finish());
        TextView title=new TextView(this);
        title.setText("地图选点");
        title.setGravity(Gravity.CENTER);
        title.setTextColor(INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(20);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        center=button(bar,"回到标记",v->focusPoint());
        center.setEnabled(false);
        point=line(page,16,INK);
        info=line(page,14,GREEN);
        info.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        settings=button(page,"去定位设置",v->startActivity(new Intent(this,LocationSettingsActivity.class)));
        canvas=new FrameLayout(this);
        page.addView(canvas,new LinearLayout.LayoutParams(-1,0,1));
        actions=new LinearLayout(this);
        actions.setPadding(dp(10),dp(6),dp(10),dp(8));
        cancel=button(actions,"取消选点",v->{
            if(selected==null)return;
            clearSelection();
            renderPoint();
        });
        apply=button(actions,"应用此点",v->commitSelection());
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0,dp(54),1));
        apply.setLayoutParams(new LinearLayout.LayoutParams(0,dp(54),1.4f));
        apply.setBackgroundTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},
                new int[]{GREEN,0xff718581}));
        apply.setTextColor(0xffffffff);
        cancel.setTextColor(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},
                new int[]{GREEN,0xff718581}));
        actions.setVisibility(View.GONE);
        page.addView(actions);
        setContentView(page);
        WindowInsetsController c=getWindow().getInsetsController();
        int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if(c!=null)c.setSystemBarsAppearance(light,light);
    }

    @Override protected void onResume(){
        super.onResume();
        running=true;
        PanelProvider.prefs(this).registerOnSharedPreferenceChangeListener(changes);
        refresh();
    }

    private void refresh(){
        try {
            JSONObject gps=PanelProvider.mapState();
            String pkg=gps.getString("pkg");
            if(target!=null && !target.equals(pkg)){
                note("目标应用已切换，请重新打开地图");
                finish();
                return;
            }
            target=pkg;
            long next=gps.getLong("revision");
            if(next!=revision){
                if(selected!=null)note("设置已更新，请重新选点");
                clearSelection();
                revision=next;
            }else if(view!=null && gps.getBoolean("on"))return;
            if(!gps.getBoolean("on")){
                dropMap();
                point.setText("位置模拟已关闭");
                info.setText("在信号台启用卫星定位并应用后即可选点。");
                settings.setVisibility(View.GONE);
                return;
            }
            current=new MapPoint(gps.getDouble("lat"),gps.getDouble("lon"));
            renderPoint();
            if(view==null){
                String key=AmapSettings.keyIfMapEnabled(this);
                if(key==null){
                    settings.setVisibility(View.VISIBLE);
                    info.setText("请在定位设置中填写高德 Key，开启「地图查看与选点」。");
                    return;
                }
                settings.setVisibility(View.GONE);
                createMap(key);
            }
            display=toMap(current.lat,current.lon);
            actions.setVisibility(View.VISIBLE);
            center.setEnabled(true);
            focusPoint();
        } catch(Exception | LinkageError unavailable) {
            dropMap();
            settings.setVisibility(View.VISIBLE);
            info.setText("无法显示模拟点，请检查高德设置或当前设备的地图支持。");
        }
    }

    private LatLng toMap(double lat,double lon){
        LatLng value=new CoordinateConverter(getApplicationContext())
                .from(CoordinateConverter.CoordType.GPS).coord(new LatLng(lat,lon)).convert();
        if(value==null)throw new IllegalArgumentException();
        return value;
    }

    private void selectPoint(MapView owner,LatLng tap){
        if(!running || !loaded || owner!=view || tap==null)return;
        clearSelection();
        try {
            selected=MapPoint.fromMap(tap.latitude,tap.longitude,(lat,lon)->{
                LatLng shown=toMap(lat,lon);
                return new MapPoint(shown.latitude,shown.longitude);
            });
            preview=tap;
        }catch(RuntimeException | LinkageError failed){
            note("无法确认这个点的坐标，请重新选点");
        }
        renderPoint();
    }

    private void clearSelection(){
        preview=null;
        selected=null;
        apply.setEnabled(false);
        cancel.setEnabled(false);
    }

    private void renderPoint(){
        boolean pending=selected!=null;
        MapPoint value=pending?selected:current;
        point.setTextColor(pending?ORANGE:INK);
        point.setText(String.format(Locale.ROOT,"%s  %.6f, %.6f",pending?"待应用":"当前",value.lat,value.lon));
        if(loaded)info.setText(pending?"橙色为待选点，绿色为当前模拟位置":"轻点地图选点，拖动浏览。坐标为 WGS84。");
        cancel.setEnabled(pending);
        apply.setEnabled(pending);
        if(pin!=null)pin.invalidate();
    }

    private void commitSelection(){
        if(!running || !loaded || selected==null)return;
        MapPoint value=selected;
        clearSelection();
        try {
            boolean saved=PanelProvider.applyMapPoint(target,revision,value);
            note(saved?"已应用模拟位置":"配置已变化，请重新选点");
        }catch(Exception unavailable){note("未能保存位置，请重试");}
        renderPoint();
        refresh();
    }

    private void note(String text){Toast.makeText(this,text,Toast.LENGTH_SHORT).show();}

    private void createMap(String key){
        AmapConsent.map(getApplicationContext());
        MapsInitializer.setApiKey(key);
        MapsInitializer.setProtocol(MapsInitializer.HTTPS);
        info.setText("正在加载地图，标记对应已应用的模拟坐标。");
        view=new MapView(this);
        canvas.addView(view,new FrameLayout.LayoutParams(-1,-1));
        view.onCreate(null);
        map=view.getMap();
        map.getUiSettings().setMyLocationButtonEnabled(false);
        map.getUiSettings().setRotateGesturesEnabled(false);
        MapView owner=view;
        // A POI label should select the tapped position too, without a native POI overlay.
        map.setTouchPoiEnable(false);
        map.setOnMapClickListener(tap->selectPoint(owner,tap));
        map.setOnMapLongClickListener(tap->selectPoint(owner,tap));
        // Keep the marker in the Android view tree. The native overlay layer
        // can crash the render thread before the first frame on Android 17.
        pin=new View(this){
            private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c){
                if(!loaded || view!=owner || display==null)return;
                drawPoint(c,display,GREEN,preview==null?"模拟位置":null);
                if(preview!=null)drawPoint(c,preview,ORANGE,"待应用");
            }
            private void drawPoint(Canvas c,LatLng value,int color,String label){
                Point p;
                try {p=map.getProjection().toScreenLocation(value);}
                catch(RuntimeException | LinkageError unavailable){return;}
                if(p==null || p.x<0 || p.y<0 || p.x>getWidth() || p.y>getHeight())return;
                paint.setColor((color & 0xffffff) | 0x35000000);
                c.drawCircle(p.x,p.y,dp(22),paint);
                paint.setColor(0xffffffff);
                c.drawCircle(p.x,p.y,dp(11),paint);
                paint.setColor(color);
                c.drawCircle(p.x,p.y,dp(8),paint);
                if(label==null)return;
                int x=Math.max(dp(43),Math.min(getWidth()-dp(43),p.x));
                int y=p.y<dp(57)?p.y+dp(38):p.y-dp(38);
                c.drawRoundRect(x-dp(41),y-dp(16),x+dp(41),y+dp(16),dp(9),dp(9),paint);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(dp(14));
                paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setColor(0xffffffff);
                c.drawText(label,x,y-(paint.ascent()+paint.descent())/2,paint);
            }
        };
        pin.setContentDescription("模拟位置标记");
        canvas.addView(pin,new FrameLayout.LayoutParams(-1,-1));
        final View layer=pin;
        map.setOnCameraChangeListener(new AMap.OnCameraChangeListener(){
            @Override public void onCameraChange(CameraPosition p){layer.postInvalidateOnAnimation();}
            @Override public void onCameraChangeFinish(CameraPosition p){layer.postInvalidateOnAnimation();}
        });
        map.setOnMapLoadedListener(()->{
            if(view!=owner)return;
            loaded=true;
            renderPoint();
        });
        canvas.postDelayed(timeout,12000);
        view.onResume();
    }

    private void focusPoint(){
        if(map==null || display==null)return;
        try {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(preview==null?display:preview,16f));
            pin.invalidate();
        } catch(RuntimeException | LinkageError failed){info.setText("暂时无法定位到标记");}
    }

    private void dropMap(){
        canvas.removeCallbacks(timeout);
        clearSelection();
        actions.setVisibility(View.GONE);
        center.setEnabled(false);
        MapView old=view;
        if(pin!=null)canvas.removeView(pin);
        view=null;map=null;pin=null;display=null;loaded=false;
        if(old!=null){
            try { old.onPause(); } catch(RuntimeException | LinkageError ignored){}
            try { old.onDestroy(); } catch(RuntimeException | LinkageError ignored){}
            canvas.removeView(old);
        }
    }
    @Override protected void onPause(){
        running=false;
        PanelProvider.prefs(this).unregisterOnSharedPreferenceChangeListener(changes);
        // A different key or consent state may be selected while this screen is paused.
        dropMap();
        super.onPause();
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private Button button(LinearLayout parent,String text,View.OnClickListener tap){
        Button button=new Button(this);
        button.setText(text);
        button.setTextColor(GREEN);
        button.setOnClickListener(tap);
        parent.addView(button);
        return button;
    }
    private TextView line(LinearLayout parent,int size,int color){
        TextView text=new TextView(this);
        text.setTextColor(color);
        text.setTextSize(size);
        text.setPadding(dp(18),dp(6),dp(18),dp(6));
        parent.addView(text);
        return text;
    }
}
