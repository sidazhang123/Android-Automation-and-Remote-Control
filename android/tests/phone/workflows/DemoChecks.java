package dev.lowlatency.rclab.workflows;

import android.graphics.Bitmap;
import android.graphics.Paint;
import dev.lowlatency.rclab.device.ImageInspector;
import dev.lowlatency.rclab.engine.WorkflowTasks;
import java.util.function.BiFunction;

/** 与示例同包，直接复用其模板生成和并行校验方法。 */
public final class DemoChecks {
    public static void verify(Paint style, ImageInspector vision, WorkflowTasks tasks,
            WorkflowTasks.Timer timer, BiFunction<Integer, String, Bitmap> render) throws Exception {
        Bitmap expected=WorkflowDemo.template(style);
        Bitmap before=render.apply(DemoScreen.WAIT_COLOR,"等待点击、拖动和中文输入");
        Bitmap after=render.apply(DemoScreen.OK_COLOR,DemoScreen.COMPLETE);
        Bitmap wrong=render.apply(DemoScreen.OK_COLOR,"三项交互测试通过".replace('三','二'));
        try(WorkflowTasks.Task<Boolean> initial=tasks.async(()->vision.matchesSimilar(before,expected,null))){
            if(initial.await(timer.remaining()))throw new AssertionError("初始图被判为完成");
            boolean hit=WorkflowDemo.verify(vision,tasks,before,after,expected,timer);
            boolean changed=WorkflowDemo.verify(vision,tasks,before,wrong,expected,timer);
            boolean same=WorkflowDemo.verify(vision,tasks,after,after,expected,timer);
            System.out.println("px="+style.getTextSize()+" passed="+hit+" wrong="+changed+" unchanged="+same+" ms="+timer.elapsedMs());
            if(!hit||changed||same)throw new AssertionError("示例图检不符合预期");
        }finally{
            before.recycle();after.recycle();wrong.recycle();expected.recycle();
        }
    }
    private DemoChecks() {}
}
