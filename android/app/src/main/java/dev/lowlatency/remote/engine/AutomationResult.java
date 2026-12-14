package dev.lowlatency.remote.engine;

/** 流程的可公开结果，禁止放入输入内容、密钥等敏感信息。 */
public final class AutomationResult {
    private final boolean ok;
    private final String text;

    public boolean isSuccess() { return ok; }
    public String message() { return text; }

    /** 保存成功标记和安全的展示文本。 */
    private AutomationResult(boolean ok, String text) { this.ok=ok; this.text=text; }
    /** 生成普通成功结果。 */
    public static AutomationResult success() { return new AutomationResult(true,"执行完成"); }
    /** 生成包含失败原因的结果。 */
    public static AutomationResult failure(String reason) { return new AutomationResult(false,reason); }
}
