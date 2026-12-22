package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.util.ArrayDeque;
import java.util.concurrent.*;

// One owned B frame. The USB thread never waits on a running solve.
final class HandRun implements AutoCloseable {
    private static native String fit(byte[] geometry,float[] left,int nl,float[] right,int nr,long stamp,byte[] state,byte[] observations);
    private static native long openFusion(byte[] config,byte[] geometry);
    private static native void closeFusion(long handle);
    private static native boolean receive(long handle,int slot,long us,float[] axis);
    private static native int update(long handle,long ns,long leadNs,float[] head,double[] acc,byte[] obs,ByteBuffer result);
    private final long handle;
    final HandSync.CameraOrigin origin;
    final GyroHands gyro;
    final HandSync sync=new HandSync();
    private static final class Frame {
        final long ns;
        final byte[] obs=new byte[2*352];
        Frame(long ns){this.ns=ns;}
    }
    private final ArrayDeque<Frame> queue=new ArrayDeque<>();
    private final ByteBuffer output=ByteBuffer.allocateDirect(2*(96+32)).order(ByteOrder.LITTLE_ENDIAN);
    private final long[] lastUs=new long[2];
    private final int[] waiting=new int[2];
    private final int[] valid=new int[2];
    private final float[][] lastAxes=new float[2][];
    private final StringBuilder fused=new StringBuilder();
    private volatile PoseFrame latest;
    // Null until the first bracketed frame. One volatile read covers all three poses.
    PoseFrame latestPose(){return latest;}
    private int beforeStart,processed;
    private final File fusionFile;
    private static native int stateSize();
    private final byte[] state=new byte[stateSize()];
    private final byte[] geometry=new byte[1072];
    private final byte[] left=new byte[640*480],right=new byte[640*480];
    private final float[] xy0=new float[128],xy1=new float[128];
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final StringBuilder rows=new StringBuilder();
    private final File file;
    private Future<?> pending;
    // Only the two blob calls read the image buffers. A queued frame owns
    // them until its own blob calls finish, so at most one can wait.
    private volatile boolean readingImages;
    private int queued;
    private long maxWaitNs,maxFitNs;
    private int busy,total,candidates,single1,single2;
    private final Trace trace;
    private final boolean streamOnly;
    private int bridgeImuSkipped,bridgeFrameSkipped;
    HandRun(File dir,Trace trace,byte[] config)throws IOException{
        this(dir,trace,config,false);
    }
    HandRun(File dir,Trace trace,byte[] config,boolean streamOnly)throws IOException{
        this.trace=trace;
        this.streamOnly=streamOnly;
        gyro=streamOnly?new GyroHands(config):null;
        if(dir==null)throw new IOException("应用目录不可用");
        try(DataInputStream in=new DataInputStream(new FileInputStream(new File(dir,"optical.bin")))){
            in.readFully(geometry);
            if(in.read()!=-1)throw new IOException("optical.bin 长度错误");
        }
        origin=new HandSync.CameraOrigin(geometry);
        long id=System.nanoTime();
        file=new File(dir,"hands-"+id+".txt");
        fusionFile=new File(dir,"fusion-"+id+".txt");
        handle=openFusion(config,geometry);
        if(handle==0)throw new IOException(".82 手柄融合初始化失败");
    }
    private void drain()throws IOException{
        for(Inputs.Imu m;(m=sync.reports.poll())!=null;){
            sync.samples.add(m);
            if(m.hands.length!=2){
                if(streamOnly)continue;
                throw new IOException("手柄 HID 缺双槽 "+m.headNs);
            }
            for(int h=0;h<2;h++){
                long us=m.handUs[h];
                boolean waitingFirst;
                try {
                    waitingFirst=m.awaitingFirstHand(h,lastUs[h]);
                } catch(IOException ex) {
                    if(streamOnly){
                        if((++bridgeImuSkipped%50)==1)
                            android.util.Log.w("Pulsar","Bridge 跳过异常手柄首包 slot="+h+" err="+ex.getMessage());
                        continue;
                    }
                    throw ex;
                }
                if(waitingFirst){
                    if(++waiting[h]==1)android.util.Log.i("Pulsar","等待手柄首样本 slot="+h);
                    continue;
                }
                if(us==lastUs[h]){
                    if(!streamOnly){
                        for(int k=0;k<6;k++)if(m.hands[h][k]!=lastAxes[h][k])
                            throw new IOException("同一时刻手柄测量不一致 "+h+" "+us);
                    }
                    continue;
                }
                if(us<lastUs[h]||!receive(handle,h,us,m.hands[h])){
                    if(streamOnly){
                        if((++bridgeImuSkipped%50)==1)
                            android.util.Log.w("Pulsar","Bridge 跳过异常手柄 IMU slot="+h+" us="+us+" last="+lastUs[h]+" skipped="+bridgeImuSkipped);
                        continue;
                    }
                    throw new IOException("手柄 IMU 时序或测量异常 "+h+" "+us);
                }
                if(lastUs[h]==0&&waiting[h]>0)
                    android.util.Log.i("Pulsar","手柄首样本 slot="+h+" us="+us+" empty="+waiting[h]);
                lastUs[h]=us;
                lastAxes[h]=m.hands[h];
            }
        }
        while(!queue.isEmpty()){
            Frame frame=queue.peek();
            int ready=sync.prepare(frame.ns);
            if(ready==0)return;
            if(ready<0){
                if(processed>0&&!streamOnly)throw new IOException("融合时间覆盖中断 "+frame.ns);
                if(streamOnly&&processed>0)gyro.invalidate(frame.ns);
                beforeStart++;queue.remove();continue;
            }
            if(lastUs[0]==0||lastUs[1]==0){
                queue.remove();
                sync.consume(frame.ns);
                beforeStart++;
                continue;
            }
            HandSync.Head closing=sync.closingHead();
            long lead=closing.future==null?0:closing.targetNs-frame.ns;
            if(closing.future!=null&&lead<=0){
                throw new IOException("预测目标未晚于 B 帧 "+frame.ns);
            }
            float[] body=origin.body(sync.head);
            int rc=update(handle,frame.ns,lead,body,sync.acc,frame.obs,output);
            if(rc==0)return;
            if(rc<0){
                if(streamOnly){
                    gyro.invalidate(frame.ns);
                    queue.remove();sync.consume(frame.ns);
                    if((++bridgeFrameSkipped%20)==1)
                        android.util.Log.w("Pulsar","Bridge 跳过 HCTracker rc="+rc+" skipped="+bridgeFrameSkipped);
                    continue;
                }
                throw new IOException("HCTracker "+rc+" "+frame.ns);
            }
            queue.remove();
            sync.consume(frame.ns);
            if(rc==2){
                if(streamOnly&&processed>0)gyro.invalidate(frame.ns);
                if(processed>0&&!streamOnly)throw new IOException("手柄 IMU 窗口中断 "+frame.ns);
                beforeStart++;continue;
            }
            processed++;
            PoseFrame snapshot=new PoseFrame(frame.ns,body,output,closing.targetNs,closing.future);
            latest=snapshot;
            if(streamOnly)gyro.frame(snapshot);
            else PoseBridge.publishFrame(snapshot);
            if(processed==1||((processed%90)==0&&streamOnly)){
                android.util.Log.i("Pulsar","Bridge 手柄推送 #"+processed
                    +" m1="+snapshot.model1.active+"/"+snapshot.model1.valid
                    +" m2="+snapshot.model2.active+"/"+snapshot.model2.valid);
            }
            if(snapshot.model1.valid)valid[0]++;
            if(snapshot.model2.valid)valid[1]++;
            if(!streamOnly){
                snapshot.appendFusion(fused);
                if(trace!=null)trace.timing(snapshot,closing.ns);
            }
        }
    }
    void submit(Inputs.Stereo pair)throws Exception{
        Future<?> prior=pending;
        if(prior!=null){
            if(prior.isDone())prior.get();
            else if(!streamOnly||readingImages){busy++;return;}
            else queued++;
        }
        long stamp=pair.timeNs;
        System.arraycopy(pair.left,0,left,0,left.length);
        System.arraycopy(pair.right,0,right,0,right.length);
        long submitted=System.nanoTime();
        readingImages=true;
        pending=worker.submit(()->{
            // Propagate a predecessor failure before touching tracking state.
            if(prior!=null)prior.get();
            long start=System.nanoTime();
            maxWaitNs=Math.max(maxWaitNs,start-submitted);
            int l=KitStream.blobs(left,0,0,xy0),r=KitStream.blobs(right,0,1,xy1);
            readingImages=false;
            long mid=System.nanoTime();
            if(l<0||r<0)throw new IOException("FindBlob "+l+"/"+r);
            Frame frame=new Frame(stamp);
            String result=fit(geometry,xy0,l,xy1,r,stamp,state,frame.obs);
            long end=System.nanoTime();
            maxFitNs=Math.max(maxFitNs,end-mid);
            queue.add(frame);
            drain();
            if(trace!=null)trace.points(stamp,xy0,l,xy1,r);
            if(!streamOnly)rows.append(stamp).append(' ').append(l).append(' ').append(r).append(' ')
                .append((mid-start)/1000).append(' ').append((end-mid)/1000).append(' ').append(result).append('\n');
            total++;
            if(result.startsWith("candidate "))candidates++;
            else if(result.contains(" single1 "))single1++;
            else if(result.contains(" single2 "))single2++;
            return null;
        });
    }
    String finish()throws Exception{
        if(pending==null)throw new IOException("无 B 帧");
        pending.get();
        drain();
        if(!streamOnly){
            try(Writer out=new FileWriter(fusionFile)){out.write(fused.toString());}
            try(Writer out=new FileWriter(file)){out.write(rows.toString());}
        }
        if(streamOnly)return " HCTracker="+processed+" valid="+valid[0]+"/"+valid[1]+" skipImu="+bridgeImuSkipped
            +" busy="+busy+" queued="+queued+" maxWaitUs="+maxWaitNs/1000+" maxFitUs="+maxFitNs/1000;
        if(lastUs[0]==0||lastUs[1]==0)
            throw new IOException("手柄首样本未齐 us="+lastUs[0]+"/"+lastUs[1]+" empty="+waiting[0]+"/"+waiting[1]);
        if(processed==0)throw new IOException("手柄融合无完整时间窗口，待处理 "+queue.size());
        return " HCTracker="+processed+" valid="+valid[0]+"/"+valid[1]+" warmup="+beforeStart+
            " pending="+queue.size()+" "+fusionFile.getName()+" Hand candidates="+candidates+"/"+total+" single1="+single1+" single2="+single2+" busy="+busy+" "+file.getName();
    }
    public void close()throws Exception{
        worker.shutdown();
        try{if(pending!=null)pending.get();}
        finally{closeFusion(handle);}
    }
}
