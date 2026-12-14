package dev.lowlatency.remote.control;

import java.util.*;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsReport;

/** 通过固定 SDK 的真实 Java 统计类型覆盖未知值、直连隔离、重复阶段和饱和计数。 */
public final class RelayDiagnosticsTest {
    /** 模拟一次来自 native 的统计行。 */
    private static RTCStats row(String type,String id,Map<String,Object> fields){
        return new RTCStats(1,type,id,fields);
    }
    /** 验证仅有观测证据的阶段允许出现。 */
    private static void require(boolean value){
        if(!value)throw new AssertionError("Unexpected relay diagnostic stage");
    }
    public static void main(String[] args){
        List<String> emitted=new ArrayList<>();
        RelayDiagnostics stats=new RelayDiagnostics((key,value)->emitted.add(key+"="+value));
        stats.sample(null);
        require(emitted.isEmpty());
        String relay="candidate:11 1 udp 123 192.0.2.16 16000 typ relay";
        stats.candidate(true,"v=0\r\na="+relay+"\r\n");
        stats.candidate(true,relay);
        stats.candidate(false,"candidate:8 1 udp 123 192.0.2.2 16000 typ host extension typ relay");
        stats.candidateError(701);stats.candidateError(701);stats.gatherDone();
        require(emitted.equals(List.of("local-relay=1","candidate-error=701","gather-done=1")));
        Map<String,RTCStats> rows=new HashMap<>();
        rows.put("p",row("candidate-pair","p",Map.of("localCandidateId","l","remoteCandidateId","r",
            "state","succeeded","requestsSent",4,"responsesSent",0,"requestsReceived",80000)));
        rows.put("l",row("local-candidate","l",Map.of("candidateType","host")));
        rows.put("r",row("remote-candidate","r",Map.of("candidateType","host")));
        stats.sample(new RTCStatsReport(1,rows));
        require(emitted.get(emitted.size()-1).equals("pair-stats=0"));
        require(!emitted.contains("pair-succeeded=1"));
        rows.put("r",row("remote-candidate","r",Map.of("candidateType","relay")));
        stats.sample(new RTCStatsReport(2,rows));
        require(emitted.containsAll(List.of("pair-stats=1","pair-succeeded=1","check-sent=4",
            "response-sent=0","check-received=65535")));
        require(emitted.stream().noneMatch(x->x.startsWith("response-received")));
        int before=emitted.size();stats.sample(new RTCStatsReport(3,rows));require(emitted.size()==before);
        System.out.println("PASS: relay candidate, pair stats, missing counters, limits and duplicate suppression");
    }
}
