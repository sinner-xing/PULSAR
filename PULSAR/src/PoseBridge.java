package dev.pulsar.vr;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Ultra-low-latency loopback UDP pose + controller input publisher for PULSAR-Home linkage.
 * Sends 152-byte little-endian "PLSR" v1 packets to 127.0.0.1:28082 (first 136 bytes fully
 * backwards-compatible with v1 pose layout; bytes 136..151 carry raw 8-byte controller input
 * blocks from HID offsets 0x4a..0x51 and 0x6e..0x75 for slots 0 & 1).
 * Failure is strictly non-fatal so PULSAR standalone runs are never affected.
 */
final class PoseBridge {
    static final int PORT = 28082;
    static final int PACKET_SIZE = 152;

    static final int FLAG_HEAD_6DOF    = 1;
    static final int FLAG_HAND1_OK     = 2;
    static final int FLAG_HAND2_OK     = 4;
    static final int FLAG_PREDICTED    = 8;
    static final int FLAG_IMU_FRESH    = 16;
    static final int FLAG_HAND1_ACTIVE = 32;
    static final int FLAG_HAND2_ACTIVE = 64;

    static final int FLAG_HAND_UPDATE = 128;
    static final int FLAG_SESSION_END = 256;

    private static final Object LOCK = new Object();
    private static DatagramSocket socket;
    private static InetAddress loopback;
    private static final byte[] raw = new byte[PACKET_SIZE];
    private static final ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
    private static DatagramPacket packet;
    private static Trace trace;
    static void record(Trace t){
        synchronized(LOCK){trace=t;}
    }
    private static int seq;
    private static int imuDiv;

    // Cached latest state so IMU packets can carry the latest valid 6DoF poses + buttons too
    private static int cachedFlags;
    private static long cachedNs; // Last actual head pose, never the HID timestamp.
    private static final float[] cachedHead = {0, 0, 0, 1, 0, 0, 0};
    private static final float[] cachedHand1 = {0, 0, 0, 1, 0, 0, 0};
    private static int cachedHand1State;
    private static final float[] cachedHand2 = {0, 0, 0, 1, 0, 0, 0};
    private static int cachedHand2State;
    private static final float[] cachedImu = new float[6];
    private static final byte[] cachedCtrlInput = new byte[16]; // 8 bytes slot0 + 8 bytes slot1

    private static boolean ensureSocket() {
        if (socket != null && !socket.isClosed()) return true;
        try {
            loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            socket = new DatagramSocket();
            packet = new DatagramPacket(raw, PACKET_SIZE, loopback, PORT);
            return true;
        } catch (java.io.IOException | SecurityException e) {
            e.printStackTrace();
            return false;
        }
    }

    private static void sendLocked(int flags, long ns) {
        if (!ensureSocket()) return;
        try {
            buf.clear();
            buf.put((byte) 'P').put((byte) 'L').put((byte) 'S').put((byte) 'R');
            buf.putShort((short) 1);
            buf.putShort((short) flags);
            buf.putInt(++seq);
            buf.putLong(ns);
            for (int i = 0; i < 7; i++) buf.putFloat(cachedHead[i]);
            for (int i = 0; i < 7; i++) buf.putFloat(cachedHand1[i]);
            buf.putInt(cachedHand1State);
            for (int i = 0; i < 7; i++) buf.putFloat(cachedHand2[i]);
            buf.putInt(cachedHand2State);
            for (int i = 0; i < 6; i++) buf.putFloat(cachedImu[i]);
            buf.put(cachedCtrlInput, 0, 16);
            socket.send(packet);
            if(trace!=null)trace.sent(ns,seq,flags,cachedHand1State,cachedHand2State);
        } catch (java.io.IOException | SecurityException e) {
            e.printStackTrace();
        }
    }

    static void publishImu(long ns, float[] head6) {
        publishImu(ns, head6, null);
    }

    static void publishImu(long ns, float[] head6, byte[] hidReport128) {
        if (head6 == null || head6.length < 6) return;
        synchronized (LOCK) {
            System.arraycopy(head6, 0, cachedImu, 0, 6);
            boolean inputChanged = false;
            if (hidReport128 != null && hidReport128.length >= 128 && hidReport128[0x30] == 0x20) {
                for (int k = 0; k < 8; k++) {
                    byte b0 = hidReport128[0x4a + k];
                    byte b1 = hidReport128[0x6e + k];
                    // Trigger/button bytes are first 4 bytes of each 8-byte block; send immediately on edge change
                    if (k < 4 && (cachedCtrlInput[k] != b0 || cachedCtrlInput[8 + k] != b1)) {
                        inputChanged = true;
                    }
                    cachedCtrlInput[k] = b0;
                    cachedCtrlInput[8 + k] = b1;
                }
            }
            // Send immediately on button change, otherwise throttle 1 kHz HID IMU to ~125 Hz loopback packets
            if (!inputChanged && ((++imuDiv & 7) != 0)) return;
            // Home feeds the head tracker whenever bit 0 is set, even on IMU packets.
            sendLocked((cachedFlags & ~(FLAG_HEAD_6DOF | FLAG_PREDICTED)) | FLAG_IMU_FRESH, ns);
        }
    }

    static void publishHead(long ns, float qx, float qy, float qz, float qw,
                            float px, float py, float pz, long targetNs, float[] future) {
        publishHead(ns,qx,qy,qz,qw,px,py,pz,targetNs,future,true);
    }

    // Home local axes in kit body coordinates: right +Y, up -X, forward -Z.
    // Right-multiply by Rz(+90). Home applies the inverse initial head
    // orientation to all world positions and both controller orientations.
    private static void orientBodyHead() {
        float x=cachedHead[0], y=cachedHead[1], z=cachedHead[2], w=cachedHead[3];
        float k=(float)Math.sqrt(0.5);
        cachedHead[0]=(x+y)*k;
        cachedHead[1]=(y-x)*k;
        cachedHead[2]=(z+w)*k;
        cachedHead[3]=(w-z)*k;
    }

    static void publishHead(long ns,float qx,float qy,float qz,float qw,
                            float px,float py,float pz,long targetNs,float[] future,boolean body) {
        synchronized (LOCK) {
            boolean pred = future != null;
            if (pred && (future.length != 7 || targetNs <= 0))
                throw new IllegalArgumentException("无效头姿预测");
            if ((pred ? targetNs : ns) <= cachedNs) return;
            if (pred) {
                System.arraycopy(future, 0, cachedHead, 0, 7);
                cachedNs = targetNs;
                cachedFlags = (cachedFlags | FLAG_HEAD_6DOF | FLAG_PREDICTED) & ~FLAG_IMU_FRESH;
            } else {
                cachedHead[0] = qx; cachedHead[1] = qy; cachedHead[2] = qz; cachedHead[3] = qw;
                cachedHead[4] = px; cachedHead[5] = py; cachedHead[6] = pz;
                cachedNs = ns;
                cachedFlags = (cachedFlags | FLAG_HEAD_6DOF) & ~(FLAG_PREDICTED | FLAG_IMU_FRESH);
            }
            if(body) orientBodyHead();
            sendLocked(cachedFlags, cachedNs);
        }
    }

    // A separate predicted head packet. Raw IMU and hand events never renew head age.
    static void publishRotation(long ns,float[] body){
        synchronized(LOCK){
            if(ns<=cachedNs)return;
            System.arraycopy(body,0,cachedHead,0,7);
            orientBodyHead();
            cachedNs=ns;
            sendLocked(FLAG_HEAD_6DOF | FLAG_PREDICTED,ns);
        }
    }

    private static void copyPose(PoseFrame.Pose p, float[] dst) {
        dst[0] = p.qx; dst[1] = p.qy; dst[2] = p.qz; dst[3] = p.qw;
        dst[4] = p.x;  dst[5] = p.y;  dst[6] = p.z;
    }

    // Trace 132135244380738: shortest local rotation from Home -Z to
    // mean R_hand_in_body^T (0,0,-1) during the user's forward grip.
    // The correction quaternion has z=0. Keep EKF and world positions intact.
    private static void copyAim(PoseFrame.Pose p,float[] dst,float x,float y,float w) {
        dst[0]=p.qw*x+p.qx*w-p.qz*y;
        dst[1]=p.qw*y+p.qy*w+p.qz*x;
        dst[2]=p.qz*w+p.qx*y-p.qy*x;
        dst[3]=p.qw*w-p.qx*x-p.qy*y;
        dst[4]=p.x; dst[5]=p.y; dst[6]=p.z;
    }

    static void publishFrame(PoseFrame frame) {
        if (frame == null) return;
        PoseFrame.Prediction p=frame.prediction;
        publishFrame(frame,p!=null?p.model1:frame.model1.world,p!=null?p.model2:frame.model2.world);
    }

    static void publishHandRotation(long ns,PoseFrame.Pose left,PoseFrame.Pose right){
        synchronized(LOCK){
            sendHands(ns,FLAG_PREDICTED,left,cachedHand1State,right,cachedHand2State);
        }
    }

    static void publishFrame(PoseFrame frame,PoseFrame.Pose h1,PoseFrame.Pose h2) {
        synchronized (LOCK) {
            PoseFrame.Prediction pr = frame.prediction;
            PoseFrame.Pose h = pr != null ? pr.head : frame.head;
            long stamp = pr != null ? pr.deviceNs : frame.deviceNs;
            int flags = pr != null ? FLAG_PREDICTED : 0;
            // A delayed B solve may update hands, but must not rewind the head.
            if (stamp > cachedNs) {
                copyPose(h, cachedHead);
                orientBodyHead();
                cachedNs = stamp;
                flags |= FLAG_HEAD_6DOF;
            }

            // sendHands assigns state 0 to null poses. A retained gyro-only
            // pose stays inertial even when the native optical tracker resets.
            sendHands(stamp,flags,h1,frame.model1.valid?2:1,h2,frame.model2.valid?2:1);
        }
    }

    private static void sendHands(long stamp,int flags,PoseFrame.Pose h1,int state1,PoseFrame.Pose h2,int state2){
        cachedHand1State=h1==null?0:state1;
        cachedHand2State=h2==null?0:state2;
        if(cachedHand1State!=0){
            copyAim(h1,cachedHand1,-0.00117071f,0.87633816f,0.48169498f);
            flags|=FLAG_HAND1_ACTIVE;
            if(state1==2)flags|=FLAG_HAND1_OK;
        }
        if(cachedHand2State!=0){
            copyAim(h2,cachedHand2,-0.04813974f,0.79326691f,0.60696802f);
            flags|=FLAG_HAND2_ACTIVE;
            if(state2==2)flags|=FLAG_HAND2_OK;
        }
        cachedFlags=flags;
        sendLocked(flags|FLAG_HAND_UPDATE,stamp);
    }

    static void invalidateHands(long ns) {
        synchronized (LOCK) {
            cachedFlags = 0;
            cachedHand1State = cachedHand2State = 0;
            sendLocked(FLAG_HAND_UPDATE, ns);
        }
    }

    static void reset() {
        synchronized (LOCK) {
            cachedFlags = 0;
            cachedHand1State = 0;
            cachedHand2State = 0;
            if (cachedNs != 0) sendLocked(FLAG_SESSION_END, cachedNs);
            cachedNs = 0;
            trace = null;
            imuDiv = 0;
            java.util.Arrays.fill(cachedCtrlInput, (byte) 0);
        }
    }
}
