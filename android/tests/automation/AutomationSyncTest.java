package dev.lowlatency.remote;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** 将生产同步器、调度器和调度档案连在一起，替换设备身份、HTTPS 和 SQLite 边界。 */
public final class AutomationSyncTest {
    private static final Context c=new Context();
    private static final List<String> order=new ArrayList<>();
    private static int checks;
    /** 失败时显示被破坏的约定。 */
    static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
        checks++;
    }
    /** 检查停用、首次目录、空箱重试、启动停止顺序、短时补发和离线重试。 */
    public static void main(String[] args)throws Exception {
        AutomationSync.flushOnce(c);
        check(Http.calls==0,"默认关闭不联网");
        AutomationScheduler.setEnabled(c,true);
        Http.fail=true;
        AutomationSync.flushOnce(c);
        check(Http.calls==1&&AutomationSync.pending(c),"空待发箱也需重试目录");
        Http.fail=false;
        AutomationSync.flushOnce(c);
        check(!AutomationSync.pending(c)&&Http.last.getBoolean("enabled"),"发布后清除重试标志");
        check(Http.last.getJSONArray("modules").length()==3&&Http.timeout==2500,"待机提交目录使用短超时");
        Http.fail=true;
        AutomationSync.pull(c);
        check(AutomationSync.pending(c)&&Http.timeout==3500,"紧急指令失败可重试");
        Http.fail=false;
        long now=System.currentTimeMillis();
        JSONObject start=Json.of("action","start","id","s","moduleId","a","runId","r","createdAt",now,"expiresAt",now+60000);
        JSONObject stop=Json.of("action","stop","id","x","runId","r","expiresAt",now+60000);
        Http.orders=new JSONArray().put(stop).put(start);
        AutomationSync.flushOnce(c);
        check(!AutomationScheduler.hasReady(c),"同批停止优先于实际运行");
        check(order.indexOf("stop:r")>=0&&order.indexOf("stop:r")<order.indexOf("ack:x"),"先取消再回执");
        check(AutomationSync.pending(c),"命令回执等待下一轮");
        AutomationSync.flushOnce(c);
        check(!AutomationScheduler.hasReady(c)&&Http.last.getJSONArray("events").length()==2,"重复领取不重放");
        Http.orders=new JSONArray();
        AutomationSync.flushOnce(c);
        check(!AutomationSync.pending(c),"回执已确认");
        AutomationScheduler.enqueuePhone(c,"a");
        check(AutomationScheduler.hasReady(c),"本机任务可以运行");
        c.service.enabled=false;
        AutomationScheduler.stop(c);
        Http.fail=true;
        AutomationSync.flushOnce(c);
        check(AutomationSync.pending(c),"停止失败保留记录");
        Http.fail=false;
        Http.orders=new JSONArray().put(start);
        AutomationSync.flushOnce(c);
        JSONArray sent=Http.last.getJSONArray("events");
        check(!Http.last.getBoolean("enabled")&&sent.length()==2,"停止时补报而不启用");
        check("cancelled".equals(sent.getJSONObject(1).getString("state")),"取消终态存在");
        check(!AutomationSync.pending(c)&&!AutomationScheduler.hasReady(c),"停用后不领取");
        System.out.println(checks+" automation sync checks passed");
    }
    /** 收到具体任务的取消和回执时记录先后。 */
    static void record(String entry){order.add(entry);}
}

/** 以下均为测试替身，仅驻留于本机临时 JVM。 */
final class AgentService {
    static boolean allowed(Context c){return c.service.enabled;}
    static void stopAutomation(Context c,String run){
        AutomationScheduler.cancelQueued(c,run);
        AutomationSyncTest.record("stop:"+run);
    }
    static void automationChanged(Context c){}
}
final class Enrollment { static String origin(Context c){return "https://test.invalid";} }
final class DeviceKey { static String token(Context c){return "fixture";} }
final class Http {
    static int calls,timeout;
    static boolean fail;
    static JSONObject last;
    static JSONArray orders=new JSONArray();
    static JSONObject post(String origin,String path,String token,JSONObject body,int ms,boolean close)throws Exception {
        if(!close||!"/api/device/automation/sync".equals(path))throw new AssertionError("请求路径或复用策略不符");
        calls++;last=body;timeout=ms;
        if(fail)throw new java.io.IOException();
        return Json.of("commands",orders);
    }
}
final class AutomationOutbox {
    static final AutomationOutbox box=new AutomationOutbox();
    static AutomationOutbox get(Context c){return box;}
    JSONArray events=new JSONArray(),acks=new JSONArray();
    void put(JSONObject event,byte[] image){events.put(event);}
    void receipt(String id){AutomationSyncTest.record("ack:"+id);acks.put(id);}
    JSONObject batch(boolean urgent){return Json.of("events",urgent?new JSONArray():events,"acks",acks);}
    void acknowledge(JSONObject body)throws Exception {
        if(body.get("events")==events)events=new JSONArray();
        acks=new JSONArray();
    }
    boolean pending(){return events.length()+acks.length()>0;}
}
