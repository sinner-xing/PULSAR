package dev.pulsar.vr;

import java.io.OutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * PLSR goes to the current OpenXR session over a local stream. Home uses UDP.
 * Both use 152-byte little-endian "PLSR" v1 packets (first 136 bytes fully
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
    private static OutputStream xrOutput;
    private static void closeXrLocked(){
        if(xrOutput==null)return;
        try{xrOutput.close();}catch(IOException e){e.printStackTrace();}
        xrOutput=null;
    }
    private static InetAddress loopback;
    private static final byte[] raw = new byte[PACKET_SIZE];
    private static final ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
    private static DatagramPacket packet;
    private static Trace trace;
    static void record(Trace t){
        synchronized(LOCK){trace=t;}
    }
    private static int seq;
    private static boolean paused, frozen,awaitingObservation;
    private static long cutoff;
    private static final boolean[] held=new boolean[2];
    static void freeze(boolean all){
        synchronized(LOCK){
            if(all)closeXrLocked();
            paused=all;
            frozen=true;
            cachedFlags=cachedHand1State=cachedHand2State=0;
            java.util.Arrays.fill(cachedCtrlInput,(byte)0);
        }
    }
    static int open(boolean hands,long lastImu){
        return open(hands,lastImu,null);
    }
    static int open(boolean hands,long lastImu,OutputStream output){
        synchronized(LOCK){
            xrOutput=output;
            cachedFlags=cachedHand1State=cachedHand2State=0;
            java.util.Arrays.fill(cachedCtrlInput,(byte)0);
            held[0]=held[1]=true;
            cutoff=lastImu;
            awaitingObservation=true;
            frozen=!hands;
            paused=false;
            return seq+1;
        }
    }
    static void skeleton(long ns,float[][] world)throws java.io.IOException{
        synchronized(LOCK){
            if(paused||frozen||ns<=cutoff)return;
            if(!ensureSocket())throw new java.io.IOException("手部 UDP 不可用");
            ByteBuffer b=encodeSkeleton(++seq,ns,world);
            socket.send(new DatagramPacket(b.array(),608,loopback,PORT));
        }
    }
    static ByteBuffer encodeSkeleton(int sequence,long ns,float[][] world){
        ByteBuffer b=ByteBuffer.allocate(608).order(ByteOrder.LITTLE_ENDIAN);
        int mask=(world[0]==null?0:1)|(world[1]==null?0:2);
        b.putInt(0x48534c50).putShort((short)1).putShort((short)0).putInt(sequence).putLong(ns).putInt(mask);
        for(int i=0;i<2;i++)if(world[i]!=null){
            b.position(24+i*292);
            b.putInt(3).putInt(8); // world joints only, no action, pinch or aim
            b.position(64+i*292);
            float[] j=world[i];
            for(int k=0;k<j.length;k+=3)b.putFloat(j[k]).putFloat(j[k+2]).putFloat(-j[k+1]);
        }
        return b;
    }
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
        if (paused || (xrOutput==null && !ensureSocket())) return;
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
            if(xrOutput!=null)xrOutput.write(raw);
            else socket.send(packet);
            if(trace!=null)trace.sent(ns,seq,flags,cachedHand1State,cachedHand2State,cachedHand1,cachedHand2);
        } catch (java.io.IOException | SecurityException e) {
            if(xrOutput!=null){
                // A partial stream write breaks framing. End this channel. Never
                // route the remainder of an XR session to the Home UDP port.
                paused=true;
                closeXrLocked();
            }
            e.printStackTrace();
        }
    }

    static void publishImu(long ns, float[] head6) {
        publishImu(ns, head6, null);
    }

    // Digital button mask from HID offsets 0x31 (slot 0) and 0x55 (slot 1):
    // bit 5=confirm(A/X), bit 4=back(B/Y), bit 3=thumbstick click, bit 1=home.
    // Packed into cachedCtrlInput byte 3 / byte 11 (originally high byte of 0..4 grip, always 0)
    // to keep the 152-byte PLSR v1 wire format 100% backwards-compatible.
    private static final int DIGITAL_BTN_MASK = 0x3A;

    static void publishImu(long ns, float[] head6, byte[] hidReport128) {
        if (head6 == null || head6.length < 6) return;
        synchronized (LOCK) {
            System.arraycopy(head6, 0, cachedImu, 0, 6);
            boolean inputChanged = false;
            if (!frozen && !awaitingObservation && hidReport128 != null && hidReport128.length >= 128 && hidReport128[0x30] == 0x20) {
                for(int i=0;i<2;i++)if(held[i]){
                    int off=i==0?0x4a:0x6e;
                    int dig=hidReport128[i==0?0x31:0x55]&DIGITAL_BTN_MASK;
                    held[i]=(hidReport128[off]|hidReport128[off+1]|hidReport128[off+2]|hidReport128[off+3]|dig)!=0;
                }
                for (int k = 0; k < 8; k++) {
                    byte b0 = held[0]?0:(k==3?(byte)(hidReport128[0x31]&DIGITAL_BTN_MASK):hidReport128[0x4a + k]);
                    byte b1 = held[1]?0:(k==3?(byte)(hidReport128[0x55]&DIGITAL_BTN_MASK):hidReport128[0x6e + k]);
                    // Trigger/grip/digital-button bytes are first 4 bytes of each 8-byte block; send immediately on edge change
                    if (k < 4 && (cachedCtrlInput[k] != b0 || cachedCtrlInput[8 + k] != b1)) {
                        inputChanged = true;
                    }
                    cachedCtrlInput[k] = b0;
                    cachedCtrlInput[8 + k] = b1;
                }
            }
            // Send immediately on button change, otherwise throttle 1 kHz HID IMU to ~125 Hz loopback packets
            if (!inputChanged && ((++imuDiv & 7) != 0)) return;
            if(xrOutput!=null)eyeGyro();
            sendLocked((cachedFlags & ~(FLAG_HEAD_6DOF | FLAG_PREDICTED)) | FLAG_IMU_FRESH, ns);
        }
    }

    static void publishHead(long ns, float qx, float qy, float qz, float qw,
                            float px, float py, float pz, long targetNs, float[] future) {
        publishHead(ns,qx,qy,qz,qw,px,py,pz,targetNs,future,true);
    }

    // CV10 .82 factory camera-to-HMD extrinsics (TransSlamCoord2Hmd).
    // In SLAM coordinates the lever points from the eye origin to camera 0.
    // Fold the HMD local basis change into the mount, independent of recenter.
    private static final PoseFrame.Pose EYE_IN_CAMERA =
        new PoseFrame.Pose(.211309f,.211309f,.0468461f,.953154f,0,0,0)
        .compose(new PoseFrame.Pose(1,0,0,0,.059f,.029f,-.018f));
    private static PoseFrame.Pose eyeInBody;
    static void setOrigin(HandSync.CameraOrigin origin){
        synchronized(LOCK){eyeInBody=origin.cameraInBody().compose(EYE_IN_CAMERA);}
    }

    // SLAM world -> Y-up world. Change the world basis for ALL tracked objects.
    private static void toRoom(float[] p){
        final float k=(float)Math.sqrt(.5);
        float x=p[0],y=p[1],z=p[2],w=p[3],py=p[5];
        p[0]=k*(x-w); p[1]=k*(y+z); p[2]=k*(z-y); p[3]=k*(w+x);
        p[5]=p[6]; p[6]=-py;
    }
    private static void orientHead(PoseFrame.Pose mount){
        float[] h=cachedHead;
        PoseFrame.Pose source=new PoseFrame.Pose(h[0],h[1],h[2],h[3],h[4],h[5],h[6]);
        copyPose(source.compose(mount),h);
        toRoom(h);
    }
    // The XR predictor post-multiplies eye-local angular velocity. The SLAM
    // integrator still consumes unmodified body IMU samples.
    private static void eyeGyro(){
        float x=-eyeInBody.qx,y=-eyeInBody.qy,z=-eyeInBody.qz,w=eyeInBody.qw;
        float a=cachedImu[3],b=cachedImu[4],c=cachedImu[5];
        float u=2*(y*c-z*b),v=2*(z*a-x*c),t=2*(x*b-y*a);
        cachedImu[3]=a+w*u+y*t-z*v;
        cachedImu[4]=b+w*v+z*u-x*t;
        cachedImu[5]=c+w*t+x*v-y*u;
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
            orientHead(body?eyeInBody:EYE_IN_CAMERA);
            sendLocked(cachedFlags, cachedNs);
        }
    }

    // A separate predicted head packet. Raw IMU and hand events never renew head age.
    static void publishRotation(long ns,float[] body){
        synchronized(LOCK){
            if(ns<=cachedNs)return;
            System.arraycopy(body,0,cachedHead,0,7);
            orientHead(eyeInBody);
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
        toRoom(dst);
    }

    static void publishFrame(PoseFrame frame) {
        if (frame == null) return;
        PoseFrame.Prediction p=frame.prediction;
        publishFrame(frame,p!=null?p.model1:frame.model1.world,p!=null?p.model2:frame.model2.world);
    }

    static void publishHandRotation(long ns,PoseFrame.Pose left,PoseFrame.Pose right){
        synchronized(LOCK){
            if(awaitingObservation)return;
            sendHands(ns,FLAG_PREDICTED,left,cachedHand1State,right,cachedHand2State);
        }
    }

    static void publishFrame(PoseFrame frame,PoseFrame.Pose h1,PoseFrame.Pose h2) {
        synchronized (LOCK) {
            if(frozen || frame.deviceNs<=cutoff)return;
            if(h1!=null||h2!=null)awaitingObservation=false;
            PoseFrame.Prediction pr = frame.prediction;
            PoseFrame.Pose h = pr != null ? pr.head : frame.head;
            long stamp = pr != null ? pr.deviceNs : frame.deviceNs;
            int flags = pr != null ? FLAG_PREDICTED : 0;
            // A delayed B solve may update hands, but must not rewind the head.
            if (stamp > cachedNs) {
                copyPose(h, cachedHead);
                orientHead(eyeInBody);
                cachedNs = stamp;
                flags |= FLAG_HEAD_6DOF;
            }

            // sendHands assigns state 0 to null poses. A retained gyro-only
            // pose stays inertial even when the native optical tracker resets.
            // A packet that carries a new head must use its actual SLAM timestamp.
            if(pr!=null && (flags&FLAG_HEAD_6DOF)==0)stamp=pr.handNs;
            sendHands(stamp,flags,h1,frame.model1.valid?2:1,h2,frame.model2.valid?2:1);
        }
    }

    private static void sendHands(long stamp,int flags,PoseFrame.Pose h1,int state1,PoseFrame.Pose h2,int state2){
        if(frozen)return;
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
            java.util.Arrays.fill(cachedCtrlInput,(byte)0);
            sendLocked(FLAG_HAND_UPDATE, ns);
        }
    }

    static void reset() {
        synchronized (LOCK) {
            cachedFlags = 0;
            cachedHand1State = 0;
            cachedHand2State = 0;
            if (cachedNs != 0) sendLocked(FLAG_SESSION_END, cachedNs);
            closeXrLocked();
            cachedNs = 0;
            eyeInBody = null;
            trace = null;
            paused=frozen=awaitingObservation=held[0]=held[1]=false;
            cutoff=0;
            imuDiv = 0;
            java.util.Arrays.fill(cachedCtrlInput, (byte) 0);
        }
    }
}
