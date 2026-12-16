package dev.lowlatency.remote.device;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.engine.WorkflowTasks;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.Display;
import com.topjohnwu.superuser.ipc.RootService;
import java.util.concurrent.TimeoutException;
import org.webrtc.EglBase;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoFrame;

/** 通过同步的纹理与 Binder 替身测试真实的采集服务、几何映射和绑定租约。 */
final class SharedCaptureTest {
    private static final Context APP=new Context();
    private static final IPrivilegedOps OPS=IPrivilegedOps.INSTANCE;
    private static int frames;

    /** 覆盖两种进入顺序、两种退出顺序、重连保留、方向与画质切换。 */
    public static void main(String[] args) throws Exception {
        ScreenCaptureService automation=new ScreenCaptureService(APP,false,()->true);
        check(automation.open(null,0),"automation first");
        check(OPS.width==1080 && OPS.height==2400 && OPS.mirrors==1,"native source");
        ScreenCaptureService video=new ScreenCaptureService(APP,true,()->true);
        check(video.open((frame,id)->frames++,800),"join video");
        check(frames>0 && OPS.mirrors==1 && ScreenPixels.reads==0,"join created duplicate or read pixels");
        check(video.resize(480,false) && OPS.mirrors==1,"quality changed native source");
        check(!automation.capture(500).recycled && ScreenPixels.reads==1,"on-demand capture");
        OPS.touches=true;
        check(!video.resize(480,true) && OPS.mirrors==1,"refreshed during touch");
        OPS.touches=false;
        check(video.resize(480,true) && OPS.mirrors==2,"could not recover source");
        int seen=frames;
        video.close(true);
        check(OPS.stopped==0 && RootService.active==1,"video closed active source");
        Display.angle=1;
        automation.capture(500).recycle();
        check(OPS.width==2400 && OPS.height==1080 && frames==seen,"landscape or stale video sink");
        Display.angle=3;
        automation.capture(500).recycle();
        check(OPS.mirrors==4,"180 degree changes ignored");
        VideoFrame.stamp=0;
        try {
            automation.capture(30);
            throw new AssertionError("empty surface accepted");
        } catch (TimeoutException expected) {}
        VideoFrame.stamp=100;
        automation.capture(500).recycle();
        automation.close(false);
        automation.close(false);
        check(OPS.stopped==1 && RootService.active==1,"reconnect lease lost");
        RootBridge.close();
        released();

        Display.angle=0;
        video=new ScreenCaptureService(APP,true,()->true);
        check(video.open((frame,id)->frames++,800) && OPS.height==800,"video first");
        automation=new ScreenCaptureService(APP,false,()->true);
        check(automation.open(null,0) && OPS.height==2400,"automation must see native resolution");
        check(video.resize(640,false) && OPS.height==2400,"quality leaked");
        RootBridge.close();
        check(RootService.active==1 && SurfaceTextureHelper.active==1,"external close dropped a live user");
        automation.close(false);
        check(OPS.height==640 && OPS.stopped==1,"video did not retain requested size");
        seen=frames;
        video.forceFrame();
        check(frames>seen,"no frames after automation left");
        video.close(false);
        check(OPS.stopped==2,"last owner failed to close");
        released();
        controller();
        System.out.println("PASS: single shared mirror, RTC quality, rotation, cancellation, recovery, grace, region and app control");
    }

    /** 验证模块入口的区域截图归属、图检、应用命令、参考坐标与取消路径。 */
    private static void controller() throws Exception {
        boolean[] allowed={true};
        try(ScreenController screen=new ScreenController(APP,()->allowed[0])) {
            screen.open();
            Bitmap crop=screen.capture(new Rect(3,1,6,5));
            check(crop.getWidth()==3 && crop.getHeight()==4 && !crop.recycled && ScreenPixels.last.recycled,
                "wrong crop or leaked source bitmap");
            crop.recycle();
            Bitmap full=screen.capture(new Rect(0,0,16,8));
            check(!full.recycled && screen.vision().matchesColor(full,1,1,127,0),"full crop recycled or wrong last pixel");
            full.recycle();
            try {
                screen.capture(new Rect(-1,0,8,8));
                throw new AssertionError("out-of-bounds crop accepted");
            } catch (IllegalArgumentException expected) {}
            check(ScreenPixels.last.recycled,"invalid crop leaked source");
            screen.vision().waitForColor(0,0,0,0,1000);
            check(ScreenPixels.last.recycled,"image check leaked frame");
            check(screen.showTestActivity(1000) && OPS.testPages==1,"test page was not requested");
            Bitmap template=new Bitmap();
            check(!screen.vision().matchesSimilar(template,template,new Rect(0,0,16,8)),"flat fixture matched");
            try{
                screen.vision().matchesSimilar(template,template,new Rect(-1,0,8,8));
                throw new AssertionError("invalid similarity area accepted");
            }catch(IllegalArgumentException expected){}
            try{
                screen.vision().waitForSimilar(template,null,25);
                throw new AssertionError("missing similarity timeout");
            }catch(TimeoutException expected){}
            check(ScreenPixels.last.recycled && !template.recycled,"wrong image ownership");
            Bitmap.drawSymbol=true;
            try{
                masked(screen.vision(),template);
                check(screen.vision().matchesSimilar(template,template,new Rect(1,0,15,8)),"regional match");
                screen.vision().waitForSimilar(template,null,1000);
                try(WorkflowTasks tasks=new WorkflowTasks(()->true)){
                    java.util.List<Boolean> checks=tasks.parallel(1000,
                        ()->screen.vision().matchesSimilar(template,template,null),
                        ()->screen.vision().findTemplate(template,template,null,0)!=null);
                    check(!checks.contains(false),"parallel read failed");
                    int reads=ScreenPixels.reads;
                    try{
                        tasks.async(()->screen.showTestActivity(1000)).await(1000);
                        throw new AssertionError("child launched test page");
                    }catch(IllegalStateException expected){}
                    check(OPS.testPages==1,"child request reached device");
                    try{
                        tasks.async(screen::capture).await(1000);
                        throw new AssertionError("child captured new frame");
                    }catch(IllegalStateException expected){}
                    check(ScreenPixels.reads==reads,"child competed for pending capture");
                    try{
                        tasks.async(()->{screen.tap(.1,.1);return true;}).await(1000);
                        throw new AssertionError("child injected touch");
                    }catch(IllegalStateException expected){}
                }
                check(ScreenPixels.last.recycled && !template.recycled,"leaked on successful wait");
            }finally{Bitmap.drawSymbol=false;template.recycle();}
            check(screen.lastInputAt()==0,"capture must not count as a gesture");
            screen.reference(101,201).drag(0,0,50,200,0);
            long touch=screen.lastInputAt();
            check(touch>0,"missing gesture timestamp");
            check(DeviceControl.last.get("x").equals(0.5) && DeviceControl.last.get("y").equals(1.0),"reference coordinates");
            check(screen.apps()==DeviceControl.apps && "apps".equals(DeviceControl.last.get("type")),"wrong app listing");
            check(screen.lastInputAt()==touch,"read-only query must not reset input time");
            screen.closeApp("demo.example");
            check("app".equals(DeviceControl.last.get("type")) && "close".equals(DeviceControl.last.get("action")) &&
                "demo.example".equals(DeviceControl.last.get("packageName")),"wrong close command");
            forceStop(screen,touch);
            allowed[0]=false;
            try {
                screen.vision().prepareMaskedTemplate(new Bitmap());
                throw new AssertionError("cancelled template read accepted");
            } catch (InterruptedException expected) {}
            int sent=DeviceControl.commands;
            try {
                screen.forceStopApp("demo.example");
                throw new AssertionError("cancelled force-stop accepted");
            } catch (InterruptedException expected) {}
            check(DeviceControl.commands==sent,"cancelled force-stop submitted");
            try {
                screen.launch("demo.example");
                throw new AssertionError("cancelled app command accepted");
            } catch (InterruptedException expected) {}
        }
        check(DeviceControl.releases==1,"input cleanup count");
        released();
    }

    /** 在图案替身的非零起点区域匹配，检查坐标、模板所有权和空结果。 */
    private static void masked(ImageInspector vision,Bitmap frame) throws Exception {
        Bitmap ink=new Bitmap(8,4) {
            /** 返回与截图中间深色块相同的固定色。 */
            @Override public int getPixel(int x,int y) { return 0xff102030; }
        };
        MaskedTemplate pattern=vision.prepareMaskedTemplate(ink);
        check(!ink.recycled,"prepared template stole input bitmap");
        ink.recycle();
        Rect region=new Rect(2,1,13,7);
        MaskedTemplate.Match hit=vision.findMaskedTemplate(frame,pattern,region,0);
        check(hit!=null && hit.x==3 && hit.y==2 && hit.width==8 && hit.height==4 && hit.error==0,
            "masked ROI returned cropped coordinates");
        check(vision.findAllMaskedTemplates(frame,pattern,region,0,3).size()==1,"duplicate ROI match");
        check(vision.findMaskedTemplate(frame,pattern,new Rect(4,2,13,7),0)==null,"outside ROI");
        check(!frame.recycled,"masked search recycled the caller's frame");
    }

    /** 验证强停只发一次指定包名，保留助手拒绝原因，禁止子任务发送命令。 */
    private static void forceStop(ScreenController screen,long touch) throws Exception {
        String target="demo.example";
        int sent=DeviceControl.commands;
        screen.forceStopApp(target);
        check(DeviceControl.commands==sent+1 && "app".equals(DeviceControl.last.get("type")) &&
            "forceStop".equals(DeviceControl.last.get("action")) && target.equals(DeviceControl.last.get("packageName")),
            "wrong force-stop command");
        check(screen.lastInputAt()==touch,"force-stop changed gesture time");
        DeviceControl.rejection="Protected system component";
        try {
            screen.forceStopApp(target);
            throw new AssertionError("force-stop rejection ignored");
        } catch (IllegalStateException expected) {
            check(DeviceControl.rejection.equals(expected.getMessage()),"force-stop rejection message lost");
        } finally { DeviceControl.rejection=null; }
        try(WorkflowTasks tasks=new WorkflowTasks(()->true)) {
            try {
                tasks.async(()->{screen.forceStopApp(target);return true;}).await(1000);
                throw new AssertionError("child issued force-stop");
            } catch (IllegalStateException expected) {}
        }
        check(DeviceControl.commands==sent+2,"unexpected force-stop submission or retry");
    }

    /** 所有引用释放后，不得遗留线程替身、EGL 共享组或 Binder。 */
    private static void released() {
        check(RootService.active==0 && SurfaceTextureHelper.active==0 && EglBase.active==0,"resource leak");
    }

    /** 分类报告失败。 */
    private static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }
}
