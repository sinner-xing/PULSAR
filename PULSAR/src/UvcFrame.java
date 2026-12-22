package dev.pulsar.vr;

import java.io.IOException;

// Called after validating the UVC header. A changed FID belongs to the incoming packet.
final class UvcFrame {
    final byte[] data=new byte[Inputs.FRAME];
    private final boolean bridge;
    private int fid=-1;
    int used,dropped;

    UvcFrame(boolean bridge){this.bridge=bridge;}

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

    void end()throws IOException{
        if(used!=data.length)throw new IOException("帧长 "+used);
        used=0;
    }
}
