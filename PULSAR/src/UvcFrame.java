package dev.pulsar.vr;

import java.io.IOException;

// Called after validating the UVC header. A changed FID belongs to the incoming packet.
final class UvcFrame {
    final byte[] data=new byte[Inputs.FRAME];
    private final boolean bridge;
    private int fid=-1;
    int used,dropped;

    UvcFrame(boolean bridge){this.bridge=bridge;}

    static boolean frameBoundary(byte[] packet,int n){
        return n>=12 && packet[0]==12 && (packet[1]==14 || packet[1]==15);
    }

    static int header(byte[] packet,int n,boolean continuous)throws IOException{
        if(n<2)throw new IOException("UVC 头过短 "+n);
        int offset=packet[0]&255,flags=packet[1]&255;
        // This kit sends PTS and SCR in a 12-byte header, with FID and EOF in bits 0..1.
        if(offset<2 || offset>n || (flags&64)!=0 ||
           (continuous && (offset!=12 || (flags&0xfc)!=12)))
            throw new IOException("UVC 头异常 "+offset+" flags="+flags+" bytes="+n);
        return offset;
    }

    void discard(){
        fid=-1;
        used=0;
        dropped++;
    }

    boolean append(byte[] packet,int offset,int n,int flags)throws IOException{
        int next=flags&1;
        boolean changed=fid>=0&&next!=fid&&used!=0;
        if(changed){
            if(!bridge||used==data.length)throw new IOException("缺少帧结束标记 "+used);
            dropped++;
            used=0;
        }
        fid=next;
        if(used+n-offset>data.length)throw new IOException("帧过长 "+used+" + "+(n-offset));
        System.arraycopy(packet,offset,data,used,n-offset);
        used+=n-offset;
        return changed;
    }

    boolean end()throws IOException{
        if(used!=data.length){
            if(!bridge)throw new IOException("帧长 "+used);
            dropped++;
            used=0;
            return false;
        }
        used=0;
        return true;
    }
}
