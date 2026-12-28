package dev.pulsar.vr;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import java.io.*;
import java.util.ArrayList;
import android.os.*;
import android.hardware.usb.*;
import android.graphics.Typeface;
import android.util.Log;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Main extends Activity {
    static { System.loadLibrary("pulsar"); }
    static native String probe(int module, boolean create, byte[] config, String model, byte[] recording, java.nio.ByteBuffer[] frames,java.nio.ByteBuffer poses,Live live);
    private volatile HandRun activeHands;
    /** Latest complete B frame, null outside a running hand session or before its first frame. */
    public PoseFrame latestPose(){
        HandRun session=activeHands;
        return session==null?null:session.latestPose();
    }
    private CheckBox tracing;
    private Button marker, stopBridge, tracking, handPreview, homeTab, debugTab;
    private volatile Trace active;
    private volatile Live activeLive;
    private volatile boolean enabled;
    private interface Task { String run(Trace t) throws Exception; }
    private String measured(boolean bridge,Task task)throws Exception{
        Trace t=enabled?new Trace(bridge):null;
        active=t;
        long start=System.nanoTime(),cpu=android.os.Process.getElapsedCpuTime();
        String result;
        try { result=task.run(t); }
        catch(Exception e){
            if(t!=null)try{t.save(getExternalFilesDir(null),e.toString(),android.os.Process.getElapsedCpuTime()-cpu);}
            catch(IOException err){e.addSuppressed(err);}
            throw e;
        } finally {active=null;}
        long ms=android.os.Process.getElapsedCpuTime()-cpu;
        result+="  elapsed_us="+(System.nanoTime()-start)/1000+" cpu_ms="+ms;
        if(t!=null){
            t.save(getExternalFilesDir(null),result,ms);
            result+="  trace-"+t.start+".zip";
        }
        return result;
    }
    static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout panel,screen,tabs;
    private ScrollView home,scroll;
    private BareView preview;
    private boolean bareMode;
    private TextView output, captureStatus, batteryState, runtimeState;
    private String level(int hand){
        int value=Tracking.battery(hand);
        return value<0?"—":value+"%";
    }
    private final Runnable refreshBattery=new Runnable(){
        public void run(){
            batteryState.setText("6DoF   左手 "+level(0)+"     右手 "+level(1));
            batteryState.postDelayed(this,1000);
        }
    };
    private void refreshRuntime(){
        android.net.Uri uri=android.net.Uri.parse("content://org.khronos.openxr.runtime_broker/openxr/1/abi/arm64-v8a/runtimes/active");
        String state;
        try(android.database.Cursor row=getContentResolver().query(uri,
                new String[]{"package_name","native_lib_dir","so_filename"},null,null,null)){
            if(row==null)state="无法查询";
            else if(!row.moveToFirst())state="未启用";
            else state=getPackageName().equals(row.getString(0)) && "libopenxr_pulsar.so".equals(row.getString(2))
                    ?"已启用":"未启用";
        }catch(RuntimeException e){
            Log.e("Pulsar","无法查询 OpenXR 运行时",e);
            state="查询失败";
        }
        runtimeState.setText("PULSAR OpenXR 服务   "+state);
    }
    private final int mint = 0xff67ead2, white = 0xffecf0ff, muted = 0xffa6b6ce;

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private TextView label(String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setPadding(0, dp(8), 0, dp(8));
        panel.addView(t);
        return t;
    }
    private Button button(String name, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(name);
        b.setAllCaps(false);
        b.setOnClickListener(action);
        panel.addView(b);
        return b;
    }
    private void report(String text) {
        Log.i("Pulsar", text);
        output.append(text + "\n");
        output.post(() -> output.requestRectangleOnScreen(new android.graphics.Rect(0,0,output.getWidth(),output.getHeight())));
    }
    private void showCaptureStatus(String text,int color) {
        captureStatus.setText(text);
        captureStatus.setTextColor(color);
        captureStatus.setVisibility(View.VISIBLE);
    }
    private void runTest(int index, boolean create) {
        busy(true);
        output.setText("");
        worker.execute(() -> {
            for (int i=0; i<3; i++) {
                if (create && i!=index) continue;
                String result = probe(i, create,null,null,null,null,null,null);
                runOnUiThread(() -> report(result));
            }
            runOnUiThread(() -> busy(false));
        });
    }
    private static final int HID=10, FRAMES=11, SAVE=12, USB=13, CONFIG=20, REPLAY=30, REPORTS=40, STEREO=50;
    private byte[] replayConfig;
    private Capture pending;
    private AlertDialog preparation;
    private Runnable showHandResult;
    private boolean video,fusion,calibrating,optical,handTest,bridgeMode,bridgeTrace;
    private int frameCount;
    private void calibrated(int count,boolean hands){
        bridgeMode=false;
        handTest=hands;
        calibrating=false;video=true;fusion=true;frameCount=count;
        selectEndpoint();
    }
    private void startBridgeMode(boolean trace){
        bridgeTrace=trace;
        bridgeMode=true;
        handTest=new File(getExternalFilesDir(null),"optical.bin").exists();
        calibrating=false;video=true;fusion=true;frameCount=18000; // ~20 min continuous 6DoF session
        selectEndpoint();
    }
    private void startHandPreview(){
        bridgeMode=false;handTest=false;calibrating=false;
        video=true;fusion=true;frameCount=225;
        selectEndpoint(true);
    }
    private void startGesture(){
        bridgeMode=true;handTest=false;calibrating=false;
        video=true;fusion=true;
        selectEndpoint(true);
    }
    private void stopTracking(){
        if(Tracking.occupied()){Tracking.stop();return;}
        Live l=activeLive;
        if(l!=null && l.streamOnly){
            l.requestStop=true;
            tracking.setEnabled(false);
            Log.i("Pulsar","用户停止 6DoF 联动 ns="+System.nanoTime());
            showCaptureStatus("正在停止 6DoF 追踪",muted);
        }
        else Toast.makeText(this,"当前未运行 6DoF 追踪",Toast.LENGTH_SHORT).show();
    }
    private byte[] archive;

    private void busy(boolean value) {
        tracking.setEnabled(!value);
        if(!value){
            tracking.setText("启动 6DoF 手柄");
            tracking.setOnClickListener(v->startBridgeMode(false));
        }
        if(handPreview!=null)handPreview.setEnabled(!value);
        for (int i=0;i<panel.getChildCount();i++) {
            View view=panel.getChildAt(i);
            if (view instanceof Button && view!=marker && view!=stopBridge) view.setEnabled(!value);
        }
    }
    private void setupError(String message){
        bridgeMode=bareMode=false;
        showCaptureStatus(message,0xffff9797);
        report(message);
    }
    private void failed(Exception e) {
        Log.e("Pulsar","操作失败",e);
        runOnUiThread(() -> { busy(false); report("失败  " + e); });
    }
    private static final int CAMERA_FOR_USB=51;
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(code,permissions,grants);
        if (code!=CAMERA_FOR_USB) return;
        if (grants.length==1 && grants[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)
            selectEndpoint(bareMode);
        else setupError("未获得相机权限，无法访问含视频接口的 USB 套件");
    }
    private void selectEndpoint() {
        selectEndpoint(false);
    }
    private void selectEndpoint(boolean bare) {
        bareMode=bare;
        captureStatus.setVisibility(View.GONE);
        output.setText("");
        UsbManager manager=getSystemService(UsbManager.class);
        if (manager==null) { setupError("未提供 USB 服务"); return; }
        ArrayList<Capture> choices=new ArrayList<>();
        ArrayList<String> names=new ArrayList<>();
        for (UsbDevice device:manager.getDeviceList().values()) {
            if (device.getVendorId()!=0x12d1 || device.getProductId()!=0x3a09) continue;
            for (int i=0;i<device.getInterfaceCount();i++) {
                UsbInterface f=device.getInterface(i);
                if (f.getInterfaceClass()!=UsbConstants.USB_CLASS_HID || f.getAlternateSetting()!=0) continue;
                for (int j=0;j<f.getEndpointCount();j++) {
                    UsbEndpoint e=f.getEndpoint(j);
                    if (e.getDirection()!=UsbConstants.USB_DIR_IN || e.getType()!=UsbConstants.USB_ENDPOINT_XFER_INT) continue;
                    choices.add(new Capture(device,f,e));
                    names.add(String.format(Locale.ROOT,"设备 %d  接口 %d  IN 0x%02x  %d B",
                            device.getDeviceId(),f.getId(),e.getAddress(),e.getMaxPacketSize()));
                }
            }
        }
        if (choices.isEmpty()) {
            setupError("未找到 6DoF 套件，请检查 USB 连接");
            report("没有 12d1:3a09 的 HID 中断输入端点，请记录 USB 接口列表");
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.CAMERA)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA},CAMERA_FOR_USB);
            return;
        }
        if (bridgeMode && choices.size() == 1) {
            busy(true);
            pending = choices.get(0);
            if (manager.hasPermission(pending.device)) { capture(); return; }
            try {
                PendingIntent result = createPendingResult(USB, new Intent(),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
                if (result == null) throw new IllegalStateException("无法请求 USB 权限");
                manager.requestPermission(pending.device, result);
            } catch (RuntimeException ex) { usbRequestFailed(ex); }
            return;
        }
        new AlertDialog.Builder(this).setTitle(calibrating?"查询套件标定 · 不写设备参数":video?"启动双目视频与 HID，不保存画面":"临时接管 HID 接口 2 · 读取 256 次")
            .setItems(names.toArray(new String[0]),(dialog,i) -> {
                busy(true);
                pending=choices.get(i);
                if (manager.hasPermission(pending.device)) { capture(); return; }
                try {
                    PendingIntent result=createPendingResult(USB,new Intent(),
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
                    if (result==null) throw new IllegalStateException("无法请求 USB 权限");
                    manager.requestPermission(pending.device,result);
                } catch (RuntimeException ex) { usbRequestFailed(ex); }
            }).setOnCancelListener(d->bridgeMode=bareMode=false).show();
    }
    private void usbRequestFailed(RuntimeException ex){
        pending=null;
        bridgeMode=bareMode=false;
        showCaptureStatus("请求 USB 权限失败，详见调试页",0xffff9797);
        failed(ex);
    }
    private void capture() {
        Capture session=pending;
        pending=null;
        UsbManager manager=getSystemService(UsbManager.class);
        if (!manager.hasPermission(session.device)) {
            busy(false);
            setupError("未获得 USB 权限");
            return;
        }
        if(calibrating){
            worker.execute(()->{
                try{
                    String msg=KitCalibration.read(manager,session,getExternalFilesDir(null));
                    runOnUiThread(()->{busy(false);report(msg);});
                }catch(Exception e){failed(e);}
            });
            return;
        }
        if (bridgeMode && (!bridgeTrace || bareMode)) {
            int mode=bareMode?dev.pulsar.link.Control.HAND:dev.pulsar.link.Control.CONTROLLER;
            bridgeMode=bareMode=false;
            Tracking.start(this,session,mode);
            return;
        }
        TextView seconds=new TextView(this);
        seconds.setGravity(Gravity.CENTER);
        seconds.setTextSize(24);
        seconds.setPadding(dp(16),dp(28),dp(16),dp(28));
        seconds.setText("点击后倒计时 3 秒");
        boolean repeatHands=video && fusion && handTest && !bridgeMode;
        AlertDialog dialog=new AlertDialog.Builder(this)
                .setTitle(bareMode?"手势追踪 · 约 15 秒":bridgeMode?"6DoF 联动采集":repeatHands?"双手采集 · 15 秒":"准备采集")
                .setView(seconds)
                .setPositiveButton("开始采集",null)
                .setNegativeButton("取消",(d,w)->d.cancel())
                .create();
        preparation=dialog;
        CountDownTimer timer=new CountDownTimer(3000,1000){
            int round;
            @Override public void onTick(long ms){
                seconds.setText(Long.toString((ms+999)/1000));
            }
            @Override public void onFinish(){
                if (!dialog.isShowing()) return;
                preparation=null;
                if(repeatHands){
                    dialog.setTitle("双手采集 · 第 "+(++round)+" 轮");
                    dialog.setCancelable(false);
                    Button start=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                    Button close=dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
                    start.setVisibility(View.GONE);
                    close.setVisibility(View.GONE);
                    seconds.setTextSize(28);
                    seconds.setTextColor(0xffffd27a);
                    seconds.setText("采集中");
                    showHandResult=()->{
                        seconds.setKeepScreenOn(false);
                        seconds.setTextSize(22);
                        seconds.setTextColor(captureStatus.getCurrentTextColor());
                        seconds.setText(captureStatus.getText());
                        close.setText("结束");
                        close.setVisibility(View.VISIBLE);
                        start.setText("重新采集");
                        start.setEnabled(true);
                        start.setVisibility(View.VISIBLE);
                    };
                } else dialog.dismiss();
                Log.i("Pulsar","倒计时结束 ns="+System.nanoTime());
                startCapture(manager,session);
            }
        };
        dialog.setOnCancelListener(d->{
            if(preparation!=dialog)return;
            timer.cancel();
            preparation=null;
            bridgeMode=false;
            busy(false);
            showCaptureStatus("已取消采集",muted);
            report("已取消采集");
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            v.setEnabled(false);
            if(repeatHands){
                preparation=dialog;
                dialog.setCancelable(true);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText("取消");
                dialog.setTitle("双手采集 · 15 秒");
                seconds.setTextColor(white);
                captureStatus.setVisibility(View.GONE);
                busy(true);
            }
            seconds.setKeepScreenOn(true);
            seconds.setTextSize(72);
            seconds.setText("3");
            Log.i("Pulsar","屏幕确认采集 ns="+System.nanoTime());
            timer.start();
        });
    }
    void trackingState(){
        boolean running=Tracking.occupied();
        busy(running);
        if(running){
            tracking.setText("停止追踪");
            tracking.setOnClickListener(v->stopTracking());
            tracking.setEnabled(!Tracking.stopping());
            int next=Tracking.localSwitch();
            handPreview.setVisibility(next>=0?View.VISIBLE:View.GONE);
            handPreview.setEnabled(next>=0);
            handPreview.setText(next==dev.pulsar.link.Control.CONTROLLER?"切换到 6DoF 手柄":"切换到手势");
            handPreview.setOnClickListener(v->Tracking.switchLocal());
        }
        else{
            handPreview.setVisibility(View.VISIBLE);
            handPreview.setText("启动手势");
            handPreview.setOnClickListener(v->startGesture());
        }
        if(Tracking.status!=null)showCaptureStatus(Tracking.status,muted);
    }
    @Override protected void onStart(){
        super.onStart();
        Tracking.ui=this;
        refreshRuntime();
        refreshBattery.run();
        if(Tracking.occupied() || Tracking.status!=null)trackingState();
    }
    @Override protected void onStop(){
        batteryState.removeCallbacks(refreshBattery);
        if(Tracking.ui==this)Tracking.ui=null;
        if(preparation!=null)preparation.cancel();
        super.onStop();
    }
    private void startCapture(UsbManager manager,Capture session){
        showCaptureStatus("采集中",0xffffd27a);
        captureStatus.setKeepScreenOn(!bridgeMode);
        if(video){
            if(!Tracking.reserveDebug()){trackingState();report("追踪或调试已占用");return;}
            final boolean isBridge=bridgeMode;
            bridgeMode=false;
            final BareView display=bareMode?new BareView(this):null;
            bareMode=false;
            if(display!=null){
                preview=display;
                tabs.setVisibility(View.GONE);
                home.setVisibility(View.GONE);
                scroll.setVisibility(View.GONE);
                screen.addView(display,new LinearLayout.LayoutParams(-1,0,1));
            }
            if(isBridge)try{BridgeKeepAliveService.start(this);}
            catch(RuntimeException e){Tracking.endDebug();captureFailed(e);return;}
            worker.execute(()->{
                try {
                    String result=measured(isBridge,t->{
                        byte[] cfg=null;
                        if(fusion)try(DataInputStream in=new DataInputStream(frameCount==48?
                                getAssets().open("sample-mode2.bin"):new FileInputStream(new File(getExternalFilesDir(null),"helmet.bin")))){
                            cfg=readConfig(in);
                            if(cfg[0x728]!=2||cfg[0x848]!=1||cfg[0x849]!=1)throw new IOException("标定模式或分发状态错误");
                        }
                        try(BareHands bare=display==null?null:new BareHands(getExternalFilesDir(null),cfg,display)){
                            Live live=fusion?new Live(cfg,t,frameCount,isBridge,bare):null;
                            if(live!=null){
                                PoseBridge.record(t);
                                activeLive=live;
                            }
                            boolean useHands=fusion&&handTest&&(frameCount==225||isBridge);
                            try(HandRun hands=useHands?new HandRun(getExternalFilesDir(null),t,live.config,isBridge):null){
                                if(live!=null)live.hands=hands;
                                if(hands!=null)PoseBridge.setOrigin(hands.origin);
                                activeHands=hands;
                                if(isBridge)runOnUiThread(()->{
                                    tracking.setText("停止追踪");
                                    tracking.setOnClickListener(v->stopTracking());
                                    tracking.setEnabled(true);
                                });
                                String summary=KitStream.run(manager,session,t,live,!fusion && optical,hands,fusion&&isBridge);
                                if(bare!=null)return summary+"\n"+bare.finish();
                                return hands==null?summary:summary+hands.finish();
                            }
                            finally{
                                activeHands=null;activeLive=null;
                                if(live!=null){PoseBridge.reset();live.release();}
                                if(isBridge)BridgeKeepAliveService.stop(Main.this);
                            }
                        }
                    });
                    runOnUiThread(()->{
                        captureStatus.setKeepScreenOn(false);
                        if(fusion && !result.contains("SLAM OK"))
                            showCaptureStatus("采集失败 · SLAM 未成功，详见调试页",0xffff9797);
                        else showCaptureStatus("采集完成",mint);
                        busy(false);
                        report(result);
                        finishHandDialog();
                    });
                } catch(Exception e){
                    if(isBridge)BridgeKeepAliveService.stop(Main.this);
                    captureFailed(e);
                }finally{runOnUiThread(Tracking::endDebug);}
            });
            return;
        }
        report("正在采样，完成后请选择 ZIP 保存位置");
        worker.execute(() -> {
            try {
                byte[] data=session.read(manager);
                runOnUiThread(() -> {
                    captureStatus.setKeepScreenOn(false);
                    showCaptureStatus("采集完成",mint);
                    archive=data;
                    startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .setType("application/zip").putExtra(Intent.EXTRA_TITLE,"pulsar-hid.zip"),SAVE);
                });
            } catch (Exception e) { captureFailed(e); }
        });
    }
    private void captureFailed(Exception e){
        runOnUiThread(()->{
            captureStatus.setKeepScreenOn(false);
            showCaptureStatus("采集失败 · "+e,0xffff9797);
            failed(e);
            finishHandDialog();
        });
    }
    private void finishHandDialog(){
        if(preview!=null){
            screen.removeView(preview);
            preview=null;
            tabs.setVisibility(View.VISIBLE);
            selectTab(homeTab.isSelected());
        }
        if(showHandResult!=null){
            showHandResult.run();
            showHandResult=null;
        }
    }
    private void open(int code) {
        output.setText("");
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),code);
    }
    private void chooseConfig(boolean replay) {
        new AlertDialog.Builder(this).setTitle(replay ? "连续 IMU 回放 · 选择算法" : "初始化实验 · 选择算法")
            .setItems(new String[]{"头显 SLAM","手柄 VR6Dof","手柄 CTRL3DOF"},(dialog,i) ->
                new AlertDialog.Builder(this).setTitle("仅使用可信的 .82 配置快照")
                .setMessage("需本套设备 VrConfiguration 的前 10208 字节。原始 HID、XML 或其他版本配置不能直接使用。原生库可能退出。")
                .setPositiveButton("选择文件",(d,w) -> open((replay ? REPLAY : CONFIG)+i)).setNegativeButton("取消",null).show())
            .show();
    }
    static byte[] readConfig(DataInputStream in) throws IOException {
        byte[] cfg=new byte[0x27e0];
        in.readFully(cfg);
        if (in.read()!=-1) throw new IOException("配置超过 0x27e0 字节");
        return cfg;
    }
    private String initialize(int index,byte[] cfg,byte[] recording) throws IOException {
        String path=null;
        if (index==1) {
            String name="SDmmm1_fp16_480_640.om";
            File file=new File(getFilesDir(),name);
            try (InputStream src=getAssets().open(name); OutputStream dst=new FileOutputStream(file)) {
                byte[] chunk=new byte[16384];
                int n;
                while ((n=src.read(chunk))!=-1) dst.write(chunk,0,n);
            }
            path=file.getAbsolutePath();
        }
        return probe(index,true,cfg,path,recording,null,null,null);
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if (code==USB) {
            if (pending==null) { busy(false); setupError("USB 授权会话已失效"); return; }
            capture();
            return;
        }
        if (result!=RESULT_OK || data==null || data.getData()==null) {
            busy(false); archive=null; replayConfig=null; report("已取消，未处理文件"); return;
        }
        busy(true);
        worker.execute(() -> {
            try {
                String message;
                if (code==SAVE) {
                    if (archive==null) throw new IOException("采样会话已失效");
                    try (OutputStream out=getContentResolver().openOutputStream(data.getData(),"wt")) {
                        if (out==null) throw new IOException("无法打开目标文件");
                        out.write(archive);
                    }
                    archive=null;
                    message="已保存原始传输、到达时间和端点描述";
                } else {
                    InputStream source=getContentResolver().openInputStream(data.getData());
                    if (source==null) throw new IOException("无法打开文件");
                    try (DataInputStream in=new DataInputStream(new BufferedInputStream(source))) {
                        if (code==STEREO) {
                            StereoReplay replay=new StereoReplay(in);
                            message=measured(false,t->probe(0,true,replay.config,null,replay.imu,replay.frames,t==null?null:t.poses,null));
                        } else if (code==HID) message=Replay.hid(in);
                        else if (code==FRAMES) message=Replay.frames(in);
                        else if (code>=CONFIG && code<CONFIG+3) message=initialize(code-CONFIG,readConfig(in),null);
                        else if (code>=REPLAY && code<REPLAY+3) {
                            replayConfig=readConfig(in);
                            runOnUiThread(() -> new AlertDialog.Builder(this).setTitle("选择已对齐的 IMU 报告")
                                .setMessage("每包 128 字节。手柄要求每包均有双槽。将启动所选算法，按文件顺序提交，不包含图像。")
                                .setPositiveButton("选择报告",(d,w) -> open(REPORTS+code-REPLAY))
                                .setNegativeButton("取消",(d,w) -> { replayConfig=null; busy(false); })
                                .setOnCancelListener(d -> { replayConfig=null; busy(false); }).show());
                            return;
                        } else if (code>=REPORTS && code<REPORTS+3) {
                            byte[] cfg=replayConfig;
                            replayConfig=null;
                            if (cfg==null) throw new IOException("回放配置已失效");
                            int index=code-REPORTS;
                            message=initialize(index,cfg,Replay.packets(index,in));
                        }
                        else throw new IOException("未知操作 " + code);
                    }
                }
                runOnUiThread(() -> { busy(false); report(message); });
            } catch (Exception e) { failed(e); }
        });
    }
    private void usb() {
        output.setText("");
        UsbManager manager = getSystemService(UsbManager.class);
        if (manager == null) { report("系统未提供 USB 服务"); return; }
        java.util.Collection<UsbDevice> devices = manager.getDeviceList().values();
        report("Android 可见 USB 设备数  " + devices.size());
        for (UsbDevice d : devices) {
            report(String.format(Locale.ROOT, "%04x:%04x", d.getVendorId(), d.getProductId()));
            for (int i=0; i<d.getInterfaceCount(); i++) {
                UsbInterface face=d.getInterface(i);
                report("  接口 " + face.getId() + "/" + face.getAlternateSetting()
                       + "  类 " + face.getInterfaceClass() + "." + face.getInterfaceSubclass());
                for (int j=0; j<face.getEndpointCount(); j++) {
                    UsbEndpoint ep = face.getEndpoint(j);
                    report(String.format(Locale.ROOT,"    0x%02x  类型 %d  包长 %d",
                            ep.getAddress(),ep.getType(),ep.getMaxPacketSize()));
                }
            }
        }
    }
    private void selectTab(boolean showHome){
        home.setVisibility(showHome?View.VISIBLE:View.GONE);
        scroll.setVisibility(showHome?View.GONE:View.VISIBLE);
        homeTab.setSelected(showHome);
        debugTab.setSelected(!showHome);
        homeTab.setTextColor(showHome?mint:muted);
        debugTab.setTextColor(showHome?muted:mint);
        homeTab.setTypeface(showHome?Typeface.DEFAULT_BOLD:Typeface.DEFAULT);
        debugTab.setTypeface(showHome?Typeface.DEFAULT:Typeface.DEFAULT_BOLD);
    }
    private Button tab(String text,boolean showHome){
        Button b=new Button(this,null,android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setTextSize(16);
        b.setOnClickListener(v->selectTab(showHome));
        tabs.addView(b,new LinearLayout.LayoutParams(0,dp(60),1));
        return b;
    }
    private Button homeButton(LinearLayout actions,String text,int background,int foreground){
        Button b=new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(18);
        b.setTextColor(foreground);
        android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();
        shape.setColor(new android.content.res.ColorStateList(
                new int[][]{{-android.R.attr.state_enabled},{}},new int[]{0xff46556a,background}));
        shape.setCornerRadius(dp(16));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33ffffff),shape,null));
        b.setStateListAnimator(null);
        b.setMinWidth(dp(300));
        LinearLayout.LayoutParams row=new LinearLayout.LayoutParams(-2,dp(60));
        row.setMargins(0,dp(6),0,dp(6));
        actions.addView(b,row);
        return b;
    }
    private void buildHome(){
        home=new ScrollView(this);
        home.setFillViewport(true);
        screen.addView(home,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout actions=new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(dp(20),dp(24),dp(20),dp(24));
        home.addView(actions);
        TextView title=new TextView(this);
        title.setText("PULSAR");
        title.setGravity(Gravity.CENTER);
        title.setLetterSpacing(.18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(32);
        title.setTextColor(white);
        title.setPadding(0,0,0,dp(28));
        actions.addView(title);
        batteryState=new TextView(this);
        runtimeState=new TextView(this);
        for(TextView status:new TextView[]{batteryState,runtimeState}){
            status.setTextSize(16);
            status.setTextColor(status==batteryState?white:muted);
            status.setGravity(Gravity.CENTER);
            status.setPadding(0,0,0,dp(status==batteryState?8:18));
            actions.addView(status);
        }
        tracking=homeButton(actions,"启动 6DoF 手柄",mint,0xff0b1220);
        tracking.setOnClickListener(v->startBridgeMode(false));
        handPreview=homeButton(actions,"启动手势",0xff21344e,white);
        handPreview.setOnClickListener(v->startGesture());
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        screen=new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(0xff0b1220);
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        captureStatus=new TextView(this);
        captureStatus.setGravity(Gravity.CENTER);
        captureStatus.setTextSize(24);
        captureStatus.setTypeface(Typeface.DEFAULT_BOLD);
        captureStatus.setBackgroundColor(0xff172339);
        captureStatus.setPadding(dp(16),dp(16),dp(16),dp(16));
        captureStatus.setVisibility(View.GONE);
        screen.addView(captureStatus);
        buildHome();
        scroll = new ScrollView(this);
        screen.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(22),dp(18),dp(22),dp(24));
        scroll.addView(panel);
        tabs=new LinearLayout(this);
        tabs.setBackgroundColor(0xff121f32);
        screen.addView(tabs);
        homeTab=tab("首页",true);
        debugTab=tab("调试",false);
        selectTab(true);
        setContentView(screen);
        label("P U L S A R     /     09",15,mint).setTypeface(Typeface.MONOSPACE);
        label("追踪输入与自检",28,white).setTypeface(Typeface.DEFAULT_BOLD);
        label(Build.MODEL + "   ·   Android " + Build.VERSION.RELEASE + "   ·   ARM64",14,muted);
        tracing=new CheckBox(this);
        tracing.setText("PULSAR Trace · 屏幕确认后倒计时 3 秒 · 不保存画面");
        tracing.setOnCheckedChangeListener((v,on)->enabled=on);
        panel.addView(tracing);
        marker=button("标记异常 · 本轮最后一次",v->{
            Trace t=active;
            if(t!=null)t.marker=System.nanoTime();
            Toast.makeText(this,t==null?"没有运行中的追踪":"已标记",Toast.LENGTH_SHORT).show();
        });
        button("启动 6DoF 联动服务",v->startBridgeMode(enabled));
        stopBridge=button("停止 6DoF 联动",v->stopTracking());
        button("裸手双目追踪 · 21 点 · 约 15 秒",v->startHandPreview());
        button("本机标定 · 运动验证 15 秒",v->calibrated(225,false));
        button("本机标定 · 连续融合 120 秒",v->calibrated(1800,false));
        button("双手光学与惯性融合 · 15 秒",v->calibrated(225,true));
        button("手柄光学 Init · 模板手柄参数 + 原厂 OM",v->{
            busy(true);
            worker.execute(()->{
                try(DataInputStream in=new DataInputStream(getAssets().open("sample-mode2.bin"))){
                    String result=initialize(1,readConfig(in),null);
                    runOnUiThread(()->{busy(false);report(result);});
                }catch(Exception e){failed(e);}
            });
        });
        button("读取套件标定",v->{calibrating=true;selectEndpoint();});
        button("检查三套原厂接口", v -> runTest(-1,false));
        button("读取 USB 接口列表", v -> usb());
        button("采集 HID 原始传输", v -> {calibrating=false;video=false;selectEndpoint();});
        button("B 帧光点 · 原厂 FindBlob",v->{optical=true;calibrating=false;video=true;fusion=false;selectEndpoint();});
        button("双目与手柄实测",v -> {optical=false;calibrating=false;video=true;fusion=false;selectEndpoint();});
        button("实时融合 · 原厂样例标定 · 48 帧",v->calibrated(48,false));
        label("离线检查   /   选择已组装的原始文件",16,mint);
        button("IMU 与标定报告 · 每包 128 字节",v -> open(HID));
        button("双目灰度帧 · 1280 × 481",v -> open(FRAMES));
        label("原厂库实验   /   初始化与回放",16,mint);
        label("连续 IMU 和双目回放会调用 Start。原生调用可能导致应用退出，请先保存上方检查结果。",14,muted);
        button("头显    SLAM", v -> runTest(0,true));
        button("手柄    光学 6DoF", v -> runTest(1,true));
        button("手柄    惯性 3DoF", v -> runTest(2,true));
        button("用原厂配置快照测试 Init",v -> chooseConfig(false));
        button("双目 + IMU 联合回放 · PVR7",v -> new AlertDialog.Builder(this)
                .setTitle("SLAM 双目回放").setMessage("仅选可信的 PVR7 短录制。文件内含原生配置，错误配置可能导致应用退出。开启 Trace 可保存逐帧结果。")
                .setPositiveButton("选择文件",(d,w) -> open(STEREO)).setNegativeButton("取消",null).show());
        button("连续 IMU 回放 · 配置 + 报告",v -> chooseConfig(true));
        label("本次结果   /   长按复制",16,mint);
        output=label("请选择一项检查",14,white);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
    }
}
