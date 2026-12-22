package top.kyarurat.signallab;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.*;
import java.util.Arrays;

public final class ModernEntry extends XposedModule {
    @Override public void onPackageReady(PackageReadyParam p){
        if(!p.isFirstPackage() || p.getApplicationInfo()==null)return;
        XposedBridge.module=this;
        Hooks.install(p.getPackageName());
    }
}

// Local before/after contract for the shared readers. No legacy API classes are loaded.
abstract class XC_MethodHook {
    static final class MethodHookParam {
        final Object thisObject;
        final Object[] args;
        private Object value;
        private Throwable error;
        MethodHookParam(XposedInterface.Chain chain){
            thisObject=chain.getThisObject();
            args=chain.getArgs().toArray();
        }
        boolean hasThrowable(){return error!=null;}
        Object getResult(){return value;}
        void setResult(Object result){value=result;error=null;}
    }
    interface Unhook {void unhook();}
    protected void beforeHookedMethod(MethodHookParam p){}
    protected void afterHookedMethod(MethodHookParam p){}
    final Object invoke(XposedInterface.Chain chain)throws Throwable{
        MethodHookParam p=new MethodHookParam(chain);
        try{beforeHookedMethod(p);}
        catch(Throwable ignored){return chain.proceed();}
        try{p.value=chain.proceed(p.args);}
        catch(Throwable failed){p.error=failed;}
        try{afterHookedMethod(p);}catch(Throwable ignored){}
        if(p.error!=null)throw p.error;
        return p.value;
    }
}

final class XposedBridge {
    static volatile ModernEntry module;
    static void log(String message){module.log(Log.WARN,"SignalLab",message);}
    static XC_MethodHook.Unhook add(Method m,XC_MethodHook callback){
        XposedInterface.HookHandle handle=module.hook(m).intercept(callback::invoke);
        return handle::unhook;
    }
    static void hookAllMethods(Class<?> cls,String name,XC_MethodHook callback){
        for(Method m:cls.getDeclaredMethods()){
            if(!name.equals(m.getName()) || Modifier.isAbstract(m.getModifiers()) || m.isBridge())continue;
            try{add(m,callback);}catch(RuntimeException unavailable){log("Unsupported method "+name);}
        }
    }
    static Object invokeOriginalMethod(Method m,Object owner,Object[] args)throws Throwable{
        return module.getInvoker(m).setType(XposedInterface.Invoker.Type.ORIGIN).invoke(owner,args);
    }
}

final class XposedHelpers {
    static XC_MethodHook.Unhook findAndHookMethod(Class<?> cls,String name,Object... signature){
        int n=signature.length-1;
        Class<?>[] types=Arrays.copyOf(signature,n,Class[].class);
        try{return XposedBridge.add(cls.getDeclaredMethod(name,types),(XC_MethodHook)signature[n]);}
        catch(ReflectiveOperationException unavailable){throw new IllegalArgumentException(name,unavailable);}
    }
    static void setObjectField(Object owner,String name,Object value){
        try {
            Field field=owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(owner,value);
        }catch(ReflectiveOperationException unavailable){throw new IllegalArgumentException(name,unavailable);}
    }
}
