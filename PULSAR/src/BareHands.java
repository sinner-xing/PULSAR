package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.*;

// One owned pair. The SLAM thread never waits for a running inference.
final class BareHands implements AutoCloseable {
    private static native long create(double[] geometry,byte[] detector,byte[] keypoint) throws IOException;
    private static native void detect(long handle,byte[] images,float[] result) throws IOException;
    private static native void destroy(long handle);

    // Per channel: status (absent/rejected/2D/3D), then 21 x (u0,v0,u1,v1,x,y,z).
    static final int STRIDE=1+21*7;
    final float[] result=new float[2*STRIDE];
    final float[][] world=new float[2][];
    private final byte[] images=new byte[Inputs.META];
    private final HandSync.CameraOrigin origin;
    private final BareView view;
    private final long handle;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private Future<?> task;
    private int busy,processed,detections,withPose;
    private long lastNs;

    private static byte[] read(File dir,String name,int size) throws IOException {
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

    BareHands(File dir,byte[] config,BareView view) throws Exception {
        if(dir==null)throw new IOException("应用目录不可用");
        this.view=view;
        byte[] geometry=read(dir,"optical.bin",1072);
        origin=new HandSync.CameraOrigin(geometry);
        double[] cameras=new double[38];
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
            System.loadLibrary("bare");
            handle=create(cameras,
                model(dir,"grayscale_detection_160x160.onnx",7299956,
                      "1f1a039a266e13dc186bb884430ebd9c8216bdda680ab08a533d4c671f27ed36"),
                model(dir,"grayscale_keypoint_jan18.onnx",3966382,
                      "40c0daa598cedb993b54fff17685231b7465d6db342656c401b01c2029efd1d5"));
        }catch(UnsatisfiedLinkError e){throw new IOException("裸手推理库加载失败",e);}
        if(handle==0)throw new IOException("裸手模型初始化失败");
    }

    void submit(ByteBuffer frame,long ns,float[] camera) throws IOException {
        if(frame.getLong(0)!=ns || ns<=lastNs)throw new IOException("裸手 A 帧时间不匹配 "+ns);
        lastNs=ns;
        if(task!=null && !task.isDone()){busy++;return;}
        await();
        ByteBuffer src=frame.duplicate();
        src.position(16);
        src.get(images);
        int skipped=busy;
        task=worker.submit(()->{
            long start=System.nanoTime();
            detect(handle,images,result);
            long cost=System.nanoTime()-start;
            PoseFrame.Pose head=null;
            if(camera!=null){
                float[] b=origin.body(camera);
                head=new PoseFrame.Pose(b[0],b[1],b[2],b[3],b[4],b[5],b[6]);
                withPose++;
            }
            for(int h=0;h<2;h++){
                world[h]=null;
                int base=h*STRIDE;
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
            view.show(images,result,world,head!=null,ns,cost,skipped);
            return null;
        });
    }

    void await() throws IOException {
        if(task==null)return;
        try{task.get();}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        catch(ExecutionException e){throw new IOException("裸手推理失败 "+e.getCause(),e.getCause());}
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
        }finally{
            destroy(handle);
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
}
