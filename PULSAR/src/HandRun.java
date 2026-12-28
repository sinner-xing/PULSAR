package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.util.ArrayDeque;
import java.util.concurrent.*;

// One owned B frame. The USB thread never waits on a running solve.
final class HandRun implements AutoCloseable {
    private static native long openFusion(byte[] config,byte[] geometry);
    private static native void closeFusion(long handle);
    private static native boolean receive(long handle,int slot,long arrival,long us,float[] axis);
    private native int update(long handle,long index,long previous,long ns,long arrival,long leadNs,
            float[] head,double[] acc,int l,float[] xy0,float[] q0,int r,float[] xy1,float[] q1,
            ByteBuffer result,ByteBuffer details);
    private final long handle;
    final HandSync.CameraOrigin origin;
    final GyroHands gyro;
    final HandSync sync=new HandSync();
    private static final class Frame {
        final long ns,arrival,previous,index;
        final float[] xy0=new float[128],xy1=new float[128];
        final float[] q0=new float[256],q1=new float[256];
        int l,r;
        long extractUs,pairGap,advance;
        Future<?> extraction;
        Frame(long ns,long arrival,long previous,long index){
            this.ns=ns;this.arrival=arrival;this.previous=previous;this.index=index;
        }
    }
    private long previous;
    private final ByteBuffer details=ByteBuffer.allocateDirect(2*56).order(ByteOrder.LITTLE_ENDIAN);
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
    private final byte[] left=new byte[640*480],right=new byte[640*480];
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final StringBuilder rows=new StringBuilder();
    private final File file;
    private Future<?> pending;
    // Live serializes submit/head. Only one extractor owns the shared pixels.
    private final ExecutorService images;
    private final ArrayDeque<Frame> submitted=new ArrayDeque<>();
    private Future<?> extracting;
    private long lastHead;
    private int queued;
    private long maxWaitNs,maxFitNs;
    private int busy,total,candidates,single1,single2;
    private final Trace trace;
    private final boolean streamOnly;
    private int bridgeImuSkipped;
    private final int[] aheadReports=new int[2];
    HandRun(File dir,Trace trace,byte[] config)throws IOException{
        this(dir,trace,config,false);
    }
    HandRun(File dir,Trace trace,byte[] config,boolean streamOnly)throws IOException{
        this(dir,trace,config,streamOnly,BareHands.read(dir,"optical.bin",1072));
    }
    HandRun(File dir,Trace trace,byte[] config,boolean streamOnly,byte[] geometry)throws IOException{
        this.trace=trace;
        this.streamOnly=streamOnly;
        images=streamOnly?Executors.newSingleThreadExecutor():worker;
        gyro=streamOnly?new GyroHands(config):null;
        if(dir==null)throw new IOException("应用目录不可用");
        origin=new HandSync.CameraOrigin(geometry);
        long id=System.nanoTime();
        file=new File(dir,"hands-"+id+".txt");
        fusionFile=new File(dir,"fusion-"+id+".txt");
        handle=openFusion(config,geometry);
        if(handle==0)throw new IOException(".82 手柄融合初始化失败");
    }
    private void record(Frame f,long solveUs,String status){
        if(streamOnly)return;
        rows.append(f.ns).append(' ').append(f.l).append(' ').append(f.r).append(' ')
            .append(f.extractUs).append(' ').append(solveUs).append(' ').append(status);
        if(solveUs>=0){
            for(int h=0;h<2;h++){
                int offset=h*56;
                rows.append(" T").append(h+1).append(" pnp");
                for(int i=0;i<7;i++)rows.append(' ').append(details.getFloat(offset+28+4*((i+4)%7)));
                for(int i=0;i<7;i++)rows.append(' ').append(details.getInt(offset+4*i));
            }
        }
        rows.append('\n');
    }
    private void receiveReports()throws IOException{
        for(Inputs.Imu m;(m=sync.reports.poll())!=null;){
            sync.samples.add(m);
            if(m.hands.length!=2){
                if(streamOnly)continue;
                throw new IOException("手柄 HID 缺双槽 "+m.headNs);
            }
            for(int h=0;h<2;h++){
                long us=m.handUs[h];
                if((m.aheadMask&(1<<h))!=0){
                    if(++aheadReports[h]==1)
                        android.util.Log.w("Pulsar","手柄时钟超前 slot="+h+" us="+us+" last="+lastUs[h]);
                    continue;
                }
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
                if(us<lastUs[h]||!receive(handle,h,m.arrivalNs,us,m.hands[h])){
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
    }

    // Called synchronously from update after both HC trackers have advanced.
    // No Live, gyro or image lock is held while the solver waits for HID.
    private void awaitImu(double left,double right,long arrival)throws IOException,InterruptedException{
        if(!streamOnly)return;
        receiveReports();
        while(lastUs[0]*1e-6<left || lastUs[1]*1e-6<right){
            if(!sync.awaitReport(arrival+GyroHands.WINDOW)){
                android.util.Log.w("Pulsar","预测窗口结束，IMU 未覆盖 "+left+"/"+right
                    +" latestUs="+lastUs[0]+"/"+lastUs[1]);
                return;
            }
            receiveReports();
        }
    }
    private void drain()throws IOException{
        receiveReports();
        while(!queue.isEmpty()){
            Frame frame=queue.peek();
            int ready=sync.prepare(frame.ns);
            if(ready==0)return;
            if(ready<0){
                if(processed>0&&!streamOnly)throw new IOException("融合时间覆盖中断 "+frame.ns);
                if(streamOnly&&processed>0)gyro.invalidate(frame.ns);
                record(frame,-1,"warmup");beforeStart++;queue.remove();continue;
            }
            if(frame.previous==0||lastUs[0]==0||lastUs[1]==0){
                record(frame,-1,"warmup");
                queue.remove();
                sync.consume(frame.ns);
                beforeStart++;
                continue;
            }
            HandSync.Head closing=sync.closingHead();
            long handNs=closing.targetNs-frame.advance;
            long lead=closing.future==null?0:handNs-frame.ns;
            if(closing.future!=null&&lead<=0){
                throw new IOException("预测目标未晚于 B 帧 "+frame.ns);
            }
            float[] body=origin.body(sync.head);
            long start=System.nanoTime();
            int rc=update(handle,frame.index,frame.previous,frame.ns,frame.arrival,lead,body,sync.acc,
                    frame.l,frame.xy0,frame.q0,frame.r,frame.xy1,frame.q1,output,details);
            long elapsed=System.nanoTime()-start;
            maxFitNs=Math.max(maxFitNs,elapsed);
            if(rc<0)throw new IOException("原厂 PnP/HCTracker "+rc+" "+frame.ns);
            queue.remove();
            sync.consume(frame.ns);
            if(rc==2){
                if(streamOnly&&processed>0)gyro.invalidate(frame.ns);
                if(processed>0&&!streamOnly)throw new IOException("手柄 IMU 窗口中断 "+frame.ns);
                record(frame,-1,"warmup");beforeStart++;continue;
            }
            if(rc!=1)throw new IOException("原厂跟踪返回值异常 "+rc);
            boolean m1=details.getInt(8)>>>16==1,m2=details.getInt(64)>>>16==1;
            if(m1&&m2)candidates++;
            else if(m1)single1++;
            else if(m2)single2++;
            record(frame,elapsed/1000,"pnp");
            processed++;
            PoseFrame snapshot=new PoseFrame(frame.ns,body,output,closing.targetNs,closing.future,handNs);
            latest=snapshot;
            if(streamOnly){
                int missing=gyro.frame(snapshot,trace==null,frame.pairGap);
                if(missing!=0)android.util.Log.w("Pulsar","手柄预测 IMU 缺测 mask="+missing+" frameNs="+frame.ns);
                if(trace!=null)trace.pnp(snapshot,frame.index,frame.arrival,elapsed,details,output);
            }else PoseBridge.publishFrame(snapshot);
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
    // Transfer only observations bracketed by this head. In particular the
    // B1 triggering this query belongs to the next bracket, even if extracted.
    void head(long ns,float[] camera,long targetNs,float[] future){
        if(!streamOnly){sync.pose(ns,camera,targetNs,future);return;}
        ArrayDeque<Frame> batch=new ArrayDeque<>();
        while(!submitted.isEmpty()&&submitted.peek().ns<=ns)batch.add(submitted.remove());
        if(lastHead!=0 && batch.size()==2 && batch.peek().ns>lastHead){
            Frame first=batch.peek(),second=batch.getLast();
            long gap=second.ns-first.ns;
            if(gap<=0)throw new IllegalStateException("双 B 帧时序异常");
            first.advance=first.pairGap=second.pairGap=gap;
        }
        lastHead=ns;
        Future<?> prior=pending;
        pending=worker.submit(()->{
            if(prior!=null)prior.get();
            sync.pose(ns,camera,targetNs,future);
            for(Frame frame:batch){
                frame.extraction.get();
                queue.add(frame);
            }
            drain();
            return null;
        });
    }
    void submit(Inputs.Stereo pair,long arrival)throws Exception{
        if(pending!=null&&pending.isDone())pending.get();
        if(extracting!=null){
            if(!extracting.isDone()){busy++;return;}
            extracting.get();
        }
        if(pending!=null&&!pending.isDone())queued++;
        Frame frame=new Frame(pair.timeNs,arrival,previous,total);
        System.arraycopy(pair.left,0,left,0,left.length);
        System.arraycopy(pair.right,0,right,0,right.length);
        long enqueued=System.nanoTime();
        extracting=images.submit(()->{
            long start=System.nanoTime();
            maxWaitNs=Math.max(maxWaitNs,start-enqueued);
            frame.l=KitStream.blobs(left,0,0,frame.xy0,frame.q0);
            frame.r=KitStream.blobs(right,0,1,frame.xy1,frame.q1);
            frame.extractUs=(System.nanoTime()-start)/1000;
            if(frame.l<0||frame.r<0||frame.l>64||frame.r>64)
                throw new IOException("FindBlob "+frame.l+"/"+frame.r);
            if(trace!=null)trace.points(frame.ns,frame.xy0,frame.l,frame.xy1,frame.r,frame.q0,frame.q1);
            if(!streamOnly){
                queue.add(frame);
                drain();
            }
            return null;
        });
        if(streamOnly){
            frame.extraction=extracting;
            submitted.add(frame);
        }else pending=extracting;
        previous=frame.ns;
        total++;
    }
    private void joinTasks()throws Exception{
        if(extracting!=null)extracting.get();
        if(streamOnly&&pending!=null)pending.get();
    }
    String finish()throws Exception{
        sync.endReports();
        if(extracting==null)throw new IOException("无 B 帧");
        joinTasks();
        drain();
        if(!streamOnly){
            for(Frame f:queue)record(f,-1,"pending");
            try(Writer out=new FileWriter(fusionFile)){out.write(fused.toString());}
            try(Writer out=new FileWriter(file)){out.write(rows.toString());}
        }
        if(streamOnly)return " HCTracker="+processed+" valid="+valid[0]+"/"+valid[1]+" skipImu="+bridgeImuSkipped
            +" aheadReports="+aheadReports[0]+"/"+aheadReports[1]
            +" busy="+busy+" queued="+queued+" maxWaitUs="+maxWaitNs/1000+" maxFitUs="+maxFitNs/1000;
        if(lastUs[0]==0||lastUs[1]==0)
            throw new IOException("手柄首样本未齐 us="+lastUs[0]+"/"+lastUs[1]+" empty="+waiting[0]+"/"+waiting[1]);
        if(processed==0)throw new IOException("手柄融合无完整时间窗口，待处理 "+queue.size());
        return " HCTracker="+processed+" valid="+valid[0]+"/"+valid[1]+" warmup="+beforeStart+
            " pending="+queue.size()+" "+fusionFile.getName()+" Hand candidates="+candidates+"/"+total+" single1="+single1+" single2="+single2+" busy="+busy+" "+file.getName();
    }
    public void close()throws Exception{
        sync.endReports();
        if(streamOnly)images.shutdown();
        worker.shutdown();
        boolean interrupted=false;
        try{
            for(ExecutorService pool:new ExecutorService[]{images,worker}){
                while(!pool.isTerminated()){
                    try{pool.awaitTermination(Long.MAX_VALUE,TimeUnit.NANOSECONDS);}
                    catch(InterruptedException e){interrupted=true;}
                }
            }
            joinTasks();
        }finally{
            closeFusion(handle);
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
}
