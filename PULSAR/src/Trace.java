package dev.pulsar.vr;
import java.io.*;
import java.nio.*;
import java.util.zip.*;

// One producer per ring. Export only after producers stop.
final class Trace {
    static final class Ring {
        final ByteBuffer data;
        final int stride,capacity;
        long count;
        Ring(int capacity,int stride){
            this.capacity=capacity;this.stride=stride;
            data=ByteBuffer.allocate(capacity*stride).order(ByteOrder.LITTLE_ENDIAN);
        }
        ByteBuffer next(long ns){
            data.position((int)(count++%capacity)*stride);
            return data.putLong(ns);
        }
        void write(ZipOutputStream out,String name)throws IOException{
            out.putNextEntry(new ZipEntry(name));
            int kept=(int)Math.min(count,capacity),first=(int)((count-kept)%capacity);
            int n=Math.min(kept,capacity-first);
            out.write(data.array(),first*stride,n*stride);
            out.write(data.array(),0,(kept-n)*stride);
            out.closeEntry();
        }
    }
    // The 225-A-frame hand test records ~15,200 HID reports and ~690 A/B frames.
    final Ring hid,frames,usb;
    private final boolean linked;
    Trace(){this(false);}
    Trace(boolean linked){
        this.linked=linked;
        // Keep the HID and image history for the same minute as bridge PnP.
        hid=new Ring(linked?65536:16384,140);
        frames=new Ring(linked?3072:1024,36);
        usb=new Ring(linked?65536:8192,20);
    }
    // Native stores total count then 2048 x 96-byte query records.
    final ByteBuffer poses=ByteBuffer.allocateDirect(8+2048*96).order(ByteOrder.LITTLE_ENDIAN);
    final long start=System.nanoTime();
    volatile long marker;
    
    private Ring points,blobs,timing,bridge,pnp,positions;
    void sent(long ns,int seq,int flags,int left,int right,float[] one,float[] two){
        if(bridge==null)bridge=new Ring(65536,32);
        bridge.next(System.nanoTime()).putLong(ns).putInt(seq).putInt(flags).putInt(left).putInt(right);
        if(linked && (flags&PoseBridge.FLAG_HAND_UPDATE)!=0){
            if(positions==null)positions=new Ring(32768,32);
            ByteBuffer row=positions.next(seq);
            for(int i=4;i<7;i++)row.putFloat(one[i]);
            for(int i=4;i<7;i++)row.putFloat(two[i]);
        }
    }
    // Bridge only. Device B and target clocks are separate from host monotonic times.
    void pnp(PoseFrame frame,long index,long arrival,long solveNs,ByteBuffer details,ByteBuffer output){
        long published=System.nanoTime();
        if(pnp==null)pnp=new Ring(1800,240);
        ByteBuffer row=pnp.next(frame.deviceNs).putLong(index).putLong(arrival)
            .putLong(solveNs).putLong(published).putLong(frame.prediction==null?frame.deviceNs:frame.prediction.handNs);
        // Both MatchLogs, then active/valid/loss and relative pose for each HCTracker.
        for(int i=0;i<112;i+=8)row.putLong(details.getLong(i));
        for(int h=0;h<2;h++)for(int i=0;i<40;i+=8)row.putLong(output.getLong(96*h+i));
    }
    void timing(PoseFrame frame,long closingNs){
        if(timing==null)timing=new Ring(512,40);
        PoseFrame.Prediction p=frame.prediction;
        timing.next(frame.deviceNs).putLong(closingNs).putLong(System.nanoTime())
            .putLong(p==null?0:p.deviceNs).putInt(p!=null&&p.model1!=null?1:0)
            .putInt(p!=null&&p.model2!=null?1:0);
    }
    void points(long stamp,float[] left,int l,float[] right,int r,float[] quality0,float[] quality1){
        if(points==null){
            points=new Ring(linked?2048:512,16+2*128*4);
            blobs=new Ring(points.capacity,16+4*128*4);
        }
        ByteBuffer dst=points.next(stamp).putInt(l).putInt(r);
        ByteBuffer meta=blobs.next(stamp).putInt(l).putInt(r);
        if(l>64||r>64)return; // The solver reports blob capacity. No partial frame.
        for(int i=0;i<2*l;i++)dst.putFloat(left[i]);
        for(int i=0;i<2*r;i++)dst.putFloat(right[i]);
        for(int i=0;i<4*l;i++)meta.putFloat(quality0[i]);
        for(int i=0;i<4*r;i++)meta.putFloat(quality1[i]);
    }
    void report(long ns,byte[] bytes,int length){
        if(length>128)throw new IllegalArgumentException("HID >128");
        ByteBuffer dst=hid.next(ns).putInt(length).put(bytes,0,length);
        for(int i=length;i<128;i++)dst.put((byte)0);
    }
    void save(File dir,String result,long cpuMs)throws IOException{
        long end=System.nanoTime(),queries=poses.getLong(0);
        if(dir==null)throw new IOException("Trace 目录不可用");
        File tmp=File.createTempFile("trace-",".tmp",dir);
        try(ZipOutputStream out=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))){
            out.setLevel(0);
            out.putNextEntry(new ZipEntry("session.txt"));
            out.write(((linked?"PTRACE3":"PTRACE2")+"\nstart="+start+"\nend="+end+"\nmarker="+marker+"\ncpu_ms="+cpuMs+
                "\nhid="+hid.count+"\nframes="+frames.count+"\nusb="+usb.count+"\nposes="+queries+"\n"+result).getBytes("UTF-8"));
            out.closeEntry();
            if(bridge!=null)bridge.write(out,"bridge.bin");
            if(positions!=null)positions.write(out,"positions.bin");
            if(pnp!=null)pnp.write(out,"pnp.bin");
            if(timing!=null)timing.write(out,"timing.bin");
            if(points!=null){
                points.write(out,"points.bin");
                blobs.write(out,"blobs.bin");
            }
            hid.write(out,"hid.bin");frames.write(out,"frames.bin");usb.write(out,"usb.bin");
            out.putNextEntry(new ZipEntry("poses.bin"));
            byte[] row=new byte[96];
            for(long i=Math.max(0,queries-2048);i<queries;i++){
                poses.position(8+(int)(i%2048)*96);poses.get(row);out.write(row);
            }
            out.closeEntry();
        }
        if(!tmp.renameTo(new File(dir,"trace-"+start+".zip")))throw new IOException("Trace 导出失败 "+tmp);
    }
}
