package dev.lowlatency.remote.workflows;

import dev.lowlatency.remote.device.ImageInspector;
import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;
import dev.lowlatency.remote.engine.WorkflowProcess;
import dev.lowlatency.remote.engine.WorkflowTasks;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * 流程编写示例。把定位、操作、验收分开，每次运行的状态仅放在局部变量。
 * 注册方式见 AutomationRegistry。复制本类后更换标识、页面定位和模板，保留超时与资源边界。
 */
public final class WorkflowDemo implements AutomationModule {
    /** 计划、跟随依赖和历史按此标识关联，发布后保持稳定。 */
    public String id(){return "workflow-demo";}
    /** 手机及已配对网页展示的名称。 */
    public String name(){return "流程编写示例";}
    /** 运行前告知所需权限、操作和上报范围。 */
    public String description(){return "在本机测试页演示点击、拖动、输入、异步和并行图检。需要 Root 和中文输入辅助，仅提交验证通过的结果条。";}

    /** 第一步建立总预算。只处理能给出明确反馈的失败，停止和中断继续交给运行器。 */
    @Override public AutomationResult run(AutomationContext ctx)throws Exception{
        WorkflowTasks tasks=ctx.tasks();
        WorkflowTasks.Timer budget=tasks.timer(30_000);
        try{
            // 可选的外部工具示例。只运行固定的空操作，实际模块应按退出码决定是否继续。
            try(WorkflowProcess probe=tasks.startProcess("/system/bin/true")){
                if(probe.await(2000)!=0)return AutomationResult.failure("本地工具自检失败");
            }
            ctx.report("打开本机测试页，等待控件就绪",5);
            ctx.check();
            if(!ctx.screen().showTestActivity(budget.remaining()))
                return AutomationResult.failure("未能打开本机测试页");
            tasks.waitUntil(Math.min(6000,budget.remaining()),100,()->DemoScreen.target(DemoScreen.RESULT)!=null);
            DemoScreen.Target page=DemoScreen.target(DemoScreen.RESULT);
            if(page==null)return AutomationResult.failure("测试页不可见");
            DemoScreen.resetDemo(ctx,page.pageId);
            DemoScreen.Target start=target(ctx,page,DemoScreen.RESULT);
            if(start.ready)return AutomationResult.failure("测试页未复位");
            ctx.vision().waitForColor(start.left,start.y,DemoScreen.WAIT_COLOR,20,budget.remaining());
            target(ctx,start,DemoScreen.RESULT);

            // 业务流程通常使用 ctx.template(R.raw.xxx)。此处按设备字体绘制预期文案，无需固定分辨率。
            Bitmap expected=template(start.label);
            try{
                Bitmap before=ctx.screen().capture(start.bounds);
                try{
                    return demonstrate(ctx,start,before,expected,budget);
                }finally{before.recycle();}
            }finally{expected.recycle();}
        }catch(TimeoutException timeout){
            ctx.check();
            return AutomationResult.failure("等待测试页或回显超时，已用 "+budget.elapsedMs()+" 毫秒");
        }
    }

    /** 第二步边分析初始图边串行操作。子任务借用的位图由外层持有，提前返回也会先关闭任务。 */
    private AutomationResult demonstrate(AutomationContext ctx,DemoScreen.Target start,
            Bitmap before,Bitmap expected,WorkflowTasks.Timer budget)throws Exception{
        WorkflowTasks tasks=ctx.tasks();
        try(WorkflowTasks.Task<Boolean> wasComplete=tasks.async(()->ctx.vision().matchesSimilar(before,expected,null))){
            ctx.report("点击计数并拖动滑块，后台核验初始图",20);
            DemoScreen.Target tap=target(ctx,start,DemoScreen.TAP);
            ctx.screen().tap(tap.x,tap.y);
            awaitControl(ctx,start,DemoScreen.TAP,budget);
            DemoScreen.Target slider=target(ctx,start,DemoScreen.SLIDER);
            ctx.screen().drag(slider.left,slider.y,slider.right,slider.y,700);
            awaitControl(ctx,start,DemoScreen.SLIDER,budget);
            if(wasComplete.await(budget.remaining()))return AutomationResult.failure("初始画面已显示完成");
        }

        // 输入前再次确认焦点。条件可观察时优先等回显，只给输入法连接留一次短暂缓冲。
        ctx.report("聚焦并输入测试文字",50);
        DemoScreen.Target editor=target(ctx,start,DemoScreen.EDITOR);
        ctx.screen().tap(editor.x,editor.y);
        awaitControl(ctx,start,DemoScreen.EDITOR,budget);
        ctx.waitFor(350);
        if(!target(ctx,start,DemoScreen.EDITOR).ready)return AutomationResult.failure("输入框已失去焦点");
        ctx.input().text(DemoScreen.SAMPLE);
        tasks.waitUntil(Math.min(5000,budget.remaining()),100,()->target(ctx,start,DemoScreen.EDITOR).complete);
        target(ctx,start,DemoScreen.EDITOR);
        DemoScreen.hideKeyboard(start.pageId);
        ctx.waitFor(350);

        // 同一时间只有流程工作线程取新帧。键盘收起后重新定位，等待颜色和整块文字都出现。
        ctx.report("等待完成标志，核对文字、颜色和区域变化",75);
        DemoScreen.Target result=target(ctx,start,DemoScreen.RESULT);
        ctx.vision().waitForColor(result.left,result.y,DemoScreen.OK_COLOR,20,budget.remaining());
        ctx.vision().waitForSimilar(expected,result.bounds,budget.remaining());
        if(!confirmed(ctx,result))return AutomationResult.failure("结果区域已移动");
        Bitmap after=ctx.screen().capture(result.bounds);
        try{
            if(!verify(ctx.vision(),tasks,before,after,expected,budget))
                return AutomationResult.failure("图像检查未全部通过");
            // 只上报经过同一帧校验的结果条。不要上报全屏、输入内容或失败时的未知窗口。
            if(!confirmed(ctx,result))return AutomationResult.failure("已离开原测试页");
            ctx.reportImage("本机操作及图像校验通过",after);
            ctx.report("示例完成，用时 "+budget.elapsedMs()+" 毫秒",100);
            return AutomationResult.success();
        }finally{after.recycle();}
    }

    /** 第三步只读共享同一帧。检查结果按提交顺序返回，任何分支抛异常都会停止其余分支。 */
    static boolean verify(ImageInspector vision,WorkflowTasks tasks,Bitmap before,Bitmap after,
                          Bitmap expected,WorkflowTasks.Timer budget)throws Exception{
        Bitmap swatch=Bitmap.createBitmap(12,12,Bitmap.Config.ARGB_8888);
        try{
            swatch.eraseColor(DemoScreen.OK_COLOR);
            List<Boolean> checks=tasks.parallel(budget.remaining(),
                ()->vision.findTemplate(after,swatch,null,12)!=null,
                ()->vision.matchesSimilar(after,expected,null),
                ()->vision.changed(before,after,null,24,.15));
            return !checks.contains(false);
        }finally{swatch.recycle();}
    }

    /** 本机示例按已知成功文案生成独立模板，前景和背景由测试页约定，不能用待测截图当真值。 */
    static Bitmap template(Paint style){
        Paint paint=new Paint(style);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetricsInt fm=paint.getFontMetricsInt();
        int width=(int)Math.ceil(paint.measureText(DemoScreen.COMPLETE))+32;
        Bitmap expected=Bitmap.createBitmap(width,fm.bottom-fm.top+32,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(expected);
        canvas.drawColor(DemoScreen.OK_COLOR);
        canvas.drawText(DemoScreen.COMPLETE,16,16-fm.top,paint);
        return expected;
    }

    /** 示例专用定位。实际模块可用模板或稳定锚点取得控件位置，离开原页面即停止。 */
    private static DemoScreen.Target target(AutomationContext ctx,DemoScreen.Target page,int kind)throws Exception{
        ctx.check();
        DemoScreen.Target value=DemoScreen.target(kind);
        if(value==null||value.pageId!=page.pageId)throw new InterruptedException("已离开测试页");
        return value;
    }

    /** 每次操作的局部等待最多三秒，不额外延长整个流程的预算。 */
    private static void awaitControl(AutomationContext ctx,DemoScreen.Target page,int kind,
                                     WorkflowTasks.Timer budget)throws Exception{
        ctx.tasks().waitUntil(Math.min(3000,budget.remaining()),80,()->target(ctx,page,kind).ready);
    }

    /** 采图和上报前检查原测试实例、三项操作回显与裁剪范围。 */
    private static boolean confirmed(AutomationContext ctx,DemoScreen.Target result)throws Exception{
        DemoScreen.Target current=target(ctx,result,DemoScreen.RESULT);
        return current.ready&&current.bounds.equals(result.bounds);
    }
}
