package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.util.ArrayList;

/** One .82 config followed by groups of HID reports and a complete A frame. */
final class StereoReplay {
    final byte[] config=new byte[0x27e0];
    final byte[] imu;
    final ByteBuffer[] frames;

    StereoReplay(DataInputStream in) throws IOException {
        if (in.readInt()!=0x50565237) throw new IOException("需要 PVR7 双目回放文件");
        in.readFully(config);
        ByteBuffer cfg=ByteBuffer.wrap(config).order(ByteOrder.LITTLE_ENDIAN);
        if (config[0x848]!=1 || config[0x849]!=1 || cfg.getInt(0x728)!=2 || cfg.getInt(8)!=2)
            throw new IOException("需要已分发的双目 SLAM 模式 2 配置");
        ArrayList<ByteBuffer> images=new ArrayList<>();
        ByteArrayOutputStream hid=new ByteArrayOutputStream();
        byte[] raw=new byte[Inputs.FRAME];
        Inputs.Stereo pair=new Inputs.Stereo();
        long prev=0;
        int high;
        while ((high=in.read())!=-1) {
            int reports=(high<<8)|in.readUnsignedByte();
            if (reports==0) throw new IOException("缺少 IMU");
            for (int i=0;i<reports;i++) {
                in.readFully(raw,0,Inputs.REPORT);
                hid.write(raw,0,Inputs.REPORT);
            }
            in.readFully(raw);
            pair.decode(raw);
            if (pair.flag!=0 || pair.timeNs<=prev || (prev!=0 && pair.timeNs-prev>10000000000L))
                throw new IOException("需要时序正确的 A 帧，帧 "+(images.size()+1));
            prev=pair.timeNs;
            ByteBuffer frame=ByteBuffer.allocateDirect(16+Inputs.META).order(ByteOrder.LITTLE_ENDIAN);
            frame.putLong(pair.timeNs).putInt(hid.size()/Inputs.REPORT*2).putInt(pair.exposureUs);
            frame.put(pair.left).put(pair.right);
            images.add(frame);
        }
        if (images.size()<2) throw new IOException("双目回放至少需要两帧");
        imu=Replay.packets(0,new ByteArrayInputStream(hid.toByteArray()));
        frames=images.toArray(new ByteBuffer[0]);
    }
}
