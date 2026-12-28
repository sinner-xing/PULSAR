package dev.pulsar.vr;

import java.nio.*;
import java.io.*;
import java.util.concurrent.FutureTask;

/** Mode 2 copies both planes during Push. Continuous sessions retain four slots. */
final class Live {
    final int N;
    final byte[] config;
    HandRun hands;
    BareHands bare;
    final boolean continuous;
    HandSync.CameraOrigin origin;
    final CameraCadence cadence=new CameraCadence();
    private int firstImage;
    synchronized void install(HandRun controller,BareHands gesture){
        if(hands!=null || bare!=null || (controller!=null && gesture!=null))
            throw new IllegalStateException("手部算法占用冲突");
        firstImage=images;
        hands=controller;
        bare=gesture;
    }
    void retire() throws Exception {
        HandRun oldHands;
        BareHands oldBare;
        synchronized(this){
            oldHands=hands;oldBare=bare;
            hands=null;bare=null;lastB=0;
        }
        if(oldHands!=null)oldHands.close();
        if(oldBare!=null)oldBare.close();
    }
    private long lastB;
    synchronized void submitB(Inputs.Stereo pair,long arrival)throws Exception{
        if(hands!=null && (!continuous||cadence.ready)){
            hands.submit(pair,arrival);
            lastB=pair.timeNs;
            notifyAll();
        }
    }
    // Query the closing A on the next B1. Only the controller worker waits
    // for the corrected hand clocks, independently of the image extractor.
    synchronized int awaitQuery(long ns)throws InterruptedException{
        while(prevImage<=ns && lastB<=ns && !stop)wait();
        if(prevImage>ns || lastB>ns)return 1;
        return manualEnd ? -1 : 0;
    }
    synchronized void observeA(int index,long ns,float[] camera)throws IOException{
        if(bare!=null && (!continuous||cadence.ready) && index>=firstImage)bare.submit(frames[index%frames.length],ns,camera);
    }
    private final GyroHead gyro=new GyroHead();
    private void sendRotation(){
        long ns=gyro.time();
        if(ns!=0 && !stop)PoseBridge.publishRotation(ns,gyro.pose);
    }
    private synchronized void headPose(long ns,float x,float y,float z,float w,float px,float py,float pz,long targetNs,float[] future){
        if(hands!=null || continuous){
            HandSync.CameraOrigin bodyOrigin=continuous?origin:hands.origin;
            float[] camera={x,y,z,w,px,py,pz};
            if(future!=null)future=bodyOrigin.body(future);
            if(streamOnly && future!=null){
                gyro.start(future,targetNs,data,reports);
                sendRotation();
                if(hands!=null)hands.head(ns,camera,targetNs,future);
                return;
            }
            gyro.clear();
            if(hands!=null)hands.head(ns,camera,targetNs,future);
            float[] body=bodyOrigin.body(camera);
            PoseBridge.publishHead(ns,body[0],body[1],body[2],body[3],body[4],body[5],body[6],targetNs,future);
            return;
        }
        PoseBridge.publishHead(ns,x,y,z,w,px,py,pz,targetNs,future,false);
    }
    private static final int MAX=1000; // one second of HID at 1 kHz
    final long deadlineNs;
    final boolean calibrated;
    final boolean streamOnly;
    private static final int SLOTS=3;
    private int released,releasedReports;
    private final ByteBuffer arena;
    private static native ByteBuffer allocateFrames(int n);
    private static native void freeFrames(ByteBuffer b);
    void release(){freeFrames(arena);}
    final ByteBuffer[] frames;
    final byte[] packets;
    private final ByteBuffer data;
    final FutureTask<String> result;
    private int images,reports;
    private long first,prevImage;
    volatile long last;
    Runnable onStreaming;
    volatile boolean stop;
    volatile boolean requestStop;
    private boolean manualEnd;

    Live(byte[] config,Trace trace,int n) throws IOException {
        this(config,trace,n,false);
    }
    Live(byte[] config,Trace trace,int n,boolean streamOnly) throws IOException {
        this(config,trace,n,streamOnly,null);
    }
    Live(byte[] config,Trace trace,int n,boolean streamOnly,BareHands bare) throws IOException {
        this.bare=bare;
        this.config=config;
        this.streamOnly=streamOnly;
        calibrated=n!=48;
        continuous=n==0;
        N=continuous?SLOTS+1:n;
        deadlineNs=(long)(n/15+3)*1000000000L;
        frames=new ByteBuffer[N];
        packets=new byte[MAX*80];
        data=ByteBuffer.wrap(packets).order(ByteOrder.LITTLE_ENDIAN);
        int size=16+Inputs.META;
        int slots=bare==null&&!continuous?SLOTS:SLOTS+1;
        arena=allocateFrames(slots);
        if(arena==null)throw new IOException("无法分配帧存储");
        for(int i=0;i<slots;i++){
            arena.limit((i+1)*size);arena.position(i*size);
            frames[i]=arena.slice().order(ByteOrder.LITTLE_ENDIAN);
        }
        for(int i=slots;i<N;i++)frames[i]=frames[i%slots];
        result=new FutureTask<>(()->Main.probe(0,true,config,null,packets,frames,trace==null?null:trace.poses,this));
    }
    private final int[] battery={-1,-1};
    private final long[] batteryUs=new long[2], batteryArrival=new long[2];
    synchronized int battery(int slot,long now){
        return now-batteryArrival[slot]<1_000_000_000L?battery[slot]:-1;
    }
    synchronized void imu(byte[] raw,long arrival) throws IOException{
        Inputs.Imu m=new Inputs.Imu(raw);
        m.arrivalNs=arrival;
        long ns=m.slamNs();
        if(ns<=last||reports-releasedReports>=MAX){
            if(streamOnly)return;
            throw new IOException("实时 IMU 时序或容量异常 "+reports);
        }
        // A sleeping controller can leave its last level in repeated reports.
        for(int h=0;h<m.handUs.length;h++){
            if(m.handUs[h]==0 || m.handUs[h]==batteryUs[h])continue;
            batteryUs[h]=m.handUs[h];
            batteryArrival[h]=arrival;
            battery[h]=Inputs.Imu.battery(raw,h);
        }
        if(reports==0)first=ns;
        data.position((reports%MAX)*80);
        for(int k=0;k<2;k++){
            int pos=data.position();
            data.putLong(ns).putInt(k).putInt(0).putDouble(m.headSeconds());
            for(int j=0;j<3;j++)data.putFloat(m.head[k*3+j]);
            data.position(pos+40);
        }
        if(streamOnly && hands!=null && !stop)hands.gyro.imu(m);
        if(hands!=null)hands.sync.imu(m);
        PoseBridge.publishImu(ns,m.head,continuous&&hands==null?null:raw);
        reports++;last=ns;
        if(streamOnly && (continuous || hands!=null) && !stop){
            gyro.step(ns,m.head[3],m.head[4],m.head[5]);
            if(gyro.periodicDue(m.headNs))sendRotation();
        }
    }
    synchronized boolean image(Inputs.Stereo pair)throws IOException{
        if(pair.flag!=0||(!continuous&&images==N)||first==0||pair.timeNs<=first)return false;
        if(pair.timeNs<=prevImage||pair.timeNs>last){
            if(streamOnly)return false;
            throw new IOException("A 帧超出 IMU 时间范围 "+pair.timeNs+" latest="+last);
        }
        if(images-released>=SLOTS){
            if(streamOnly)return false;
            throw new IOException("SLAM 图像队列已满 "+images);
        }
        ByteBuffer frame=frames[images%N];
        frame.clear();
        frame.putLong(pair.timeNs).putInt(reports*2).putInt(pair.exposureUs).put(pair.left).put(pair.right);
        prevImage=pair.timeNs;
        images++;
        if(onStreaming!=null && cadence.ready){
            onStreaming.run();
            onStreaming=null;
        }
        notifyAll();
        return true;
    }
    // Called on the SLAM thread. The monitor publishes each immutable buffer.
    // JNI: 1 = frame, -1 = user ended bridge, 0 = interrupted source.
    synchronized int awaitFrame(int index)throws InterruptedException{
        // JNI requests the next index only after a successful image Push.
        if(index>0)releasedReports=frames[(index-1)%N].getInt(8)/2;
        released=index;
        while(images<=index&&!stop)wait();
        if(images>index)return 1;
        return manualEnd ? -1 : 0;
    }
    synchronized void close(boolean manual){manualEnd=manual;stop=true;notifyAll();}
}
