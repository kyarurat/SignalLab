package top.kyarurat.signallab;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.*;
import io.github.libxposed.api.error.XposedFrameworkError;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.*;
import top.kyarurat.signallab.XC_MethodHook.MethodHookParam;

// Keep the real entry point and API 102 wrapper, without installing any Android readers.
final class Hooks {
    static Function<String,android.content.SharedPreferences> startup;
    static void install(String pkg){}
}

final class ModernBridgeCheck {
    private static <T> T proxy(Class<T> type,InvocationHandler handler){
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));
    }
    private static Object invoke(Consumer<MethodHookParam> before,Function<Object,Object> original,
                                 Consumer<MethodHookParam> after)throws Throwable{
        Chain chain=proxy(Chain.class,(self,method,args)->switch(method.getName()){
            case "getThisObject" -> null;
            case "getArgs" -> List.of("original");
            case "proceed" -> original.apply(args==null ? "original" : ((Object[])args[0])[0]);
            default -> throw new AssertionError(method);
        });
        return new XC_MethodHook(){
            protected void beforeHookedMethod(MethodHookParam p){before.accept(p);}
            protected void afterHookedMethod(MethodHookParam p){after.accept(p);}
        }.invoke(chain);
    }
    private interface Action {void run()throws Throwable;}
    private static void expect(Throwable error,Action action)throws Throwable{
        try{action.run();}
        catch(Throwable actual){if(actual==error)return; throw actual;}
        throw new AssertionError("Swallowed "+error);
    }
    private static void callbacks()throws Throwable{
        for(Object early:new Object[]{null,"before"}){
            int[] calls={0};
            Object result=invoke(p->p.setResult(early),arg->{calls[0]++;return arg;},
                p->{if(!p.hasThrowable() && p.getResult()==early)p.setResult("after");});
            if(calls[0]!=0 || !"after".equals(result))throw new AssertionError("Early result "+early);
        }
        Object normal=invoke(p->p.args[0]="edited",arg->arg,p->p.setResult(p.getResult()+"!"));
        if(!"edited!".equals(normal))throw new AssertionError("Argument or result lost");
        RuntimeException failure=new IllegalStateException();
        Object recovered=invoke(p->{},arg->{throw failure;},p->{if(p.hasThrowable())p.setResult("recovered");});
        if(!"recovered".equals(recovered))throw new AssertionError("Recovery failed");
        expect(failure,()->invoke(p->{},arg->{throw failure;},p->{}));
    }

    static class Target {void read(){} void read(int arg){}}
    private static void register(Throwable first,Throwable logging){
        Set<Method> seen=new HashSet<>();
        int[] logs={0};
        XposedBridge.module=new ModernEntry();
        XposedBridge.module.attachFramework(proxy(XposedInterface.class,(self,method,args)->{
            if(method.getName().equals("log")){logs[0]++;throw logging;}
            if(!method.getName().equals("hook"))throw new AssertionError(method);
            // Fail whichever overload is visited first, independent of JVM reflection order.
            return proxy(HookBuilder.class,(builder,op,params)->{
                if(!op.getName().equals("intercept"))throw new AssertionError(op);
                seen.add((Method)args[0]);
                if(seen.size()==1)throw first;
                return proxy(HookHandle.class,(handle,m,a)->null);
            });
        }),()->{});
        XposedBridge.hookAllMethods(Target.class,"read",new XC_MethodHook(){});
        if(seen.size()!=2 || logs[0]!=1)throw new AssertionError("Overload skipped or failure not logged");
    }
    public static void main(String[] args)throws Throwable{
        callbacks();
        Throwable[] recoverable={new XposedFrameworkError("unsupported"),new NoSuchMethodError(),new IllegalArgumentException()};
        for(Throwable first:recoverable)for(Throwable log:recoverable)register(first,log);
        for(Error fatal:new Error[]{new InternalError(),new ThreadDeath()}){
            expect(fatal,()->invoke(p->{throw fatal;},arg->arg,p->{}));
            expect(fatal,()->invoke(p->{},arg->{throw fatal;},p->p.setResult(null)));
            expect(fatal,()->invoke(p->{},arg->arg,p->{throw fatal;}));
            expect(fatal,()->register(fatal,recoverable[0]));
            expect(fatal,()->register(recoverable[0],fatal));
        }
        System.out.println("PASS modern bridge callbacks, overload isolation and fatal error propagation");
    }
}
