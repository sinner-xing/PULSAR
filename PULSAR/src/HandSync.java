package dev.pulsar.vr;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;

// The HID and SLAM threads publish immutable samples. Only HandRun consumes them.
final class HandSync {
    // .82 reports camera 0 in world space. HandFit uses the helmet body.
    static final class CameraOrigin {
        private final double x,y,z,w,tx,ty,tz;
        CameraOrigin(byte[] geometry)throws IOException{
            ByteBuffer b=ByteBuffer.wrap(geometry).order(ByteOrder.LITTLE_ENDIAN);
            b.position(96);
            x=-b.getDouble();y=-b.getDouble();z=-b.getDouble();w=b.getDouble();
            tx=b.getDouble();ty=b.getDouble();tz=b.getDouble();
            if(!(Math.abs(x*x+y*y+z*z+w*w-1)<=.001&&Double.isFinite(tx)&&Double.isFinite(ty)&&Double.isFinite(tz)))
                throw new IOException("首相机外参无效");
        }
        PoseFrame.Pose cameraInBody(){
            return new PoseFrame.Pose((float)-x,(float)-y,(float)-z,(float)w,(float)tx,(float)ty,(float)tz);
        }
        // Rwb = Rwc Rbc^T, pwb = pwc - Rwb tbc. Never modify a queued SLAM pose.
        float[] body(float[] camera){
            double a=camera[0],b=camera[1],c=camera[2],d=camera[3];
            float[] p=new float[7];
            p[0]=(float)(d*x+w*a+(b*z-c*y));
            p[1]=(float)(d*y+w*b+(c*x-a*z));
            p[2]=(float)(d*z+w*c+(a*y-b*x));
            p[3]=(float)(d*w-(a*x+b*y+c*z));
            a=p[0];b=p[1];c=p[2];d=p[3];
            double u=2*(b*tz-c*ty),v=2*(c*tx-a*tz),r=2*(a*ty-b*tx);
            p[4]=(float)(camera[4]-(tx+d*u+b*r-c*v));
            p[5]=(float)(camera[5]-(ty+d*v+c*u-a*r));
            p[6]=(float)(camera[6]-(tz+d*r+a*v-b*u));
            return p;
        }
    }
    static final class Head {
        final long ns,targetNs;
        final float[] v,future;
        Head(long ns,float[] v,long targetNs,float[] future){
            this.ns=ns;this.v=v;this.targetNs=targetNs;this.future=future;
        }
    }
    private final ConcurrentLinkedQueue<Head> poses=new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<Inputs.Imu> reports=new ConcurrentLinkedQueue<>();
    final ArrayDeque<Inputs.Imu> samples=new ArrayDeque<>();
    private Head a,b;
    final double[] acc=new double[3];
    int prepare(long ns)throws IOException{
        int ready=bracket(ns);
        if(ready==0||samples.isEmpty()||samples.getLast().headNs<ns)return 0;
        if(ready<0||ns<=samples.peek().headNs)return -1;
        acc[0]=acc[1]=acc[2]=0;
        int count=0;
        for(Inputs.Imu m:samples){
            if(m.headNs>=ns)break;
            for(int k=0;k<3;k++)acc[k]+=m.head[k];
            count++;
        }
        for(int k=0;k<3;k++)acc[k]/=count;
        return 1;
    }
    void consume(long ns){
        while(!samples.isEmpty()&&samples.peek().headNs<ns)samples.remove();
    }
    final float[] head=new float[7];
    void pose(long ns,float[] v,long targetNs,float[] future){poses.add(new Head(ns,v,targetNs,future));}
    Head closingHead(){return b;}
    private boolean ended;
    synchronized void imu(Inputs.Imu m){
        reports.add(m);
        notifyAll();
    }
    synchronized boolean awaitReport(long deadline)throws InterruptedException{
        while(reports.isEmpty()&&!ended){
            long remaining=deadline-System.nanoTime();
            if(remaining<=0)return false;
            wait(remaining/1_000_000L,(int)(remaining%1_000_000L));
        }
        return !reports.isEmpty() && System.nanoTime()<deadline;
    }
    synchronized void endReports(){ended=true;notifyAll();}

    // -1 before the first valid A pose, 0 awaiting a bracket, 1 interpolated.
    int bracket(long ns)throws IOException{
        if(a==null)a=poses.poll();
        if(a==null)return 0;
        if(ns<a.ns)return -1;
        for(;;){
            if(b==null)b=poses.poll();
            if(b==null)return 0;
            if(b.ns<=a.ns)throw new IOException("SLAM 位姿时间倒退");
            if(ns<=b.ns)break;
            a=b;b=null;
        }
        double f=(double)(ns-a.ns)/(b.ns-a.ns),dot=0,norm=0;
        for(int i=0;i<4;i++)dot+=(double)a.v[i]*b.v[i];
        for(int i=0;i<7;i++){
            head[i]=(float)((1-f)*a.v[i]+(i<4&&dot<0?-f:f)*b.v[i]);
            if(i<4)norm+=(double)head[i]*head[i];
        }
        norm=Math.sqrt(norm);
        if(!(norm>0))throw new IOException("SLAM 插值四元数无效");
        for(int i=0;i<4;i++)head[i]/=norm;
        return 1;
    }
}
