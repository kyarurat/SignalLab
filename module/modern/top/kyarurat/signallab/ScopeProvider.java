package top.kyarurat.signallab;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import io.github.libxposed.service.IXposedService;
import io.github.libxposed.service.XposedProvider;

/** Only this wrapper is registered. The upstream final provider does not verify the sender. */
public final class ScopeProvider extends ContentProvider {
    private final XposedProvider delegate=new XposedProvider();

    @Override public void attachInfo(Context context,ProviderInfo info){
        super.attachInfo(context,info);
        delegate.attachInfo(context,info);
    }
    @Override public boolean onCreate(){return true;}

    @Override public Bundle call(String method,String arg,Bundle extras){
        int uid=Binder.getCallingUid();
        if(uid!=0 && uid!=Process.SYSTEM_UID)return null;
        if(!IXposedService.SEND_BINDER.equals(method) || extras==null)return null;
        long token=Binder.clearCallingIdentity();
        try{
            return delegate.call(method,arg,extras);
        }finally{
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override public Cursor query(Uri uri,String[] p,String s,String[] a,String order){return null;}
    @Override public String getType(Uri uri){return null;}
    @Override public Uri insert(Uri uri,ContentValues values){return null;}
    @Override public int delete(Uri uri,String s,String[] a){return 0;}
    @Override public int update(Uri uri,ContentValues values,String s,String[] a){return 0;}
}
