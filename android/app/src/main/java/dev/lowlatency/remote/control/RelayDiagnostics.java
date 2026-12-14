package dev.lowlatency.remote.control;

import org.webrtc.RTCStats;
import org.webrtc.RTCStatsReport;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** 在服务的串行线程汇总会话中的 ICE 证据，线上消息只发送阶段、码值及计数。 */
final class RelayDiagnostics {
    private static final int LIMIT=65535;
    private static final int MAX_CANDIDATES=128;
    private final BiConsumer<String,Integer> send;
    private final Map<String,Integer> last=new HashMap<>();
    private final Set<String> local=new HashSet<>(),remote=new HashSet<>();
    private final Set<Integer> errors=new HashSet<>();

    /** 调用方在已协商此扩展的会话进入中继阶段才创建实例。 */
    RelayDiagnostics(BiConsumer<String,Integer> send){this.send=send;}

    /** 仅发送新的值；累计值在协议上限处饱和。 */
    void report(String stage,long value){
        if(value<0)return;
        int bounded=(int)Math.min(value,LIMIT);
        Integer previous=last.put(stage,bounded);
        if(previous==null||previous!=bounded)send.accept(stage,bounded);
    }

    /** 同时支持 SDP 中的候选行和增量候选，同一行只计一次，地址不离开手机。 */
    void candidate(boolean outgoing,String description){
        if(description==null||description.isEmpty())return;
        Set<String> observed=outgoing?local:remote;
        for(String line:description.split("\\r?\\n")){
            String candidate=line.startsWith("a=")?line.substring(2):line;
            if(observed.size()>=MAX_CANDIDATES)break;
            if(!candidate.startsWith("candidate:"))continue;
            String[] fields=candidate.trim().split("\\s+",9);
            if(fields.length>=8&&"typ".equalsIgnoreCase(fields[6])&&"relay".equalsIgnoreCase(fields[7]))
                observed.add(candidate.trim());
        }
        if(!observed.isEmpty())report(outgoing?"local-relay":"remote-relay",observed.size());
    }

    /** 采集完成时才能确认本端候选为零，远端候选数量不能用本端的完成事件推断。 */
    void gatherDone(){report("local-relay",local.size());report("gather-done",1);}

    /** 相同 ICE 错误码每次会话最多一次，不发送 URL、IP 或厂商错误文本。 */
    void candidateError(int code){
        if(code>=0&&code<=LIMIT&&errors.size()<12&&errors.add(code))report("candidate-error",code);
    }

    /** 仅统计实际一端为中继的候选对；缺失计数字段不会被当成零报告。 */
    void sample(RTCStatsReport snapshot){
        if(snapshot==null)return;
        Map<String,RTCStats> rows=snapshot.getStatsMap();
        Map<String,Long> totals=new HashMap<>();
        int pairs=0;
        boolean succeeded=false;
        for(RTCStats row:rows.values()){
            if(!"candidate-pair".equals(row.getType()))continue;
            Map<String,Object> pair=row.getMembers();
            if(!isRelay(rows.get(pair.get("localCandidateId")))&&!isRelay(rows.get(pair.get("remoteCandidateId"))))continue;
            pairs++;
            succeeded|="succeeded".equals(pair.get("state"));
            add(totals,"check-sent",pair.get("requestsSent"));
            add(totals,"check-received",pair.get("requestsReceived"));
            add(totals,"response-sent",pair.get("responsesSent"));
            add(totals,"response-received",pair.get("responsesReceived"));
        }
        report("pair-stats",pairs>0?1:0);
        if(succeeded)report("pair-succeeded",1);
        for(Map.Entry<String,Long> counter:totals.entrySet())report(counter.getKey(),counter.getValue());
    }

    /** 原生统计的 candidateType 明确为 relay 时才能用于中继归因。 */
    private static boolean isRelay(RTCStats candidate){
        return candidate!=null&&"relay".equals(candidate.getMembers().get("candidateType"));
    }

    /** 对实际提供的非负数求和，保留明确提供的零。 */
    private static void add(Map<String,Long> totals,String stage,Object value){
        if(!(value instanceof Number))return;
        double number=((Number)value).doubleValue();
        if(!Double.isFinite(number)||number<0)return;
        long bounded=(long)Math.min(LIMIT,number);
        totals.put(stage,Math.min(LIMIT,totals.getOrDefault(stage,0L)+bounded));
    }
}
