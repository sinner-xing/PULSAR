package dev.pulsar.vr;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.*;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import android.util.Log;
import static dev.pulsar.link.Control.*;

/** The Messenger handler and all ownership transitions run on the process main queue. */
public final class ControlService extends Service {
    private final Messenger inbox=new Messenger(new Handler(Looper.getMainLooper(),this::receive));
    public IBinder onBind(Intent i){return inbox.getBinder();}

    static final class Client implements IBinder.DeathRecipient {
        final Messenger reply;
        final int uid;
        final boolean home;
        Client(Message m,boolean isHome)throws RemoteException{
            reply=m.replyTo;uid=m.sendingUid;home=isHome;
            reply.getBinder().linkToDeath(this,0);
        }
        boolean matches(Message m){return m.sendingUid==uid && reply.equals(m.replyTo);}
        public void binderDied(){Tracking.main.post(()->Tracking.lost(this));}
        void unlink(){reply.getBinder().unlinkToDeath(this,0);}
        void activateXr(int id,long lastImu,String detail)throws IOException,RemoteException{
            ParcelFileDescriptor[] pair=ParcelFileDescriptor.createSocketPair();
            try(ParcelFileDescriptor reader=pair[0]){
                // Never block the shared USB/pose publisher on a stalled client.
                ParcelFileDescriptor writer=pair[1];
                try{
                    Os.fcntlInt(writer.getFileDescriptor(),OsConstants.F_SETFL,OsConstants.O_NONBLOCK);
                }catch(ErrnoException e){
                    writer.close();
                    throw new IOException("设置姿态通道非阻塞模式失败",e);
                }
                int first=PoseBridge.open(true,lastImu,new ParcelFileDescriptor.AutoCloseOutputStream(writer));
                Message active=Message.obtain(null,ACTIVE,id,first,reader);
                active.getData().putString("detail",detail);
                reply.send(active);
            }
        }
        void tell(int what,int id,int value,String detail){
            respond(reply,what,id,value,detail);
        }
    }
    private static void respond(Messenger to,int event,int id,int value,String detail){
        Message r=Message.obtain(null,event,id,value);
        r.getData().putString("detail",detail);
        try{to.send(r);}catch(RemoteException e){Log.e("Pulsar","回复控制请求失败",e);}
    }
    private boolean receive(Message m){
        if(m.replyTo==null)return true;
        try{
            int uid=m.sendingUid;
            PackageManager pm=getPackageManager();
            boolean home=signed(pm,HOME,uid,"955ad645633372b99a262335fd443c652168604ed9d9cd72a108a6230c94114a");
            // The runtime executes in the client UID. OPENXR is a normal permission,
            // not proof of runtime provenance. Only the signed Home can register as Home.
            if(!home && checkPermission(OPENXR,-1,uid)!=PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("客户端缺少 OPENXR 权限");
            // Only Home receives loopback UDP. XR receives its own local socket.
            if(home && checkPermission(android.Manifest.permission.INTERNET,-1,uid)!=PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("客户端缺少 INTERNET 权限，不能接收姿态");
            Log.i("Pulsar","control uid="+uid+" home="+home+" what="+m.what+" id="+m.arg1);
            if(m.what==STATUS)respond(m.replyTo,Tracking.occupied()?OCCUPIED:OFF,0,0,Tracking.status);
            else if(!home && m.what==REQUEST && !Tracking.occupied())
                respond(m.replyTo,OFF,0,0,"请先在 PULSAR 启动追踪");
            else Tracking.receive(m,home);
        }catch(RemoteException|SecurityException|IllegalStateException e){
            Log.w("Pulsar","uid="+m.sendingUid+" "+e);
            respond(m.replyTo,ERROR,m.arg1,0,e.getMessage());
        }
        return true;
    }
}
