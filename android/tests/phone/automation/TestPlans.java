package dev.lowlatency.rclab.automation;

import android.content.Context;
import dev.lowlatency.rclab.workflows.WorkflowDemo;

/** 只在独立实验包调用包内的计划接口。 */
public final class TestPlans {
    public static void enable(Context app) { AutomationScheduler.setEnabled(app,true); }
    public static void enqueue(Context app, String id) { AutomationScheduler.enqueuePhone(app,id); }
    public static void boot(Context app) {
        AutomationScheduler.put(app,new AutomationPlan("boot","frame-check",true,"boot",6,7,"",false));
        AutomationScheduler.put(app,new AutomationPlan("follow","lab-follow",true,"after",0,0,"frame-check",false));
    }
    public static String daily(Context app, int when) {
        AutomationScheduler.put(app,new AutomationPlan("daily","frame-check",true,"daily",when,when,"",false));
        AutomationScheduler.put(app,new AutomationPlan("follow","lab-follow",true,"after",1,1,"frame-check",false));
        return AutomationPlan.hhmm(when);
    }
    public static boolean hasDemo() {
        return AutomationRegistry.find("workflow-demo") instanceof WorkflowDemo;
    }
    private TestPlans() {}
}
