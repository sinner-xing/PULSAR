package dev.pulsar.openxr;

import android.app.Activity;
import android.app.Application;
import android.app.Presentation;
import android.content.Context;
import dev.pulsar.link.Control;
import java.io.IOException;
import java.io.DataInputStream;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.ErrnoException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import static dev.pulsar.link.Control.*;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;

import java.util.Locale;

/**
 * Hosted inside the OpenXR client process by libopenxr_pulsar.so.
 * Owns the external CV10 Presentation window, SurfaceView, DisplayListener, and
 * ActivityLifecycleCallbacks for the specific client Activity passed via
 * XrInstanceCreateInfoAndroidKHR.
 *
 * Strictly selects a CV10-compatible external display (never treats an arbitrary
 * secondary display as CV10 and never substitutes fabricated dimensions/refresh).
 * Tracks requested vs actual display mode separately and propagates fatal errors.
 */
public final class Cv10DisplayHost {
    private static final String TAG = "PulsarOpenXR";

    private final Activity activity;
    private final Application app;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DisplayManager displayManager;

    volatile boolean detached = false;
    private volatile boolean activityResumed = false;
    private volatile boolean activityStopping = false;
    private volatile boolean activityDestroyed = false;

    // Surface and actual display mode fields are guarded together by stateLock so generation,
    // surface dimensions, physical mode dimensions, modeId, and Hz are read/written atomically.
    private final Object stateLock = new Object();
    private Surface currentSurface = null;
    private int surfaceW = 0;
    private int surfaceH = 0;
    private int surfaceGeneration = 0;

    // Requested vs actual display mode (0 / -1 means unknown, never fabricated).
    private volatile int requestedModeId = -1;
    private volatile int requestedW = 0;
    private volatile int requestedH = 0;
    private volatile float requestedHz = 0.0f;

    private int actualModeId = -1;
    private int actualW = 0;
    private int actualH = 0;
    private float actualHz = 0.0f;

    private volatile String displaySummary = "DETACHED";
    private volatile String fatalError = "";

    private Cv10Presentation presentation = null;
    private int currentDisplayId = -1;
    private boolean listenersRegistered = false;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) {
            Log.i(TAG, "[DISPLAY] onDisplayAdded id=" + displayId);
            if (granted && !detached && !activityStopping && !activityDestroyed) {
                ensurePresentationOnMain();
            }
        }

        @Override public void onDisplayRemoved(int displayId) {
            Log.i(TAG, "[DISPLAY] onDisplayRemoved id=" + displayId);
            if (displayId == currentDisplayId) {
                dismissPresentationOnMain();
                displaySummary = "NO_CV10_DISPLAY";
            }
        }

        @Override public void onDisplayChanged(int displayId) {
            if (displayId == currentDisplayId && displayManager != null) {
                Display d = displayManager.getDisplay(displayId);
                if (d != null) {
                    updateActualMode(d);
                    int aId, aW, aH;
                    float aHz;
                    synchronized (stateLock) {
                        aId = actualModeId;
                        aW = actualW;
                        aH = actualH;
                        aHz = actualHz;
                    }
                    Log.i(TAG, String.format(Locale.ROOT,
                            "[DISPLAY] onDisplayChanged id=%d reqMode=%d(%dx%d@%.2fHz) actualMode=%d(%dx%d@%.2fHz)",
                            displayId,
                            requestedModeId, requestedW, requestedH, requestedHz,
                            aId, aW, aH, aHz));
                }
            }
        }
    };

    private final Application.ActivityLifecycleCallbacks lifecycleCallbacks =
            new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle savedInstanceState) {}
                @Override public void onActivityStarted(Activity a) {
                    if (a != activity) return;
                    Log.i(TAG, "[XR-02] Client Activity onStart pkg=" + a.getPackageName());
                    activityStopping = false;
                }
                @Override public void onActivityResumed(Activity a) {
                    if (a != activity) return;
                    Log.i(TAG, "[XR-02] Client Activity onResume pkg=" + a.getPackageName());
                    activityResumed = true;
                    activityStopping = false;
                    if (detached || !fatalError.isEmpty()) return;
                    if (control == null) {
                        requestControl();
                    } else if (granted) ensurePresentationOnMain();
                }
                @Override public void onActivityPaused(Activity a) {
                    if (a != activity) return;
                    Log.i(TAG, "[XR-02] Client Activity onPause finishing=" + a.isFinishing());
                    activityResumed = false;
                    // A second XR activity can resume before the old one reaches
                    // onStop. End display/pose ownership before that handoff.
                    if (a.isFinishing()) activityStopping = true;
                    releaseOnMain();
                }
                @Override public void onActivityStopped(Activity a) {
                    if (a != activity) return;
                    Log.i(TAG, "[XR-02] Client Activity onStop finishing=" + a.isFinishing());
                    activityResumed = false;
                    activityStopping = true;
                    // A client can keep its XrSession in IDLE for the whole background period.
                    releaseOnMain();
                }
                @Override public void onActivitySaveInstanceState(Activity a, Bundle outState) {}
                @Override public void onActivityDestroyed(Activity a) {
                    if (a != activity) return;
                    Log.i(TAG, "[XR-02] Client Activity onDestroy");
                    activityResumed = false;
                    activityStopping = true;
                    activityDestroyed = true;
                    releaseOnMain();
                    unregisterListenersOnMain();
                }
            };

    public Cv10DisplayHost(Activity activity) {
        this.activity = activity;
        this.app = activity.getApplication();
        this.displayManager = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
        this.activityResumed = !activity.isFinishing() && !activity.isDestroyed();
        this.activityDestroyed = activity.isDestroyed();
        this.activityStopping = activity.isFinishing() || activity.isDestroyed();
        if (this.displayManager == null) {
            setFatalError("DisplayManager service unavailable");
        }
        Log.i(TAG, "[DISPLAY] Cv10DisplayHost constructed pkg=" + activity.getPackageName()
                + " pid=" + Process.myPid() + " uid=" + Process.myUid()
                + " resumed=" + activityResumed + " destroyed=" + activityDestroyed);
    }

    private void setFatalError(String msg) {
        fatalError = (msg != null && !msg.isEmpty()) ? msg : "UNKNOWN_DISPLAY_ERROR";
        displaySummary = "FATAL: " + fatalError;
        Log.e(TAG, "[DISPLAY] FATAL: " + fatalError);
    }

    public static String probeClientEnvironment(Activity activity) {
        String pkg=activity.getPackageName();
        String summary="pkg="+pkg+" pid="+Process.myPid()+" uid="+Process.myUid()+" transport=local";
        // Check the actual caller UID without requesting input or disturbing Home.
        Handler main=new Handler(Looper.getMainLooper());
        main.post(()->{
            Control[] probe=new Control[1];
            Runnable timeout=()->{
                Log.e(TAG,"[PROBE] control timeout "+pkg);
                probe[0].close();
            };
            probe[0]=new Control(activity.getApplicationContext(),main.getLooper(),(event,id,mode,detail)->{
                main.removeCallbacks(timeout);
                Log.i(TAG,"[PROBE] control "+pkg+" event="+event+" "+detail);
                probe[0].close();
            },STATUS,0);
            main.postDelayed(timeout,TIMEOUT_MS);
            probe[0].bind(runtimePackage());
        });
        return summary;
    }

    private static native String runtimePackage();
    private static native void receivePose(byte[] packet,long hostNs);
    private volatile int handoff,boundary;
    private volatile boolean granted,releaseFailed;
    private volatile Control control;
    private boolean waitingSurface;
    private final Runnable timeout=()->{
        if(!detached && !granted && control!=null){
            setFatalError("PULSAR timeout during XR handoff");
            releaseOnMain();
        }
    };
    private void requestControl(){
        Log.i(TAG,"PULSAR request package="+activity.getPackageName()+" uid="+android.os.Process.myUid());
        control=new Control(activity,Looper.getMainLooper(),this::event,REQUEST,CONTROLLER);
        mainHandler.postDelayed(timeout,TIMEOUT_MS);
        control.bind(runtimePackage());
    }

    private ParcelFileDescriptor poses;
    private DataInputStream poseInput;
    private Thread receiver;

    private void event(int what,int id,int value,String detail){
        if(detached)return;
        switch(what){
            case PENDING: handoff=id;break;
            case PREPARE:
                if(id!=handoff)return;
                waitingSurface=true;
                ensurePresentationOnMain();
                if(!fatalError.isEmpty())releaseOnMain();
                break;
            case ACTIVE:
                synchronized(this){
                    if(detached || id!=handoff || granted)return;
                    poses=control.takePoseChannel();
                    if(poses==null){
                        setFatalError("Missing PLSR channel");
                        releaseOnMain();
                        return;
                    }
                    poseInput=new DataInputStream(new ParcelFileDescriptor.AutoCloseInputStream(poses));
                    boundary=value;
                    receivePose(null,0);
                    granted=true;
                    receiver=new Thread(this::receive,"PulsarXR-Rx");
                    receiver.start();
                    mainHandler.removeCallbacks(timeout);
                }
                break;
            case OFF:
                // No active source yet. Leave the session unfocused so onResume
                // can acquire the channel after the user starts tracking.
                Log.w(TAG,"[XR-02] Waiting for tracking: "+detail);
                releaseOnMain();
                break;
            case ERROR: case STOPPED:
                setFatalError("PULSAR "+detail);
                releaseOnMain();
                break;
        }
    }
    private void receive(){
        // UNIX stream reads can split or coalesce writes. Deliver one complete
        // PLSR v1 packet to the tracker per call, including both input blocks.
        byte[] buf=new byte[152];
        ByteBuffer header=ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        int next=boundary;
        try{
            while(granted){
                poseInput.readFully(buf);
                if(!granted)break;
                if(header.getInt(0)!=0x52534c50 || header.getShort(4)!=1)
                    throw new IOException("Invalid PLSR header");
                int seq=header.getInt(8);
                if(seq-next<0)continue;
                if(next==boundary)Log.i(TAG,"[XR-02] First local PLSR frame id="+handoff+" seq="+seq);
                next=seq+1;
                receivePose(buf,System.nanoTime());
            }
        }catch(IOException e){
            if(granted){
                Thread failed=Thread.currentThread();
                mainHandler.post(()->{
                    if(receiver!=failed || !granted)return;
                    setFatalError("PLSR channel "+e);
                    releaseOnMain();
                });
            }
        }finally{receivePose(null,0);}
    }
    public boolean startTracking(){
        // NativeActivity can wait for the XR worker to process APP_CMD_START.
        // Never block xrCreateSession waiting for a callback on that main thread.
        return mainHandler.post(()->{
            if(detached)return;
            registerListenersOnMain();
            if(activityResumed && !activityStopping && !activityDestroyed && control==null)requestControl();
        });
    }
    public void attach() {
        detached=false;
        android.app.ActivityManager.RunningAppProcessInfo process=new android.app.ActivityManager.RunningAppProcessInfo();
        android.app.ActivityManager.getMyMemoryState(process);
        if(process.importance!=android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                !activityResumed || activityStopping || activityDestroyed ||
                displayManager==null || findCv10ExternalDisplay()==null){
            setFatalError("XR handoff requires a foreground activity and CV10 display");
            return;
        }
    }

    private synchronized boolean stopReceiver(){
        granted=false;
        if(poses!=null){
            // Wake a blocking read before joining, even while the writer is idle.
            try{Os.shutdown(poses.getFileDescriptor(),OsConstants.SHUT_RD);}
            catch(ErrnoException e){
                setFatalError("PLSR shutdown "+e);
                releaseFailed=true;
                return false;
            }
        }
        if(receiver!=null){
            try{receiver.join();}
            catch(InterruptedException e){
                Thread.currentThread().interrupt();
                releaseFailed=true;
                setFatalError("PLSR receiver join interrupted");
                return false;
            }
        }
        receiver=null;
        if(poseInput!=null){
            try{poseInput.close();}
            catch(IOException e){
                setFatalError("PLSR close "+e);
                releaseFailed=true;
                return false;
            }
            poseInput=null;
            poses=null;
        }
        return true;
    }

    private void releaseOnMain(){
        mainHandler.removeCallbacks(timeout);
        waitingSurface=false;
        if(!stopReceiver())return;
        dismissPresentationOnMain();
        Control previous=control;
        control=null;
        int id=handoff;
        handoff=0;
        if(previous!=null){
            if(!releaseFailed && id!=0 && previous.isConnected())previous.send(RELEASED,id,0);
            previous.close();
        }
    }

    public void detach() {
        if(detached)return;
        detached=true;
        stopReceiver();
        Runnable finish=()->{
            releaseOnMain();
            unregisterListenersOnMain();
        };
        if(Looper.myLooper()==Looper.getMainLooper())finish.run();
        else mainHandler.post(finish);
    }

    private void registerListenersOnMain() {
        if (detached) {
            dismissPresentationOnMain();
            unregisterListenersOnMain();
            return;
        }
        if (!listenersRegistered) {
            listenersRegistered = true;
            if (app != null) {
                app.registerActivityLifecycleCallbacks(lifecycleCallbacks);
            }
            if (displayManager != null) {
                displayManager.registerDisplayListener(displayListener, mainHandler);
            }
        }
    }

    private void unregisterListenersOnMain() {
        if (listenersRegistered) {
            listenersRegistered = false;
            try {
                if (app != null) app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks);
            } catch (Throwable t) {
                Log.w(TAG, "[DISPLAY] unregisterActivityLifecycleCallbacks failed: " + t, t);
            }
            try {
                if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable t) {
                Log.w(TAG, "[DISPLAY] unregisterDisplayListener failed: " + t, t);
            }
        }
    }

    /**
     * Strict CV10 external display filter (brand name alone is NEVER accepted).
     * Requires a non-default display that exposes a 3200x1600 physical mode.
     */
    public static boolean isCv10DisplayCandidate(int displayId, String name, int[][] supportedModes) {
        if (displayId == 0) {  // Display.DEFAULT_DISPLAY == 0
            return false;
        }
        if (supportedModes != null) {
            for (int[] m : supportedModes) {
                if (m != null && m.length >= 2 && m[0] == 3200 && m[1] == 1600) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasCv10Dimensions(Display d) {
        Display.Mode active = d.getMode();
        if (active != null && active.getPhysicalWidth() == 3200 && active.getPhysicalHeight() == 1600) {
            return true;
        }
        Display.Mode[] modes = d.getSupportedModes();
        if (modes != null) {
            for (Display.Mode m : modes) {
                if (m.getPhysicalWidth() == 3200 && m.getPhysicalHeight() == 1600) {
                    return true;
                }
            }
        }
        return false;
    }

    private Display findCv10ExternalDisplay() {
        if (displayManager == null) return null;
        Display[] all = displayManager.getDisplays();
        if (all == null) return null;

        for (Display d : all) {
            Display.Mode active = d.getMode();
            StringBuilder modesStr = new StringBuilder();
            Display.Mode[] modes = d.getSupportedModes();
            int modeCount = (active != null ? 1 : 0) + (modes != null ? modes.length : 0);
            int[][] modeDims = new int[modeCount][2];
            int mi = 0;
            if (active != null) {
                modeDims[mi][0] = active.getPhysicalWidth();
                modeDims[mi][1] = active.getPhysicalHeight();
                mi++;
            }
            if (modes != null) {
                for (Display.Mode m : modes) {
                    if (modesStr.length() > 0) modesStr.append(",");
                    modesStr.append(String.format(Locale.ROOT, "%d:%dx%d@%.2f",
                            m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate()));
                    modeDims[mi][0] = m.getPhysicalWidth();
                    modeDims[mi][1] = m.getPhysicalHeight();
                    mi++;
                }
            }
            Log.i(TAG, String.format(Locale.ROOT,
                    "[DISPLAY] Enum id=%d name=\"%s\" active=%d:%dx%d@%.2fHz supported=[%s]",
                    d.getDisplayId(), d.getName(),
                    active != null ? active.getModeId() : -1,
                    active != null ? active.getPhysicalWidth() : 0,
                    active != null ? active.getPhysicalHeight() : 0,
                    active != null ? active.getRefreshRate() : d.getRefreshRate(),
                    modesStr.toString()));

            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;

            if (!isCv10DisplayCandidate(d.getDisplayId(), d.getName(), modeDims)) {
                Log.w(TAG, "[DISPLAY] Skipping non-CV10 external display id=" + d.getDisplayId()
                        + " name=\"" + d.getName() + "\" (no 3200x1600 physical mode)");
                continue;
            }
            return d;
        }
        return null;
    }

    private static Display.Mode pickBestMode(Display d) {
        Display.Mode active = d.getMode();
        Display.Mode[] modes = d.getSupportedModes();
        if (modes == null || modes.length == 0) return active;

        Display.Mode best = active;
        for (Display.Mode m : modes) {
            boolean is3200 = (m.getPhysicalWidth() == 3200 && m.getPhysicalHeight() == 1600);
            boolean bestIs3200 = (best != null && best.getPhysicalWidth() == 3200 && best.getPhysicalHeight() == 1600);
            if (is3200 && !bestIs3200) {
                best = m;
            } else if (best == null || (is3200 == bestIs3200 && m.getRefreshRate() > best.getRefreshRate())) {
                best = m;
            }
        }
        return best;
    }

    private void updateActualMode(Display d) {
        Display.Mode active = d.getMode();
        float fallbackHz = d.getRefreshRate();
        synchronized (stateLock) {
            if (active != null && active.getPhysicalWidth() > 0 && active.getPhysicalHeight() > 0) {
                actualModeId = active.getModeId();
                actualW = active.getPhysicalWidth();
                actualH = active.getPhysicalHeight();
                float hz = active.getRefreshRate();
                actualHz = (Float.isFinite(hz) && hz > 0f) ? hz : 0f;
            } else {
                actualModeId = -1;
                actualW = 0;
                actualH = 0;
                actualHz = (Float.isFinite(fallbackHz) && fallbackHz > 0f) ? fallbackHz : 0f;
            }
        }
    }

    private void clearModeInfo() {
        requestedModeId = -1;
        requestedW = 0;
        requestedH = 0;
        requestedHz = 0.0f;
        synchronized (stateLock) {
            actualModeId = -1;
            actualW = 0;
            actualH = 0;
            actualHz = 0.0f;
        }
    }

    private int requestedInternalMode, previousInternalMode;

    // SurfaceFlinger can pace the external Presentation on the activity display.
    private void matchActivityRefresh(float hz) {
        Window window = activity.getWindow();
        Display display = window.getDecorView().getDisplay();
        if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY) return;
        Display.Mode current = display.getMode();
        for (Display.Mode mode : display.getSupportedModes()) {
            if (mode.getPhysicalWidth() != current.getPhysicalWidth() ||
                    mode.getPhysicalHeight() != current.getPhysicalHeight() ||
                    Math.round(mode.getRefreshRate()) != Math.round(hz)) continue;
            WindowManager.LayoutParams lp = window.getAttributes();
            previousInternalMode = lp.preferredDisplayModeId;
            requestedInternalMode = mode.getModeId();
            lp.preferredDisplayModeId = requestedInternalMode;
            window.setAttributes(lp);
            Log.i(TAG, "[DISPLAY] Activity request " + requestedInternalMode + " @" + mode.getRefreshRate());
            return;
        }
        Log.w(TAG, "[DISPLAY] No matching activity display mode @" + hz);
    }

    private void ensurePresentationOnMain() {
        if (detached || activityStopping || activityDestroyed || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        Display ext = findCv10ExternalDisplay();
        if (ext == null) {
            dismissPresentationOnMain();
            displaySummary = "NO_CV10_DISPLAY";
            Log.w(TAG, "[DISPLAY] No CV10-compatible external display found; waiting for display");
            return;
        }
        if (presentation != null && currentDisplayId == ext.getDisplayId()) {
            updateActualMode(ext);
            return;
        }
        dismissPresentationOnMain();

        Display.Mode best = pickBestMode(ext);
        if (best == null || best.getPhysicalWidth() <= 0 || best.getPhysicalHeight() <= 0 || best.getRefreshRate() <= 0f) {
            setFatalError("External display id=" + ext.getDisplayId() + " reports invalid Display.Mode");
            return;
        }

        requestedModeId = best.getModeId();
        requestedW = best.getPhysicalWidth();
        requestedH = best.getPhysicalHeight();
        requestedHz = best.getRefreshRate();
        updateActualMode(ext);

        currentDisplayId = ext.getDisplayId();
        displaySummary = String.format(Locale.ROOT,
                "id=%d name=%s reqMode=%d(%dx%d@%.2fHz) actualMode=%d(%dx%d@%.2fHz)",
                ext.getDisplayId(), ext.getName(),
                requestedModeId, requestedW, requestedH, requestedHz,
                actualModeId, actualW, actualH, actualHz);
        Log.i(TAG, "[DISPLAY] Opening Presentation: " + displaySummary);

        try {
            presentation = new Cv10Presentation(activity, ext, best, requestedW, requestedH, requestedHz);
            presentation.show();
        } catch (Throwable t) {
            presentation = null;
            currentDisplayId = -1;
            clearModeInfo();
            setFatalError("Presentation.show() failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            Log.e(TAG, "[DISPLAY] Presentation.show() exception detail", t);
            return;
        }
        matchActivityRefresh(requestedHz);
    }

    private void dismissPresentationOnMain() {
        if (requestedInternalMode != 0) {
            Window window = activity.getWindow();
            WindowManager.LayoutParams lp = window.getAttributes();
            if (!activity.isDestroyed() && lp.preferredDisplayModeId == requestedInternalMode) {
                lp.preferredDisplayModeId = previousInternalMode;
                window.setAttributes(lp);
            }
            requestedInternalMode = 0;
        }
        if (presentation != null) {
            Log.i(TAG, "[DISPLAY] Dismissing Presentation id=" + currentDisplayId);
            try {
                presentation.dismiss();
            } catch (Throwable t) {
                releaseFailed=true;
                setFatalError("Presentation.dismiss "+t);
            }
            presentation = null;
        }
        currentDisplayId = -1;
        clearModeInfo();
        clearSurface();
    }

    private void clearSurface() {
        int newGen = -1;
        synchronized (stateLock) {
            if (currentSurface != null || surfaceW != 0 || surfaceH != 0) {
                currentSurface = null;
                surfaceW = 0;
                surfaceH = 0;
                surfaceGeneration++;
                newGen = surfaceGeneration;
            }
        }
        if (newGen >= 0) {
            Log.i(TAG, "[DISPLAY] Surface cleared gen=" + newGen);
        }
    }

    private final class Cv10Presentation extends Presentation implements SurfaceHolder.Callback {
        private final Display.Mode preferredMode;
        private final int reqW;
        private final int reqH;
        private final float reqHz;

        Cv10Presentation(Context outerContext, Display display, Display.Mode mode,
                         int reqW, int reqH, float reqHz) {
            super(outerContext, display);
            this.preferredMode = mode;
            this.reqW = reqW;
            this.reqH = reqH;
            this.reqHz = reqHz;
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window win = getWindow();
            if (win != null) {
                win.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
                if (preferredMode != null) {
                    WindowManager.LayoutParams lp = win.getAttributes();
                    lp.preferredDisplayModeId = preferredMode.getModeId();
                    win.setAttributes(lp);
                }
            }
            SurfaceView sv = new SurfaceView(getContext());
            // Lock buffer to requested physical panel dimensions (e.g. 3200x1600 on CV10)
            // to prevent logical/physical HWC rescaling blur.
            if (reqW > 0 && reqH > 0) {
                sv.getHolder().setFixedSize(reqW, reqH);
            }
            sv.getHolder().addCallback(this);
            setContentView(sv);
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            Log.i(TAG, "[DISPLAY] surfaceCreated");
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            Display d = getDisplay();
            Display.Mode active = (d != null) ? d.getMode() : null;
            float fallbackHz = (d != null) ? d.getRefreshRate() : 0.0f;
            Surface s = holder.getSurface();
            if (Build.VERSION.SDK_INT >= 31 && s != null && s.isValid() && reqHz > 0f) {
                try {
                    s.setFrameRate(reqHz,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ALWAYS);
                } catch (Throwable t) {
                    Log.w(TAG, "[DISPLAY] setFrameRate(" + reqHz + ") failed: " + t, t);
                }
            }
            int gen, aId, aW, aH;
            float aHz;
            boolean validSurf;
            synchronized (stateLock) {
                if (d != null) {
                    if (active != null && active.getPhysicalWidth() > 0 && active.getPhysicalHeight() > 0) {
                        actualModeId = active.getModeId();
                        actualW = active.getPhysicalWidth();
                        actualH = active.getPhysicalHeight();
                        float hz = active.getRefreshRate();
                        actualHz = (Float.isFinite(hz) && hz > 0f) ? hz : 0f;
                    } else {
                        actualModeId = -1;
                        actualW = 0;
                        actualH = 0;
                        actualHz = (Float.isFinite(fallbackHz) && fallbackHz > 0f) ? fallbackHz : 0f;
                    }
                }
                currentSurface = (s != null && s.isValid()) ? s : null;
                surfaceW = width;
                surfaceH = height;
                surfaceGeneration++;
                gen = surfaceGeneration;
                aId = actualModeId;
                aW = actualW;
                aH = actualH;
                aHz = actualHz;
                validSurf = (currentSurface != null);
            }
            if(waitingSurface && !detached && hasValidSurface() && !activityStopping && control!=null){
                waitingSurface=false;
                control.send(READY,handoff,CONTROLLER);
            }
            displaySummary = String.format(Locale.ROOT,
                    "id=%d reqMode=%d(%dx%d@%.2fHz) actualMode=%d(%dx%d@%.2fHz) surf=%dx%d",
                    currentDisplayId,
                    requestedModeId, requestedW, requestedH, requestedHz,
                    aId, aW, aH, aHz,
                    width, height);
            Log.i(TAG, String.format(Locale.ROOT,
                    "[DISPLAY] surfaceChanged gen=%d %s format=%d valid=%s",
                    gen, displaySummary, format,
                    validSurf ? "true" : "false"));
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            Log.i(TAG, "[DISPLAY] surfaceDestroyed");
            clearSurface();
        }
    }

    // Accessors polled by native android_display_bridge.cpp
    public Surface getCurrentSurface() {
        synchronized (stateLock) { return currentSurface; }
    }
    public boolean hasValidSurface() {
        synchronized (stateLock) { return currentSurface != null && surfaceW > 0 && surfaceH > 0; }
    }
    public int getSurfaceWidth() {
        synchronized (stateLock) { return surfaceW; }
    }
    public int getSurfaceHeight() {
        synchronized (stateLock) { return surfaceH; }
    }
    public int getSurfaceGeneration() {
        synchronized (stateLock) { return surfaceGeneration; }
    }
    public float getRefreshHz() {
        synchronized (stateLock) { return actualHz; }
    }
    public int getActualModeId() {
        synchronized (stateLock) { return actualModeId; }
    }
    public float[] getActualModeSnapshot() {
        synchronized (stateLock) {
            return new float[] { actualModeId, actualW, actualH, actualHz };
        }
    }
    // Atomic single-lock snapshot: [hasSurface, generation, surfW, surfH, modeId, modeW, modeH, rawHzBits].
    public int[] getDisplayStateSnapshot() {
        synchronized (stateLock) {
            boolean validSurf = (currentSurface != null && surfaceW > 0 && surfaceH > 0);
            return new int[] {
                validSurf ? 1 : 0,
                surfaceGeneration,
                validSurf ? surfaceW : 0,
                validSurf ? surfaceH : 0,
                validSurf ? actualModeId : -1,
                validSurf ? actualW : 0,
                validSurf ? actualH : 0,
                Float.floatToRawIntBits(validSurf ? actualHz : 0.0f)
            };
        }
    }
    public String getDisplaySummary() { return displaySummary; }
    public String getFatalError() { return fatalError; }
    public boolean isActivityResumed() { return activityResumed && granted; }
    public boolean isActivityStopping() { return activityStopping; }
    public boolean isActivityDestroyed() { return activityDestroyed; }
}
