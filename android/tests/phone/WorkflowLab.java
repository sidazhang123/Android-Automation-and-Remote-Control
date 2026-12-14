package dev.lowlatency.rclab;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 在手机 ART 中复用示例模板、并行检查和真实 HWUI 渲染，独立于实际窗口、Root 及输入法。 */
public final class WorkflowLab {
    /** 绘制与测试页一致的粗体回显或单字错误，返回从硬件帧裁出的结果条。 */
    private static Bitmap render(HardwareMatchingLab hw,Paint style,int color,String label){
        Canvas c=hw.begin();
        Paint paint=new Paint(style);
        paint.setColor(color);
        c.drawRect(45,300,1035,480,paint);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        c.drawText(label,540,405,paint);
        Bitmap frame=hw.finish();
        try{return Bitmap.createBitmap(frame,45,300,990,180);}
        finally{frame.recycle();}
    }

    /** 检验异步初始图与并行结果，拒绝同颜色的单字替换以及未变化的图片。 */
    private static void verify(HardwareMatchingLab hw,ScreenController screen,WorkflowTasks tasks,float px)throws Exception{
        Paint style=new Paint(Paint.ANTI_ALIAS_FLAG);
        style.setTypeface(Typeface.DEFAULT_BOLD);
        style.setTextSize(px);
        WorkflowTasks.Timer timer=tasks.timer(10_000);
        Bitmap expected=WorkflowDemo.template(style);
        Bitmap before=render(hw,style,TestActivity.WAIT_COLOR,"等待点击、拖动和中文输入");
        Bitmap after=render(hw,style,TestActivity.OK_COLOR,TestActivity.COMPLETE);
        Bitmap wrong=render(hw,style,TestActivity.OK_COLOR,"三项交互测试通过".replace('三','二'));
        ImageInspector vision=screen.vision();
        try(WorkflowTasks.Task<Boolean> initial=tasks.async(()->vision.matchesSimilar(before,expected,null))){
            if(initial.await(timer.remaining()))throw new AssertionError("初始图被判为完成");
            boolean hit=WorkflowDemo.verify(vision,tasks,before,after,expected,timer);
            boolean changed=WorkflowDemo.verify(vision,tasks,before,wrong,expected,timer);
            boolean same=WorkflowDemo.verify(vision,tasks,after,after,expected,timer);
            System.out.println("px="+px+" passed="+hit+" wrong="+changed+" unchanged="+same+" ms="+timer.elapsedMs());
            if(!hit||changed||same)throw new AssertionError("示例图检不符合预期");
        }finally{
            before.recycle();after.recycle();wrong.recycle();expected.recycle();
        }
    }

    /** 通过交叉栅栏检验实际并行度和超时后的任务退出。 */
    private static void scheduling(WorkflowTasks tasks)throws Exception{
        CountDownLatch ready=new CountDownLatch(2),exited=new CountDownLatch(2);
        java.util.concurrent.Callable<Boolean> job=()->{
            ready.countDown();
            try{
                if(!ready.await(1,TimeUnit.SECONDS))throw new AssertionError("未并行");
                tasks.waitFor(10_000);
                return true;
            }finally{exited.countDown();}
        };
        try{
            tasks.parallel(500,job,job);
            throw new AssertionError("未超时");
        }catch(TimeoutException expected){
            if(ready.getCount()!=0||exited.getCount()!=0)throw new AssertionError("超时后仍有子任务");
        }
        tasks.waitUntil(1000,20,()->exited.getCount()==0);
    }

    /** 真实工具的退出码、超时、外部停止和未显式关闭四条路径，结束前必须确认全部退出。 */
    private static void processes()throws Exception{
        WorkflowProcess forgotten;
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            try(WorkflowProcess normal=scope.startProcess("/system/bin/true")){
                if(normal.await(2000)!=0||normal.isAlive())throw new AssertionError("退出码错误");
            }
            WorkflowProcess slow=scope.startProcess("/system/bin/sleep","10");
            try{
                slow.await(120);
                throw new AssertionError("未触发进程超时");
            }catch(TimeoutException expected){
                if(slow.isAlive())throw new AssertionError("超时后仍在执行");
            }
            forgotten=scope.startProcess("/system/bin/sleep","10");
        }
        if(forgotten.isAlive())throw new AssertionError("流程结束泄漏进程");
        try(WorkflowTasks scope=new WorkflowTasks(()->true)){
            WorkflowProcess child=scope.startProcess("/system/bin/sleep","10");
            Thread stop=new Thread(scope::stop);
            stop.start();
            stop.join(1000);
            try{
                child.await(1000);
                throw new AssertionError("未响应外部停止");
            }catch(InterruptedException expected){
                if(child.isAlive())throw new AssertionError("停止后仍在执行");
            }
        }
        System.out.println("process return, timeout, close and stop PASS");
    }

    /** 仅执行独立进程内的测试，不触摸实际屏幕或安装应用。 */
    public static void main(String[] args){
        try{
            Context context=MatchingLab.setup();
            processes();
            try(HardwareMatchingLab hw=new HardwareMatchingLab();
                ScreenController screen=new ScreenController(context,()->true);
                WorkflowTasks tasks=new WorkflowTasks(()->true)){
                if(!(AutomationRegistry.find("workflow-demo") instanceof WorkflowDemo))throw new AssertionError("目录缺失");
                scheduling(tasks);
                for(float px:new float[]{30,37.5f,41.25f,45,55})verify(hw,screen,tasks,px);
            }
            System.out.println("WORKFLOW PASS");
            System.exit(0);
        }catch(Throwable failure){
            failure.printStackTrace(System.out);
            System.exit(1);
        }
    }
}
