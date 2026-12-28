package dev.pulsar.vr;

import android.hardware.usb.UsbDeviceConnection;
import java.io.*;

/** Only the daily stream changes the kit's exposure sequence. */
final class CameraCadence implements Closeable {
    private UsbDeviceConnection hid;
    private boolean aab,restore;
    private int pattern,seen,previous;
    private long deadline;
    volatile boolean ready;

    synchronized void attach(UsbDeviceConnection connection,boolean gesture)throws IOException{
        hid=connection;
        // A process killed during AAB cannot restore ABB in close().
        send(gesture);
    }

    private void begin(boolean gesture){
        aab=gesture;
        ready=false;
        seen=pattern=0;
        deadline=System.nanoTime()+1_000_000_000L;
    }

    // .82 IMUThread::SetCameraMode. No handle light command.
    private void send(boolean gesture)throws IOException{
        begin(gesture);
        if(gesture)restore=true;
        byte[] report=new byte[64];
        byte[] header={2,(byte)0x84,(byte)0x80,0,4,0x29,1,1,(byte)(gesture?1:0)};
        System.arraycopy(header,0,report,0,header.length);
        int n=hid.controlTransfer(0x21,9,0x202,2,report,report.length,1000);
        if(n!=report.length)throw new IOException("相机模式 SET_REPORT "+n);
    }

    synchronized void select(boolean gesture)throws IOException,InterruptedException{
        if(hid==null)throw new IOException("HID 已关闭");
        if(aab!=gesture)send(gesture);
        while(!ready){
            long left=deadline-System.nanoTime();
            if(hid==null||left<=0)throw new IOException("未确认相机模式 "+(gesture?"AAB":"ABB"));
            wait(Math.max(1,left/1_000_000));
        }
    }

    // Two consecutive cycles, allowing any phase at the UVC read boundary.
    synchronized void observe(Inputs.Stereo pair)throws IOException{
        if(ready||hid==null)return;
        if(System.nanoTime()>deadline)throw new IOException("相机帧序列未确认 "+pattern);
        if(pair.flag!=0 && pair.flag!=1)throw new IOException("相机帧类型 "+pair.flag);
        if(seen>0 && ((pair.rawIndex-previous)&65535)!=1)seen=0;
        previous=pair.rawIndex;
        pattern=((pattern<<1)|pair.flag)&63;
        int cycle=pattern&7;
        if(++seen>=6 && cycle==(pattern>>3) && Integer.bitCount(cycle)==(aab?1:2)){
            ready=true;
            if(!aab)restore=false;
            android.util.Log.i("Pulsar","相机模式已确认 "+(aab?"AAB":"ABB"));
            notifyAll();
        }
    }

    @Override public synchronized void close()throws IOException{
        try{if(restore)send(false);}
        finally{hid=null;ready=false;notifyAll();}
    }
}
