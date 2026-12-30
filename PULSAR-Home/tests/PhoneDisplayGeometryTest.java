package dev.pulsar.home;

import static dev.pulsar.home.VrEngineNative.*;

public final class PhoneDisplayGeometryTest {
    private static void near(float actual, float expected) {
        if (!(Math.abs(actual - expected) < 1e-5f))
            throw new AssertionError(actual + " != " + expected);
    }

    private static void point(float[] mapped, float u, float v) {
        near(mapped[0], u);
        near(mapped[1], v);
    }

    public static void main(String[] args) {
        for (int[] display : new int[][]{{3040,1904}, {1904,3040}, {1920,1080}, {1080,1920},
                                         {1081,2243}, {2243,1081}, {1600,1600}}) {
            int width = display[0], height = display[1];
            PhoneDisplayGeometry g = new PhoneDisplayGeometry(width, height, STEREO_2D, true,
                    0, VideoTrim.NONE, false, VIEW_EYE_BOTH, 0, 0, false, false, 0);
            near(g.aspect, (float)width / height);
            if (g.portrait != (width < height)) throw new AssertionError("orientation");
            point(g.map(0,0,0),0,0);
            point(g.map(1,1,0),1,1);
            point(g.map(.2f,.8f,0),.2f,.8f);
            point(g.map(.2f,.8f,.05f),.23f,.77f);
        }
        for (int mode = 1; mode <= 4; mode++) {
            for (int view = 0; view < 3; view++) {
                for (int flags = 0; flags < 4; flags++) {
                    boolean swap = (flags & 1) != 0, flip = (flags & 2) != 0;
                    PhoneDisplayGeometry g = new PhoneDisplayGeometry(1920,1080, mode, false,
                            0,VideoTrim.NONE,swap,view,0,0,flip,false,0);
                    int eye = view == VIEW_EYE_RIGHT ? 1 : 0;
                    if (swap) eye = 1 - eye;
                    if (flip) eye = 1 - eye;
                    float center = eye == 0 ? .25f : .75f;
                    if (mode <= 2) point(g.map(.5f,.5f,0),center,.5f);
                    else point(g.map(.5f,.5f,0),.5f,center);
                }
            }
        }
        PhoneDisplayGeometry cropped = new PhoneDisplayGeometry(1600,1000,STEREO_HALF_SBS,true,
                0,new int[]{100,200,100,0},false,VIEW_EYE_RIGHT,0,0,false,false,0);
        near(cropped.aspect,16f/9);
        point(cropped.map(0,0,0),.55f+2f/1600,.23f);
        point(cropped.map(1,1,0),.95f-2f/1600,.95f);
        PhoneDisplayGeometry rotated = new PhoneDisplayGeometry(1600,1000,STEREO_2D,true,
                0,new int[]{100,200,0,0},false,VIEW_EYE_BOTH,0,0,true,false,1);
        near(rotated.aspect,1f/1.8f);
        point(rotated.map(.25f,.75f,0),.775f,.4f);
        PhoneDisplayGeometry aligned = new PhoneDisplayGeometry(1920,1080,STEREO_HALF_OU,false,
                0,VideoTrim.NONE,false,VIEW_EYE_BOTH,.08f,.04f,false,false,0);
        point(aligned.map(.5f,.52f,0),.46f,.25f);
        PhoneDisplayGeometry bars = new PhoneDisplayGeometry(1920,1080,STEREO_FULL_SBS,true,
                .25f, VideoTrim.NONE,false,VIEW_EYE_BOTH,0,0,false,false,0);
        near(bars.aspect,16f/9);
        point(bars.map(.5f,0,0),.25f,.25f);
        PhoneDisplayGeometry vr = new PhoneDisplayGeometry(1920,1080,STEREO_VR180,true,
                .1f,VideoTrim.NONE,false,VIEW_EYE_RIGHT,0,0,false,false,0);
        point(vr.map(.5f,0,0),.75f,.1f);
        System.out.println("Phone display geometry tests passed");
    }
}
