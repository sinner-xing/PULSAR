package dev.pulsar.vr;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.zip.ZipFile;

// Run against two archived HID reads, the original .82 outputs and the built APK.
// Arguments: first-read-dir second-read-dir helmet.bin optical.bin PULSAR.apk
public class CalibrationSetupTest {
    private static class Replay implements CalibrationSetup.Reports {
        final byte[][][] log=new byte[2][3][];
        final int[] passes=new int[3];
        int hashes;
        Replay(String[] args)throws IOException{
            for(int i=0;i<2;i++)for(int id=129;id<=131;id++)
                log[i][id-129]=Files.readAllBytes(Paths.get(args[i],id+".hid"));
        }
        public byte[] query(int id,int seq){
            int slot=id-129;
            if(seq==1)passes[slot]++;
            if(seq==0)hashes++;
            byte[] bytes=log[Math.max(0,passes[slot]-1)][slot];
            if((seq+1)*128>bytes.length)throw new AssertionError("Unexpected request");
            return Arrays.copyOfRange(bytes,128*seq,128*(seq+1));
        }
    }
    private static byte[] asset(ZipFile apk,String name,int length)throws IOException{
        try(DataInputStream in=new DataInputStream(apk.getInputStream(apk.getEntry("assets/"+name)))){
            byte[] data=new byte[length];
            in.readFully(data);
            if(in.read()!=-1)throw new AssertionError(name);
            return data;
        }
    }
    private static void check(boolean ok,String why){
        if(!ok)throw new AssertionError(why);
    }
    public static void main(String[] args)throws Exception{
        byte[] template,leds;
        try(ZipFile apk=new ZipFile(args[4])){
            template=asset(apk,"sample-mode2.bin",10208);
            leds=asset(apk,"controller-led.bin",768);
            check(apk.getEntry("assets/helmet.bin")==null&&apk.getEntry("assets/optical.bin")==null,"Device data packaged");
        }
        Path dir=Files.createTempDirectory(Paths.get("."),"kit-test-");
        Path h=dir.resolve("helmet.bin"),o=dir.resolve("optical.bin"),stamp=dir.resolve("calibration.sha256");
        byte[] helmet=Files.readAllBytes(Paths.get(args[2])),optical=Files.readAllBytes(Paths.get(args[3]));
        Replay first=new Replay(args);
        CalibrationSetup.ensure(dir.toFile(),first,template,leds);
        check(Arrays.equals(first.passes,new int[]{2,2,2}),"Missing read");
        check(Arrays.equals(Files.readAllBytes(h),helmet)&&Arrays.equals(Files.readAllBytes(o),optical),"Reference mismatch");
        Replay again=new Replay(args);
        CalibrationSetup.ensure(dir.toFile(),again,template,leds);
        check(again.hashes==3&&Arrays.equals(again.passes,new int[3]),"Cache not reused");
        Files.delete(stamp);
        Files.setLastModifiedTime(h,java.nio.file.attribute.FileTime.fromMillis(1000000000000L));
        CalibrationSetup.ensure(dir.toFile(),new Replay(args),template,leds);
        check(Files.getLastModifiedTime(h).toMillis()==1000000000000L,"Legacy file overwritten");
        byte[] oldStamp=Files.readAllBytes(stamp);
        Replay mismatch=new Replay(args);
        mismatch.log[0][0][50]^=1;
        mismatch.log[1][0][50]^=1;
        mismatch.log[1][0][128+51]^=1;
        try{
            CalibrationSetup.ensure(dir.toFile(),mismatch,template,leds);
            throw new AssertionError("Different payloads accepted");
        }catch(IOException e){check(e.getMessage().contains("两次标定读取不一致"),e.toString());}
        check(Arrays.equals(oldStamp,Files.readAllBytes(stamp))&&Arrays.equals(helmet,Files.readAllBytes(h))&&
            Arrays.equals(optical,Files.readAllBytes(o)),"Failed read modified files");
        Replay changed=new Replay(args);
        for(int pass=0;pass<2;pass++){
            byte[] rows=changed.log[pass][0];
            rows[50]^=1;
            int offset=64+38;
            for(int i=128;i<rows.length;i+=128){
                int len=(rows[i+47]&255)-3;
                if(offset<len){rows[i+51+offset]^=1;break;}
                offset-=len;
            }
        }
        CalibrationSetup.ensure(dir.toFile(),changed,template,leds);
        check(!Arrays.equals(helmet,Files.readAllBytes(h))&&!Arrays.equals(optical,Files.readAllBytes(o)),"Changed kit ignored");
        Files.delete(o);
        CalibrationSetup.ensure(dir.toFile(),new Replay(args),template,leds);
        check(Arrays.equals(helmet,Files.readAllBytes(h))&&Arrays.equals(optical,Files.readAllBytes(o)),"Missing file");
        byte[] broken=optical.clone();
        broken[0]^=1;
        Files.write(o,broken);
        try{
            CalibrationSetup.ensure(dir.toFile(),new Replay(args),template,leds);
            throw new AssertionError("Damaged cache accepted");
        }catch(IOException e){check(e.getMessage().contains("校验失败"),e.toString());}
        Files.delete(o);Files.delete(h);Files.delete(stamp);Files.delete(dir);
        System.out.println("PASS first use, exact reference pair, cached reuse, legacy pair, inconsistent reads, replacement, missing file and corruption");
    }
}
