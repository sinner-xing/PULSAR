package dev.pulsar.vr;

import android.hardware.usb.*;
import java.io.*;
import java.nio.*;
import java.util.concurrent.*;

// Par-CG012 UVC 1.10. Never persist camera pixels.
final class KitStream {
    static native int blobs(byte[] pixels,long stamp,int eye,float[] xy);
    private static int bright(byte[] pixels){
        int n=0;
        for(byte value:pixels)if((value&255)>180)n++;
        return n;
    }
    static void control(UsbDeviceConnection c,int request,int selector,byte[] data) throws IOException {
        int rc=c.controlTransfer(request==1?0x21:0xa1,request,selector<<8,1,data,data.length,1500);
        if(rc!=data.length) throw new IOException("UVC request="+request+" selector="+selector+" rc="+rc);
    }
    static String run(UsbManager manager,Capture capture,Trace trace,Live live,boolean optical,HandRun hands,boolean bridge) throws Exception {
        UsbDevice d=capture.device;
        UsbInterface vs=d.getInterface(1);
        UsbEndpoint ep=vs.getEndpoint(0);
        if(d.getVendorId()!=0x12d1||d.getProductId()!=0x3a09||vs.getId()!=1||
           vs.getInterfaceClass()!=14||vs.getInterfaceSubclass()!=2||ep.getAddress()!=0x81||ep.getType()!=2)
            throw new IOException("UVC 接口不匹配");
        UsbDeviceConnection c=manager.openDevice(d);
        if(c==null) throw new IOException("打开套件失败");
        try {
            if(!c.claimInterface(vs,true)) throw new IOException("接管视频接口失败");
            try(Closeable release=()->{if(!c.releaseInterface(vs))throw new IOException("释放视频接口失败");}) {
                byte[] p=new byte[34];
                ByteBuffer b=ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
                b.putShort((short)1).put((byte)1).put((byte)1).putInt(222222);
                control(c,1,1,p);
                control(c,129,1,p);
                int payload=b.getInt(22);
                android.util.Log.i("Pulsar","UVC probe "+android.util.Base64.encodeToString(p,2));
                if(p[2]!=1||p[3]!=1||b.getInt(4)!=222222||b.getInt(18)!=Inputs.FRAME||payload<2||payload>Inputs.FRAME+255)
                    throw new IOException("UVC 格式不符 "+b.getInt(4)+" "+b.getInt(18)+" "+payload);
                control(c,1,2,p);
                FutureTask<String> hid=new FutureTask<>(()->{
                    if(live==null)return capture.measure(manager,trace);
                    capture.collect(manager,false,trace,live);
                    return "HID 完成";
                });
                Thread reader=new Thread(hid,"KitHID");
                UsbRequest[] requests=new UsbRequest[8];
                boolean synced=false;
                int startPackets=0;
                int zeroPackets=0,frames=0,part=0,flags=0;
                UvcFrame uvc=new UvcFrame(bridge);
                byte[] buf=new byte[payload],frame=uvc.data;
                Inputs.Stereo pair=new Inputs.Stereo();
                byte[] bFrame=null;
                boolean manualEnd=false;
                if(live!=null)new Thread(live.result,"KitSLAM").start();
                try {
                    for(int i=0;i<requests.length;i++){
                        UsbRequest req=requests[i]=new UsbRequest();
                        ByteBuffer dst=ByteBuffer.allocateDirect(payload);
                        req.setClientData(dst);
                        if(!req.initialize(c,ep)||!req.queue(dst))throw new IOException("UVC queue "+i);
                    }
                    
                    long start=System.nanoTime();
                    while(live==null?(!hid.isDone()||frames<10):!live.result.isDone()){
                        if(live!=null&&hid.isDone())throw new IOException("HID 提前结束 "+hid.get());
                        if(bridge && live.requestStop){
                            manualEnd=true;
                            break;
                        }
                        if(System.nanoTime()-start>(live==null?3000000000L:live.deadlineNs)) throw new IOException("UVC 超时 frames="+frames+" bytes="+uvc.used);
                        int len=Math.min(buf.length,payload-part);
                        UsbRequest done=c.requestWait(1000);
                        if(done==null)throw new IOException("UVC requestWait");
                        ByteBuffer dst=(ByteBuffer)done.getClientData();
                        int n=dst.position();
                        dst.flip();dst.get(buf,0,n);dst.clear();
                        if(!done.queue(dst))throw new IOException("UVC requeue");

                        
                        if(trace!=null)trace.usb.next(System.nanoTime()).putInt(n).putInt(uvc.used).putInt(n>=2?buf[1]&255:-1);
                        if(!synced){
                            startPackets++;
                            if(n>=12 && buf[0]==12 && ((buf[1]&255)==14 || (buf[1]&255)==15)){
                                synced=true;
                                android.util.Log.i("Pulsar","UVC 首个帧尾，启动包数 "+startPackets);
                            }
                            continue;
                        }
                        int offset=0;
                        if(n==0 && part==0){zeroPackets++;continue;}
                        if(part==0){
                            if(n<2)throw new IOException("UVC 头过短 "+n);
                            offset=buf[0]&255;flags=buf[1]&255;
                            if(offset<2||offset>n||(flags&64)!=0)throw new IOException("UVC 头异常 "+offset+" flags="+flags);
                        }
                        int previous=uvc.used;
                        if(uvc.append(buf,offset,n,flags))
                            android.util.Log.w("Pulsar","UVC 残帧 bytes="+previous+" nextFID="+(flags&1)+" dropped="+uvc.dropped);
                        part+=n;
                        if(n<len||part==payload){
                            part=0;
                            if((flags&2)!=0){
                                uvc.end();
                                pair.decode(frame);frames++; if(frames==10)reader.start();
                                if(live!=null)live.image(pair);
                                if(hands!=null&&pair.flag==1&&frames>10)hands.submit(pair);
                                if(optical && pair.flag==1 && frames>10){
                                    if(bFrame==null)bFrame=new byte[Inputs.FRAME];
                                    System.arraycopy(frame,0,bFrame,0,frame.length);
                                }
                                if(trace!=null)trace.frames.next(System.nanoTime()).putLong(pair.timeNs).putInt(pair.rawIndex)
                                    .putInt(pair.flag).putInt(pair.exposureUs).putInt(frame.length).putInt(zeroPackets);

                            }
                        }
                    }
                } finally {
                    for(UsbRequest req:requests) if(req!=null){req.cancel();req.close();}
                    if(live!=null)live.close(manualEnd);
                    reader.join();
                    if(live!=null)live.result.get();
                }
                if(live!=null)return (live.calibrated?"本机头显标定 ":"样例标定 A 帧实验 ")+live.result.get()+" "+(hid.isDone()?hid.get():"未启动 HID")+(bridge?" UVC dropped="+uvc.dropped:"");
                if(optical){
                    String status=hid.get();
                    if(bFrame==null)throw new IOException("未收到双目 B 帧");
                    pair.decode(bFrame);
                    byte[] control=new byte[640*480];
                    for(int cx:new int[]{160,320,480})
                        for(int y=-4;y<=4;y++)for(int x=-4;x<=4;x++)
                            if(x*x+y*y<=16)control[(240+y)*640+cx+x]=(byte)255;
                    int check=blobs(control,0,-1,null);
                    if(check!=3)throw new IOException("FindBlob 合成对照 "+check+"/3");
                    int left=blobs(pair.left,pair.timeNs,0,null),right=blobs(pair.right,pair.timeNs,1,null);
                    if(left<0||right<0)throw new IOException("FindBlob "+left+"/"+right);
                    return "B frame "+pair.timeNs+" control=3/3 FindBlob L/R="+left+"/"+right+
                        " pixels>180="+bright(pair.left)+"/"+bright(pair.right)+" "+status;
                }
                return "USB 零长度包 "+zeroPackets+" 双目帧 "+frames+"  "+hid.get();
            }
        } finally {c.close();}
    }
}
