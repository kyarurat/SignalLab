package top.kyarurat.signallab;

import android.app.AndroidAppHelper;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.reflect.Method;

public final class LegacyEntry implements IXposedHookLoadPackage {
    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p){
        if(!p.isFirstApplication || p.appInfo==null)return;
        Hooks.install(p.packageName);
        Hooks.attached(p.packageName,AndroidAppHelper.currentApplication());
    }
}

abstract class XC_MethodHook extends de.robv.android.xposed.XC_MethodHook {}
final class XposedBridge {
    static boolean frameworkError(Error failure){return false;}
    static void log(String message){de.robv.android.xposed.XposedBridge.log(message);}
    static void hookAllMethods(Class<?> cls,String name,XC_MethodHook callback){
        de.robv.android.xposed.XposedBridge.hookAllMethods(cls,name,callback);
    }
    static Object invokeOriginalMethod(Method m,Object owner,Object[] args)throws Throwable{
        return de.robv.android.xposed.XposedBridge.invokeOriginalMethod(m,owner,args);
    }
}
final class XposedHelpers {
    static XC_MethodHook.Unhook findAndHookMethod(Class<?> cls,String name,Object... signature){
        return de.robv.android.xposed.XposedHelpers.findAndHookMethod(cls,name,signature);
    }
    static void setObjectField(Object owner,String name,Object value){
        de.robv.android.xposed.XposedHelpers.setObjectField(owner,name,value);
    }
}
