package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.*;

// AAB can deliver two pairs just 22 ms apart. Allow one waiting pair. The SLAM thread never waits for a running inference.
final class BareHands implements AutoCloseable {
    private static native long create(double[] geometry,byte[] detector,byte[] keypoint) throws IOException;
    private static native void detect(long handle,byte[] images,float[] result,boolean continuous,
                                      long ns,float[] body,long[] stats) throws IOException;
    private static native void destroy(long handle);

    // Per channel: status (-1 behind camera, 0 absent, 1 rejected, 2 2D, 3 3D), then 21 x (u0,v0,u1,v1,x,y,z).
    static final int STRIDE=1+21*7;
    final float[] result=new float[2*STRIDE];
    final float[][] world=new float[2][];
    private final byte[][] slots;
    private int slot;
    private final HandSync.CameraOrigin origin;
    private final BareView view;
    private final long handle;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private Future<?> task,previous;
    private int busy,processed,detections,withPose,both;
    private long lastNs,totalCost,maxCost;
    private final int[] publishedHands=new int[2];
    private final int[] lost=new int[2];
    // Native Tracker::Counter, cumulative per channel. No images or joint coordinates in logs.
    private static final int COUNTERS=33;
    private final long[] stats=new long[2*COUNTERS];

    private void logStats(int skipped){
        for(int h=0;h<2;h++){
            int k=h*COUNTERS;
            android.util.Log.i("Pulsar","裸手统计 channel="+h+" frames="+processed+" head="+withPose+
                    " meanUs="+totalCost/processed/1000+" maxUs="+maxCost/1000+" busy="+skipped+" missing="+stats[k]+" overlap="+stats[k+1]+" crop="+stats[k+2]+
                    " keypoint="+stats[k+3]+" joint="+stats[k+4]+" disparity="+stats[k+5]+
                    " depth="+stats[k+6]+" complete="+stats[k+7]+" borderEyes="+stats[k+8]+
                    " borderPixels="+stats[k+9]+" history="+stats[k+10]+" continued="+stats[k+11]+
                    " gap="+stats[k+12]+" priorProjection="+stats[k+13]+
                    " weakContinued="+stats[k+14]+" recovered="+stats[k+15]+
                    " unmatched="+stats[k+16]+" local="+stats[k+17]+" world="+publishedHands[h]+" lost="+lost[h]+
                    " candidates="+stats[k+18]+" peakL="+stats[k+19]+" peakR="+stats[k+20]+" peakStereo="+stats[k+21]+
                    " both="+both+" predicted="+stats[k+25]+" associated="+stats[k+26]+" dualLocal="+stats[k+27]+
                    " lostDetector="+stats[k+28]+" lostIdentity="+stats[k+29]+" lostKeypoint="+stats[k+30]+
                    " lostGeometry="+stats[k+31]+" lostHead="+stats[k+32]+
                    " nearComplete="+stats[k+24]+" luma="+stats[k+22]/((processed-1)%150+1)+" contrast="+stats[k+23]/((processed-1)%150+1));
        }
    }

    static byte[] read(File dir,String name,int size) throws IOException {
        if(dir==null)throw new IOException("应用目录不可用");
        File file=new File(dir,name);
        if(file.length()!=size)throw new IOException(name+" 缺失或文件长度不符");
        byte[] data=new byte[size];
        try(DataInputStream in=new DataInputStream(new FileInputStream(file))){
            in.readFully(data);
            if(in.read()!=-1)throw new IOException(name+" 长度错误");
        }
        return data;
    }

    private static byte[] model(File dir,String name,int size,String hash) throws Exception {
        byte[] bytes=read(dir,name,size);
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes);
        for(int i=0;i<digest.length;i++)
            if((digest[i]&255)!=Integer.parseInt(hash.substring(2*i,2*i+2),16))
                throw new IOException(name+" SHA-256 不匹配");
        return bytes;
    }

    static final class Models {
        final double[] cameras=new double[38];
        final byte[] geometry,detector,landmarks;
        Models(File dir,byte[] config)throws Exception{
            if(dir==null)throw new IOException("应用目录不可用");
            geometry=read(dir,"optical.bin",1072);
            ByteBuffer.wrap(geometry).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer().get(cameras);
            ByteBuffer helmet=ByteBuffer.wrap(config).order(ByteOrder.LITTLE_ENDIAN);
            for(int eye=0;eye<2;eye++){
                int base=304*eye;
                for(int k=0;k<4;k++)
                    if(cameras[eye*19+k]!=helmet.getDouble(base+80+8*k))throw new IOException("双目标定内参不一致");
                for(int k=0;k<3;k++)
                    if(cameras[eye*19+16+k]!=helmet.getDouble(base+208+32*k))throw new IOException("双目相机原点不一致");
            }
            try{
                detector=model(dir,"grayscale_detection_160x160.onnx",7299956,
                      "1f1a039a266e13dc186bb884430ebd9c8216bdda680ab08a533d4c671f27ed36");
                landmarks=model(dir,"grayscale_keypoint_jan18.onnx",3966382,
                      "40c0daa598cedb993b54fff17685231b7465d6db342656c401b01c2029efd1d5");
                System.loadLibrary("bare");
            }catch(UnsatisfiedLinkError e){throw new IOException("裸手推理库加载失败",e);}
        }
    }
    BareHands(File dir,byte[] config,BareView view) throws Exception {
        this(new Models(dir,config),view);
    }
    BareHands(Models models,BareView view)throws IOException{
        this.view=view;
        slots=new byte[view==null?2:1][Inputs.META];
        origin=new HandSync.CameraOrigin(models.geometry);
        handle=create(models.cameras,models.detector,models.landmarks);
        if(handle==0)throw new IOException("裸手模型初始化失败");
    }

    void submit(ByteBuffer frame,long ns,float[] camera) throws IOException {
        if(frame.getLong(0)!=ns || ns<=lastNs)throw new IOException("裸手 A 帧时间不匹配 "+ns);
        lastNs=ns;
        if(task!=null && task.isDone())await();
        if(task!=null && (view!=null || (previous!=null && !previous.isDone()))){
            busy++;
            return;
        }
        byte[] images=slots[slot];
        slot=(slot+1)%slots.length;
        ByteBuffer src=frame.duplicate();
        src.position(16);
        src.get(images);
        int skipped=busy;
        Future<?> before=previous=task;
        task=worker.submit(()->{
            // Single worker: the preceding task is complete. Propagate a
            // failure before touching its tracker or publishing another frame.
            if(before!=null)before.get();
            float[] body=camera==null?null:origin.body(camera);
            PoseFrame.Pose head=body==null?null:new PoseFrame.Pose(body[0],body[1],body[2],body[3],
                                                                    body[4],body[5],body[6]);
            long start=System.nanoTime();
            detect(handle,images,result,view==null,ns,body,stats);
            long cost=System.nanoTime()-start;
            totalCost+=cost;maxCost=Math.max(maxCost,cost);
            if(head!=null)withPose++;
            for(int h=0;h<2;h++){
                if(world[h]!=null && (result[h*STRIDE]!=3 || head==null))lost[h]++;
                world[h]=null;
                int base=h*STRIDE;
                if(result[base]==-1){
                    android.util.Log.w("Pulsar","裸手投影无效 behind camera channel="+h+" frameNs="+ns);
                }
                if(result[base]>=2)detections++;
                if(result[base]!=3 || head==null)continue;
                float[] points=new float[63];
                for(int j=0;j<21;j++){
                    int k=base+5+7*j;
                    PoseFrame.Pose p=head.compose(new PoseFrame.Pose(0,0,0,1,result[k],result[k+1],result[k+2]));
                    points[3*j]=p.x;points[3*j+1]=p.y;points[3*j+2]=p.z;
                }
                world[h]=points;
            }
            processed++;
            if(view==null){
                PoseBridge.skeleton(ns,world);
                if(world[0]!=null && world[1]!=null)both++;
                boolean first=false;
                for(int h=0;h<2;h++)if(world[h]!=null){
                    if(publishedHands[h]==0)first=true;
                    publishedHands[h]++;
                }
                if(processed%150==0 || first)logStats(skipped);
            }else view.show(images,result,world,head!=null,ns,cost,skipped);
            return null;
        });
    }

    void await() throws IOException {
        if(task==null)return;
        // A failed inference is reported once. Closing the worker must not report
        // the very same Future again as a second, independent release failure.
        try{task.get();task=previous=null;}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        catch(ExecutionException e){
            task=previous=null;
            throw new IOException("裸手推理失败 "+e.getCause(),e.getCause());
        }
    }

    String finish() throws IOException {
        await();
        if(processed==0)throw new IOException("未处理裸手 A 帧");
        return String.format(Locale.ROOT,"裸手追踪  处理 %d 帧 · 忙时未处理 %d 帧 · 有头姿 %d 帧 · 骨骼 %d 次",
                processed,busy,withPose,detections);
    }

    @Override public void close() throws IOException {
        worker.shutdown();
        boolean interrupted=false;
        try{
            while(!worker.isTerminated()){
                try{worker.awaitTermination(Long.MAX_VALUE,TimeUnit.NANOSECONDS);}
                catch(InterruptedException e){interrupted=true;}
            }
            await();
            if(view==null && processed>0)logStats(busy);
        }finally{
            destroy(handle);
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
}
