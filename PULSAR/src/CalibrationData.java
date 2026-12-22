package dev.pulsar.vr;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Selected .82 fields in the reassembled device payload. Keep wire coordinate order. */
final class CalibrationData {
    private static double[] vector(ByteBuffer b, int offset, int count) {
        double[] result=new double[count];
        for (int i=0;i<count;i++) {
            result[i]=b.getDouble(offset+i*8);
            if (!Double.isFinite(result[i])) throw new IllegalArgumentException("非有限标定值 @" + (offset+i*8));
        }
        return result;
    }
    static final class Camera {
        final double[] intrinsics, distortion, transform0, transform1;
        final double delay;
        Camera(ByteBuffer b,int base) {
            if (b.getInt(base+1)!=640 || b.getInt(base+5)!=480)
                throw new IllegalArgumentException("标定分辨率与 640×480 不符");
            delay=b.getDouble(base+30);
            if (!Double.isFinite(delay)) throw new IllegalArgumentException("相机时间偏移无效");
            intrinsics=vector(b,base+38,4);
            distortion=vector(b,base+72,8);
            transform0=vector(b,base+156,7);
            transform1=vector(b,base+212,7);
        }
    }

    // .82 SaveHand b351c..b3700. VrQuaterniond::inverted conjugates only.
    private static double[] runtimeTransform(double[] q) {
        double x=-q[0], y=-q[1], z=-q[2], w=q[3];
        double xx=x*(x+x), yy=y*(y+y), zz=z*(z+z);
        double xy=x*(y+y), xz=x*(z+z), yz=y*(z+z);
        double xw=(x+x)*w, yw=(y+y)*w, zw=(z+z)*w;
        double[] r={1-(yy+zz),xy-zw,xz+yw,
                    xy+zw,1-(xx+zz),yz-xw,
                    xz-yw,yz+xw,1-(xx+yy)};
        double[] result={x,y,z,w,0,0,0};
        for (int i=0;i<3;i++) {
            int k=i*3;
            double v=(-r[k])*q[4]+(-r[k+1])*q[5]+(-r[k+2])*q[6];
            if (!Double.isFinite(v)) throw new IllegalArgumentException("手柄外参变换溢出");
            result[4+i]=v;
        }
        return result;
    }

    final Camera[] cameras;
    final double[] handTransform, runtimeHandTransform, points, imuValues;
    final float rate0, rate1;

    CalibrationData(int id,byte[] payload) {
        // SaveHelmet b2e80 and SaveHand b3374 use object+0xc as payload origin.
        if (id!=0x81 && id!=0x82 && id!=0x83) throw new IllegalArgumentException("未知设备");
        int imu=id==0x81 ? 0x2a0 : 0x240;
        // GetImuPara reads two rates, six triples, a four-vector and four doubles.
        if (payload.length<imu+10+26*8) throw new IllegalArgumentException("标定数据不足 " + payload.length);
        ByteBuffer b=ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        if (id==0x81) {
            cameras=new Camera[]{new Camera(b,0x40),new Camera(b,0x170)};
            handTransform=null;
            runtimeHandTransform=null;
            points=null;
        } else {
            cameras=null;
            handTransform=vector(b,0x40,7);
            runtimeHandTransform=runtimeTransform(handTransform);
            points=vector(b,0x98,16*3);
        }
        rate0=b.getFloat(imu+1);
        rate1=b.getFloat(imu+5);
        if (!Float.isFinite(rate0) || !Float.isFinite(rate1)) throw new IllegalArgumentException("IMU 频率无效");
        // SaveHand b3778..b378c uses both signed integers from GetImuPara.
        if (id!=0x81 && ((int)rate0<11 || (int)rate1<11))
            throw new IllegalArgumentException("手柄 IMU 频率未通过原厂检查 " + rate0 + " / " + rate1);
        imuValues=vector(b,imu+10,26);
    }

    String summary() {
        StringBuilder result=new StringBuilder("\nIMU 频率字段 ").append(rate0).append(" / ").append(rate1);
        if (cameras!=null) {
            for (Camera c:cameras) result.append("\n640×480  内参 ").append(Arrays.toString(c.intrinsics))
                    .append("  时差 ").append(c.delay).append(" s");
        } else result.append("\n手柄运行时外参 (xyzw, t) ").append(Arrays.toString(runtimeHandTransform))
                .append("\n16 组三维点，首点 ").append(Arrays.toString(Arrays.copyOf(points,3)));
        return result.toString();
    }
}
