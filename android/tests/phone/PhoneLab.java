package dev.lowlatency.rclab;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;
import java.time.LocalTime;
import java.util.concurrent.atomic.AtomicBoolean;

/** 独立测试包中由 ADB 启动的固定场景。生产源码不含本入口，不接受脚本、坐标或服务地址。 */
public final class PhoneLab extends Activity {
    static final String TAG="RcLab";
    private final AtomicBoolean visible=new AtomicBoolean();
    private TextView label;

    /** 仅在测试 Activity 可见时允许额外的图检操作。 */
    boolean ready(){return visible.get()&&hasWindowFocus()&&!isFinishing();}

    /** 仅输出本地测试统计和非敏感状态。 */
    void info(String text) {
        android.util.Log.i(TAG,text);
        runOnUiThread(()->label.setText("RC 真机测试\n\n"+text));
    }

    /** 只构造独立的测试页，避免采集其他应用。 */
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        label=new TextView(this);
        label.setBackgroundColor(Color.WHITE);
        label.setTextColor(0xff0e695b);
        label.setGravity(Gravity.CENTER);
        label.setTextSize(20);
        setContentView(label);
        String mode=getIntent().getStringExtra("mode");
        info("LAB "+mode);
        label.postDelayed(()->runMode(mode),500);
    }

    /** 页面退到后台立即关闭额外测试操作。 */
    @Override protected void onPause(){visible.set(false);super.onPause();}
    /** 测试进入前台后允许继续。 */
    @Override protected void onResume(){super.onResume();visible.set(true);}

    /** 内置的跟随测试仅报告公开信息。 */
    static final class Follow implements AutomationModule {
        public String id(){return "lab-follow";}
        public String name(){return "跟随验证";}
        public String description(){return "读取一帧，验证跟随及按实例停止";}
        /** 输出尺寸后短暂等待，方便观察和中止。 */
        public AutomationResult run(AutomationContext context)throws Exception{
            Bitmap frame=context.screen().capture();
            try {context.report("跟随帧 "+frame.getWidth()+" × "+frame.getHeight(),50);}
            finally{frame.recycle();}
            context.waitFor(4000);
            return AutomationResult.success();
        }
    }

    /** 默认只查询状态。所有生产调度调用均由独立包自身发起。 */
    private void runMode(String mode) {
        try {
            if("root".equals(mode)) {
                new Thread(()->{
                    try{info("ROOT "+RootBridge.get(this).isRootProcess());}
                    catch(Exception e){android.util.Log.e(TAG,"ROOT failed",e);}
                    finally{RootBridge.close();}
                }).start();
            } else if("init".equals(mode)){
                AgentService.enable(this);
                AutomationScheduler.setEnabled(this,true);
                AgentService.automationChanged(this);
                info("ENABLED");
            } else if("boot".equals(mode)){
                AgentService.setAutoStartOnBoot(this,true);
                AutomationScheduler.put(this,new AutomationPlan("boot","frame-check",true,"boot",6,7,"",false));
                AutomationScheduler.put(this,new AutomationPlan("follow","lab-follow",true,"after",0,0,"frame-check",false));
                AgentService.automationChanged(this);
                info("BOOT ready");
            } else if("daily".equals(mode)){
                LocalTime next=LocalTime.now().plusSeconds(90);
                int when=next.getHour()*60+next.getMinute();
                AutomationScheduler.put(this,new AutomationPlan("daily","frame-check",true,"daily",when,when,"",false));
                AutomationScheduler.put(this,new AutomationPlan("follow","lab-follow",true,"after",1,1,"frame-check",false));
                AgentService.automationChanged(this);
                info("DAILY "+AutomationPlan.hhmm(when));
            } else if("demo".equals(mode)||"frame".equals(mode)){
                AutomationScheduler.enqueuePhone(this,"demo".equals(mode)?"interaction-demo":"frame-check");
                AgentService.automationChanged(this);
            } else if("ui".equals(mode)){
                startActivity(new android.content.Intent(this,AutomationActivity.class));
            } else if("stop".equals(mode)){
                AgentService.setAutoStartOnBoot(this,false);
                AgentService.disable(this);
                info("STOPPED");
            } else if("bench".equals(mode)||"stable".equals(mode)){
                new VisionLab(this).start("stable".equals(mode));
            } else {
                info(AgentService.status(this).toString());
            }
        } catch(Exception e){android.util.Log.e(TAG,"LAB failed",e);}
    }
}
