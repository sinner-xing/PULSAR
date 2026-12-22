package dev.pulsar.vr;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.Locale;

/** Transient sensor-space overlay. Never retain an earlier frame's skeleton. */
final class BareView extends View {
    private static final int[] COLORS={0xff59f2cc,0xffffb66e};
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final Bitmap[] eyes={Bitmap.createBitmap(640,480,Bitmap.Config.ARGB_8888),
                                 Bitmap.createBitmap(640,480,Bitmap.Config.ARGB_8888)};
    private final int[] rgb=new int[640*480];
    private final float[] points=new float[2*BareHands.STRIDE];
    private final String[] labels=new String[2];
    private String status;

    BareView(Context context){
        super(context);
        setBackgroundColor(0xff0b1220);
        setContentDescription("裸手双目实时预览");
    }

    synchronized void show(byte[] images,float[] result,float[][] world,boolean hasPose,
                           long ns,long cost,int busy){
        for(int i=0;i<2;i++){
            for(int j=0;j<rgb.length;j++)rgb[j]=0xff000000|(images[i*rgb.length+j]&255)*0x010101;
            eyes[i].setPixels(rgb,0,640,0,0,640,480);
        }
        System.arraycopy(result,0,points,0,points.length);
        status=String.format(Locale.ROOT,"A  %.3f s   ·   推理 %.1f ms   ·   忙帧 %d   ·   %s",
                             ns/1e9,cost/1e6,busy,hasPose?"头姿有效":"无有效头姿");
        for(int h=0;h<2;h++){
            String channel=h==0?"L  ":"R  ";
            int state=(int)points[h*BareHands.STRIDE];
            if(world[h]!=null){
                float[] p=world[h];
                labels[h]=channel+String.format(Locale.ROOT,"腕部世界坐标 (m)   %.3f   %.3f   %.3f",p[0],p[1],p[2]);
            }else labels[h]=channel+(state==0?"未检出":state==1?"候选未通过":state==2?"仅二维 · 双目几何无效":"机体坐标 · 无头姿");
        }
        postInvalidateOnAnimation();
    }

    @Override protected synchronized void onDraw(Canvas c){
        float w=getWidth(),h=getHeight(),dp=getResources().getDisplayMetrics().density;
        float text=Math.min(15*dp,w/34);
        paint.setTextSize(text);
        paint.setColor(0xffecf0ff);
        c.drawText(status==null?"等待双目 A 帧":status,text,text*1.7f,paint);
        if(status==null)return;
        for(int k=0;k<2;k++){
            paint.setColor(COLORS[k]);
            c.drawText(labels[k],text,text*(3.3f+k*1.5f),paint);
        }
        float top=6*text;
        boolean landscape=w>h-top;
        float cellW=landscape?w/2:w, cellH=landscape?h-top:(h-top)/2;
        float scale=Math.min((cellW-8*dp)/640,(cellH-8*dp)/480);
        if(scale<=0)return;
        for(int i=0;i<2;i++){
            c.save();
            c.translate((cellW-640*scale)/2+(landscape?i*cellW:0),
                        top+(cellH-480*scale)/2+(landscape?0:i*cellH));
            c.scale(scale,scale);
            c.clipRect(0,0,640,480);
            c.drawBitmap(eyes[i],null,new Rect(0,0,640,480),paint);
            paint.setColor(0xbb0b1220);
            c.drawRect(0,0,90,36,paint);
            paint.setColor(Color.WHITE);
            paint.setTextSize(22);
            c.drawText("相机 "+i,10,26,paint);
            for(int k=0;k<2;k++){
                int base=k*BareHands.STRIDE;
                if(points[base]<2)continue;
                int start=base+1+2*i;
                paint.setStrokeWidth(3);
                paint.setColor(COLORS[k]);
                for(int j=1;j<21;j++){
                    int a=start+7*j,b=start+7*((j-1)%4==0?0:j-1);
                    c.drawLine(points[b],points[b+1],points[a],points[a+1],paint);
                }
                for(int j=0;j<21;j++){
                    int a=start+7*j;
                    paint.setColor(0xff081322);
                    c.drawCircle(points[a],points[a+1],5,paint);
                    paint.setColor(COLORS[k]);
                    c.drawCircle(points[a],points[a+1],3.5f,paint);
                }
            }
            c.restore();
        }
    }
}
