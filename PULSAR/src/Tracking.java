package dev.pulsar.vr;

import android.os.*;
import android.util.Log;
import android.hardware.usb.UsbManager;
import java.io.*;
import java.util.concurrent.*;
import dev.pulsar.vr.ControlService.Client;
import static dev.pulsar.link.Control.*;

/** Process-wide owner. Fields are confined to main except the volatile cancellation
 * ticket and stream, and the algorithm objects transferred on the single change queue. */
final class Tracking {
    static final Handler main=new Handler(Looper.getMainLooper());
    private static final ExecutorService changes=Executors.newSingleThreadExecutor();
    private static volatile Live live;
    private static volatile int ticket;
    private static File dir;
    private static byte[] geometry;
    private static Capture capture;
    private static int mode,desired,ownerId;
    private static Client home,owner,target;
    private static boolean yielded,debug,failedClose,local;
    private static BareHands.Models models;
    private enum Phase { OFF, STARTING, IDLE, CHECK, YIELDING, SWITCH, WAIT_READY, STOPPING, BLOCKED }
    private static Phase phase=Phase.OFF;
    static Main ui;
    static String status;

    private static void show(String msg){
        Log.i("Pulsar","handoff="+ticket+" "+phase+" mode="+mode+" ns="+System.nanoTime()+" "+msg);
        status=msg;
        if(ui!=null)ui.trackingState();
    }
    static int battery(int hand){
        Live session=live;
        return session==null || stopping()?-1:session.battery(hand,System.nanoTime());
    }
    static boolean occupied(){return phase!=Phase.OFF;}
    static boolean stopping(){return phase==Phase.STOPPING || phase==Phase.BLOCKED && live==null;}
    static int localSwitch(){
        return phase==Phase.IDLE&&owner==null?(mode==HAND?CONTROLLER:HAND):-1;
    }
    static void switchLocal(){
        int next=localSwitch();
        if(next<0){show("接收方已占用或正在交接");return;}
        local=true;
        request(next);
    }
    static boolean reserveDebug(){
        if(occupied()||debug||owner!=null)return false;
        debug=true;
        return true;
    }
    static void endDebug(){debug=false;}
    static void start(Main activity,Capture device,int requested){
        if(debug||occupied()||owner!=null){show("追踪或调试已占用");return;}
        phase=Phase.STARTING;capture=device;desired=requested;dir=activity.getExternalFilesDir(null);
        ticket++;
        show("正在核对套件标定，首次使用将自动读取");
        try{BridgeKeepAliveService.start(activity);}
        catch(RuntimeException e){phase=Phase.OFF;capture=null;show("启动失败 "+e);}
    }
    static void foreground(BridgeKeepAliveService service){
        if(capture==null)return; // bounded Trace session uses only the notification
        final Capture device=capture;
        capture=null;
        final int start=ticket,initial=desired;
        Main.worker.execute(()->{
            String result="追踪已停止";
            try{
                if(dir==null)throw new IOException("应用目录不可用");
                KitCalibration.prepare(service,device,dir,()->start!=ticket||stoppingRequested);
                if(start!=ticket||stoppingRequested)return;
                byte[] config;
                try(DataInputStream in=new DataInputStream(new FileInputStream(new File(dir,"helmet.bin")))){
                    config=Main.readConfig(in);
                }
                if(config[0x728]!=2||config[0x848]!=1||config[0x849]!=1)throw new IOException("头显标定错误");
                geometry=BareHands.read(dir,"optical.bin",1072);
                Live session=new Live(config,null,0,true);
                live=session;
                session.origin=new HandSync.CameraOrigin(geometry);
                PoseBridge.setOrigin(session.origin);
                PoseBridge.freeze(true);
                if(start!=ticket || stoppingRequested)return;
                install(session,initial,initial==HAND?new BareHands.Models(dir,config):null,start);
                if(start!=ticket)return;
                session.onStreaming=()->main.post(()->{
                    if(ticket!=start || phase!=Phase.STARTING)return;
                    phase=Phase.IDLE;mode=initial;
                    show(label());
                    available();
                });
                String summary=KitStream.run(service.getSystemService(UsbManager.class),device,null,session,false,null,true);
                if(!session.requestStop || !summary.contains("SLAM OK"))result="追踪结束 "+summary;
            }catch(Exception|LinkageError e){
                if(e instanceof CancellationException && stoppingRequested)Log.i("Pulsar","用户停止标定读取");
                else{Log.e("Pulsar","追踪失败",e);result="追踪失败 "+e;}
            }finally{
                final String end=result;
                main.post(()->finish(service,end));
            }
        });
    }
    private static volatile boolean stoppingRequested;
    private static void revoke(Phase previous){
        stoppingRequested=true;
        ++ticket;
        phase=Phase.STOPPING;
        PoseBridge.freeze(true);
        if(live!=null)live.requestStop=true;
        if(target!=null && target!=home)target.tell(STOPPED,ticket,0,"追踪停止");
        if(owner!=null && owner!=home)owner.tell(STOPPED,ownerId,0,"追踪停止");
        if(home!=null)home.tell(STOPPED,ticket,0,"追踪停止");
        if(target!=null && target!=home && previous==Phase.WAIT_READY){
            owner=target;ownerId=ticket-1;
        }else if(target!=null && target!=home)target.unlink();
        if(owner==home)owner=null;
        models=null;target=null;local=false;
    }
    static void stop(){
        if(!occupied()||stopping())return;
        revoke(phase);show("正在停止追踪");
    }
    private static void finish(BridgeKeepAliveService service,String result){
        stop();
        changes.execute(()->{
            String message=result;
            if(live!=null){
                try{live.retire();}
                catch(Exception|LinkageError e){failedClose=true;message+=" · 释放失败 "+e;}
                live.release();live=null;
            }
            PoseBridge.reset();
            final String end=message;
            main.post(()->{
                mode=HEAD;geometry=null;stoppingRequested=false;
                phase=failedClose?Phase.BLOCKED:Phase.OFF;
                service.stopSelf();
                show(end);
                if(!failedClose)available();
            });
        });
    }
    private static String label(){
        return mode==HAND?"手势追踪已启动":mode==CONTROLLER?"6DoF 手柄追踪已启动":"仅头显追踪";
    }
    private static void available(){
        boolean busy=owner!=null&&owner!=home || target!=null&&target!=home || phase==Phase.BLOCKED;
        if(home!=null)home.tell(busy?OCCUPIED:phase==Phase.IDLE?AVAILABLE:OFF,ticket,mode,status);
    }
    private static void require(boolean ok,String why){if(!ok)throw new IllegalStateException(why);}

    static void receive(Message m,boolean isHome)throws RemoteException{
        Client client=isHome?home:target!=null&&target.matches(m)?target:owner;
        if(client!=null&&!client.matches(m))client=null;
        if(m.what==WATCH && isHome){
            require(home==null||client==home,"Home 已注册");
            if(home==null){home=new Client(m,true);yielded=false;}
            available();return;
        }
        if(m.what==REQUEST){
            if(isHome && owner==home && owner!=null)require(m.arg1==ownerId,"Home 请求已过期");
            if(client!=null&&client==target&&m.arg2==desired){
                client.tell(PENDING,ticket,desired,status);return;
            }
            require(!debug,"调试采集中");
            require(phase==Phase.IDLE,phase==Phase.OFF?"请先在 PULSAR 启动追踪":"交接忙 "+phase);
            require(owner==null||owner==home,"XR 已占用");
            require(isHome?client!=null&&m.arg2>=HEAD&&m.arg2<=HAND:m.arg2==CONTROLLER,"模式或会话无效");
            target=isHome?client:new Client(m,false);
            request(m.arg2);
            return;
        }
        confirm(m,client);
    }
    private static void request(int requestedMode){
        desired=requestedMode;
        int id=++ticket;
        phase=Phase.CHECK;
        if(target!=null)target.tell(PENDING,id,desired,"检查追踪资源");
        show("正在检查追踪资源");
        if(desired==mode || desired==HEAD){checked(id,null);return;}
        final int requested=desired;
        changes.execute(()->{
            try{
                BareHands.Models checked=null;
                if(requested==HAND)checked=new BareHands.Models(dir,live.config);
                byte[] optical=checked!=null?checked.geometry:BareHands.read(dir,"optical.bin",1072);
                if(!java.util.Arrays.equals(geometry,optical))throw new IOException("标定已变更，请停止后重新启动");
                final BareHands.Models ready=checked;
                main.post(()->checked(id,ready));
            }catch(Exception|LinkageError e){main.post(()->{if(ticket==id)fail("检查失败 "+e,false);});}
        });
    }
    private static void confirm(Message m,Client client){
        require(client!=null,"未知会话");
        if(m.what==RELEASED && client==home && phase==Phase.YIELDING && m.arg1==ticket){
            yielded=true;owner=null;change(ticket);return;
        }
        if(m.what==RELEASED && client==owner && m.arg1==ownerId){
            if(phase==Phase.IDLE)PoseBridge.freeze(true);
            owner=null;
            if(client!=home){client.unlink();available();}
            if(phase==Phase.IDLE)show(label()+" · 等待接收方");
            return;
        }
        if(m.what==CANCEL && client==home){
            require(owner!=client||m.arg1==ownerId,"Home 会话已失效");
            lost(client);client.unlink();return;
        }
        require(m.arg1==ticket,"交接编号失效");
        if(m.what==FAILED && client==home && phase==Phase.YIELDING){fail("Home 释放失败",true);return;}
        require(client==target,"已失效的目标");
        if(m.what==FAILED || m.what==CANCEL || m.what==RELEASED){
            fail("目标退出或准备失败",phase==Phase.SWITCH || phase==Phase.YIELDING);return;
        }
        require(m.what==READY && phase==Phase.WAIT_READY,"未获准接管");
        if(target==home){
            yielded=false;
            home.tell(ACTIVE,ticket,PoseBridge.open(mode!=HEAD,live.last),label());
        }else{
            try{target.activateXr(ticket,live.last,label());}
            catch(IOException|RemoteException e){
                PoseBridge.freeze(true);
                fail("OpenXR 姿态通道失败 "+e,false);
                return;
            }
        }
        owner=target;ownerId=ticket;target=null;
        phase=Phase.IDLE;
        show(label()+" · "+(owner==home?"Home":"XR"));
    }
    private static void checked(int id,BareHands.Models resources){
        if(ticket!=id)return;
        models=resources;
        PoseBridge.freeze(target!=home || owner!=home);
        if(!local&&target!=home&&home!=null&&!yielded){
            phase=Phase.YIELDING;
            home.tell(YIELD,id,desired,"OpenXR");
            timeout(id,phase);
        }else change(id);
    }
    private static void timeout(int id,Phase expected){
        main.postDelayed(()->{
            if(ticket==id && phase==expected)fail("交接超时 "+expected,true);
        },TIMEOUT_MS);
    }
    private static void install(Live stream,int next,BareHands.Models models,int id)throws Exception{
        if(ticket!=id)return;
        Log.i("Pulsar","install="+next+" handoff="+id+" stream="+System.identityHashCode(stream)+" ns="+System.nanoTime());
        if(next==CONTROLLER){
            HandRun controller=new HandRun(dir,null,stream.config,true,geometry);
            if(ticket==id)stream.install(controller,null);
            else controller.close();
        }
        if(next==HAND){
            BareHands hands=new BareHands(models,null);
            if(ticket==id)stream.install(null,hands);
            else hands.close();
        }
    }
    private static void change(int id){
        if(mode==desired){prepare(id);return;}
        phase=Phase.SWITCH;
        final BareHands.Models resources=models;models=null;
        final int next=desired;
        show("正在切换输入方式");
        timeout(id,phase);
        changes.execute(()->{
            try{live.retire();}
            catch(Exception|LinkageError e){
                failedClose=true;
                main.post(()->{if(id==ticket)fail("旧算法退出失败 "+e,true);});return;
            }
            try{
                Log.i("Pulsar","retired handoff="+id+" ns="+System.nanoTime());
                if(id==ticket)live.cadence.select(next==HAND);
                install(live,next,resources,id);
                main.post(()->{if(id==ticket){mode=next;prepare(id);}});
            }catch(Exception|LinkageError e){
                if(next==HAND && id==ticket && live.cadence.ready){
                    try{live.cadence.select(false);}
                    catch(Exception restore){e.addSuppressed(restore);}
                }
                main.post(()->{if(id==ticket){
                    if(!live.cadence.ready){show("切换相机失败 "+e);stop();return;}
                    mode=HEAD;fail("仅头显 · 启动失败 "+e,false);
                }});
            }
        });
    }
    private static void prepare(int id){
        if(local){
            local=false;
            phase=Phase.IDLE;
            show(label());
            return;
        }
        phase=Phase.WAIT_READY;
        target.tell(PREPARE,id,mode,"等待接收端就绪");
        timeout(id,phase);
    }
    private static void fail(String reason,boolean block){
        Phase previous=phase;
        if(target!=null){
            target.tell(ERROR,ticket,mode,reason);
            if(block && previous==Phase.WAIT_READY && target!=home){
                // A timeout is not proof the display and pose channel were released.
                owner=target;
                ownerId=ticket;
            }else if(target!=home)target.unlink();
        }
        boolean notifyHome=target!=home && yielded;
        target=null;models=null;local=false;ticket++;
        phase=block?Phase.BLOCKED:Phase.IDLE;
        show(reason);
        if(block)return;
        if(owner==home && home!=null && previous!=Phase.CHECK)
            home.tell(ACTIVE,ownerId,PoseBridge.open(mode!=HEAD,live.last),reason);
        else if(notifyHome)available();
    }
    static void lost(Client dead){
        if(dead!=home && dead!=owner && dead!=target)return;
        boolean wasHome=dead==home;
        if(wasHome)home=null;
        if(dead==owner){owner=null;if(occupied())PoseBridge.freeze(true);}
        if(dead==target){fail("请求方断开",phase==Phase.SWITCH||phase==Phase.YIELDING);return;}
        if(wasHome && phase==Phase.YIELDING){change(ticket);return;}
        if(!wasHome)available();
    }
}
