package dev.lowlatency.remote.control;

import java.util.List;
import org.webrtc.PeerConnection;

/** 手机的中继配置策略，只在双方协商了服务器门控的仅中继会话启用预取。 */
final class RelaySetup {
    private RelaySetup(){}

    /** 没有 gate 能力声明的旧服务和先直连后回退的会话仍使用原来的初始化过程。 */
    static boolean gated(boolean gate,boolean relayOnly,boolean directOnly){
        return gate&&relayOnly&&!directOnly;
    }

    /** 为所有模式创建统一计划的配置。门控模式必须能取得至少一个认证 TURN 服务。 */
    static PeerConnection.RTCConfiguration config(List<PeerConnection.IceServer> servers,boolean gated)
            throws SessionEnd.Failure {
        if(gated&&servers.isEmpty())throw new SessionEnd.Failure(SessionEnd.TURN_CONFIGURATION);
        PeerConnection.RTCConfiguration cfg=new PeerConnection.RTCConfiguration(servers);
        cfg.sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN;
        if(gated){
            cfg.iceTransportsType=PeerConnection.IceTransportsType.RELAY;
            cfg.iceCandidatePoolSize=1;
        }
        return cfg;
    }
    /** 门控模式只接纳有凭据的 TURN 配置，直接模式和自动回退沿用原先支持的协议。 */
    static boolean accepts(String url,boolean allowRelay,boolean gated,String username,String credential){
        if(url.startsWith("turn:")||url.startsWith("turns:"))
            return allowRelay&&(!gated||(!username.isEmpty()&&!credential.isEmpty()));
        return !gated&&(url.startsWith("stun:")||url.startsWith("stuns:"));
    }
    /** 只比较由信令决定的字段。该 SDK 的 IceServer.equals 对默认空 ALPN 列表会抛异常。 */
    static boolean sameServers(List<PeerConnection.IceServer> previous,List<PeerConnection.IceServer> next){
        if(previous==null||previous.size()!=next.size())return false;
        for(int i=0;i<previous.size();i++){
            PeerConnection.IceServer a=previous.get(i),b=next.get(i);
            if(!a.urls.equals(b.urls)||!a.username.equals(b.username)||!a.password.equals(b.password))return false;
        }
        return true;
    }
}
