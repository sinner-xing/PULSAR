package dev.pulsar.vr;

import android.hardware.usb.*;
import android.os.SystemClock;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeoutException;
import java.util.zip.*;

/** The daily stream owns camera mode commands on the same claimed HID interface. */
final class Capture {
    static final int COUNT=256;
    final UsbDevice device;
    final UsbInterface face;
    final UsbEndpoint endpoint;

    Capture(UsbDevice d, UsbInterface f, UsbEndpoint e) {
        device=d;
        face=f;
        endpoint=e;
    }

    String measure(UsbManager manager,Trace trace) throws Exception {
        byte[] raw=collect(manager,false,trace,null);
        if(raw.length!=COUNT*128) throw new IOException("HID 长度 "+raw.length);
        int[] valid=new int[2],moving=new int[2];
        long[] last=new long[2];
        int[] changed=new int[2];
        float[][] prev=new float[2][];
        for(int i=0;i<COUNT;i++){
            Inputs.Imu imu=new Inputs.Imu(java.util.Arrays.copyOfRange(raw,i*128,i*128+128));
            for(int j=0;j<imu.hands.length;j++){
                long ts=imu.controllerNs(j);
                if(ts>last[j]){
                    valid[j]++;
                    float[] axes=java.util.Arrays.copyOf(imu.hands[j],6);
                    if(prev[j]!=null&&!java.util.Arrays.equals(prev[j],axes)) changed[j]++;
                    prev[j]=axes;
                }
                if(ts!=last[j] && valid[j]<5)android.util.Log.i("Pulsar","HID "+i+" slot="+j+" ns="+ts+" head="+imu.headNs);
                last[j]=ts;
                for(int k=0;k<6;k++) if(imu.hands[j][k]!=0){moving[j]++;break;}
            }
        }
        String result="手柄时间增长 "+valid[0]+"/"+valid[1]+" 六轴非零 "+moving[0]+"/"+moving[1]+" 六轴变化 "+changed[0]+"/"+changed[1];
        android.util.Log.i("Pulsar",result);
        return result;
    }
    byte[] read(UsbManager manager) throws IOException, TimeoutException {
        return collect(manager,true,null,null);
    }
    byte[] collect(UsbManager manager,boolean archive,Trace trace,Live live) throws IOException, TimeoutException {
        int size=endpoint.getMaxPacketSize();
        if (size<=0 || size>1024) throw new IOException("端点包长异常 " + size);
        ByteBuffer buffer=ByteBuffer.allocateDirect(size);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        StringBuilder csv=new StringBuilder("arrival_elapsed_ns,offset,length\n");
        UsbDeviceConnection conn=manager.openDevice(device);
        if (conn==null) throw new IOException("打开设备失败");
        byte[] descriptors=conn.getRawDescriptors();
        try {
            if (descriptors==null || descriptors.length<18) throw new IOException("设备描述符不可用");

            if (device.getVendorId()!=0x12d1 || device.getProductId()!=0x3a09 ||
                    face.getId()!=2 || endpoint.getAddress()!=0x89)
                throw new IOException("仅支持 12d1:3a09 接口 2 端点 0x89");
            if (!conn.claimInterface(face,true)) throw new IOException("无法接管 HID 接口 2");
            try (Closeable claim=() -> {
                if (!conn.releaseInterface(face)) throw new IOException("释放 USB 接口失败");
            }; CameraCadence cadence=live!=null&&live.continuous?live.cadence:null) {
                if(cadence!=null)cadence.attach(conn,live.bare!=null);
                UsbRequest req=new UsbRequest();
                try {
                    if (!req.initialize(conn,endpoint)) throw new IOException("初始化 USB 请求失败");
                    byte[] report=new byte[size];
                    for (int i=0;live==null?i<COUNT:!live.stop;i++) {
                        buffer.clear();
                        if (!req.queue(buffer)) throw new IOException("提交 USB 请求失败 " + i);
                        UsbRequest done;
                        try {
                            done=conn.requestWait(1500);
                        } catch (TimeoutException ex) {
                            if (!req.cancel()) ex.addSuppressed(new IOException("取消请求失败"));
                            throw ex;
                        }
                        long t=SystemClock.elapsedRealtimeNanos();
                        if (done!=req || buffer.position()==0) throw new IOException("传输失败 " + i);
                        int length=buffer.position();
                        if(archive) csv.append(t).append(',').append(bytes.size()).append(',').append(length).append('\n');
                        byte[] data=report;
                        buffer.flip();
                        buffer.get(data,0,length);
                        long arrival=System.nanoTime();
                        if(trace!=null)trace.report(arrival,data,length);
                        if(live!=null){
                            if(length!=128)throw new IOException("HID 包长 "+length);
                            // First report belongs to the previous USB session on Par-CG012.
                            if(i==0)android.util.Log.i("Pulsar","HID 首包隔离 "+ByteBuffer.wrap(data).getLong(12));
                            else live.imu(data,arrival);
                        } else bytes.write(data,0,length);
                    }
                } finally {
                    req.close();
                }
            }
        } finally {
            conn.close();
        }
        if(!archive) return bytes.toByteArray();
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try (ZipOutputStream zip=new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("usb-descriptors.bin"));
            zip.write(descriptors);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("raw.bin"));
            bytes.writeTo(zip);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("transfers.csv"));
            zip.write(csv.toString().getBytes("UTF-8"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("endpoint.txt"));
            zip.write(("12d1:3a09 interface=" + face.getId() + " address=" + endpoint.getAddress()
                    + " maxPacket=" + size + "\n").getBytes("UTF-8"));
            zip.closeEntry();
        }
        return out.toByteArray();
    }
}
