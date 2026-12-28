package top.kyarurat.signallab;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Module app only. A disconnected service is distinct from a valid empty scope. */
final class ScopeSource {
    static final boolean SUPPORTED=true;
    private static final AtomicReference<XposedService> current=new AtomicReference<>();
    private static final AtomicBoolean started=new AtomicBoolean();
    private static volatile Runnable changed;
    private ScopeSource() {}

    static android.content.SharedPreferences preferences(String group){
        XposedService service=current.get();
        if(service==null)throw new IllegalStateException("service disconnected");
        if((service.getFrameworkProperties()&XposedService.PROP_CAP_REMOTE)==0)return null;
        return service.getRemotePreferences(group);
    }

    static void delete(String group){
        XposedService service=current.get();
        if(service==null)throw new IllegalStateException("service disconnected");
        service.deleteRemotePreferences(group);
    }

    static void start(Runnable onChange){
        changed=onChange;
        // libxposed allows only one listener registration per process.
        if(!started.compareAndSet(false,true)){
            if(current.get()!=null)onChange.run();
            return;
        }
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener(){
            @Override public void onServiceBind(XposedService service){
                current.set(service);
                changed.run();
            }
            @Override public void onServiceDied(XposedService service){
                // A late death notification must not clear a replacement service.
                if(current.compareAndSet(service,null))changed.run();
            }
        });
    }

    // Called on a worker thread. Never return the last successful scope after an IPC failure.
    static List<String> read(){
        XposedService service=current.get();
        if(service==null)return null;
        try{
            List<String> packages=service.getScope();
            if(packages==null)return null;
            List<String> snapshot=new ArrayList<>(packages);
            return current.get()==service ? Collections.unmodifiableList(snapshot) : null;
        }catch(RuntimeException unavailable){
            return null;
        }
    }
}
