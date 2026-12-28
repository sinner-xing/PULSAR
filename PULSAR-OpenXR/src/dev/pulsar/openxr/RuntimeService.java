package dev.pulsar.openxr;

import android.app.Service;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.util.Log;
import java.util.ArrayList;
import static dev.pulsar.link.Control.*;

/**
 * The loader can see the advertised Runtime even when the client cannot query
 * the tracking APK. Return the actual Binder, never proxy the caller's requests.
 */
public final class RuntimeService extends Service implements ServiceConnection {
    private boolean bound;
    private int uid;
    private Messenger endpoint;
    private String error;

    private final ArrayList<Messenger> pending=new ArrayList<>();
    private final Messenger lookup=new Messenger(new Handler(Looper.getMainLooper(),m->{
        if(m.what!=LOOKUP || m.replyTo==null)return true;
        if(endpoint!=null || error!=null)reply(m.replyTo);
        else {
            pending.add(m.replyTo);
            if(!bound){
                Intent intent=new Intent().setClassName(SERVICE,SERVICE+".ControlService");
                bound=bindService(intent,this,BIND_AUTO_CREATE);
                if(!bound)complete(null,"无法绑定追踪服务");
            }
        }
        return true;
    }));
    @Override public IBinder onBind(Intent intent){return lookup.getBinder();}
    @Override public void onServiceConnected(ComponentName name,IBinder service){
        try{
            uid=verifiedUid(getPackageManager(),SERVICE);
            complete(new Messenger(service),null);
        }catch(PackageManager.NameNotFoundException|SecurityException e){
            complete(null,e.toString());
        }
    }
    @Override public void onServiceDisconnected(ComponentName name){
        complete(null,"追踪服务断开");
    }
    private void complete(Messenger service,String failure){
        endpoint=service;
        error=failure;
        for(Messenger target:pending)reply(target);
        pending.clear();
    }
    private void reply(Messenger target){
        Message result=Message.obtain(null,LOOKUP,uid,0);
        result.replyTo=endpoint;
        if(error!=null)result.getData().putString("detail",error);
        try{target.send(result);}
        catch(RemoteException e){Log.w("PulsarOpenXR","查询方断开",e);}
    }
    @Override public void onDestroy(){
        if(bound)unbindService(this);
        super.onDestroy();
    }
}
