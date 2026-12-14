package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.workflows.DemoWorkflow;
import dev.lowlatency.remote.workflows.FrameCheckWorkflow;
import dev.lowlatency.remote.workflows.WorkflowDemo;

import java.util.Collections;
import java.util.List;

/** 唯一的静态模块目录，禁止通过网络加载或执行动态代码。 */
final class AutomationRegistry {
    private static final List<AutomationModule> MODULES = Collections.unmodifiableList(
        java.util.Arrays.asList(
            new DemoWorkflow(),
            new FrameCheckWorkflow(),
            new WorkflowDemo()
        ));
    // 在发布目录前核对协调服务约束，避免新增模块阻塞所有设备报告。
    static {
        java.util.Set<String> ids=new java.util.HashSet<>();
        if(MODULES.size()>64)throw new IllegalStateException("注册流程过多");
        for(AutomationModule module:MODULES) {
            if(!module.id().matches("[A-Za-z0-9_.-]{1,96}")||!ids.add(module.id())||module.name().isEmpty()
                ||module.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>128
                ||module.description().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>512)
                throw new IllegalArgumentException("流程目录字段不合法");
        }
    }
    /** 手机、执行器与服务器共用同一份只读目录。 */
    static List<AutomationModule> all() { return MODULES; }
    /** 按稳定标识查找，已移除或未知的模块返回空。 */
    static AutomationModule find(String id) {
        for (AutomationModule module : MODULES) if (module.id().equals(id)) return module;
        return null;
    }
    private AutomationRegistry() {}
}
