package dev.pulsar.vr;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

// .82 SaveHelmet -> VrConfiguration. Offsets are relative to the callback prefix.
// The same two cameras and IMU occur in both SLAM and controller configuration.
final class KitConfig {
    final byte[] helmet;
    final byte[] optical=new byte[1072];

    private static double[] rotation(double[] q,int offset)throws IOException{
        double x=q[offset],y=q[offset+1],z=q[offset+2],w=q[offset+3];
        double xx=x*x,yy=y*y,zz=z*z,ww=w*w;
        if(!(Math.abs(Math.sqrt(xx+yy+zz+ww)-1)<=.001))throw new IOException("标定旋转四元数无效");
        return new double[]{
            ww+xx-yy-zz,2*(x*y-z*w),2*(x*z+y*w),
            2*(x*y+z*w),ww-xx+yy-zz,2*(y*z-x*w),
            2*(x*z-y*w),2*(y*z+x*w),ww-xx-yy+zz};
    }
    private static float checked(double x)throws IOException{
        if(!Float.isFinite((float)x))throw new IOException("标定数值无效");
        return (float)x;
    }
    private static void imu(ByteBuffer out,double[] v,int i)throws IOException{
        // Upper-triangular scale/misalignment matrix M. Bias = -inverse(M) * b.
        double a=v[i+3],b=v[i+4],c=v[i+5],d=v[i+6],e=v[i+7],f=v[i+8];
        double[] m={a,a*d,a*e,0,b,b*f,0,0,c};
        if(i==9){
            // Express accelerometer correction in the gyroscope frame.
            double[] r=rotation(v,18);
            for(int row=0;row<3;row++)for(int col=0;col<3;col++)
                out.putFloat(checked(r[row]*m[col]+r[3+row]*m[3+col]+r[6+row]*m[6+col]));
        }else for(double value:m)out.putFloat(checked(value));
        double z=-v[i+2]/c,y=-v[i+1]/b-f*z,x=-v[i]/a-d*y-e*z;
        out.putFloat(checked(x)).putFloat(checked(y)).putFloat(checked(z));
    }
    KitConfig(byte[] payload,byte[] template,byte[] leds)throws IOException{
        if(template.length!=0x27e0||template[0x728]!=2||template[0x848]!=1||template[0x849]!=1||leds.length!=768)
            throw new IOException("原厂标定模板错误");
        CalibrationData data=new CalibrationData(129,payload);
        helmet=template.clone();
        ByteBuffer raw=ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer cfg=ByteBuffer.wrap(helmet).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer geo=ByteBuffer.wrap(optical).order(ByteOrder.LITTLE_ENDIAN);
        for(int eye=0;eye<2;eye++){
            int src=64+304*eye,base=0x10+0x130*eye;
            CalibrationData.Camera cam=data.cameras[eye];
            if((raw.get(src)&255)!=eye)throw new IOException("相机编号错误，期望 "+eye+"，收到 "+(raw.get(src)&255));
            // Par-CG012 units report either model 1 or 2. Preserve the device value in both camera blocks.
            int distortionModel=raw.get(src+71)&255;
            if(distortionModel!=1 && distortionModel!=2)
                throw new IOException("相机 "+eye+" 的畸变模型不支持："+distortionModel);
            if(!(cam.intrinsics[0]>0 && cam.intrinsics[1]>0))throw new IOException("相机焦距无效");
            float fps=raw.getFloat(src+9);
            if(!(fps>0 && fps==(int)fps))throw new IOException("相机帧率无效");
            cfg.putFloat(base+0x14,fps);
            for(int j=0;j<4;j++)cfg.putDouble(base+0x18+8*j,checked(raw.getFloat(src+140+4*j)));
            cfg.position(base+0x40);
            for(double v:cam.intrinsics){cfg.putDouble(v);geo.putDouble(v);}
            cfg.putInt(raw.get(src+70)&255).putInt(distortionModel);
            for(int j:new int[]{0,1,2,5,6,7,3,4})cfg.putDouble(cam.distortion[j]);
            for(double v:cam.distortion)geo.putDouble(v);
            for(double v:cam.transform0)geo.putDouble(v);
            double[] r=rotation(cam.transform0,0);
            rotation(cam.transform1,0);
            for(int j=0;j<3;j++){
                for(int k=0;k<3;k++)cfg.putDouble(r[3*j+k]);
                cfg.putDouble(cam.transform0[4+j]);
            }
            double readout=raw.getDouble(src+14);
            if(!Double.isFinite(readout))throw new IOException("相机读出时间无效");
            cfg.putDouble(base+0x128,readout);
        }
        geo.put(leds);
        System.arraycopy(helmet,0x10,helmet,0x20b8,0x260);
        double shift=raw.getDouble(64+22);
        if(!Double.isFinite(shift))throw new IOException("相机时间偏移无效");
        cfg.putDouble(0x4e8,data.cameras[0].delay).putDouble(0x4f0,shift);
        cfg.position(0x578);
        cfg.putInt(raw.get(681)&255);
        imu(cfg,data.imuValues,9);
        imu(cfg,data.imuValues,0);
        cfg.position(0x5e0);
        for(int j:new int[]{22,24,23,25})cfg.putDouble(data.imuValues[j]);
        System.arraycopy(helmet,0x4d0,helmet,0x2358,0x130);
        // .82 keeps the SLAM sample rates in the template and writes aFPS/gFPS
        // to the controller copy only.
        if(data.rate0<=0||data.rate1<=0)throw new IOException("头显 IMU 频率无效");
        cfg.putFloat(0x2364,data.rate1).putFloat(0x2368,data.rate0);
    }
}
