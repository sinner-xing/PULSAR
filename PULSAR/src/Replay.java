package dev.pulsar.vr;

import java.io.*;
import java.util.Arrays;

/** Same decoders on desktop and Android. File boundaries are explicit. */
public final class Replay {
    static String frames(InputStream stream) throws IOException {
        DataInputStream in = new DataInputStream(stream);
        byte[] raw = new byte[Inputs.FRAME];
        Inputs.Stereo f = new Inputs.Stereo();
        long prev=0;
        int a=0,b=0,pcReject=0;
        int first;
        while ((first=in.read())!=-1) {
            raw[0]=(byte)first;
            in.readFully(raw,1,raw.length-1);
            f.decode(raw);
            if (f.timeNs<=prev || (prev!=0 && f.timeNs-prev>10000000000L))
                throw new IOException("图像时序异常，帧 " + (a+b+1));
            if (f.flag==0) a++; else b++;
            if (f.flag>1 || f.timeNs<1000000) pcReject++;
            prev=f.timeNs;
        }
        if (prev==0) throw new EOFException("空图像文件");
        return "Android 常规 A/B " + a + "/" + b + "，PC 标志或时间下限不符 " + pcReject
             + "\n末帧 " + prev + " ns，曝光 " + f.exposureUs + " μs，原索引 " + f.rawIndex;
    }

    static String hid(InputStream stream) throws IOException {
        DataInputStream in = new DataInputStream(stream);
        int count=0, stale=0, handReports=0;
        long prev=0, prevSlam=0, maxError=0;
        int collapsed=0;
        long[] lastHand=new long[2];
        int[] zero=new int[2], duplicate=new int[2], reverse=new int[2], gap=new int[2];
        Inputs.Imu imu=null;
        Inputs.Calibration[] cal = new Inputs.Calibration[256];
        StringBuilder details = new StringBuilder();
        byte[] raw = new byte[Inputs.REPORT];
        int first;
        while ((first=in.read())!=-1) {
            raw[0]=(byte)first;
            in.readFully(raw,1,raw.length-1);
            count++;
            int cmd=raw[0x30]&255, id=raw[0x2d]&255;
            if (cmd==0x29 || cmd==0x2a) {
                if (cmd==0x2a) {
                    byte[] hash = new Inputs.Calibration(id).hash(raw);
                    details.append("\n设备 ").append(Integer.toHexString(id)).append(" 哈希字段 ").append(hash.length).append(" B");
                } else {
                    if (cal[id]==null) cal[id]=new Inputs.Calibration(id);
                    cal[id].add(raw);
                }
            }
            if ((cmd==0x29 || cmd==0x2a) && (raw[0x14]!=0 || raw[0x1b]!=1)) {
                details.append("\n包 ").append(count).append(" 无有效头显类型");
                continue;
            }
            imu=new Inputs.Imu(raw);
            if (imu.headNs<=prev) stale++;
            long stamp=imu.slamNs();
            if (prev!=0 && imu.headNs>prev && stamp==prevSlam) collapsed++;
            maxError=Math.max(maxError,Math.abs(stamp-imu.headNs));
            prevSlam=stamp;
            prev=imu.headNs;
            if (imu.hands.length==2) {
                handReports++;
                for (int s=0;s<2;s++) {
                    long now=imu.controllerNs(s);
                    if (now==0) zero[s]++;
                    else if (lastHand[s]!=0) {
                        long delta=now-lastHand[s];
                        if (delta==0) duplicate[s]++;
                        else if (delta<0) reverse[s]++;
                        else if (delta>15000000L) gap[s]++;
                    }
                    lastHand[s]=now;
                }
            }
        }
        if (count==0) throw new EOFException("空报告文件");
        for (int i=0;i<cal.length;i++) if (cal[i]!=null) {
            byte[] payload=cal[i].finish();
            details.append("\n设备 ").append(Integer.toHexString(i)).append(" 标定拼包 ")
                .append(payload.length).append(" B，未校验哈希")
                .append(new CalibrationData(i,payload).summary());
        }
        if (imu!=null) details.append("\n末次头显 ").append(prev).append(" ns\n").append(Arrays.toString(imu.head))
                .append("\n同包手柄时间 (s) ").append(Arrays.toString(imu.handSeconds));
        if (imu!=null) details.append("\nSLAM 转换后相邻递增时间合并 ").append(collapsed)
                .append("，最大绝对误差 ").append(maxError).append(" ns");
        if (handReports>0) for (int s=0;s<2;s++)
            details.append("\n槽 ").append(s).append(" 零时间 ").append(zero[s])
                .append("，重复 ").append(duplicate[s]).append("，倒退 ").append(reverse[s])
                .append("，间隔 >15 ms ").append(gap[s]);
        return "报告 " + count + "，头显时间非递增 " + stale + "，含双槽 " + handReports + details;
    }

    // Strict, aligned IMU recordings. Each output record is timestamp LE64 + body.
    static byte[] packets(int module,InputStream stream) throws IOException {
        if (module<0 || module>2) throw new IllegalArgumentException("未知算法");
        DataInputStream in=new DataInputStream(stream);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] raw=new byte[Inputs.REPORT];
        long head=0, slam=0;
        long[] hands=new long[2];
        int first, n=0;
        while ((first=in.read())!=-1) {
            raw[0]=(byte)first;
            in.readFully(raw,1,raw.length-1);
            Inputs.Imu imu=new Inputs.Imu(raw);
            n++;
            if (imu.headNs<=head) throw new IOException("头显时间非递增，包 "+n);
            head=imu.headNs;
            if (module!=0 && imu.hands.length!=2) throw new IOException("缺少手柄双槽，包 "+n);
            if (module==0 && imu.slamNs()<=slam) throw new IOException("SLAM 转换时间非递增，包 "+n);
            if (module==0) slam=imu.slamNs();
            for (int i=0;i<2;i++) {
                long time=module==0 ? slam : imu.controllerNs(i);
                if (module!=0) {
                    if (time<=hands[i]) throw new IOException("手柄时间无效或非递增，包 "+n+" 槽 "+i);
                    hands[i]=time;
                }
                for (int j=0;j<8;j++) out.write((int)(time >>> (8*j)));
                out.write(module==0 ? imu.slamBody(i) : module==1 ? imu.opticalBody(i) : imu.orientationBody(i));
            }
        }
        if (n==0) throw new EOFException("空 IMU 文件");
        return out.toByteArray();
    }

    public static void main(String[] args) throws IOException {
        if (args.length!=2 || !("hid".equals(args[0]) || "frames".equals(args[0])))
            throw new IllegalArgumentException("Replay hid|frames FILE");
        try (InputStream in=new BufferedInputStream(new FileInputStream(args[1]))) {
            System.out.println("hid".equals(args[0]) ? hid(in) : frames(in));
        }
    }
}
