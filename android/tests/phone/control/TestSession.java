package dev.lowlatency.rclab.control;

/** 独立测试页仅查询授权，避免暴露可写的服务引用。 */
public final class TestSession {
    public static boolean allowsAutomation() {
        AgentService service = AgentService.current;
        return service == null || service.automationAllowed();
    }
    private TestSession() {}
}
