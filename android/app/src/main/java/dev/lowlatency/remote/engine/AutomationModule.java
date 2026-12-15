package dev.lowlatency.remote.engine;

/** 内置模块契约。通过上下文操作设备，禁止自行持有远控会话或跨运行复用资源。 */
public interface AutomationModule {
    /** 返回稳定的 ASCII 标识，供调度、报告及 Web 命令引用。 */
    String id();
    /** 返回面向手机和网页的简短名称。 */
    String name();
    /** 返回模块用途和执行前提。 */
    String description();
    /** 在单独的执行线程运行，必须响应上下文取消和线程中断。 */
    AutomationResult run(AutomationContext ctx) throws Exception;
    /** 仅在调度器已记录最终失败后调用一次。只能做有时限的通知，不再持有本轮屏幕及任务资源。 */
    default void onFailure(android.content.Context application) throws InterruptedException {}
}
