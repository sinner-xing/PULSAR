package dev.pulsar.vr;

import java.nio.ByteBuffer;

// Body-local angular velocity, rad/s. Called under Live's monitor.
// The SLAM callback arrives one A frame after the prediction target.
// Only bridge that delay and the following A interval, never coast indefinitely.
final class GyroHead {
    private static final long WINDOW_NS=2_000_000_000L/15;
    final float[] pose=new float[7];
    private long anchor,previous;
    private long lastPeriodicNs;

    // The nominal eight 1 kHz reports can span more than 8 ms after a HID gap.
    // Use raw device time before the .82 float-seconds conversion.
    boolean periodicDue(long headNs){
        if(lastPeriodicNs!=0 && headNs-lastPeriodicNs<8_000_000L)return false;
        lastPeriodicNs=headNs;
        return true;
    }
    private double x,y,z,w,gx,gy,gz;

    void clear(){anchor=0;}

    void start(float[] body,long target,ByteBuffer packets,int reports){
        // Live stores acceleration then gyro, each a 40-byte packet.
        int capacity=packets.capacity()/80;
        int i=reports-1;
        while(i>=0 && reports-i<=capacity && packets.getLong(i%capacity*80)>target)i--;
        if(i<0 || reports-i>capacity || packets.getLong(i%capacity*80)!=target)
            throw new IllegalStateException("头姿预测目标缺少 IMU 样本 "+target);
        int p=i%capacity*80+64;
        gx=packets.getFloat(p);gy=packets.getFloat(p+4);gz=packets.getFloat(p+8);
        x=body[0];y=body[1];z=body[2];w=body[3];
        System.arraycopy(body,0,pose,0,7);
        anchor=previous=target;
        for(i++;i<reports;i++){
            p=i%capacity*80;
            step(packets.getLong(p),packets.getFloat(p+64),packets.getFloat(p+68),packets.getFloat(p+72));
        }
    }

    void step(long ns,float a,float b,float c){
        if(anchor==0)return;
        if(ns<=previous)throw new IllegalStateException("陀螺时间未递增 "+ns);
        if(ns-anchor>WINDOW_NS){clear();return;}
        double dt=(ns-previous)*.5e-9;
        double u=(gx+a)*dt,v=(gy+b)*dt,r=(gz+c)*dt;
        previous=ns;gx=a;gy=b;gz=c;
        double angle=Math.sqrt(u*u+v*v+r*r);
        if(angle==0)return;
        double scale=Math.sin(angle*.5)/angle, t=Math.cos(angle*.5);
        u*=scale;v*=scale;r*=scale;
        double nx=x*t+w*u+y*r-z*v,ny=y*t+w*v+z*u-x*r,nz=z*t+w*r+x*v-y*u;
        w=w*t-x*u-y*v-z*r;
        x=nx;y=ny;z=nz;
        pose[0]=(float)x;pose[1]=(float)y;pose[2]=(float)z;pose[3]=(float)w;
    }

    long time(){return anchor==0?0:previous;}
}
