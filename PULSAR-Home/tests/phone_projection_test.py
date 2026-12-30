"""Run from any directory with Python 3 and a JDK. No device or Android runtime needed."""

from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory


def check(work):
    tests = Path(__file__).resolve().parent
    src = tests.parent / "src/dev/pulsar/home"

    def mock(name, body):
        package, classname = name.rsplit(".", 1)
        (work / (classname + ".java")).write_text(f"package {package};\n{body}\n")

    # Exercise the original geometry helpers without loading the ARM64 JNI library.
    mock("android.content.res.AssetManager", "public class AssetManager {}")
    mock("android.view.Surface", "public class Surface {}")
    engine = work / "VrEngineNative.java"
    engine.write_text((src / engine.name).read_text().replace('System.loadLibrary("pulsar_home");', ''))
    run(["javac", "-d", work, *work.glob("*.java"), src / "VideoTrim.java",
         src / "PhoneDisplayGeometry.java", tests / "PhoneDisplayGeometryTest.java"], check=True)
    run(["java", "-ea", "-cp", work, "dev.pulsar.home.PhoneDisplayGeometryTest"], check=True)

    # The real session runs against a manually drained main queue and a fake frame producer.
    mock('android.content.Intent', 'public class Intent {}')
    mock('android.os.Build', 'public class Build {public static class VERSION {public static int SDK_INT=35;}}')
    mock('android.os.Handler', '''public class Handler {
        java.util.Queue<Runnable> jobs=new java.util.ArrayDeque<>();
        public boolean post(Runnable job){return jobs.add(job);}
        public void drain(){while(!jobs.isEmpty())jobs.remove().run();}
    }''')
    mock('android.util.Log', 'public class Log {public static int e(String tag,String msg, Throwable e){assert "injected unlock error".equals(e.getMessage());return 0;}}')
    mock('android.graphics.Point', 'public class Point {public int x,y;}')
    mock('android.graphics.SurfaceTexture', '''public class SurfaceTexture {
        public interface Listener {void frame(SurfaceTexture t);}
        public Listener listener;
        public boolean released, fail;
        public Runnable duringUpdate;
        public int w,h;
        public SurfaceTexture(int id){assert id==17;}
        public void setDefaultBufferSize(int w,int h){this.w=w;this.h=h;}
        public void setOnFrameAvailableListener(Listener l){listener=l;}
        public void setOnFrameAvailableListener(Listener l,android.os.Handler hand){listener=l;}
        public void updateTexImage(){assert !released;if(fail)throw new IllegalStateException("frame");if(duringUpdate!=null)duringUpdate.run();}
        public void getTransformMatrix(float[] m){}
        public int getDataSpace(){return 0;}
        public long getTimestamp(){return 1;}
        public void release(){assert !released;released=true;}
    }''')
    mock('android.view.Surface', '''public class Surface {
        public static final int ROTATION_0=0; public android.graphics.SurfaceTexture texture;
        public boolean released;
        public Surface(android.graphics.SurfaceTexture st){texture=st;}
        public void release(){assert !released;released=true;}
    }''')
    mock('android.view.Display', '''public class Display {
        public static final int DEFAULT_DISPLAY=0,INVALID_DISPLAY=-1;
        public int w=3040,h=1904,rotation; public int getRotation(){return rotation;}
        public void getRealSize(android.graphics.Point p){p.x=w;p.y=h;}
        public int getDisplayId(){return 42;}
    }''')
    mock('android.hardware.DataSpace', 'public class DataSpace {public static final int TRANSFER_ST2084=2,TRANSFER_HLG=3;public static int getTransfer(int v){return v;}}')
    mock('android.hardware.display.DisplayManager', '''public class DisplayManager {
        public static final int VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR=1;
        public android.view.Display screen=new android.view.Display();
        public android.view.Display getDisplay(int id){assert id==0;return screen;}
    }''')
    mock('android.hardware.display.VirtualDisplay', '''public class VirtualDisplay {
        public int w,h,changes;
        public android.view.Surface surface;
        public boolean released;
        public void resize(int w,int h,int dpi){assert surface==null && !released;changes++;this.w=w;this.h=h;}
        public void setSurface(android.view.Surface s){assert !released; if(s!=null)assert !s.released && s.texture.w==w && s.texture.h==h;surface=s;}
        public android.view.Display getDisplay(){return new android.view.Display();}
        public void release(){assert !released;released=true;surface=null;}
    }''')
    mock('android.media.projection.MediaProjectionManager', '''public class MediaProjectionManager {
        public MediaProjection last;
        public MediaProjection getMediaProjection(int rc,android.content.Intent data){return last=new MediaProjection();}
    }''')
    mock('android.media.projection.MediaProjection', '''import android.hardware.display.VirtualDisplay;
    public class MediaProjection {
        public static abstract class Callback {public abstract void onStop();public abstract void onCapturedContentResize(int width,int height);}
        public Callback cb;
        public int creates;
        public boolean stopped,unregistered,fail;
        public VirtualDisplay display;
        public void registerCallback(Callback cb,android.os.Handler main){this.cb=cb;}
        public void unregisterCallback(Callback cb){assert cb==this.cb;unregistered=true;}
        public VirtualDisplay createVirtualDisplay(String name,int w,int h,int dpi,int flags,android.view.Surface s,Object c,android.os.Handler main){
            assert !stopped && !unregistered && cb!=null;creates++;assert creates==1;
            if(fail)throw new IllegalStateException("create");
            display=new VirtualDisplay();display.w=w;display.h=h;display.setSurface(s);return display;
        }
        public void stop(){assert !stopped && unregistered;stopped=true;}
    }''')
    mock('dev.pulsar.home.DebugLogger', 'class DebugLogger {static void logf(String tag,String fmt,Object... args){}}')
    mock('dev.pulsar.home.VrEngineNative', '''class VrEngineNative {
        static final int SLOT_PHONE_APP=0;
        static boolean live;
        static int getWindowTexture(int id){assert id==0;return 17;}
        static void setWindowTexMatrix(int i,float[] m,boolean has,long ts,int rev,boolean hdr){assert i==0;live=has;}
    }''')
    mock('dev.pulsar.home.VrHostService', '''import android.hardware.display.DisplayManager;
    import android.media.projection.MediaProjectionManager;
    class VrHostService {
        DisplayManager dm=new DisplayManager();
        MediaProjectionManager manager=new MediaProjectionManager();
        int failures,densityDpi=320;
        boolean suspended;
        android.os.Handler main=new android.os.Handler();
        PhoneProjectionSession session=new PhoneProjectionSession(this,main);
        VrHostService getResources(){return this;}
        VrHostService getConfiguration(){return this;}
        <T>T getSystemService(Class<T> type){return type.cast(type==DisplayManager.class?dm:manager);}
        void markHudDirty(){}
        void stopPhoneProjection(){session.stop();}
        void failPhoneProjection(RuntimeException e){failures++;session.stop();}
        void onPhoneProjectionResized(){}
        int first;
        void onPhoneFrameReady(){first++;}
        boolean canBindPhoneOutput(){return !suspended;}
    }''')

    run(["javac", "-d", work, *work.glob("*.java"), src / "PhoneProjectionSession.java",
         tests / "PhoneProjectionSessionTest.java"], check=True)
    run(["java", "-ea", "-cp", work, "dev.pulsar.home.PhoneProjectionSessionTest"],
        check=True, timeout=15)


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        check(Path(directory))
