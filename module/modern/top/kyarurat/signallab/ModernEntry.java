package top.kyarurat.signallab;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.XposedFrameworkError;
import java.lang.reflect.*;
import java.util.Arrays;

public final class ModernEntry extends XposedModule {
    @Override public void onPackageReady(PackageReadyParam p){
        if(!p.isFirstPackage() || p.getApplicationInfo()==null)return;
        XposedBridge.module=this;
        Hooks.startup=this::preferences;
        Hooks.install(p.getPackageName());
    }
    private android.content.SharedPreferences preferences(String group){
        try{
            if((getFrameworkProperties()&PROP_CAP_REMOTE)==0)return null;
            return getRemotePreferences(group);
        }catch(XposedFrameworkError unavailable){return null;}
    }
}

// Local before/after contract for the shared readers. No legacy API classes are loaded.
abstract class XC_MethodHook {
    static final class MethodHookParam {
        final Object thisObject;
        final Object[] args;
        private Object value;
        private Throwable error;
        private boolean returnEarly;
        MethodHookParam(XposedInterface.Chain chain){
            thisObject=chain.getThisObject();
            args=chain.getArgs().toArray();
        }
        boolean hasThrowable(){return error!=null;}
        Object getResult(){return value;}
        void setResult(Object result){value=result;error=null;returnEarly=true;}
    }
    interface Unhook {void unhook();}
    protected void beforeHookedMethod(MethodHookParam p){}
    protected void afterHookedMethod(MethodHookParam p){}
    final Object invoke(XposedInterface.Chain chain)throws Throwable{
        MethodHookParam p=new MethodHookParam(chain);
        try{beforeHookedMethod(p);}
        catch(RuntimeException | LinkageError | XposedFrameworkError ignored){return chain.proceed();}
        if(!p.returnEarly){
            try{p.value=chain.proceed(p.args);}
            catch(Throwable failed){p.error=failed;}
        }
        if(p.error instanceof VirtualMachineError || p.error instanceof ThreadDeath)throw p.error;
        try{afterHookedMethod(p);}catch(RuntimeException | LinkageError | XposedFrameworkError ignored){}
        if(p.error!=null)throw p.error;
        return p.value;
    }
}

final class XposedBridge {
    static volatile ModernEntry module;
    static boolean frameworkError(Error failure){return failure instanceof XposedFrameworkError;}
    static void log(String message){
        try{module.log(Log.WARN,"SignalLab",message);}
        catch(RuntimeException | LinkageError | XposedFrameworkError ignored){}
    }
    static XC_MethodHook.Unhook add(Method m,XC_MethodHook callback){
        XposedInterface.HookHandle handle=module.hook(m).intercept(callback::invoke);
        return handle::unhook;
    }
    static void hookAllMethods(Class<?> cls,String name,XC_MethodHook callback){
        for(Method m:cls.getDeclaredMethods()){
            if(!name.equals(m.getName()) || Modifier.isAbstract(m.getModifiers()) || m.isBridge())continue;
            try{add(m,callback);}
            catch(RuntimeException | LinkageError | XposedFrameworkError unavailable){log("Unsupported method "+name);}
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
