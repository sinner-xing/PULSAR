package dev.pulsar.link;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;

/** Low-rate control only. Each connection uses a new reply binder as its session token. */
public final class Control implements ServiceConnection {
    public static final int HEAD=0, CONTROLLER=1, HAND=2;
    public static final int WATCH=1, REQUEST=2, RELEASED=3, READY=4, FAILED=5, CANCEL=6, STATUS=7;
    public static final int AVAILABLE=11, YIELD=12, PREPARE=13, ACTIVE=14, ERROR=15,
        STOPPED=16, OCCUPIED=17, OFF=18, PENDING=19;
    public static final int TIMEOUT_MS=5000;
    public static final String HOME="dev.pulsar.home", SERVICE="dev.pulsar.vr";
    public static final String OPENXR="org.khronos.openxr.permission.OPENXR";
    public static final String RUNTIME="dev.pulsar.openxr";
    public static final int LOOKUP=8;
    public static int verifiedUid(PackageManager pm,String pkg)throws PackageManager.NameNotFoundException{
        int uid=pm.getPackageUid(pkg,0);
        String cert=SERVICE.equals(pkg)?"ed13c3c7c35523a02a84b45f6e53b6b31923cc26def8e24a3c3aa5f835caac24":
            "69a7bdc208e85a7c577720a945ac3168c1ca6c52d5d21401d72dc90b1af5ddde";
        if(!signed(pm,pkg,uid,cert))throw new SecurityException(pkg+" 签名不符");
        return uid;
    }
    public static boolean signed(PackageManager pm,String pkg,int uid,String hash){
        try{
            if(pm.getPackageUid(pkg,0)!=uid)return false;
            byte[] digest=new byte[32];
            for(int i=0;i<32;i++)digest[i]=(byte)Integer.parseInt(hash.substring(2*i,2*i+2),16);
            return pm.hasSigningCertificate(pkg,digest,PackageManager.CERT_INPUT_SHA256);
        }catch(PackageManager.NameNotFoundException e){return false;}
    }
    public interface Listener {
        void event(int what,int id,int value,String detail);
    }
    private final Context context;
    private final Listener listener;
    private final Messenger token;
    private final int initial,mode;
    private volatile Messenger remote;
    // ACTIVE transfers the receiver end only to the matching session callback.
    private ParcelFileDescriptor poseChannel;
    public ParcelFileDescriptor takePoseChannel(){
        ParcelFileDescriptor channel=poseChannel;
        poseChannel=null;
        return channel;
    }
    private int serverUid=-1,runtimeUid=-1;
    private volatile boolean bound;
    private final IBinder.DeathRecipient death=this::serverDied;
    private void serverDied(){new Handler(Looper.getMainLooper()).post(()->{
        if(bound && remote!=null){
            remote=null;
            if(initial!=WATCH)close();
            listener.event(STOPPED,0,0,"追踪服务断开");
        }
    });}

    public Control(Context c,Looper loop,Listener callback,int first,int desired){
        context=c;
        listener=callback;
        initial=first;
        mode=desired;
        token=new Messenger(new Handler(loop,m->{
            if(m.what==ACTIVE && m.obj instanceof ParcelFileDescriptor){
                poseChannel=(ParcelFileDescriptor)m.obj;
                try{
                    if(bound && remote!=null && m.sendingUid==serverUid)
                        listener.event(ACTIVE,m.arg1,m.arg2,m.getData().getString("detail"));
                }finally{
                    // A stale grant may already be queued when the client detaches.
                    if(poseChannel!=null){
                        try{poseChannel.close();}catch(java.io.IOException e){android.util.Log.e("Pulsar","关闭过期姿态通道失败",e);}
                        poseChannel=null;
                    }
                }
                return true;
            }
            if(!bound)return true;
            if(m.what==LOOKUP && m.sendingUid==runtimeUid && runtimeUid>=0){
                if(m.replyTo==null){
                    remote=null;
                    listener.event(STOPPED,0,0,m.getData().getString("detail"));
                }else if(remote==null){
                    serverUid=m.arg1;
                    try{
                        m.replyTo.getBinder().linkToDeath(death,0);
                        remote=m.replyTo;
                        send(initial,0,mode);
                    }catch(RemoteException e){listener.event(STOPPED,0,0,e.toString());}
                }
                return true;
            }
            if(remote!=null && m.sendingUid==serverUid)listener.event(m.what,m.arg1,m.arg2,m.getData().getString("detail"));
            return true;
        }));
    }
    public boolean isConnected(){return remote!=null;}
    public void bind(){bind(SERVICE);}
    public void bind(String runtimePackage){
        // Only the separate development APK needs a lookup to cross package visibility.
        if(!SERVICE.equals(runtimePackage) && !RUNTIME.equals(runtimePackage))
            throw new IllegalArgumentException("未知 Runtime 包 "+runtimePackage);
        if(bound && remote!=null)return;
        if(bound){
            context.unbindService(this);
            bound=false;
        }
        Intent intent=SERVICE.equals(runtimePackage)?new Intent().setClassName(SERVICE,SERVICE+".ControlService"):
                new Intent().setClassName(RUNTIME,RUNTIME+".RuntimeService");
        int flags=initial==WATCH?(Context.BIND_AUTO_CREATE|Context.BIND_IMPORTANT):Context.BIND_AUTO_CREATE;
        bound=context.bindService(intent,this,flags);
        if(!bound)listener.event(ERROR,0,0,"无法绑定 PULSAR 控制服务");
    }
    public void onServiceConnected(ComponentName name,IBinder service){
        if(!bound)return;
        PackageManager pm=context.getPackageManager();
        try{
            if(SERVICE.equals(name.getPackageName())){
                serverUid=verifiedUid(pm,SERVICE);
                remote=new Messenger(service);
                send(initial,0,mode);
            }else{
                runtimeUid=verifiedUid(pm,RUNTIME);
                Message query=Message.obtain(null,LOOKUP);
                query.replyTo=token;
                new Messenger(service).send(query);
            }
        }catch(PackageManager.NameNotFoundException|SecurityException|RemoteException e){
            listener.event(ERROR,0,0,e.toString());
        }
    }
    public void onServiceDisconnected(ComponentName name){
        if(initial!=WATCH)close();
        remote=null;
        listener.event(STOPPED,0,0,"PULSAR 控制服务断开");
    }
    public void send(int what,int id,int value){
        Messenger service=remote;
        if(service==null){listener.event(ERROR,id,0,"PULSAR 尚未连接");return;}
        Message msg=Message.obtain(null,what,id,value);
        msg.replyTo=token;
        try{service.send(msg);}
        catch(RemoteException e){listener.event(STOPPED,id,0,e.toString());}
    }
    public void close(){
        if(runtimeUid>=0 && remote!=null)remote.getBinder().unlinkToDeath(death,0);
        if(bound)context.unbindService(this);
        remote=null;
        bound=false;
    }
}
