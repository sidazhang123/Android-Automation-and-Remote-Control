package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.common.DeviceKey;
import dev.lowlatency.remote.common.Enrollment;
import dev.lowlatency.remote.common.Http;
import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.control.AgentService;
import dev.lowlatency.remote.engine.AutomationModule;

import android.content.Context;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** 自动化独立 HTTPS 协议。信令仅作通知，慢图片不会阻塞紧急启动和停止指令。 */
public final class AutomationSync {
    private static final String PUBLISHED="automationPublished", RETRY="automationSyncRetry";
    private static final Object APPLY=new Object();
    private static final AtomicBoolean scheduled=new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor reports=new ScheduledThreadPoolExecutor(1,r->new Thread(r,"automation-reports"));
    static {
        reports.setKeepAliveTime(2,TimeUnit.SECONDS);
        reports.allowCoreThreadTimeOut(true);
    }
    /** 状态事件与普通日志共用待发箱，写入失败不影响本机调度。 */
    static void event(Context c,String run,String module,String source,String state,String text,int progress) {
        event(c,run,module,source,state,text,progress,null);
    }
    /** 只接受模块显式提交的 JPEG；限制文字长度，避免单条事件阻塞后续补报。 */
    static void event(Context c,String run,String module,String source,String state,String text,int progress,byte[] image) {
        try {
            String safe=text==null?"":text;
            if(safe.length()>500)safe=safe.substring(0,Character.isHighSurrogate(safe.charAt(499))?499:500);
            AutomationOutbox.get(c).put(Json.of("at",System.currentTimeMillis(),"runId",run,"moduleId",module,
                "source",source,"state",state,"text",safe,"progress",Math.max(-1,Math.min(100,progress))),image);
            request(c);
        } catch(RuntimeException error) { android.util.Log.w("Automation","报告暂存失败"); }
    }
    /** 合并连续日志，计时器在无工作后退出，不借用远控串行线程。 */
    public static void request(Context c) {
        Context app=c.getApplicationContext();
        if(!scheduled.compareAndSet(false,true))return;
        reports.schedule(()->{
            scheduled.set(false);
            if(!AgentService.allowed(app))return;
            if(exchange(app,false,false) && pending(app))request(app);
        },650,TimeUnit.MILLISECONDS);
    }
    /** 活跃期间网络恢复及普通待机轮次顺带补发，无积压不访问网络。 */
    public static boolean pending(Context c) {
        try {
            boolean enabled=AgentService.allowed(c)&&AutomationScheduler.enabled(c);
            boolean published=Store.prefs(c).getBoolean(PUBLISHED,false);
            return enabled!=published||Store.prefs(c).getBoolean(RETRY,false)
                ||((enabled||published)&&AutomationOutbox.get(c).pending());
        } catch(RuntimeException failure) { return false; }
    }
    /** 在待机广播的短唤醒锁内补发一批。停止远控后只提交状态，不会领取任务。 */
    public static void flushOnce(Context c) {
        if(pending(c))exchange(c,false,true);
    }
    /** 设备已上线或收到任务提示时立即拉取，返回前确保任务已落入手机队列。 */
    static void pull(Context c) {
        if(exchange(c,true,false)&&pending(c)) request(c);
    }
    /** 发送一批事件及目录，取回待执行命令。停用状态仅在已发布过自动化时同步。 */
    private static boolean exchange(Context c,boolean urgent,boolean standby) {
        try {
            boolean enabled=AgentService.allowed(c)&&AutomationScheduler.enabled(c);
            if(!Store.prefs(c).contains("sealed")||(!standby&&!AgentService.allowed(c))||
                (!enabled&&!Store.prefs(c).getBoolean(PUBLISHED,false)&&!Store.prefs(c).getBoolean(RETRY,false)))return false;
            JSONArray modules=new JSONArray();
            for(AutomationModule m:AutomationRegistry.all())modules.put(Json.of("id",m.id(),"name",m.name(),"description",m.description()));
            AutomationOutbox box=AutomationOutbox.get(c);
            JSONObject body=box.batch(urgent).put("enabled",enabled).put("modules",modules);
            JSONObject reply=Http.post(Enrollment.origin(c),"/api/device/automation/sync",DeviceKey.token(c),body,standby?2500:urgent?3500:6000,true);
            JSONArray commands=reply.getJSONArray("commands");
            box.acknowledge(body);
            if(enabled&&AgentService.allowed(c)&&AutomationScheduler.enabled(c))apply(c,box,commands);
            Store.prefs(c).edit().putBoolean(PUBLISHED,enabled||box.pending()).remove(RETRY).apply();
            if(AgentService.allowed(c)&&enabled!=AutomationScheduler.enabled(c))request(c);
            return true;
        } catch(Exception e) {
            Store.prefs(c).edit().putBoolean(RETRY,true).apply();
            android.util.Log.i("Automation","任务同步未完成，将在下次联网时重试");
            return false;
        }
    }
    /** 两次响应可能交叉到达。先入队再处理停止，所有停止请求绑定具体实例。 */
    private static void apply(Context c,AutomationOutbox box,JSONArray list)throws Exception {
        if(list==null||list.length()==0)return;
        synchronized(APPLY) {
            for(int pass=0;pass<2;pass++)for(int i=0;i<list.length();i++){
                JSONObject cmd=list.getJSONObject(i);
                boolean start="start".equals(cmd.optString("action"));
                if(start!=(pass==0))continue;
                String run=cmd.getString("runId");
                if(!AgentService.allowed(c)||!AutomationScheduler.enabled(c))return;
                if(cmd.getLong("expiresAt")>System.currentTimeMillis()) {
                    if(start)AutomationScheduler.enqueueWeb(c,run,cmd.getString("moduleId"),cmd.getLong("createdAt"),cmd.getLong("expiresAt"));
                    else if("stop".equals(cmd.optString("action")))AgentService.stopAutomation(c,run);
                }
                box.receipt(cmd.getString("id"));
            }
        }
        AgentService.automationChanged(c);
    }
    private AutomationSync() {}
}
