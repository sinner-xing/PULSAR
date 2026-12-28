package dev.pulsar.vr;

import java.io.*;
import java.nio.*;
import java.util.Arrays;

/** Decoders for assembled runtime buffers, independent of USB packet boundaries. */
final class Inputs {
    static final int FRAME = 1280 * 481, META = 1280 * 480;
    static final int REPORT = 128;

    static final class Stereo {
        final byte[] left = new byte[640*480], right = new byte[640*480];
        long timeNs;
        int exposureUs, rawIndex, flag;

        void decode(byte[] data) {
            if (data.length != FRAME) throw new IllegalArgumentException("需要完整的 1280×481 灰度帧");
            ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            long t = b.getLong(META);
            if (t <= 0) throw new IllegalArgumentException("图像时间无效");
            timeNs = t;
            exposureUs = b.getShort(META + 0x16) & 65535;
            rawIndex = b.getShort(META + 0x12) & 65535;
            flag = data[META + 0x1c] & 255;
            for (int row=0; row<480; row++) {
                System.arraycopy(data, row*1280, left, row*640, 640);
                System.arraycopy(data, row*1280+640, right, row*640, 640);
            }
        }
    }

    static final class Imu {
        final long headNs;
        long arrivalNs; // Live HID receipt, the same monotonic clock as a B frame.
        final float[] head = new float[6];
        final float[][] hands;
        final float[] handSeconds;
        final long[] handUs;
        int aheadMask; // Per-slot bridge clock discontinuities. Preserve raw handUs.

        // .82 bc360, c09e8, c0a80. Keep the float rounding before widening.
        double headSeconds() { return headNs / 1e9f; }
        long slamNs() { return (long)(headSeconds()*1e9); }

        byte[] slamBody(int type) {
            if (type!=0 && type!=1) throw new IllegalArgumentException("头显 IMU 类型错误");
            ByteBuffer b=ByteBuffer.allocate(0x20).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(type).putDouble(8,headSeconds());
            for (int i=0;i<3;i++) b.putFloat(16+i*4,head[type*3+i]);
            return b.array();
        }

        long controllerNs(int slot) { return (long)(handSeconds[slot]*1e9); }

        // .82 c574c and f5c98. Slot numbers are ASCII, not physical handedness.
        byte[] opticalBody(int slot) {
            ByteBuffer b=ByteBuffer.allocate(0x38).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte)1).put((byte)('0'+slot)).putLong(8,controllerNs(slot));
            for (int i=0;i<6;i++) b.putFloat(16+i*4,hands[slot][i]);
            b.putFloat(40,1f).putFloat(44,0f).putFloat(48,0f).putFloat(52,0f);
            return b.array();
        }

        byte[] orientationBody(int slot) {
            ByteBuffer b=ByteBuffer.allocate(0x30).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte)1).put((byte)('0'+slot));
            b.putFloat(4,(float)(handSeconds[slot]*1000.0)).putFloat(8,25f);
            for (int i=0;i<9;i++) b.putFloat(12+i*4,hands[slot][i]);
            return b.array();
        }

        boolean awaitingFirstHand(int slot,long lastUs)throws IOException{
            if(handUs[slot]>0)return false;
            if(lastUs==0&&handUs[slot]==0){
                int k=0;
                while(k<6&&hands[slot][k]==0)k++;
                if(k==6)return true;
            }
            throw new IOException("手柄 IMU 时间无效 "+slot+" "+handUs[slot]+" 上次 "+lastUs);
        }

        // SDK .82 CreateVControlInfo (bc218): battery level for each 36-byte slot.
        static int battery(byte[] raw,int slot) {
            if(raw[0x30]!=0x20)return -1;
            int level=raw[0x49+0x24*slot]&255;
            return level<=100?level:-1;
        }

        Imu(byte[] raw) {
            if (raw.length != REPORT || raw[0x14]!=0 || raw[0x1b]!=1)
                throw new IllegalArgumentException("报告长度或头显 IMU 类型不匹配");
            ByteBuffer b = ByteBuffer.wrap(raw);
            headNs = b.getLong(12);
            if (headNs <= 0) throw new IllegalArgumentException("头显时间无效");
            // R bc334. Preserve both multiplications at float precision.
            for (int i=0; i<6; i++) {
                int base = i<3 ? 0x15 : 0x1c;
                int axis = i%3;
                int value = b.getShort(base + (axis==0 ? 2 : axis==1 ? 0 : 4));
                if (axis==0) value = -value;
                head[i] = i<3 ? value*Float.intBitsToFloat(0x397fda40)*9.8f
                              : value*0.07f*Float.intBitsToFloat(0x3c8efa35);
            }
            // V 06B3C2 and R bc0c4. Do not label slots as left/right.
            int slots = raw[0x30]==0x20 ? 2 : 0;
            hands = new float[slots][9];
            handSeconds = new float[slots];
            handUs = new long[slots];
            for (int s=0; s<slots; s++) {
                int off = 0x24*s;
                long us=b.order(ByteOrder.BIG_ENDIAN).getInt(off+0x32)&0xffffffffL;
                float t=us/1e6f;
                int scale = raw[off+0x48]&255;
                handUs[s]=scale==0?us:us*scale;
                handSeconds[s] = scale==0 ? t : t*scale;
                b.order(ByteOrder.LITTLE_ENDIAN);
                for (int i=0; i<9; i++) {
                    short v = b.getShort(off+0x36+2*i);
                    hands[s][i] = i<6 ? v*Float.intBitsToFloat(i<3 ? 0x3b9ce80b : 0x3b0ba054)
                                      : ((v&65535)-32767)*100f/1024f;
                }
            }
        }
    }

    // R b4e0c, b50a0. Raw hash bytes and assembled payload are not a VrConfiguration.
    static final class Calibration {
        private final int id;
        private int next=1, total;
        private final ByteArrayOutputStream parts = new ByteArrayOutputStream();
        Calibration(int id) {
            if (id!=0x81 && id!=0x83 && id!=0x82) throw new IllegalArgumentException("未知标定设备");
            this.id = id;
        }
        private int check(byte[] r, int cmd) {
            if (r.length<0x31 || (r[0x2d]&255)!=id || (r[0x30]&255)!=cmd)
                throw new IllegalArgumentException("标定设备或命令不匹配");
            int len = r[0x2f]&255;
            if (len==0 || 0x31+len>r.length) throw new IllegalArgumentException("标定长度错误");
            return len;
        }
        byte[] hash(byte[] r) {
            int len = check(r,0x2a);
            return Arrays.copyOfRange(r,0x31,0x31+len);
        }
        void add(byte[] r) {
            int len = check(r,0x29);
            if (len<4 || (r[0x2c]&255)!=0x80) throw new IllegalArgumentException("标定包头错误");
            int count = r[0x31]&255, seq = r[0x32]&255;
            if (seq!=next || seq>count || (next>1 && count!=total))
                throw new IllegalArgumentException("标定包序号或总数错误，期望 " + next + "，收到 " + seq);
            total=count;
            parts.write(r,0x33,len-3);
            next++;
        }
        byte[] finish() {
            if (total==0 || next!=total+1) throw new IllegalStateException("标定分包不完整");
            return parts.toByteArray();
        }
    }
}
