package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.control.BootPolicy;

import android.content.Context;
import android.content.SharedPreferences;
import dev.lowlatency.remote.automation.AutomationScheduler.Job;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 调度器独占的设备加密存储。一次提交同时保存计划、去重标记、待执行队列、运行占位和少量本机记录。 */
final class AutomationJournal {
    private static final String KEY = "state";
    private static final int HISTORY_LIMIT = 32;
    final Map<String, AutomationPlan> plans = new LinkedHashMap<>();
    final Map<String, Long> dailyDays = new LinkedHashMap<>();
    final Map<String, Long> webExpiry = new LinkedHashMap<>();
    final Map<String, Long> bootSeconds = new LinkedHashMap<>();
    final List<Job> queue = new ArrayList<>();
    final List<Event> history = new ArrayList<>();
    private final List<Consumer<Context>> pending = new ArrayList<>();
    boolean enabled, dirty, unreadable;
    int boot = BootPolicy.UNKNOWN;
    long bootStart = -1;
    // 最近一次开机自启的手机本地日期。跨重启保留，与本次开机的单调时钟起点分开。
    long bootDay = Long.MIN_VALUE;
    Job running;
    // 只随当前进程保留。运行占位已持久化，若进程崩溃仍按中断处理，绝不重放。
    String stoppingReason;

    /** 仅留运行元数据和简短状态，不在调度库中保存采集画面、输入或网络凭据。 */
    static final class Event {
        final long at;
        final Job job;
        final String state, text;

        /** 根据状态变更构造本地记录，限制单条文本长度。 */
        Event(long at, Job job, String state, String text) {
            this.at = at;
            this.job = job;
            this.state = state;
            String safe = text == null ? "" : text;
            if (safe.length() > 240) safe = safe.substring(0, Character.isHighSurrogate(safe.charAt(239)) ? 239 : 240);
            this.text = safe;
        }
    }

    /** 按事件发生顺序准备上报，本机界面仅展示最近的若干条。 */
    void event(long at, Job job, String state, String text) {
        event(at, job, state, text, null);
    }

    /** 同一事件的图文在本机持久化之后一起送入待发箱，历史记录不持有图像。 */
    void event(long at, Job job, String state, String text, byte[] jpeg) {
        Event event = new Event(at, job, state, text);
        pending.add(c -> {
            int progress = "success".equals(state) ? 100 : "running".equals(state) ? 0 : -1;
            AutomationSync.event(c, job.runId, job.moduleId, job.source, state, event.text, progress, jpeg);
        });
        history.add(0, event);
        if (history.size() > HISTORY_LIMIT) history.remove(history.size() - 1);
        dirty = true;
    }

    /** 使用独立设备加密区，开机首次解锁前也能读取计划，避免频繁重写远控的偏好文件。 */
    private static SharedPreferences prefs(Context c) {
        return c.createDeviceProtectedStorageContext().getSharedPreferences("automation", Context.MODE_PRIVATE);
    }

    /** 编码任务，保留单调时钟目标及跨开机重算需要的绝对时间。 */
    private static JSONObject encode(Job job) {
        return Json.of("run", job.runId, "module", job.moduleId, "source", job.source, "plan", job.planId,
            "due", job.due, "wall", job.wall, "expires", job.expires);
    }

    /** 读取完整任务，缺字段时拒绝恢复，避免使用错误时间重新操作屏幕。 */
    private static Job decode(JSONObject o) throws JSONException {
        return new Job(o.getString("run"), o.getString("module"), o.getString("source"),
            o.getString("plan"), o.getLong("due"), o.getLong("wall"), o.getLong("expires"));
    }

    /** 将标识到时间的映射读入内存，空对象表示没有记录。 */
    private static void readMap(JSONObject object, Map<String, Long> destination) throws JSONException {
        java.util.Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            destination.put(key, object.getLong(key));
        }
    }

    /** 首次访问装入状态。空白安装默认关闭，异常存档保留原样，禁止自动重建后重复执行。 */
    static AutomationJournal read(Context c) {
        AutomationJournal data = new AutomationJournal();
        String saved = prefs(c).getString(KEY, null);
        if (saved == null) return data;
        try {
            JSONObject root = new JSONObject(saved);
            data.enabled = root.getBoolean("enabled");
            data.boot = root.getInt("boot");
            data.bootStart = root.getLong("start");
            if (root.has("bootDay")) data.bootDay = root.getLong("bootDay");
            readMap(root.getJSONObject("daily"), data.dailyDays);
            readMap(root.getJSONObject("web"), data.webExpiry);
            readMap(root.getJSONObject("samples"), data.bootSeconds);
            JSONArray plans = root.getJSONArray("plans");
            for (int i = 0; i < plans.length(); i++) {
                JSONObject o = plans.getJSONObject(i);
                AutomationPlan plan = new AutomationPlan(o.getString("id"), o.getString("module"),
                    o.getBoolean("enabled"), o.getString("trigger"), o.getInt("minutes"),
                    o.getInt("end"), o.getString("previous"), o.getBoolean("failure"),
                    o.has("firstBootOnly") && o.getBoolean("firstBootOnly"));
                data.plans.put(plan.id, plan);
            }
            JSONArray queue = root.getJSONArray("queue");
            for (int i = 0; i < queue.length(); i++) data.queue.add(decode(queue.getJSONObject(i)));
            if (root.has("running")) data.running = decode(root.getJSONObject("running"));
            JSONArray history = root.getJSONArray("history");
            for (int i = 0; i < history.length(); i++) {
                JSONObject o = history.getJSONObject(i);
                data.history.add(new Event(o.getLong("at"), decode(o.getJSONObject("job")),
                    o.getString("state"), o.getString("text")));
            }
            return data;
        } catch (JSONException | IllegalArgumentException invalid) {
            throw new IllegalStateException("无法读取自动化计划，已暂停调度", invalid);
        }
    }

    /** 只在有变化时同步提交。提交成功后按序通知上报队列，网络故障不能重放已登记的执行。 */
    void commit(Context c) {
        if (!dirty) return;
        if (unreadable) throw new IllegalStateException("自动化数据损坏，已保留原始数据并暂停调度");
        JSONArray entries = new JSONArray(), jobs = new JSONArray(), events = new JSONArray();
        for (AutomationPlan plan : plans.values()) {
            entries.put(Json.of("id", plan.id, "module", plan.moduleId, "enabled", plan.enabled,
                "trigger", plan.trigger, "minutes", plan.minutes, "end", plan.endMinutes,
                "previous", plan.predecessor, "failure", plan.includeFailure, "firstBootOnly", plan.firstBootOnly));
        }
        for (Job job : queue) jobs.put(encode(job));
        for (Event event : history) events.put(Json.of("at", event.at, "job", encode(event.job),
            "state", event.state, "text", event.text));
        JSONObject root = Json.of("enabled", enabled, "boot", boot, "start", bootStart, "bootDay", bootDay,
            "plans", entries, "daily", new JSONObject(dailyDays), "web", new JSONObject(webExpiry),
            "samples", new JSONObject(bootSeconds), "queue", jobs, "history", events,
            "running", running == null ? null : encode(running));
        if (!prefs(c).edit().putString(KEY, root.toString()).commit())
            throw new IllegalStateException("无法保存自动化计划");
        dirty = false;
        if (pending.isEmpty()) return;
        List<Consumer<Context>> batch = new ArrayList<>(pending);
        pending.clear();
        for (Consumer<Context> report : batch) {
            try {
                report.accept(c);
            } catch (RuntimeException unavailable) {
                android.util.Log.w("Automation", "未能登记流程状态上报");
            }
        }
    }
}
