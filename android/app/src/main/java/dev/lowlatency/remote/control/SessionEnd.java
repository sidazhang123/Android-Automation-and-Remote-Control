package dev.lowlatency.remote.control;

/** 设备端实际结束会话的原因白名单；协议只发送固定代码，手机显示本地说明。 */
enum SessionEnd {
    WAKE_FAILED("wake_failed","唤醒手机失败"),
    WAKE_TIMEOUT("wake_timeout","等待手机唤醒或解锁超时"),
    LOCAL_UNLOCK("local_unlock_required","需要本机解锁"),
    CAPTURE_PERMISSION("capture_permission","未取得屏幕采集权限"),
    CAPTURE_BIND("capture_bind","Root 采集助手未能连接"),
    CAPTURE_MIRROR("capture_mirror","系统屏幕镜像未能建立"),
    DEVICE_UNAVAILABLE("device_unavailable","设备暂时无法接受会话"),
    LOCAL_PERMISSION("local_permission","本机授权状态已改变"),
    CONTROL_CLOSED("control_closed","控制通道已关闭"),
    CONTROL_TIMEOUT("control_timeout","等待控制通道连接超时"),
    ICE_FAILED("ice_failed","ICE 连接检查失败且未恢复"),
    MEDIA_DISCONNECTED("media_disconnected","媒体连接中断且未恢复"),
    SDP_FAILED("sdp_failed","SDP 协商失败"),
    TURN_CONFIGURATION("turn_configuration_failed","TURN 配置失败"),
    ENCODER_FAILED("encoder_failed","无法设置视频编码器"),
    CAPTURE_STOPPED("capture_stopped","屏幕采集中断"),
    INPUT_OVERFLOW("input_overflow","输入积压"),
    DEVICE_SESSION_FAILED("device_session_failed","设备端会话失败"),
    DEVICE_STOPPED("device_stopped","手机主人已停止远控");

    final String code,label;
    SessionEnd(String code,String label){this.code=code;this.label=label;}

    /** 把唤醒流程的有限错误转换为协议代码，未知失败归入唤醒失败。 */
    static SessionEnd wake(String reason){
        if(LOCAL_UNLOCK.code.equals(reason))return LOCAL_UNLOCK;
        return WAKE_TIMEOUT.code.equals(reason)?WAKE_TIMEOUT:WAKE_FAILED;
    }

    /** 透过会话初始化调用栈传递操作失败的阶段，不将原始平台异常发往服务器。 */
    static final class Failure extends Exception {
        final SessionEnd cause;
        Failure(SessionEnd cause){super(cause.label);this.cause=cause;}
    }
}
