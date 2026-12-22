package dev.pulsar.vr;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import static dev.pulsar.vr.PoseFrame.Pose;

// The HID and B workers share this session. Each controller has its own IMU clock.
final class GyroHands {
    private static final long WINDOW=2_000_000_000L/15; // same two A periods as GyroHead
    private static final class Rate {
        final long ns;
        final double x,y,z;
        Rate(long ns,float[] m,Pose thi){
            this.ns=ns;
            // Express IMU rates in model coordinates before applying the grip calibration.
            double a=m[3],b=m[4],c=m[5];
            double u=2*(thi.qy*c-thi.qz*b),v=2*(thi.qz*a-thi.qx*c),r=2*(thi.qx*b-thi.qy*a);
            x=a+thi.qw*u+thi.qy*r-thi.qz*v;
            y=b+thi.qw*v+thi.qz*u-thi.qx*r;
            z=c+thi.qw*r+thi.qx*v-thi.qy*u;
        }
    }
    static final class Slot {
        final Pose thi;
        final ArrayDeque<Rate> samples=new ArrayDeque<>();
        Pose pose;
        Pose from,to;
        long moveStart,span;
        long lastReport;
        Slot(ByteBuffer config,int slot){
            config.position(0x1060+slot*0xc18);
            thi=new Pose((float)config.getDouble(),(float)config.getDouble(),
                         (float)config.getDouble(),(float)config.getDouble(),0,0,0);
        }
        // Integrate only the part of the first interval after the .82 target.
        private void rotate(Rate a,Rate b,long start){
            double f=(double)(b.ns-start)/(b.ns-a.ns),dt=(b.ns-start)*1e-9;
            double x=(b.x+(a.x-b.x)*f*.5)*dt;
            double y=(b.y+(a.y-b.y)*f*.5)*dt;
            double z=(b.z+(a.z-b.z)*f*.5)*dt;
            double angle=Math.sqrt(x*x+y*y+z*z);
            if(angle==0)return;
            double k=Math.sin(angle*.5)/angle;
            pose=pose.compose(new Pose((float)(x*k),(float)(y*k),(float)(z*k),
                                      (float)Math.cos(angle*.5),0,0,0));
        }
        boolean sample(long now,long us,float[] axes){
            Rate prev=samples.peekLast();
            long t=us*1000;
            if(prev!=null && t==prev.ns)return false;
            if(t==0 || (prev!=null && t<prev.ns)){
                boolean active=pose!=null;
                pose=null;
                return active;
            }
            Rate next=new Rate(t,axes,thi);
            samples.add(next);
            lastReport=now;
            // H 1556b0 accepts at most 0.5 s of prediction history.
            while(t-samples.peekFirst().ns>500_000_000L)samples.remove();
            if(pose==null)return false;
            if(t-prev.ns>WINDOW)pose=null;
            else {
                rotate(prev,next,prev.ns);
            }
            return true;
        }
        // Advance only within the measured .82 common-to-IMU prediction interval.
        // Rotation is already integrated up to this hand's latest report.
        // Both hands share the HID report clock. Never integrate a repeated gyro sample.
        void translate(long t){
            if(pose==null || to==null)return;
            float f=Math.min(1f,(float)(t-moveStart)/span);
            // Reach the same endpoint with zero final speed and no extrapolation.
            f=f+f*f*(1-f);
            pose=new Pose(pose.qx,pose.qy,pose.qz,pose.qw,
                from.x+(to.x-from.x)*f,from.y+(to.y-from.y)*f,from.z+(to.z-from.z)*f);
        }
        void update(PoseFrame.Hand hand,Pose model,long lead,long now){
            if(!hand.valid){
                // Keep only an already tracked origin. The HID samples still turn it
                // after the optical tracker resets. Never start a hand from IMU alone.
                to=null;
                if(pose!=null){
                    // No optical quaternion replaces accumulated float roundoff here.
                    float x=pose.qx,y=pose.qy,z=pose.qz,w=pose.qw;
                    float n=(float)Math.sqrt(x*x+y*y+z*z+w*w);
                    pose=new Pose(x/n,y/n,z/n,w/n,pose.x,pose.y,pose.z);
                }
                return;
            }
            track(model,Math.round(hand.startSeconds*1e9)+lead,
                  hand.predictedWorld,Math.round(hand.endSeconds*1e9),now);
        }
        void track(Pose model,long target,Pose endpoint,long end,long now){
            translate(now);
            Pose previous=pose;
            anchor(model,target);
            if(model==null || endpoint==null){
                to=null;
                return;
            }
            if(end<target)throw new IllegalStateException("手柄末端早于共同预测时刻");
            if(end==target){
                to=null;
                return;
            }
            from=previous!=null && to!=null?previous:model;
            to=endpoint;
            moveStart=now;
            span=end-target;
            translate(moveStart);
        }
        void anchor(Pose model,long target){
            pose=model;
            if(model==null)return;
            if(samples.isEmpty() || samples.peekFirst().ns>target || samples.peekLast().ns<target)
                throw new IllegalStateException("手柄预测目标缺少 IMU 覆盖 "+target);
            Rate prev=null;
            for(Rate r:samples){
                if(r.ns>target)rotate(prev,r,Math.max(target,prev.ns));
                prev=r;
            }
        }
    }

    private final Slot left,right;
    private long lastFrame,now;
    GyroHands(byte[] config){
        ByteBuffer b=ByteBuffer.wrap(config).order(ByteOrder.LITTLE_ENDIAN);
        left=new Slot(b,0);
        right=new Slot(b,1);
    }
    synchronized void imu(Inputs.Imu m){
        boolean dirty=false;
        now=m.headNs;
        if(m.hands.length==2){
            dirty|=left.sample(now,m.handUs[0],m.hands[0]);
            dirty|=right.sample(now,m.handUs[1],m.hands[1]);
        }
        if(left.pose!=null && (now-left.lastReport>WINDOW || now-lastFrame>WINDOW)){
            left.pose=null;dirty=true;
        }
        if(right.pose!=null && (now-right.lastReport>WINDOW || now-lastFrame>WINDOW)){
            right.pose=null;dirty=true;
        }
        if(dirty){
            left.translate(now);
            right.translate(now);
            PoseBridge.publishHandRotation(now,left.pose,right.pose);
        }
    }
    synchronized void frame(PoseFrame f){
        PoseFrame.Prediction p=f.prediction;
        if(p==null){
            left.pose=right.pose=null;
            PoseBridge.publishFrame(f,f.model1.valid?f.model1.world:null,
                                      f.model2.valid?f.model2.world:null);
            return;
        }
        long lead=p.deviceNs-f.deviceNs;
        left.update(f.model1,p.model1,lead,now);
        right.update(f.model2,p.model2,lead,now);
        lastFrame=now;
        PoseBridge.publishFrame(f,left.pose,right.pose);
    }
    synchronized void invalidate(long ns){
        left.pose=right.pose=null;
        PoseBridge.invalidateHands(ns);
    }
}
