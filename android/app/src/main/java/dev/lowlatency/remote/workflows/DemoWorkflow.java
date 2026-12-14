package dev.lowlatency.remote.workflows;

import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;

import android.graphics.Bitmap;
import android.os.SystemClock;

/** 仅在本应用的测试画面内演示点击、拖动、文字输入及图像检查。 */
public final class DemoWorkflow implements AutomationModule {
    /** 稳定标识，升级不变。 */
    public String id(){return "interaction-demo";}
    /** 显示在手机及已配对的网页。 */
    public String name(){return "本机交互测试";}
    /** 提示运行前提和上报内容。 */
    public String description(){return "打开测试画面，点击计数、拖动滑块、输入中文并核对图像。需要 Root 和中文输入辅助，成功后提交测试区域截图。";}

    /** 等待当前 Activity 确实在前台且已完成布局，任何跳出立即中止。 */
    private DemoScreen.Target target(AutomationContext ctx,int kind)throws Exception {
        ctx.check();
        DemoScreen.Target t=DemoScreen.target(kind);
        if(t==null)throw new IllegalStateException("测试画面不可用");
        return t;
    }
    /** 模拟真实输入，通过屏幕上的完成色块核实回显，避免将私人页面作为报告。 */
    public AutomationResult run(AutomationContext ctx)throws Exception {
        ctx.report("打开本机测试画面",5);
        if(!ctx.screen().showTestActivity(45_000))return AutomationResult.failure("无法打开本机测试画面");
        long until=SystemClock.elapsedRealtime()+6000;
        while(DemoScreen.target(0)==null&&SystemClock.elapsedRealtime()<until)ctx.waitFor(100);
        ctx.waitFor(500);
        DemoScreen.Target t=target(ctx,0);
        ctx.screen().tap(t.x,t.y);
        ctx.waitFor(350);
        ctx.report("点击计数，拖动滑块",30);
        t=target(ctx,1);
        ctx.screen().drag(t.left,t.y,t.right,t.y,850);
        ctx.waitFor(350);
        t=target(ctx,2);
        ctx.screen().tap(t.x,t.y);
        ctx.waitFor(700);
        target(ctx,2);
        ctx.input().text(DemoScreen.SAMPLE);
        ctx.report("验证输入结果和屏幕颜色",75);
        ctx.waitFor(400);
        DemoScreen.hideKeyboard(target(ctx,2).pageId);
        ctx.waitFor(450);
        until=SystemClock.elapsedRealtime()+4000;
        do {
            t=target(ctx,3);
            Bitmap frame=ctx.screen().capture();
            try {
                if(ctx.vision().matchesColor(frame,t.left,t.y,DemoScreen.OK_COLOR,24)&&DemoScreen.passed()) {
                    int w=frame.getWidth(),h=frame.getHeight();
                    int x=Math.max(0,(int)(t.left*w)),y=Math.max(0,(int)(t.top*h));
                    Bitmap crop=Bitmap.createBitmap(frame,x,y,Math.min(w-x,Math.max(1,(int)((t.right-t.left)*w))),
                        Math.min(h-y,Math.max(1,(int)((t.bottom-t.top)*h))));
                    try {
                        if(!DemoScreen.passed())return AutomationResult.failure("测试画面已离开");
                        ctx.reportImage("点击、拖动、文字输入及图像校验通过",crop);
                    } finally {if(crop!=frame)crop.recycle();}
                    return AutomationResult.success();
                }
            } finally {frame.recycle();}
            ctx.waitFor(200);
        }while(SystemClock.elapsedRealtime()<until);
        return AutomationResult.failure("未检测到完成标记，请检查操作回显及输入法");
    }
}
