package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.control.ServicePreferences;

import android.content.Context;
import android.os.SystemClock;
import dev.lowlatency.remote.automation.AutomationScheduler.Job;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.TimeZone;
import static dev.lowlatency.remote.automation.AutomationScheduler.*;

/** 对生产调度器和 JSON 持久层做可重复的主机回归，模拟广播、时钟跳变、进程重建和多来源冲突。 */
public final class AutomationSchedulerTest {
    private static Context app;
    private static long wall;
    private static int checks;

    /** 失败时给出对应场景，统计通过的断言数。 */
    private static void expect(boolean ok, String scenario) {
        checks++;
        if (!ok) throw new AssertionError(scenario);
    }

    /** 仅测试中替换日历时钟和进程缓存，不增加生产调试开关。 */
    private static void replace(String name, Object value) throws ReflectiveOperationException {
        Field field = AutomationScheduler.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    /** 独立推进墙钟和经过时间，覆盖手调时间和休眠跨日。 */
    private static void advance(long wallDelta, long elapsedDelta) throws Exception {
        wall += wallDelta;
        SystemClock.elapsed += elapsedDelta;
        replace("calendar", Clock.fixed(Instant.ofEpochMilli(wall), ZoneOffset.UTC));
    }

    /** 模拟进程回收，持久偏好和设备时间保持不变。 */
    private static void restart() throws Exception {
        replace("cache", null);
        recover(app);
    }

    /** 创建单独的已启用设备状态，默认本机时间为 23:55。 */
    private static void reset() throws Exception {
        app = new Context();
        ServicePreferences.count = 6;
        AutomationSync.events.clear();
        AutomationSync.images.clear();
        SystemClock.elapsed = 15_000;
        wall = Instant.parse("2026-12-14T23:55:00Z").toEpochMilli();
        advance(0, 0);
        restart();
        expect(!enabled(app), "新安装默认关闭");
        setEnabled(app, true);
    }

    /** 构造开机区间。 */
    private static AutomationPlan atBoot(String id, int start, int end) {
        return new AutomationPlan(id, "a", true, "boot", start, end, "", false);
    }

    /** 模拟系统重启、进程重建和顺序到达的开机广播，不改变日历时间。 */
    private static void reboot() throws Exception {
        ServicePreferences.count++;
        SystemClock.elapsed = 1000;
        restart();
        boot(app);
        boot(app);
    }

    /** 构造跟随边。 */
    private static AutomationPlan after(String id, String before, String module, int wait, boolean failure) {
        return new AutomationPlan(id, module, true, "after", wait, 0, before, failure);
    }

    /** 输入必须被拒绝。 */
    private static void rejects(Runnable action) {
        boolean failed = false;
        try { action.run(); } catch (IllegalArgumentException e) { failed = true; }
        expect(failed, "应拒绝非法计划");
    }

    /** 验证整分范围、秒级目标、重复广播、修改与后续保活。 */
    private static void bootPlans() throws Exception {
        reset();
        rejects(() -> atBoot("x", -1, 0));
        rejects(() -> atBoot("x", 2, 1));
        rejects(() -> atBoot("x", 0, 31));
        put(app, atBoot("random", 1, 3));
        put(app, atBoot("fixed", 30, 30));
        boot(app);
        long start = SystemClock.elapsed;
        long first = nextBoot(app);
        expect(first >= start + 60_000 && first <= start + 180_000 && (first - start) % 1000 == 0, "含端点随机到秒");
        restart();
        boot(app);
        put(app, atBoot("random", 5, 5));
        expect(nextBoot(app) == first && snapshot(app).queue.size() == 2, "重复广播和编辑不改变已选目标");
        advance(600_000, first - start - 1);
        expect(!hasReady(app), "修改墙钟不能提前执行");
        enqueuePhone(app, "b");
        advance(1, 1);
        check(app);
        expect(nextBoot(app) == start + WINDOW, "保留后一个尚未到点的精确任务");
        Job job = claim(app);
        expect("boot".equals(job.source), "同一时刻优先领取开机任务");
        expect(claim(app) == null && !hasReady(app), "执行期间不重复领取");
        recover(app);
        expect(snapshot(app).running == job, "同一进程重复恢复不会中断");
        finish(app, job.runId, "success", "完成");
        expect("phone".equals(claim(app).source), "释放执行位后处理普通任务");
        restart();
        expect(snapshot(app).running == null && "interrupted".equals(snapshot(app).history.get(0).state), "进程中断不重放");
        put(app, atBoot("fixed", 30, 30).toggle());
        expect(nextBoot(app) == 0, "禁用立即撤销目标");
        stop(app);
        restart();
        boot(app);
        expect(snapshot(app).queue.isEmpty() && enabled(app), "远控停止保留自动化配置且同次开机不重抽");
        ServicePreferences.count++;
        SystemClock.elapsed = 1000;
        restart();
        boot(app);
        expect(nextBoot(app) == 301_000, "新开机使用已修改的固定时间");
        delete(app, "random");
        expect(nextBoot(app) == 0, "删除只撤销选中计划");
    }

    /** 同一模块的多条开机计划各自判断。重复开机不得抽取延时、唤醒或产生跟随任务。 */
    private static void firstBootPlans() throws Exception {
        reset();
        AutomationPlan one = new AutomationPlan("one", "a", true, "boot", 0, 0, "", false, true);
        AutomationPlan two = new AutomationPlan("two", "a", true, "boot", 6, 20, "", false, true);
        put(app, one);
        put(app, two);
        put(app, atBoot("always", 2, 2));
        put(app, after("follow", "a", "b", 0, false));
        restart();
        boot(app);
        expect(snapshot(app).queue.size() == 3, "首次开机每条启用的计划均入队");
        Job first = claim(app);
        expect("one".equals(first.planId), "零延时的首次开机计划可领取");
        finish(app, first.runId, "failed", "未完成");
        reboot();
        AutomationView view = snapshot(app);
        expect(view.queue.size() == 1 && "always".equals(view.queue.get(0).planId),
            "同日重启只运行普通计划，失败和仍在等待的首次计划都不重试");
        expect(view.sampled(two, wall, SystemClock.elapsed).isEmpty(), "跳过的计划没有抽样");
        expect(view.plans.get(0).firstBootOnly && view.plans.get(0).describe("").contains("首次开机"),
            "重启保留勾选状态与计划说明");
        put(app, one.toggle());
        put(app, snapshot(app).plans.get(0).toggle());
        delete(app, "always");
        int events = AutomationSync.events.size();
        reboot();
        expect(nextBoot(app) == 0 && snapshot(app).queue.isEmpty() && AutomationSync.events.size() == events,
            "再次重启不创建闹钟、上报或跟随任务，重新启用也不重置日期");
        enqueuePhone(app, "a");
        enqueueWeb(app, "manual", "a", wall, wall + WINDOW);
        for (String source : new String[]{"phone", "web"}) {
            Job manual = claim(app);
            expect(source.equals(manual.source), "不影响手动触发 " + source);
            finish(app, manual.runId, "success", "完成");
        }
        put(app, new AutomationPlan("daily", "a", true, "daily", 23 * 60 + 56, 0, "", false, true));
        advance(60_000, 60_000);
        Job daily = claim(app);
        expect("daily".equals(daily.source) && !snapshot(app).plans.get(3).firstBootOnly,
            "切换每日触发清除开机限制，同日定时仍可运行");
        finish(app, daily.runId, "success", "完成");
        Job linked = claim(app);
        expect("follow".equals(linked.planId), "正常定时结果仍然触发跟随");
        finish(app, linked.runId, "success", "完成");
        advance(4 * 60_000, 4 * 60_000);
        boot(app);
        expect(nextBoot(app) == 0, "跨日收到同次开机广播不补跑");
        reboot();
        expect(snapshot(app).queue.size() == 2, "次日零点首次开机恢复两条计划");
        Job success = claim(app);
        finish(app, success.runId, "success", "完成");
        reboot();
        expect(snapshot(app).queue.isEmpty(), "当天成功后重启不再排队");
        put(app, atBoot("one", 0, 0));
        reboot();
        expect(snapshot(app).queue.size() == 1 && "one".equals(claim(app).planId), "取消勾选后下次开机恢复");
    }

    /** 验证本地午夜边界与旧版升级。迁移时从单调时钟恢复本次开机日期。 */
    private static void firstBootUpgrade() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            reset();
            advance(-8 * 3600_000L, 0); // 上海 23:55，UTC 15:55。
            put(app, atBoot("old", 10, 10));
            boot(app);
            org.json.JSONObject old = new org.json.JSONObject(app.journal.data);
            old.remove("bootDay");
            old.getJSONArray("plans").getJSONObject(0).remove("firstBootOnly");
            app.journal.data = old.toString();
            advance(60_000, 60_000);
            restart();
            expect(!snapshot(app).plans.get(0).firstBootOnly && snapshot(app).queue.size() == 1,
                "旧计划默认不勾选，原任务仍在等待");
            put(app, new AutomationPlan("old", "a", true, "boot", 10, 10, "", false, true));
            reboot();
            expect(nextBoot(app) == 0, "旧版已开机时升级并勾选，当日再次重启不执行");
            advance(4 * 60_000, 4 * 60_000);
            reboot();
            expect(nextBoot(app) == SystemClock.elapsed + 600_000, "按手机本地午夜恢复，不受原定跨日目标影响");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    /** 验证每日时刻、跨午夜补跑、墙钟回拨、超时跳过。 */
    private static void dailyPlans() throws Exception {
        reset();
        put(app, new AutomationPlan("daily", "a", true, "daily", 23 * 60 + 58, 0, "", false));
        expect(nextCheck(app) == SystemClock.elapsed + 180_000, "在线时预约下一日历目标");
        advance(9 * 60_000, 9 * 60_000);
        check(app);
        restart();
        check(app);
        expect(snapshot(app).queue.size() == 1 && hasReady(app), "跨午夜补跑且持久去重");
        Job current = claim(app);
        finish(app, current.runId, "success", "完成");
        advance(-360_000, 1);
        check(app);
        expect(!hasReady(app), "日期回拨不重复");
        advance(25 * 3600_000L, 25 * 3600_000L);
        check(app);
        expect(!hasReady(app) && "skipped".equals(snapshot(app).history.get(0).state), "超过半小时只记录跳过");
        advance(23 * 3600_000L, 23 * 3600_000L);
        check(app);
        expect(hasReady(app), "下一天照常触发");
    }

    /** 验证跟随图、延时、排队优先级和各类非联动结果。 */
    private static void followers() throws Exception {
        reset();
        put(app, atBoot("init", 0, 0));
        put(app, after("ab", "a", "b", 2, true));
        put(app, after("ac", "a", "c", 0, false));
        put(app, after("bc", "b", "c", 0, false));
        rejects(() -> after("aa", "a", "a", 0, true));
        rejects(() -> put(app, after("ca", "c", "a", 0, true)));
        boot(app);
        Job init = claim(app);
        finish(app, init.runId, "failed", "失败");
        finish(app, init.runId, "success", "重复回调");
        expect(snapshot(app).queue.size() == 1 && !hasReady(app), "仅失败也执行的分支产生一个预约");
        expect(nextCheck(app) == SystemClock.elapsed + 120_000, "在线跟随延时");
        restart();
        advance(120_000, 120_000);
        Job next = claim(app);
        expect("b".equals(next.moduleId), "跟随预约可跨进程");
        finish(app, next.runId, "success", "完成");
        Job last = claim(app);
        expect("c".equals(last.moduleId), "跟随后立即触发后继");
        stop(app);
        enqueuePhone(app, "a");
        expect(snapshot(app).running == last && !hasReady(app), "资源回收前保留运行占位");
        expect("cancelled".equals(finish(app,last.runId,"success","已返回")), "运行器归还后才提交停止终态");
        finish(app, claim(app).runId, "success", "手动");
        expect(snapshot(app).queue.isEmpty(), "手动成功不联动");
        ServicePreferences.count++;
        restart();
        boot(app);
        finish(app, claim(app).runId, "cancelled", "停止");
        expect(snapshot(app).queue.isEmpty(), "主动停止不联动");
        ServicePreferences.count++;
        restart();
        boot(app);
        finish(app, claim(app).runId, "success", "完成");
        expect(snapshot(app).queue.size() == 2, "成功触发两条独立计划");
        ServicePreferences.count++;
        restart();
        expect(snapshot(app).queue.isEmpty(), "重启清空所有跟随");
    }

    /** 停用或删除计划与快速重启总开关不能跳过运行资源的退出屏障。 */
    private static void stopping() throws Exception {
        for (int operation=0;operation<3;operation++) {
            reset();
            AutomationPlan plan=atBoot("first",0,0);
            put(app,plan);
            put(app,after("follow","a","b",0,true));
            boot(app);
            Job running=claim(app);
            String id;
            if(operation==0){
                id=setEnabled(app,false);
                setEnabled(app,true);
            }else if(operation==1)id=put(app,plan.toggle());
            else id=delete(app,plan.id);
            expect(running.runId.equals(id),"返回当前运行实例");
            expect(!completeSuccess(app,id,"停止后的确认",new byte[]{1}),"已生效停止拒绝提前成功");
            expect(AutomationSync.images.isEmpty(),"已停止实例不得上报成功图");
            expect(snapshot(app).running==running&&!AutomationSync.events.contains(id+":cancelled"),"收尾期间不得提前上报终态");
            enqueuePhone(app,"a");
            expect(claim(app)==null,"上个实例未退出不得开始新任务");
            expect("cancelled".equals(finish(app,id,"success","迟到的完成")),"停止优先于迟到结果");
            expect(snapshot(app).queue.size()==1&&AutomationSync.events.contains(id+":cancelled"),"没有触发后继");
            Job second=claim(app);
            expect("success".equals(finish(app,second.runId,"success","正常结束")),"下个实例不继承停止请求");
        }
    }

    /** 提前成功只提交一次图文和跟随预约，重建后不会被改为中断或重放。 */
    private static void earlySuccess() throws Exception {
        reset();
        put(app,atBoot("first",0,0));
        put(app,after("follow","a","b",0,false));
        boot(app);
        Job running=claim(app);
        byte[] jpeg={1,2,3,4};
        expect(!completeSuccess(app,"stale","过期",jpeg),"不接收其他实例的完成请求");
        expect(completeSuccess(app,running.runId,"任务完成",jpeg),"接受提前确认");
        expect(snapshot(app).running==null&&snapshot(app).queue.size()==1,"确认同时登记后继");
        expect(AutomationSync.images.size()==1&&AutomationSync.images.get(0)==jpeg,"成功报告保留同一份 JPEG");
        expect(!completeSuccess(app,running.runId,"重复",jpeg)&&finish(app,running.runId,"failed","退出失败")==null,
            "后续事件不得重复完成或改写结果");
        restart();
        expect(snapshot(app).running==null&&snapshot(app).queue.size()==1,"重建后不重复跟随");
        expect("success".equals(snapshot(app).history.get(1).state)&&"任务完成".equals(snapshot(app).history.get(1).text),
            "已保存的成功不变成进程中断");
        expect(AutomationSync.images.size()==1&&java.util.Collections.frequency(AutomationSync.events,running.runId+":success")==1,
            "上报端恰好一条成功图文");
        Job next=claim(app);
        expect("b".equals(next.moduleId)&&!completeSuccess(app,running.runId,"迟到",jpeg)&&snapshot(app).running==next,
            "旧实例不得更改后继");
        finish(app,next.runId,"success","完成");
        enqueuePhone(app,"a");
        expect(completeSuccess(app,claim(app).runId,"手动完成",jpeg)&&snapshot(app).queue.isEmpty(),"手动确认不触发跟随");
    }

    /** 验证 Web 提交时刻、重发去重、取消、排队超时及远控关闭。 */
    private static void webRequests() throws Exception {
        reset();
        long submitted = wall - WINDOW + 500;
        enqueueWeb(app, "web1", "a", submitted, submitted + WINDOW);
        enqueueWeb(app, "web1", "a", submitted, submitted + WINDOW);
        expect(snapshot(app).queue.size() == 1, "同一网页命令只入队一次");
        advance(501, 501);
        expect(claim(app) == null && AutomationSync.events.contains("web1:skipped"), "网页宽限从提交时开始");
        enqueueWeb(app, "web2", "a", wall, wall + WINDOW);
        expect(cancelQueued(app, "web2") && !cancelQueued(app, "web2"), "按实例幂等取消");
        restart();
        enqueueWeb(app, "web2", "a", wall, wall + WINDOW);
        expect(!hasReady(app), "已取消命令不会重放");
        enqueueWeb(app, "web3", "a", wall, wall + WINDOW);
        finish(app, claim(app).runId, "success", "完成");
        restart();
        enqueueWeb(app, "web3", "a", wall, wall + WINDOW);
        expect(!hasReady(app) && AutomationSync.events.contains("web3:success"), "已结束实例不会重放");
        enqueuePhone(app, "b");
        advance(WINDOW + 1, WINDOW + 1);
        expect(claim(app) == null, "本机排队过期");
        app.service.enabled = false;
        enqueueWeb(app, "web4", "a", wall, wall + WINDOW);
        expect(!hasReady(app) && AutomationSync.events.contains("web4:skipped"), "关闭远控禁止新任务");
        app.service.enabled = true;
        enqueuePhone(app, "a");
        setEnabled(app, false);
        expect(snapshot(app).queue.isEmpty(), "总开关关闭清空队列");
    }

    /** 验证队列容量包含延期任务与所有来源，拒绝时产生可见终态。 */
    private static void capacity() throws Exception {
        reset();
        put(app, atBoot("later", 30, 30));
        boot(app);
        for (int i = 1; i < QUEUE_LIMIT; i++) enqueuePhone(app, "a");
        enqueueWeb(app, "overflow", "b", wall, wall + WINDOW);
        restart();
        expect(snapshot(app).queue.size() == 99 && AutomationSync.events.contains("overflow:skipped"), "统一限制等待队列");
        expect(snapshot(app).recent().contains("队列已满") && snapshot(app).history.size() == 32, "最近记录有界且写明拒绝原因");
    }

    /** 开机时关闭自动化不得在本次开机后置启用，存档异常时原有远控仍能停止。 */
    private static void lifecycle() throws Exception {
        reset();
        put(app, atBoot("off", 1, 1));
        setEnabled(app, false);
        boot(app);
        restart();
        setEnabled(app, true);
        boot(app);
        expect(nextBoot(app) == 0, "后置开启不会补开机任务");
        app.journal.data = "{";
        restart();
        boot(app);
        stop(app);
        expect(snapshot(app).unreadable && !enabled(app) && app.journal.data.equals("{"), "损坏数据保留，自动化独立停用");
    }

    /** 测试进程固定时区，使跨日场景与运行主机无关。 */
    public static void main(String[] args) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        bootPlans();
        firstBootPlans();
        firstBootUpgrade();
        dailyPlans();
        followers();
        stopping();
        earlySuccess();
        webRequests();
        capacity();
        lifecycle();
        System.out.println(checks + " automation scheduler assertions passed");
    }
}
