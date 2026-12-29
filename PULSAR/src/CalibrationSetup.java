package dev.pulsar.vr;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;

final class CalibrationSetup {
    interface Reports { byte[] query(int id,int seq)throws Exception; }
    private static final int[] IDS={129,131,130};

    private static byte[] identity(Reports reports,int id)throws Exception{
        byte[] row=reports.query(id,0);
        if(row.length!=128||(row[44]&255)!=128||row[47]!=34||row[49]!=1)
            throw new IOException("套件标定摘要无效 id="+id);
        return new Inputs.Calibration(id).hash(row);
    }

    static byte[] read(Reports reports,int id,byte[] expected)throws Exception{
        byte[] before=identity(reports,id);
        if(expected!=null&&!Arrays.equals(expected,before))throw new IOException("套件标定已变化 id="+id);
        Inputs.Calibration cal=new Inputs.Calibration(id);
        for(int seq=1;;seq++){
            byte[] row=reports.query(id,seq);
            cal.add(row);
            if(seq==(row[49]&255))break;
        }
        byte[] payload=cal.finish();
        if(!Arrays.equals(before,identity(reports,id)))throw new IOException("读取期间套件标定变化 id="+id);
        new CalibrationData(id,payload);
        return payload;
    }

    private static void publish(File dir,String name,byte[] bytes)throws IOException{
        File file=new File(dir,name);
        if(file.length()==bytes.length&&Arrays.equals(Files.readAllBytes(file.toPath()),bytes))return;
        File tmp=new File(dir,name+".tmp");
        try(FileOutputStream out=new FileOutputStream(tmp)){
            out.write(bytes);
            out.getFD().sync();
        }
        Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }

    static void ensure(File dir,Reports reports,byte[] template,byte[] leds)throws Exception{
        byte[][] ids=new byte[IDS.length][];
        MessageDigest key=MessageDigest.getInstance("SHA-256");
        for(int i=0;i<IDS.length;i++){
            ids[i]=identity(reports,IDS[i]);
            key.update(ids[i]);
        }
        key.update(template);
        byte[] kit=key.digest(leds);
        File helmet=new File(dir,"helmet.bin"),optical=new File(dir,"optical.bin");
        File stamp=new File(dir,"calibration.sha256");
        if(stamp.exists()&&helmet.exists()&&optical.exists()){
            byte[] saved=Files.readAllBytes(stamp.toPath());
            if(saved.length!=64)throw new IOException("套件标定记录长度错误");
            if(Arrays.equals(kit,Arrays.copyOf(saved,32))){
                if(helmet.length()!=10208||optical.length()!=1072)throw new IOException("套件标定文件长度错误");
                key.update(Files.readAllBytes(helmet.toPath()));
                if(!Arrays.equals(key.digest(Files.readAllBytes(optical.toPath())),Arrays.copyOfRange(saved,32,64)))
                    throw new IOException("套件标定文件校验失败");
                return;
            }
        }

        byte[][] first=new byte[IDS.length][];
        for(int pass=0;pass<2;pass++)for(int i=0;i<IDS.length;i++){
            byte[] data=read(reports,IDS[i],ids[i]);
            if(pass==0)first[i]=data;
            else if(!Arrays.equals(first[i],data))throw new IOException("两次标定读取不一致 id="+IDS[i]);
        }
        KitConfig cfg=new KitConfig(first[0],template,leds);
        byte[] record=Arrays.copyOf(kit,64);
        key.update(cfg.helmet);
        System.arraycopy(key.digest(cfg.optical),0,record,32,32);
        // Commit the identity only after both files. A partial update cannot pass the pair check.
        publish(dir,"helmet.bin",cfg.helmet);
        publish(dir,"optical.bin",cfg.optical);
        publish(dir,"calibration.sha256",record);
    }
}
