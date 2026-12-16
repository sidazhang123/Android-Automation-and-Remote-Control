package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.control.BootPolicy;
import dev.lowlatency.remote.control.ServicePreferences;

import android.content.Context;
import android.os.SystemClock;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Iterator;
import java.util.UUID;

/** 本机唯一调度入口。所有变更在类锁下持久化，耗时的触控、联网及服务切换交由调用方执行。 */
public final class AutomationScheduler {
    static final long WINDOW = 30 * 60_000L;
    static final int QUEUE_LIMIT = 99;
    private static AutomationJournal cache;
    private static Clock calendar = Clock.systemUTC();

    /** 不可变任务。due 使用 elapsedRealtime，wall 为对应日历时刻，expires 限制网页请求有效期。 */
    static final class Job {
        final String runId, moduleId, source, planId;
        final long due, wall, expires;

        /** 创建任务快照，未关联计划的手动请求使用空 planId。 */
        Job(String runId, String moduleId, String source, String planId, long due, long wall, long expires) {
            this.runId = runId;
            this.moduleId = moduleId;
            this.source = source;
            this.planId = planId;
            this.due = due;
            this.wall = wall;
            this.expires = expires;
        }

        /** 仅开机任务享有优先权，其他任务按到期顺序串行。 */
        boolean precise() { return AutomationPlan.BOOT.equals(source); }

        /** 判断是否已超出起跑宽限，网页任务还要检查协调服务给出的到期时刻。 */
        boolean expired(long now, long elapsed) {
            return elapsed > due + WINDOW || (expires > 0 && now >= expires);
        }
    }

    /** 已到期任务先按优先级、再按时间排序；相同目标保留入队次序。 */
    private static final Comparator<Job> ORDER = Comparator.comparing((Job job) -> !job.precise())
        .thenComparingLong(job -> job.due);

    /** 取当前手机时区中的日期，保证一次计算中的时间和日期来自同一时刻。 */
    private static LocalDate date(long wall, ZoneId zone) {
        return Instant.ofEpochMilli(wall).atZone(zone).toLocalDate();
    }

    /** 只读取服务运行意图，不在调度锁内调用服务的同步方法。 */
    private static boolean active(Context c, AutomationJournal data) {
        return data.enabled && Store.prefs(c).getBoolean("enabled", false);
    }

    /** 读取本进程缓存，区分进程重建和设备重启，已开始的任务始终不重放。 */
    private static AutomationJournal data(Context c) {
        int boot = ServicePreferences.boot(c);
        if (cache == null) {
            try {
                cache = AutomationJournal.read(c);
            } catch (RuntimeException invalid) {
                // 独立暂停自动化，不能让异常计划文件阻断原有的远控启停与待机。
                cache = new AutomationJournal();
                cache.unreadable = true;
                android.util.Log.w("Automation", "无法读取自动化计划，已暂停调度");
            }
            if (cache.running != null) {
                cache.event(calendar.millis(), cache.running, "interrupted", "进程已中断，本次不重试");
                cache.running = null;
            }
        }
        if (boot != BootPolicy.UNKNOWN && cache.boot == boot && cache.bootStart >= 0
                && cache.bootDay == Long.MIN_VALUE) {
            // 旧存档只有开机自启的单调时钟起点，同一次开机升级时补出原日期，避免今天重启再跑。
            long startedAt = calendar.millis() - (SystemClock.elapsedRealtime() - cache.bootStart);
            cache.bootDay = date(startedAt, ZoneId.systemDefault()).toEpochDay();
            cache.dirty = true;
        }
        if (boot != BootPolicy.UNKNOWN && cache.boot != boot) {
            if (cache.boot != BootPolicy.UNKNOWN || cache.enabled || !cache.queue.isEmpty())
                changeBoot(cache, calendar.millis(), SystemClock.elapsedRealtime());
            cache.boot = boot;
        }
        save(c, cache);
        return cache;
    }

    /** 新开机作废旧开机和跟随任务，其他排队项保留原始提交时间，不能因重启延长宽限。 */
    private static void changeBoot(AutomationJournal data, long now, long elapsed) {
        data.bootStart = -1;
        data.bootSeconds.clear();
        java.util.ListIterator<Job> jobs = data.queue.listIterator();
        while (jobs.hasNext()) {
            Job job = jobs.next();
            if (job.precise() || AutomationPlan.AFTER.equals(job.source)) {
                jobs.remove();
                data.event(now, job, "cancelled", "设备已重启，原开机或跟随任务已取消");
            } else {
                jobs.set(new Job(job.runId, job.moduleId, job.source, job.planId,
                    elapsed - Math.max(0, now - job.wall), job.wall, job.expires));
            }
        }
        data.dirty = true;
    }

    /** 持久化后才允许执行器领取任务；失败时废弃内存中的未提交变更。 */
    private static void save(Context c, AutomationJournal data) {
        try {
            data.commit(c);
        } catch (RuntimeException failure) {
            cache = null;
            throw failure;
        }
    }

    /** 查询本机保存的总开关，远控暂停不会重写此偏好。 */
    public static synchronized boolean enabled(Context c) { return data(c).enabled; }

    /** 进程首次启动时恢复持久状态，重复调用不会中断本进程正在运行的任务。 */
    public static synchronized void recover(Context c) { data(c); }

    /** 按开机自启时的手机日期判断是否首次，所有计划共享同一判断，延时跨日和任务结果不改变日期。 */
    public static synchronized void boot(Context c) {
        AutomationJournal data = data(c);
        if (data.boot == BootPolicy.UNKNOWN || data.bootStart >= 0 || data.unreadable) return;
        long now = calendar.millis();
        long today = date(now, ZoneId.systemDefault()).toEpochDay();
        boolean firstBoot = data.bootDay != today;
        data.bootDay = today;
        data.bootStart = SystemClock.elapsedRealtime();
        data.dirty = true;
        if (!active(c, data)) {
            save(c, data);
            return;
        }
        for (AutomationPlan plan : data.plans.values()) {
            if (!plan.enabled || !AutomationPlan.BOOT.equals(plan.trigger)) continue;
            if (plan.firstBootOnly && !firstBoot) continue;
            long seconds = plan.sampleSeconds();
            data.bootSeconds.put(plan.id, seconds);
            schedule(data, plan, now, data.bootStart, seconds * 1000, "开机自启后 " + seconds + " 秒运行");
        }
        save(c, data);
    }

    /** 为本地触发生成唯一运行标识，延迟从触发时的单调时钟开始。 */
    private static void schedule(AutomationJournal data, AutomationPlan plan, long now, long elapsed,
                                 long delay, String text) {
        Job job = new Job(UUID.randomUUID().toString(), plan.moduleId, plan.trigger, plan.id,
            elapsed + delay, now + delay, 0);
        queue(data, job, now, elapsed, text);
    }

    /** 统一检查起跑宽限，过期任务写明跳过原因且从不交给执行器。 */
    private static void queue(AutomationJournal data, Job job, long now, long elapsed, String text) {
        if (job.expired(now, elapsed)) {
            data.event(now, job, "skipped", "已超过可启动时间");
            return;
        }
        if (data.queue.size() >= QUEUE_LIMIT) {
            prune(data, now, elapsed);
            if (data.queue.size() >= QUEUE_LIMIT) {
                data.event(now, job, "skipped", "等待队列已满（" + QUEUE_LIMIT + " 项）");
                return;
            }
        }
        data.queue.add(job);
        data.event(now, job, "queued", text);
    }

    /** 关闭远控或总开关时清空执行意图，保留配置和去重标记，避免同一次开机再次触发。 */
    public static synchronized void stop(Context c) {
        AutomationJournal data = data(c);
        cancel(data, null, "自动化已停止");
        save(c, data);
    }

    /** 取消指定计划或全部计划的运行和预约。返回需要通知执行器中断的运行标识。 */
    private static String cancel(AutomationJournal data, String planId, String reason) {
        long now = calendar.millis();
        Iterator<Job> jobs = data.queue.iterator();
        while (jobs.hasNext()) {
            Job job = jobs.next();
            if (planId == null || job.planId.equals(planId)) {
                jobs.remove();
                data.event(now, job, "cancelled", reason);
            }
        }
        if (data.running == null || (planId != null && !data.running.planId.equals(planId))) return null;
        // 保留执行位到运行器确认子任务、子进程和镜像均已退出。快速重新启用不得抢跑。
        data.stoppingReason = reason;
        return data.running.runId;
    }

    /** 按本地日历发现最近一次到期的每日任务。跨午夜仍能补跑，回拨同一天不会重复。 */
    public static synchronized void check(Context c) {
        AutomationJournal data = data(c);
        if (!active(c, data)) return;
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        prune(data, now, elapsed);
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = date(now, zone);
        for (AutomationPlan plan : data.plans.values()) {
            if (!plan.enabled || !AutomationPlan.DAILY.equals(plan.trigger)) continue;
            LocalDate latest = plan.dailyAt(today, zone) <= now ? today : today.minusDays(1);
            if (data.dailyDays.getOrDefault(plan.id, Long.MIN_VALUE) >= latest.toEpochDay()) continue;
            data.dailyDays.put(plan.id, latest.toEpochDay());
            schedule(data, plan, now, elapsed, plan.dailyAt(latest, zone) - now, "每日计划已到时间");
        }
        save(c, data);
    }

    /** 清理超过宽限的等待项和过期的网页去重记录，不影响已经开始的任务。 */
    private static void prune(AutomationJournal data, long now, long elapsed) {
        Iterator<Job> jobs = data.queue.iterator();
        while (jobs.hasNext()) {
            Job job = jobs.next();
            if (job.expired(now, elapsed)) {
                jobs.remove();
                data.event(now, job, "skipped", "排队超过可启动时间");
            }
        }
        if (data.webExpiry.values().removeIf(expiry -> expiry < now - WINDOW)) data.dirty = true;
    }

    /** 返回最近未来开机目标；若只剩已到期的开机任务则返回其目标。无任务返回零。 */
    public static synchronized long nextBoot(Context c) {
        AutomationJournal data = data(c);
        if (!active(c, data)) return 0;
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        long next = Long.MAX_VALUE, due = Long.MAX_VALUE;
        for (Job job : data.queue) {
            if (!job.precise() || job.expired(now, elapsed)) continue;
            if (job.due > elapsed) next = Math.min(next, job.due);
            else due = Math.min(due, job.due);
        }
        if (next != Long.MAX_VALUE) return next;
        return due == Long.MAX_VALUE ? 0 : Math.max(1, due);
    }

    /** 找到每日计划尚未处理的下一次未来目标。仅用于界面提示与服务在线期间的进程内定时。 */
    static long dailyNext(AutomationPlan plan, long lastDay, long now, ZoneId zone) {
        LocalDate day = date(now, zone);
        if (day.toEpochDay() <= lastDay) day = LocalDate.ofEpochDay(lastDay + 1);
        if (plan.dailyAt(day, zone) <= now) day = day.plusDays(1);
        return plan.dailyAt(day, zone);
    }

    /** 返回在线时下次普通检查的单调时钟目标，包括跟随延时及等待项到期，不创建系统唤醒。 */
    static synchronized long nextCheck(Context c) {
        AutomationJournal data = data(c);
        if (!active(c, data)) return 0;
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime(), next = Long.MAX_VALUE;
        ZoneId zone = ZoneId.systemDefault();
        for (AutomationPlan plan : data.plans.values()) {
            if (!plan.enabled || !AutomationPlan.DAILY.equals(plan.trigger)) continue;
            long wall = dailyNext(plan, data.dailyDays.getOrDefault(plan.id, Long.MIN_VALUE), now, zone);
            next = Math.min(next, elapsed + wall - now);
        }
        for (Job job : data.queue) {
            if (!job.precise() && job.due > elapsed) next = Math.min(next, job.due);
            long end = job.due + WINDOW + 1;
            if (job.expires > 0) end = Math.min(end, elapsed + job.expires - now);
            if (end > elapsed) next = Math.min(next, end);
        }
        return next == Long.MAX_VALUE ? 0 : next;
    }

    /** 从已到期且仍可启动的任务中选出最高优先级项，不抢占正在运行的流程。 */
    private static Job ready(AutomationJournal data) {
        if (data.running != null) return null;
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        Job selected = null;
        for (Job job : data.queue) {
            if (job.due <= elapsed && !job.expired(now, elapsed) &&
                (selected == null || ORDER.compare(job, selected) < 0)) selected = job;
        }
        return selected;
    }

    /** 检查是否有可立即领取的任务，不改变队列。 */
    public static synchronized boolean hasReady(Context c) {
        AutomationJournal data = data(c);
        return active(c, data) && ready(data) != null;
    }

    /** 先持久化运行占位再返回，保证进程崩溃后不会重放已领取任务。 */
    static synchronized Job claim(Context c) {
        check(c);
        AutomationJournal data = data(c);
        if (!active(c, data)) return null;
        Job job = ready(data);
        if (job == null) return null;
        data.queue.remove(job);
        data.running = job;
        data.event(calendar.millis(), job, "running", "开始执行");
        save(c, data);
        return job;
    }

    /** 只接受当前任务的首次终态；仅计划触发的成功或明确失败可生成后继。 */
    static synchronized String finish(Context c, String runId, String state, String text) {
        return finish(c, data(c), runId, state, text, null);
    }

    /** 在同一调度锁内检查停用与删除。已生效的停止仍由运行器在清理后按原规则提交。 */
    static synchronized boolean completeSuccess(Context c, String runId, String text, byte[] jpeg) {
        AutomationJournal data = data(c);
        if (data.stoppingReason != null || !active(c, data)) return false;
        return "success".equals(finish(c, data, runId, "success", text, jpeg));
    }

    /** 调度锁内统一提交终态和跟随预约。图片只属于本次终态，不写入计划档案。 */
    private static String finish(Context c, AutomationJournal data, String runId, String state, String text, byte[] jpeg) {
        Job job = data.running;
        if (job == null || !job.runId.equals(runId)) return null;
        if (data.stoppingReason != null) {
            state = "cancelled";
            text = data.stoppingReason;
            data.stoppingReason = null;
        }
        data.running = null;
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        data.event(now, job, state, text, jpeg);
        if (active(c, data) && !job.planId.isEmpty()) {
            for (AutomationPlan plan : data.plans.values()) {
                if (!plan.enabled || !AutomationPlan.AFTER.equals(plan.trigger) ||
                    !plan.predecessor.equals(job.moduleId)) continue;
                if ("success".equals(state) || (plan.includeFailure && "failed".equals(state)))
                    schedule(data, plan, now, elapsed, plan.minutes * 60_000L,
                        plan.minutes == 0 ? "前序结束，等待运行" : "前序结束，等待 " + plan.minutes + " 分钟");
            }
        }
        save(c, data);
        return state;
    }

    /** 网页提交以协调器的毫秒时刻计算宽限，同一运行标识在完成和进程恢复后仍然幂等。 */
    static synchronized void enqueueWeb(Context c, String runId, String moduleId, long createdAt, long expiresAt) {
        AutomationJournal data = data(c);
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        if (runId == null || runId.isEmpty() || data.webExpiry.containsKey(runId)) return;
        prune(data, now, elapsed);
        long expires = Math.min(expiresAt, createdAt + WINDOW);
        data.webExpiry.put(runId, Math.max(now, expires));
        Job job = new Job(runId, moduleId, "web", "", elapsed - Math.max(0, now - createdAt), createdAt, expires);
        if (!active(c, data)) data.event(now, job, "skipped", "远控或自动化未开启");
        else if (AutomationRegistry.find(moduleId) == null) data.event(now, job, "skipped", "流程未注册");
        else if (expires <= now) data.event(now, job, "skipped", "网页请求已过期");
        else queue(data, job, now, elapsed, "网页手动启动");
        save(c, data);
    }

    /** 取消一个尚未领取的任务，返回 false 时由调用方核对是否正在执行。 */
    public static synchronized boolean cancelQueued(Context c, String runId) {
        AutomationJournal data = data(c);
        Iterator<Job> jobs = data.queue.iterator();
        while (jobs.hasNext()) {
            Job job = jobs.next();
            if (job.runId.equals(runId)) {
                jobs.remove();
                data.event(calendar.millis(), job, "cancelled", "已取消排队");
                save(c, data);
                return true;
            }
        }
        return false;
    }

    /** 手机手动运行与计划解耦，未启用远控或自动化时不创建预约。 */
    static synchronized void enqueuePhone(Context c, String moduleId) {
        AutomationJournal data = data(c);
        if (!active(c, data)) throw new IllegalStateException("请先启用远控和自动化");
        if (AutomationRegistry.find(moduleId) == null) throw new IllegalArgumentException("流程未注册");
        long now = calendar.millis(), elapsed = SystemClock.elapsedRealtime();
        Job job = new Job(UUID.randomUUID().toString(), moduleId, "phone", "", elapsed, now, 0);
        queue(data, job, now, elapsed, "本机手动启动");
        save(c, data);
    }

    /** 新增或重新启用每日计划时，从下一个时间点开始，不追补停用期间的触发。 */
    private static void startDaily(AutomationJournal data, AutomationPlan plan) {
        if (!AutomationPlan.DAILY.equals(plan.trigger)) return;
        long now = calendar.millis();
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = date(now, zone);
        long last = today.toEpochDay() - (plan.dailyAt(today, zone) > now ? 1 : 0);
        data.dailyDays.put(plan.id, Math.max(last, data.dailyDays.getOrDefault(plan.id, Long.MIN_VALUE)));
    }

    /** 修改总开关，撤销预约，返回需要立即中断的当前实例。 */
    static synchronized String setEnabled(Context c, boolean enabled) {
        AutomationJournal data = data(c);
        if (enabled == data.enabled) return null;
        String stopId = null;
        data.enabled = enabled;
        data.dirty = true;
        if (enabled) {
            for (AutomationPlan plan : data.plans.values()) startDaily(data, plan);
        } else stopId = cancel(data, null, "已关闭自动化");
        save(c, data);
        return stopId;
    }

    /** 保存单条计划。已抽取的开机时间在本次开机内不变，停用立即撤销相关任务。 */
    static synchronized String put(Context c, AutomationPlan plan) {
        AutomationJournal data = data(c);
        if (AutomationRegistry.find(plan.moduleId) == null ||
            (AutomationPlan.AFTER.equals(plan.trigger) && AutomationRegistry.find(plan.predecessor) == null))
            throw new IllegalArgumentException("请选择已注册的流程");
        plan.checkCycle(data.plans.values());
        AutomationPlan old = data.plans.get(plan.id);
        if (old != null && !old.moduleId.equals(plan.moduleId)) throw new IllegalArgumentException("流程标识不可更换");
        data.plans.put(plan.id, plan);
        data.dirty = true;
        String cancelId = null;
        if (!plan.enabled) cancelId = cancel(data, plan.id, "已停用计划");
        else startDaily(data, plan);
        save(c, data);
        return cancelId;
    }

    /** 删除计划和相关未执行预约，返回需要中断的运行标识。 */
    static synchronized String delete(Context c, String planId) {
        AutomationJournal data = data(c);
        if (data.plans.remove(planId) == null) return null;
        data.dailyDays.remove(planId);
        data.bootSeconds.remove(planId);
        data.dirty = true;
        String cancelId = cancel(data, planId, "已删除计划");
        save(c, data);
        return cancelId;
    }

    /** 界面使用的脱离内部队列的快照，列表元素均为不可变值。 */
    static synchronized AutomationView snapshot(Context c) { return new AutomationView(data(c)); }

    /** 仅提供进程级静态入口。 */
    private AutomationScheduler() {}
}
