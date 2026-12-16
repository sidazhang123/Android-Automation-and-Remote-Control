package dev.lowlatency.remote.automation;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/** 设备本地的单条自动化计划。日历时间按手机时区解释，开机和跟随延时按经过时间计算。 */
final class AutomationPlan {
    static final String BOOT = "boot", DAILY = "daily", AFTER = "after";
    final String id, moduleId, trigger, predecessor;
    final boolean enabled, includeFailure, firstBootOnly;
    // 开机为区间起止分钟，每日为从午夜算起的分钟，跟随为前序结束后的分钟。
    final int minutes, endMinutes;

    /** 没有指定每日首次限制的计划沿用每次开机触发的默认行为。 */
    AutomationPlan(String id, String moduleId, boolean enabled, String trigger, int minutes,
                   int endMinutes, String predecessor, boolean includeFailure) {
        this(id, moduleId, enabled, trigger, minutes, endMinutes, predecessor, includeFailure, false);
    }

    /** 构造并校验计划。无关字段统一清空，防止更换触发方式后残留旧参数。 */
    AutomationPlan(String id, String moduleId, boolean enabled, String trigger, int minutes,
                   int endMinutes, String predecessor, boolean includeFailure, boolean firstBootOnly) {
        if (id.isEmpty() || moduleId.isEmpty()) throw new IllegalArgumentException("缺少计划或流程标识");
        switch (trigger) {
            case BOOT:
                if (minutes < 0 || minutes > endMinutes || endMinutes > 30)
                    throw new IllegalArgumentException("开机时间须满足 0 ≤ 起点 ≤ 终点 ≤ 30 分钟");
                break;
            case DAILY:
                if (minutes < 0 || minutes >= 1440) throw new IllegalArgumentException("请选择有效的每日时间");
                break;
            case AFTER:
                if (minutes < 0) throw new IllegalArgumentException("间隔分钟不能为负数");
                if (predecessor.isEmpty() || predecessor.equals(moduleId))
                    throw new IllegalArgumentException("请选择另一个流程作为前序");
                break;
            default:
                throw new IllegalArgumentException("未知的触发方式");
        }
        this.id = id;
        this.moduleId = moduleId;
        this.enabled = enabled;
        this.trigger = trigger;
        this.minutes = minutes;
        this.endMinutes = BOOT.equals(trigger) ? endMinutes : minutes;
        this.predecessor = AFTER.equals(trigger) ? predecessor : "";
        this.includeFailure = AFTER.equals(trigger) && includeFailure;
        this.firstBootOnly = BOOT.equals(trigger) && firstBootOnly;
    }

    /** 只更改启停状态，保留计划标识和全部有效参数。 */
    AutomationPlan toggle() {
        return new AutomationPlan(id, moduleId, !enabled, trigger, minutes, endMinutes, predecessor, includeFailure, firstBootOnly);
    }

    /** 更新单条边前，沿现有跟随链查找返回前序的路径；停用的边也不能形成潜在环。 */
    void checkCycle(Collection<AutomationPlan> existing) {
        if (!AFTER.equals(trigger)) return;
        Map<String, List<String>> outgoing = new HashMap<>();
        for (AutomationPlan other : existing) {
            if (!id.equals(other.id) && AFTER.equals(other.trigger))
                outgoing.computeIfAbsent(other.predecessor, key -> new ArrayList<>()).add(other.moduleId);
        }
        ArrayDeque<String> todo = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        todo.add(moduleId);
        while (!todo.isEmpty()) {
            String next = todo.remove();
            if (next.equals(predecessor)) throw new IllegalArgumentException("这条计划会让流程循环触发，请更换前序");
            if (seen.add(next) && outgoing.containsKey(next)) todo.addAll(outgoing.get(next));
        }
    }

    /** 为开机计划抽取整数秒偏移，包含两个端点，固定时间不消耗随机数。 */
    int sampleSeconds() {
        return minutes == endMinutes ? minutes * 60
            : ThreadLocalRandom.current().nextInt(minutes * 60, endMinutes * 60 + 1);
    }

    /** 解析指定本地日期的每日计划时间，跨夏令时按系统时区规则取一次。 */
    long dailyAt(LocalDate date, ZoneId zone) {
        return date.atTime(minutes / 60, minutes % 60).atZone(zone).toInstant().toEpochMilli();
    }

    /** 以 24 小时制显示日历分钟，不受手机的 12 小时制偏好影响。 */
    static String hhmm(int minutes) {
        return String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
    }

    /** 将有效计划转换为面向用户的文字，跟随计划的前序名称由注册表提供。 */
    String describe(String previousName) {
        if (BOOT.equals(trigger)) return "开机自启后 " + minutes +
            (minutes == endMinutes ? "" : "～" + endMinutes) + " 分钟" + (minutes == endMinutes ? "" : "内随机") +
            (firstBootOnly ? " · 仅每天首次开机" : "");
        if (DAILY.equals(trigger)) return "每天 " + hhmm(minutes);
        return "「" + previousName + "」" + (includeFailure ? "成功或失败后" : "成功后") +
            (minutes == 0 ? "立即运行" : " " + minutes + " 分钟运行");
    }
}
