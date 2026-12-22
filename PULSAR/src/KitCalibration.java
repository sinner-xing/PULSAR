package dev.pulsar.vr;
import android.hardware.usb.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;

// .82 IMUThread GetHash 99420, GetPack 9966c. Output report ID 2.
final class KitCalibration {
    static byte[] query(UsbDeviceConnection c,UsbRequest req,int id,int seq)throws Exception{
        byte[] cmd=new byte[64];
        cmd[0]=2;cmd[1]=(byte)id;cmd[2]=(byte)128;cmd[4]=2;
        cmd[5]=(byte)(seq==0?42:41);cmd[6]=(byte)seq;
        // R b3924, b393c and b4794..b47b4: reissue the same read after 30 ms.
        byte[] raw=new byte[128];
        for(int attempt=1;attempt<=3;attempt++){
            int sent=c.controlTransfer(0x21,9,0x202,2,cmd,64,1000);
            if(sent!=64)throw new IOException("HID SET_REPORT "+sent);
            ByteBuffer buf=ByteBuffer.allocateDirect(128);
            long start=System.nanoTime();
            while(System.nanoTime()-start<30000000L){
                buf.clear();
                if(!req.queue(buf))throw new IOException("标定接收请求失败");
                if(c.requestWait(1000)!=req||buf.position()!=128)throw new IOException("异常 HID 长度 "+buf.position());
                buf.flip();buf.get(raw);
                if(raw[45]!=cmd[1]||raw[48]!=cmd[5])continue;
                if(seq>0 && (raw[50]&255)!=seq){
                    android.util.Log.i("Pulsar","Cal awaiting "+seq+" observed "+(raw[50]&255));
                    continue;
                }
                android.util.Log.i("Pulsar","Cal id="+id+" seq="+seq+" len="+(raw[47]&255)+" count="+(raw[49]&255)+" packet="+(raw[50]&255));
                return raw;
            }
            android.util.Log.w("Pulsar","Cal timeout id="+id+" seq="+seq+" attempt="+attempt);
        }
        throw new IOException("标定应答超时 id="+id+" seq="+seq+" last="+(raw[45]&255)+"/"+(raw[48]&255));
    }
    static String read(UsbManager manager,Capture session,File dir)throws Exception{
        if(dir==null||session.device.getVendorId()!=0x12d1||session.device.getProductId()!=0x3a09||
            session.face.getId()!=2||session.endpoint.getAddress()!=0x89)throw new IOException("需要 Par-CG012 接口 2 和存储目录");
        UsbDeviceConnection c=manager.openDevice(session.device);
        if(c==null)throw new IOException("打开设备失败");
        File out=new File(dir,"cal-"+System.nanoTime());
        try{
            if(!out.mkdir())throw new IOException("无法创建目录");
            if(!c.claimInterface(session.face,true))throw new IOException("无法接管 HID");
            UsbRequest req=new UsbRequest();
            try(Closeable release=()->{if(!c.releaseInterface(session.face))throw new IOException("释放 HID 失败");};
                Closeable closer=req::close){
                if(!req.initialize(c,session.endpoint))throw new IOException("HID 初始化失败");
                for(int id:new int[]{129,131,130}){
                    Inputs.Calibration cal=new Inputs.Calibration(id);
                    try(FileOutputStream log=new FileOutputStream(new File(out,id+".hid"))){
                        byte[] h=query(c,req,id,0);
                        log.write(h);
                        byte[] hash=cal.hash(h);
                        int count;
                        for(int seq=1;;seq++){
                            byte[] r=query(c,req,id,seq);
                            log.write(r);
                            cal.add(r);
                            count=r[49]&255;
                            if(seq==count)break;
                        }
                        byte[] payload=cal.finish();
                        byte[] again=query(c,req,id,0);
                        log.write(again);
                        if(!Arrays.equals(hash,cal.hash(again)))throw new IOException("读取期间设备哈希变化");
                        new CalibrationData(id,payload);
                        try(FileOutputStream f=new FileOutputStream(new File(out,id+".bin"))){f.write(payload);}
                    }
                }
            }
        }finally{c.close();}
        return "三组标定已读取 "+out.getName();
    }
}
