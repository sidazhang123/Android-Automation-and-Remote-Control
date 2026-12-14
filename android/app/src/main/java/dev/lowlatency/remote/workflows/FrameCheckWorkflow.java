package dev.lowlatency.remote.workflows;

import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;

import android.graphics.Bitmap;

/** 用于验证跟随调度的最小示例，只检查能否取得有效帧，不向外发送屏幕内容。 */
public final class FrameCheckWorkflow implements AutomationModule {
    /** 跨版本保持不变的标识。 */
    public String id(){return "frame-check";}
    /** 供配置页和报告使用的名称。 */
    public String name(){return "屏幕采集自检";}
    /** 说明与交互测试的不同用途。 */
    public String description(){return "读取一帧并报告图像尺寸，不触摸屏幕、不提交图片。可与本机交互测试组成跟随计划。";}
    /** 从共享源取图，异常由运行器统一记录，位图在本次调用结束时释放。 */
    public AutomationResult run(AutomationContext ctx)throws Exception {
        Bitmap image=ctx.screen().capture();
        try {
            ctx.report("已取得屏幕图像，尺寸 "+image.getWidth()+" × "+image.getHeight(),100);
            return AutomationResult.success();
        } finally {image.recycle();}
    }
}
