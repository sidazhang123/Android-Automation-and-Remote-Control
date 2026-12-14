package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.engine.AutomationModule;

import dev.lowlatency.remote.automation.AutomationScheduler.Job;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 本机管理页的只读快照及时间说明。展示时按当前手机时区转换，不更改调度数据。 */
final class AutomationView {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT);
    final List<AutomationPlan> plans;
    final List<Job> queue;
    final List<AutomationJournal.Event> history;
    final Job running;
    final boolean enabled, unreadable;
    private final Map<String, Long> samples, dailyDays;
    private final long start;

    /** 在调度锁内复制集合，避免主线程绘制期间遍历正在变更的队列。 */
    AutomationView(AutomationJournal data) {
        enabled = data.enabled;
        unreadable = data.unreadable;
        plans = new ArrayList<>(data.plans.values());
        queue = new ArrayList<>(data.queue);
        history = new ArrayList<>(data.history);
        running = data.running;
        samples = new HashMap<>(data.bootSeconds);
        dailyDays = new HashMap<>(data.dailyDays);
        start = data.bootStart;
    }

    /** 已删除的模块保留标识，便于识别旧记录和清理旧计划。 */
    static String name(String id) {
        AutomationModule module = AutomationRegistry.find(id);
        return module == null ? id : module.name();
    }

    /** 将内部触发来源转换为简短的本地说明。 */
    static String source(String value) {
        switch (value) {
            case "boot": return "开机";
            case "daily": return "每日";
            case "after": return "跟随";
            case "phone": return "手机";
            case "web": return "网页";
            default: return value;
        }
    }

    /** 将运行状态转换为本地说明，未知的旧状态保留编码。 */
    private static String state(String value) {
        switch (value) {
            case "queued": return "排队";
            case "running": return "执行中";
            case "success": return "成功";
            case "failed": return "失败";
            case "cancelled": return "已停止";
            case "skipped": return "已跳过";
            case "interrupted": return "已中断";
            default: return value;
        }
    }

    /** 以秒显示目标时间，开机随机值可与实际执行记录对比。 */
    static String time(long at) {
        return TIME.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()));
    }

    /** 展示本次开机已固定的偏移。编辑计划后仍以原抽取值显示。 */
    String sampled(AutomationPlan plan, long now, long elapsed) {
        Long seconds = samples.get(plan.id);
        if (seconds == null || start < 0) return "";
        return "本次开机选定 " + (seconds / 60) + " 分 " + (seconds % 60) + " 秒  ·  " +
            time(now + start + seconds * 1000 - elapsed);
    }

    /** 选择队列和未来每日计划中最近一项；未到期跟随按固定目标展示。 */
    String next(long now, long elapsed) {
        long first = Long.MAX_VALUE;
        String module = null;
        queue.sort(java.util.Comparator.comparingInt((Job job) ->
            job.due > elapsed ? 2 : job.precise() ? 0 : 1).thenComparingLong(job -> job.due));
        for (Job job : queue) {
            if (!job.expired(now, elapsed) && job.due < first) {
                first = job.due;
                module = job.moduleId;
                if (first <= elapsed) break;
            }
        }
        for (AutomationPlan plan : plans) {
            if (!plan.enabled || !AutomationPlan.DAILY.equals(plan.trigger)) continue;
            long wall = AutomationScheduler.dailyNext(plan, dailyDays.getOrDefault(plan.id, Long.MIN_VALUE),
                now, ZoneId.systemDefault());
            if (elapsed + wall - now < first) {
                first = elapsed + wall - now;
                module = plan.moduleId;
            }
        }
        if (module == null) return "暂无已定时的任务";
        return "下一项  " + name(module) + "  ·  " + (first <= elapsed ? "等待运行" : time(now + first - elapsed));
    }

    /** 汇总本机最近状态，按新到旧显示。 */
    String recent() {
        if (history.isEmpty()) return "暂无记录";
        StringBuilder rows = new StringBuilder();
        for (AutomationJournal.Event event : history) {
            if (rows.length() > 0) rows.append("\n\n");
            rows.append(time(event.at)).append("  ·  ").append(source(event.job.source))
                .append("  ·  ").append(state(event.state)).append("\n").append(name(event.job.moduleId));
            if (!event.text.isEmpty()) rows.append("  ").append(event.text);
        }
        return rows.toString();
    }
}
