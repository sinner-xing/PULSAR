package dev.pulsar.vr;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One B-time SLAM-world snapshot. Model numbers do not imply physical handedness. */
public final class PoseFrame {
    public final long deviceNs;
    public final Pose head;
    public final Hand model1,model2;
    /** Null if the closing A frame did not yield a valid SLAM prediction. */
    public final Prediction prediction;

    /** SLAM keeps its A target. Each controller observation has its own hand target. */
    public static final class Prediction {
        public final long deviceNs,handNs;
        public final Pose head,model1,model2;
        private Prediction(long ns,long handNs,float[] h,ByteBuffer b){
            this.handNs=handNs;
            deviceNs=ns;
            head=new Pose(h[0],h[1],h[2],h[3],h[4],h[5],h[6]);
            model1=target(b,192);
            model2=target(b,224);
        }
        // No hand estimate outside its IMU coverage or without active tracking.
        private static Pose target(ByteBuffer b,int offset){
            if(b.getInt(offset+28)==0)return null;
            b.position(offset);
            return new Pose(b);
        }
    }

    /** Local to SLAM world rotation (xyzw) and position in metres. */
    public static final class Pose {
        public final float qx,qy,qz,qw,x,y,z;
        Pose(float a,float b,float c,float d,float x,float y,float z){
            double norm=(double)a*a+(double)b*b+(double)c*c+(double)d*d;
            if(!(Math.abs(norm-1)<=.001&&Float.isFinite(x)&&Float.isFinite(y)&&Float.isFinite(z)))
                throw new IllegalArgumentException("无效的 6DoF 位姿");
            qx=a;qy=b;qz=c;qw=d;
            this.x=x;this.y=y;this.z=z;
        }
        private Pose(ByteBuffer b){
            this(b.getFloat(),b.getFloat(),b.getFloat(),b.getFloat(),b.getFloat(),b.getFloat(),b.getFloat());
        }
        Pose compose(Pose p){
            float a=2*(qy*p.z-qz*p.y),b=2*(qz*p.x-qx*p.z),c=2*(qx*p.y-qy*p.x);
            return new Pose(qw*p.qx+qx*p.qw+qy*p.qz-qz*p.qy,
                qw*p.qy+qy*p.qw+qz*p.qx-qx*p.qz,
                qw*p.qz+qz*p.qw+qx*p.qy-qy*p.qx,
                qw*p.qw-qx*p.qx-qy*p.qy-qz*p.qz,
                x+p.x+qw*a+qy*c-qz*b,y+p.y+qw*b+qz*a-qx*c,z+p.z+qw*c+qx*b-qy*a);
        }
        private void append(StringBuilder s){
            s.append(' ').append(qx).append(' ').append(qy).append(' ').append(qz).append(' ').append(qw)
             .append(' ').append(x).append(' ').append(y).append(' ').append(z);
        }
    }

    public static final class Hand {
        public final boolean active,valid;
        public final int loss;
        /** Null before initialization or after reset. During loss, check valid separately. */
        public final Pose world;
        /** Independent IMU endpoint estimate, null when no prediction was made. */
        public final Pose predictedWorld;
        public final double dtSeconds,startSeconds,endSeconds;
        private final Pose relative;

        private Hand(Pose head,ByteBuffer b,int offset){
            b.position(offset);
            active=b.getInt()!=0;
            valid=b.getInt()!=0;
            loss=b.getInt();
            relative=active?new Pose(b):null;
            world=active?head.compose(relative):null;
            b.position(offset+40);
            dtSeconds=b.getDouble();
            startSeconds=b.getDouble();
            endSeconds=b.getDouble();
            boolean predicted=b.getInt(offset+92)!=0;
            if((valid&&!active)||!Double.isFinite(dtSeconds)||
                    (predicted&&!(active&&Double.isFinite(endSeconds)&&endSeconds>startSeconds&&endSeconds-startSeconds<=.5)))
                throw new IllegalArgumentException("手柄状态或预测时间无效 model="+(offset/96+1)
                        +" active="+active+" valid="+valid+" loss="+loss+" dt="+dtSeconds
                        +" predicted="+predicted+" start="+startSeconds+" end="+endSeconds);
            predictedWorld=predicted?new Pose(b):null;
        }
        private void append(StringBuilder s,long ns,int model){
            s.append(ns).append(' ').append(model).append(' ').append(active?1:0)
                .append(' ').append(valid?1:0).append(' ').append(loss);
            if(active)relative.append(s);
            s.append(' ').append(dtSeconds).append(' ').append(predictedWorld!=null?1:0);
            if(active)s.append(' ').append(startSeconds).append(' ').append(endSeconds);
            if(predictedWorld!=null)predictedWorld.append(s);
            s.append('\n');
        }
    }

    PoseFrame(long ns,float[] h,ByteBuffer output,long targetNs,float[] future){
        this(ns,h,output,targetNs,future,targetNs);
    }
    PoseFrame(long ns,float[] h,ByteBuffer output,long targetNs,float[] future,long handNs){
        if(ns<=0||h.length!=7||output.capacity()!=256)throw new IllegalArgumentException("位姿帧输入错误");
        deviceNs=ns;
        head=new Pose(h[0],h[1],h[2],h[3],h[4],h[5],h[6]);
        ByteBuffer b=output.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        model1=new Hand(head,b,0);
        model2=new Hand(head,b,96);
        if(future!=null&&(handNs<=ns||handNs>targetNs||future.length!=7))throw new IllegalArgumentException("共同预测时刻或头姿无效");
        prediction=future==null?null:new Prediction(targetNs,handNs,future,b);
    }
    void appendFusion(StringBuilder rows){
        model1.append(rows,deviceNs,1);
        model2.append(rows,deviceNs,2);
    }
}
