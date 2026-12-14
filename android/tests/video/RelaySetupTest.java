package dev.lowlatency.remote.control;

import java.util.List;
import org.webrtc.PeerConnection;

/** 用发行包相同的 WebRTC SDK 核验首次配置、续签、旧服务回退和有限结束原因。 */
public final class RelaySetupTest {
    private static void require(boolean result,String label){if(!result)throw new AssertionError(label);}

    /** 创建固定的一组测试 TURN 凭据，不启动套接字。 */
    private static List<PeerConnection.IceServer> server(String password){
        return List.of(PeerConnection.IceServer.builder(List.of("turn:127.0.0.1:19990?transport=tcp","turns:test.invalid:443"))
            .setUsername("phone-test").setPassword(password).createIceServer());
    }
    public static void main(String[] args)throws Exception{
        require(RelaySetup.gated(true,true,false),"gated relay");
        require(!RelaySetup.gated(false,true,false)&&!RelaySetup.gated(true,false,false)
            &&!RelaySetup.gated(true,true,true),"legacy, auto and direct");
        require(!RelaySetup.accepts("stun:test.invalid",true,true,"id","token"),"relay-only STUN");
        require(!RelaySetup.accepts("turns:test.invalid",true,true,"id",""),"missing TURN password");
        require(!RelaySetup.accepts("turn:test.invalid",true,true,"","secret"),"missing TURN user");
        require(RelaySetup.accepts("turns:test.invalid",true,true,"id","token"),"authenticated TURN");
        require(RelaySetup.accepts("stun:test.invalid",false,false,"","")
            &&!RelaySetup.accepts("turns:test.invalid",false,false,"id","token"),"direct pre-fallback policy");
        PeerConnection.RTCConfiguration gated=RelaySetup.config(server("a"),true);
        require(gated.iceTransportsType==PeerConnection.IceTransportsType.RELAY&&gated.iceCandidatePoolSize==1,"relay pool");
        require(RelaySetup.sameServers(gated.iceServers,RelaySetup.config(server("a"),true).iceServers),"duplicate startup credentials");
        require(!RelaySetup.sameServers(gated.iceServers,RelaySetup.config(server("b"),true).iceServers),"renewal should apply");
        PeerConnection.RTCConfiguration legacy=RelaySetup.config(List.of(),false);
        require(legacy.iceTransportsType==PeerConnection.IceTransportsType.ALL&&legacy.iceCandidatePoolSize==0,"legacy defaults");
        try{RelaySetup.config(List.of(),true);throw new AssertionError("empty gated TURN accepted");}
        catch(SessionEnd.Failure failure){require(failure.cause==SessionEnd.TURN_CONFIGURATION,"configuration failure code");}
        require(SessionEnd.wake("wake_timeout")==SessionEnd.WAKE_TIMEOUT&&SessionEnd.wake("native text")==SessionEnd.WAKE_FAILED,"wake reasons");
        for(SessionEnd reason:SessionEnd.values())require(reason.code.matches("[a-z_]+")&&!reason.label.isEmpty(),"bounded end code");
        System.out.println("PASS: gated native relay policy, pool, authenticated TURN, duplicate startup, renewal, legacy and end causes");
    }
}
