package top.kyarurat.signallab;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.SystemClock;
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
import com.amap.api.maps.Projection;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.LatLngBounds;
import com.amap.api.maps.model.CameraPosition;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayDeque;
import java.util.Locale;
import org.json.JSONObject;

/** Preview a map tap locally. Only explicit confirmation updates the active GPS configuration. */
public final class SimulationMapActivity extends Activity {
    private static final int GREEN=0xff006d5b, INK=0xff17333c, ORANGE=0xffb24b0a;
    private static final int RED=0xffc52e3d, BLUE=0xff1260cc;
    private static final long TRAIL_MS=60_000L;
    private TextView point,info,live;
    private Button settings,center,cancel,apply;
    private LinearLayout actions;
    private FrameLayout canvas;
    private MapView view;
    private AMap map;
    private CoordinateConverter converter;
    private LatLng display,preview,output;
    private MapPoint current,selected;
    private MotionModel motion;
    private MotionModel.Fix fix;
    private long drawnTick=-1;
    private float radiusPixels;
    private final ArrayDeque<LatLng> trail=new ArrayDeque<>();
    private final Runnable advance=this::updateOutput;
    private String target;
    private long revision=-1;
    private View pin;
    private boolean running,loaded;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes=(prefs,name)->{
        // SharedPreferences can notify inline during a provider commit.
        if(running && ("revision".equals(name)||"profile.editor".equals(name)||name==null))canvas.post(()->{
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
        live=line(page,14,BLUE);
        live.setVisibility(View.GONE);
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
            MapPoint anchor=new MapPoint(gps.getDouble("lat"),gps.getDouble("lon"));
            MotionModel model=MotionModel.from(gps);
            boolean refocus=view==null || current==null || current.lat!=anchor.lat || current.lon!=anchor.lon
                    || !model.mode.equals(motion.mode) || model.radius!=motion.radius;
            current=anchor;
            motion=model;
            resetOutput();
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
            if(refocus)focusPoint();
            if(loaded)updateOutput();
        } catch(Exception | LinkageError unavailable) {
            dropMap();
            settings.setVisibility(View.VISIBLE);
            info.setText("无法显示模拟点，请检查高德设置或当前设备的地图支持。");
        }
    }

    private LatLng toMap(double lat,double lon){
        LatLng value=converter.coord(new LatLng(lat,lon)).convert();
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
        point.setTextColor(pending?ORANGE:isMoving()?RED:INK);
        String label=pending?"待应用":isMoving()?"圆心":"当前";
        point.setText(String.format(Locale.ROOT,"%s  %.6f, %.6f",label,value.lat,value.lon));
        if(loaded){
            if(pending)info.setText(isMoving()?"橙色为待选圆心，应用前仍按原来的圆心模拟。":"橙色为待选点，绿色为当前模拟位置。");
            else if(isMoving())info.setText(String.format(Locale.ROOT,"半径 %s 米 · %s轻点地图换圆心",
                    java.math.BigDecimal.valueOf(motion.radius).stripTrailingZeros().toPlainString(),
                    isDrifting()?"虚线为近 60 秒轨迹 · ":"随机偏移 · "));
            else info.setText("轻点地图选点，拖动浏览。坐标为 WGS84。");
        }
        cancel.setEnabled(pending);
        apply.setEnabled(pending);
        if(pin!=null)pin.invalidate();
    }

    private boolean isMoving(){return motion!=null && !"fixed".equals(motion.mode);}
    private boolean isDrifting(){return motion!=null && "drift".equals(motion.mode);}

    private void resetOutput(){
        canvas.removeCallbacks(advance);
        trail.clear();
        fix=null;
        output=null;
        drawnTick=-1;
        radiusPixels=0;
        live.setVisibility(View.GONE);
    }

    // Reconstruct the configured path on the model's timeline. Only new ticks
    // need a GPS-to-map conversion, including after a delayed UI frame.
    private void updateOutput(){
        canvas.removeCallbacks(advance);
        if(!running || !loaded || !isMoving())return;
        long now=SystemClock.elapsedRealtime();
        try{
            MotionModel.Fix next=motion.sample(now);
            if(isDrifting()){
                long earliest=Math.max(0,now-motion.start-TRAIL_MS);
                long first=(earliest+motion.intervalMs-1)/motion.intervalMs;
                long previous=fix==null?-1:fix.tick;
                while(!trail.isEmpty() && previous-trail.size()+1<first)trail.removeFirst();
                long from=trail.isEmpty()?first:previous+1;
                for(long tick=from;tick<=next.tick;tick++){
                    MotionModel.Fix f=tick==next.tick?next:motion.sample(motion.start+tick*motion.intervalMs);
                    trail.addLast(toMap(f.lat,f.lon));
                }
                output=trail.getLast();
            }else output=toMap(next.lat,next.lon);
            fix=next;
            live.setText(String.format(Locale.ROOT,"输出  %.6f, %.6f  ·  偏移 %.2f 米",fix.lat,fix.lon,fix.meters));
        }catch(RuntimeException | LinkageError unavailable){
            resetOutput();
            live.setText("暂时无法显示模拟输出");
        }
        live.setVisibility(View.VISIBLE);
        pin.invalidate();
        if(isDrifting()){
            long delay=motion.intervalMs-Math.floorMod(now-motion.start,(long)motion.intervalMs);
            canvas.postDelayed(advance,Math.max(1,now+delay-SystemClock.elapsedRealtime()));
        }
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
        converter=new CoordinateConverter(getApplicationContext()).from(CoordinateConverter.CoordType.GPS);
        map.getUiSettings().setMyLocationButtonEnabled(false);
        map.getUiSettings().setRotateGesturesEnabled(false);
        map.getUiSettings().setTiltGesturesEnabled(false);
        MapView owner=view;
        // A POI label should select the tapped position too, without a native POI overlay.
        map.setTouchPoiEnable(false);
        map.setOnMapClickListener(tap->selectPoint(owner,tap));
        map.setOnMapLongClickListener(tap->selectPoint(owner,tap));
        // Keep the marker in the Android view tree. The native overlay layer
        // can crash the render thread before the first frame on Android 17.
        pin=new View(this){
            private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint line=new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path route=new Path();
            private final DashPathEffect dashes=new DashPathEffect(new float[]{dp(4),dp(3)},0);
            @Override protected void onDraw(Canvas c){
                if(!loaded || view!=owner || display==null)return;
                try{
                    Projection projection=map.getProjection();
                    Point anchor=projection.toScreenLocation(display);
                    if(isMoving() && anchor!=null){
                        drawRange(c,anchor);
                        drawTrail(c,projection);
                        // Leave the trail visible at small radii, even at the SDK's zoom limit.
                        int size=Math.min(dp(8),Math.max(dp(4),Math.round(radiusPixels/7)));
                        dot(c,anchor,RED,size);
                        Point marker=output==null?null:projection.toScreenLocation(output);
                        if(marker!=null){
                            dot(c,marker,BLUE,size/2);
                            drawnTick=fix.tick;
                        }
                    }else drawPoint(c,anchor,GREEN,preview==null?"模拟位置":null);
                    if(preview!=null)drawPoint(c,projection.toScreenLocation(preview),ORANGE,"待应用");
                }catch(RuntimeException | LinkageError unavailable){
                    // A projection may be unavailable while the SDK switches render surfaces.
                }
            }
            private void drawRange(Canvas c,Point anchor){
                radiusPixels=0;
                float scale=map.getScalePerPixel();
                if(!(scale>0))return;
                float r=(float)(motion.radius/scale);
                if(!Float.isFinite(r))return;
                radiusPixels=r;
                paint.setColor(0x211260cc);
                c.drawCircle(anchor.x,anchor.y,r,paint);
                line.setStyle(Paint.Style.STROKE);
                line.setColor(0xac1260cc);
                line.setStrokeWidth(dp(1));
                line.setPathEffect(null);
                c.drawCircle(anchor.x,anchor.y,r,line);
            }
            private void drawTrail(Canvas c,Projection projection){
                if(trail.size()<2)return;
                route.rewind();
                boolean first=true;
                for(LatLng value:trail){
                    Point p=projection.toScreenLocation(value);
                    if(p==null){first=true;continue;}
                    if(first)route.moveTo(p.x,p.y);
                    else route.lineTo(p.x,p.y);
                    first=false;
                }
                line.setStyle(Paint.Style.STROKE);
                line.setColor(BLUE);
                line.setStrokeWidth(dp(2));
                line.setPathEffect(dashes);
                c.drawPath(route,line);
            }
            private void dot(Canvas c,Point p,int color,int radius){
                if(p==null)return;
                paint.setColor(0xffffffff);
                c.drawCircle(p.x,p.y,radius+Math.max(1,Math.min(dp(2),radius/3)),paint);
                paint.setColor(color);
                c.drawCircle(p.x,p.y,radius,paint);
            }
            private void drawPoint(Canvas c,Point p,int color,String label){
                if(p==null || p.x<0 || p.y<0 || p.x>getWidth() || p.y>getHeight())return;
                paint.setColor((color & 0xffffff) | 0x35000000);
                c.drawCircle(p.x,p.y,dp(22),paint);
                dot(c,p,color,dp(8));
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
            updateOutput();
        });
        canvas.postDelayed(timeout,12000);
        view.onResume();
    }

    private void focusPoint(){
        if(map==null || display==null)return;
        try {
            LatLng p=preview==null?display:preview;
            if(!isMoving())map.moveCamera(CameraUpdateFactory.newLatLngZoom(p,16f));
            else if(motion.radius<2)map.moveCamera(CameraUpdateFactory.newLatLngZoom(p,map.getMaxZoomLevel()));
            else{
                // Supply dimensions explicitly: the first focus can precede MapView layout.
                int width=canvas.getWidth()>0?canvas.getWidth():getResources().getDisplayMetrics().widthPixels;
                int height=canvas.getHeight()>0?canvas.getHeight():width;
                double dy=Math.toDegrees(motion.radius/MotionModel.EARTH_METERS);
                double dx=dy/Math.max(0.01,Math.cos(Math.toRadians(p.latitude)));
                LatLngBounds range=new LatLngBounds(new LatLng(p.latitude-dy,p.longitude-dx),
                        new LatLng(p.latitude+dy,p.longitude+dx));
                map.moveCamera(CameraUpdateFactory.newLatLngBounds(range,width,height,Math.min(width,height)/6));
            }
            pin.invalidate();
        } catch(RuntimeException | LinkageError failed){info.setText("暂时无法定位到标记");}
    }

    private void dropMap(){
        canvas.removeCallbacks(timeout);
        resetOutput();
        clearSelection();
        actions.setVisibility(View.GONE);
        center.setEnabled(false);
        MapView old=view;
        if(pin!=null)canvas.removeView(pin);
        view=null;map=null;converter=null;pin=null;display=null;loaded=false;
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
    @Override public void dump(String prefix,FileDescriptor fd,PrintWriter writer,String[] args){
        super.dump(prefix,fd,writer,args);
        if(motion!=null)writer.println(prefix+"SIGNAL_MAP mode="+motion.mode+" loaded="+loaded
                +" radius="+motion.radius+" samples="+trail.size()+" tick="+(fix==null?-1:fix.tick)
                +" offset="+(fix==null?0:fix.meters)+" preview="+(selected!=null)
                +" drawnTick="+drawnTick+" radiusPx="+radiusPixels);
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
