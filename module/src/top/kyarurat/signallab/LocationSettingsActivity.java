package top.kyarurat.signallab;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native credential entry. Only previously used services need a consent withdrawal. */
public final class LocationSettingsActivity extends Activity {
    private static final String PRIVACY="https://lbs.amap.com/pages/privacy/";
    private static final String GUIDE="https://lbs.amap.com/api/android-location-sdk/guide/create-project/get-key/";
    private static final int GREEN=0xff006e61, INK=0xff163a38, MUTED=0xff506966, RED=0xffa44534;
    private static final ExecutorService STORAGE=Executors.newSingleThreadExecutor();
    private TextView status;
    private EditText key;
    private CheckBox consent;
    private Switch use, map;
    private Button save, clear;
    private boolean hasKey, busy;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Window window=getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setDecorFitsSystemWindows(false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        ScrollView scroll=new ScrollView(this);
        scroll.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        scroll.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        scroll.setBackgroundColor(0xfff4f7f7);
        scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((view,insets)->{
            Insets safe=insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16),dp(10),dp(16),dp(24));
        page.setFocusableInTouchMode(true);
        scroll.addView(page);

        LinearLayout bar=new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(bar);
        button(bar,"返回",GREEN,v->finish());
        TextView title=text(bar,"定位设置",21,INK,true);
        title.setAccessibilityHeading(true);
        status=text(page,"正在读取本机设置…",14,GREEN,true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        text(page,"仅用于本机测试。高德定位和地图共用同一个 Key，可分别开启。",14,MUTED,false);

        LinearLayout credentials=card(page);
        TextView label=text(credentials,"高德 Android 平台 Key",16,INK,true);
        key=new EditText(this);
        key.setId(View.generateViewId());
        label.setLabelFor(key.getId());
        key.setSaveEnabled(false);
        key.setSaveFromParentEnabled(false);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        key.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        key.setSingleLine(true);
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        key.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        key.setTextSize(15);
        key.setMinHeight(dp(48));
        credentials.addView(key,new LinearLayout.LayoutParams(-1,-2));
        text(credentials,"只填 Key，无需 Secret。Key 加密保存在本机，保存后不再显示。申请资料见下方，配额以高德控制台为准。",13,MUTED,false);

        LinearLayout privacy=card(page);
        text(privacy,"数据与授权",16,INK,true);
        text(privacy,"定位开启后，仅在前台采集环境快照时向高德申请一次定位，可能刷新附近 WLAN 热点。查看地图和选点会联网加载对应区域的地图，无需获取手机当前位置。点「应用此点」才会更新模拟经纬度。",14,INK,false);
        text(privacy,"北京高德图强科技有限公司提供高德开放平台定位 SDK 和地图 SDK。为提供所选服务，SDK 可能在本机采集并向高德发送经纬度、卫星和传感器信息、IP、网络类型、WLAN 列表与网关、基站和信号强度、设备标识（OAID）、应用、设备和系统信息。",14,MUTED,false);
        button(privacy,"查看高德开放平台隐私权政策 ↗",GREEN,v->open(PRIVACY));
        consent=new CheckBox(this);
        consent.setText("我已阅读并同意该政策，允许高德按上述用途处理数据");
        consent.setTextColor(INK);
        consent.setMinHeight(dp(48));
        consent.setSaveEnabled(false);
        consent.setFilterTouchesWhenObscured(true);
        privacy.addView(consent,new LinearLayout.LayoutParams(-1,-2));
        use=option(privacy,"采集快照时使用高德定位");
        map=option(privacy,"地图查看与选点");
        consent.setOnCheckedChangeListener((v,checked)->{
            if(!checked){use.setChecked(false);map.setChecked(false);}
            use.setEnabled(!busy && checked);
            map.setEnabled(!busy && checked);
        });
        text(privacy,"勾选同意后可开启。点「保存设置」生效。两项都关闭并保存即可撤回授权，保留本机 Key。",13,MUTED,false);
        save=button(privacy,"保存设置",Color.WHITE,v->saveChanges());
        save.setBackgroundTintList(ColorStateList.valueOf(GREEN));
        save.setFilterTouchesWhenObscured(true);
        clear=button(privacy,"清除 Key",RED,v->confirmClear());

        LinearLayout app=card(page);
        text(app,"申请 Key 时填写",16,INK,true);
        text(app,"选择 Android 平台，使用当前安装的信号台包名和签名证书指纹。换用其他签名后，请重新核对。",13,MUTED,false);
        copyRow(app,"包名",getPackageName());
        copyRow(app,"证书 SHA1",fingerprint());
        button(app,"打开高德 Key 申请指南 ↗",GREEN,v->open(GUIDE));

        setContentView(scroll);
        page.requestFocus();
        WindowInsetsController controller=window.getInsetsController();
        if(controller!=null){
            int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light,light);
        }
        scroll.requestApplyInsets();
        update(null,false,false,false);
    }

    private Switch option(LinearLayout parent,String title) {
        Switch control=new Switch(this);
        control.setText(title);
        control.setTextColor(INK);
        control.setMinHeight(dp(48));
        control.setSwitchPadding(dp(10));
        control.setSaveEnabled(false);
        control.setFilterTouchesWhenObscured(true);
        parent.addView(control,new LinearLayout.LayoutParams(-1,-2));
        return control;
    }

    private void saveChanges() {
        boolean enable=use.isChecked(), mapEnable=map.isChecked();
        if((enable || mapEnable) && !consent.isChecked()){note("请先阅读并同意隐私权政策");return;}
        String value=key.getText().toString().trim();
        if(!value.isEmpty() && !value.matches("[0-9A-Za-z]{32}")){
            key.setError("请填写 32 位字母或数字组成的 Android 平台 Key");
            key.requestFocus();
            return;
        }
        if(value.isEmpty() && !hasKey){
            key.setError("请填写 Android 平台 Key");
            key.requestFocus();
            return;
        }
        update(value,enable,mapEnable,false);
    }

    private void confirmClear() {
        AlertDialog dialog=new AlertDialog.Builder(this)
            .setTitle("清除本机 Key？")
            .setMessage("同时关闭高德定位和地图并撤回授权。高德控制台里的 Key 和已保存的快照不受影响。")
            .setNegativeButton("取消",null)
            .setPositiveButton("清除",(d,which)->update(null,false,false,true)).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    // Null without a clear request reads only the persisted flags. The SDK key is never read into a view.
    private void update(String value,boolean enable,boolean mapEnable,boolean remove) {
        if(busy)return;
        setBusy(true);
        STORAGE.execute(()->{
            String message=null;
            try {
                if(remove) {
                    AmapSettings.clear(this);
                    message="已清除本机 Key 并关闭高德服务";
                } else if(value!=null) {
                    AmapSettings.save(this,value,enable,mapEnable);
                    message="已保存定位和地图设置";
                }
            } catch(IllegalArgumentException invalid) {
                message="请填写 32 位字母或数字组成的 Android 平台 Key";
            } catch(Exception unavailable) {
                message=remove?"清除失败，请重试":"未能保存定位设置，请重试";
            }
            boolean stored=AmapSettings.hasKey(this);
            boolean enabled=stored && AmapSettings.enabled(this);
            boolean mapEnabled=stored && AmapSettings.mapEnabled(this);
            if(remove || value!=null)AmapConsent.withdrawUnused(getApplicationContext(),enabled,mapEnabled);
            String result=message;
            runOnUiThread(()->{
                if(isFinishing() || isDestroyed())return;
                key.getText().clear();
                hasKey=stored;
                key.setHint(stored?"填新 Key 可更换，留空保留":"填写 32 位 Key");
                consent.setChecked(enabled || mapEnabled);
                use.setChecked(enabled);
                map.setChecked(mapEnabled);
                status.setText("定位"+(enabled?"已开启":"已关闭")+"  ·  地图"+(mapEnabled?"已开启":"已关闭")
                        + (stored?"  ·  已保存 Key":"  ·  未设置 Key"));
                setBusy(false);
                if(result!=null)note(result);
            });
        });
    }

    private void setBusy(boolean loading) {
        busy=loading;
        key.setEnabled(!busy);
        consent.setEnabled(!busy);
        use.setEnabled(!busy && consent.isChecked());
        map.setEnabled(!busy && consent.isChecked());
        clear.setEnabled(!busy);
        save.setEnabled(!busy);
    }

    private String fingerprint() {
        try {
            Signature[] signers=getPackageManager().getPackageInfo(getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES).signingInfo.getApkContentsSigners();
            byte[] digest=MessageDigest.getInstance("SHA-1").digest(signers[0].toByteArray());
            StringBuilder out=new StringBuilder();
            for(byte b:digest){
                if(out.length()>0)out.append(':');
                out.append(String.format(Locale.ROOT,"%02X",b & 255));
            }
            return out.toString();
        } catch(Exception unavailable){return null;}
    }

    private void copyRow(LinearLayout p,String caption,String value) {
        TextView field=text(p,value==null?"无法读取签名证书":value,14,INK,false);
        field.setTypeface(Typeface.MONOSPACE);
        if(value==null)return;
        button(p,"复制"+caption,GREEN,v->{
            ClipboardManager manager=getSystemService(ClipboardManager.class);
            if(manager!=null) {
                manager.setPrimaryClip(ClipData.newPlainText(caption,value));
                note("已复制"+caption);
            }
        });
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch(RuntimeException unavailable){note("请安装浏览器后重试");}
    }

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private void note(String message){Toast.makeText(this,message,Toast.LENGTH_LONG).show();}
    private LinearLayout card(LinearLayout parent) {
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16),dp(12),dp(16),dp(14));
        GradientDrawable background=new GradientDrawable();
        background.setCornerRadius(dp(16));
        background.setColor(Color.WHITE);
        box.setBackground(background);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.topMargin=dp(12);
        parent.addView(box,params);
        return box;
    }

    private TextView text(LinearLayout p,String message,int size,int color,boolean bold) {
        TextView view=new TextView(this);
        view.setText(message);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2),1f);
        view.setPadding(0,dp(5),0,dp(5));
        if(bold)view.setTypeface(Typeface.DEFAULT_BOLD);
        p.addView(view,new LinearLayout.LayoutParams(-1,-2));
        return view;
    }

    private Button button(LinearLayout p,String title,int color,View.OnClickListener listener) {
        Button button=new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextColor(color);
        button.setMinHeight(dp(48));
        if(color!=Color.WHITE)button.setBackgroundTintList(ColorStateList.valueOf(0xffe9f4f2));
        button.setOnClickListener(listener);
        p.addView(button,new LinearLayout.LayoutParams(p.getOrientation()==LinearLayout.HORIZONTAL?-2:-1,-2));
        return button;
    }

    @Override protected void onDestroy() {
        if(key!=null)key.getText().clear();
        super.onDestroy();
    }
}
