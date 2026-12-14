package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.R;
import dev.lowlatency.remote.common.ConsoleUi;
import dev.lowlatency.remote.control.AgentService;
import dev.lowlatency.remote.control.OwnerScreen;
import dev.lowlatency.remote.engine.AutomationModule;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import dev.lowlatency.remote.automation.AutomationScheduler.Job;

/** 非导出的本机自动化管理页。显示期间禁止远控和自动化注入，离开页面再交给服务调度。 */
public final class AutomationActivity extends Activity {
    private static volatile boolean visible;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::refresh;
    private ConsoleUi ui;
    private LinearLayout body, runtime, modules;
    private TextView history, status;
    private CheckBox master;
    private AlertDialog dialog;
    private AutomationJournal.Event last;
    private boolean lastActive, alarmSettings;

    /** 供注入、采集和接入入口识别本机保护页面，跨线程只读。 */
    public static boolean protectedPage() { return visible; }

    /** 创建独立滚动页，复用手机控制台的字号、按钮和颜色。 */
    @Override protected void onCreate(Bundle saved) {
        setTheme(R.style.RemoteConsole);
        super.onCreate(saved);
        alarmSettings = saved != null && saved.getBoolean("alarmSettings");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setTitle("自动化流程");
        ui = new ConsoleUi(this);
        ScrollView scroll = new ScrollView(this);
        body = ui.column();
        ui.pad(body, 16, 18);
        scroll.addView(body);
        setContentView(scroll);
        ui.text(body, "自动化流程", 27, ConsoleUi.INK, true, 0).setAccessibilityHeading(true);
        status = ui.text(body, "", 15, ConsoleUi.TEAL, true, 12);
        ui.pad(status, 14, 12);
        status.setBackground(ui.surface(ConsoleUi.TINT, ConsoleUi.EDGE, 8));
        master = new CheckBox(this);
        master.setText("启用自动化");
        master.setTextSize(17);
        master.setMinHeight(ui.dp(48));
        master.setFilterTouchesWhenObscured(true);
        master.setSaveEnabled(false);
        body.addView(master, ui.row(6));
        master.setOnClickListener(v -> act(() -> {
            changed(AutomationScheduler.setEnabled(this, master.isChecked()));
        }));
        info(body, "流程可操作屏幕并向已配对的网页报告文字和截图。停止远控会停止自动化并保留计划。");
        info(body, "管理页受本机保护。离开此页后执行待办，手动运行不会触发跟随。");
        button(body, "返回控制台", ConsoleUi.Action.NORMAL, this::finish);
        runtime = ui.column();
        body.addView(runtime, ui.row(0));
        modules = ui.column();
        body.addView(modules, ui.row(0));
        ui.heading(body, "最近记录", 20);
        history = ui.text(body, "", 14, ConsoleUi.INK, false, 8);
        ui.pad(history, 12, 12);
        history.setBackground(ui.surface(ConsoleUi.SURFACE, ConsoleUi.EDGE, 10));
        history.setSaveEnabled(false);
    }

    /** 开始保护本页并装入最新配置。若遇到并发远控连接，不展示本机配置。 */
    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (AgentService.status(this).optBoolean("sessionActive")) {
            hint("请先断开控制会话");
            finish();
            return;
        }
        render(true);
    }

    /** 前台定期更新队列和状态；编辑中的表单不参与重绘。 */
    @Override protected void onResume() {
        super.onResume();
        if (alarmSettings) {
            alarmSettings = false;
            OwnerScreen.setExternalPrompt(this, false);
            render(true);
        }
        main.postDelayed(poll, 1500);
    }

    /** 保留跳转状态，系统设置页期间重建 Activity 时也能在返回后解除本机保护。 */
    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("alarmSettings", alarmSettings);
        super.onSaveInstanceState(out);
    }

    /** 精确闹钟资格仅用于系统兜底，系统不提供设置入口时仍允许管理计划。 */
    private void openAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) return;
        OwnerScreen.setExternalPrompt(this, true);
        alarmSettings = true;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException unavailable) {
            alarmSettings = false;
            OwnerScreen.setExternalPrompt(this, false);
            hint("请在系统的“特殊应用权限”中为本应用允许“闹钟和提醒”");
        }
    }

    /** 页面不可交互后停止刷新。 */
    @Override protected void onPause() {
        main.removeCallbacks(poll);
        super.onPause();
    }

    /** UI 完全移出屏幕后解除保护，重新检查已到期或手动提交的任务。 */
    @Override protected void onStop() {
        if (dialog != null) dialog.dismiss();
        if (!isChangingConfigurations()) {
            visible = false;
            AgentService.automationChanged(this);
        }
        super.onStop();
    }

    /** 执行本机操作前再次核对会话，校验失败保留原计划。 */
    private void act(Runnable operation) {
        try {
            if (AgentService.status(this).optBoolean("sessionActive"))
                throw new IllegalStateException("请先断开控制会话");
            operation.run();
        } catch (RuntimeException failure) {
            hint(failure.getMessage() == null ? "暂时无法完成操作" : failure.getMessage());
            render(true);
        }
    }

    /** 短暂显示保存结果或错误，不持久化私人信息。 */
    private void hint(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    /** 显示受主人保护的本机确认或编辑弹窗，消失后恢复原有保护策略。 */
    private void show(AlertDialog next) {
        dialog = next;
        OwnerScreen.permission(this, true);
        next.setOnDismissListener(d -> {
            dialog = null;
            OwnerScreen.permission(this, false);
        });
        try {
            next.show();
        } catch (RuntimeException failure) {
            dialog = null;
            OwnerScreen.permission(this, false);
            throw failure;
        }
    }

    /** 创建一行帮助说明。 */
    private void info(LinearLayout parent, String text) {
        ui.text(parent, text, 14, ConsoleUi.MUTED, false, 6);
    }

    /** 创建操作按钮，同行时均分宽度，窄屏可换行。 */
    private Button button(LinearLayout parent, String label, ConsoleUi.Action style, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setFilterTouchesWhenObscured(true);
        ui.button(button, style);
        LinearLayout.LayoutParams layout = ui.row(7);
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) {
            layout.width = 0;
            layout.weight = 1;
            if (parent.getChildCount() > 0) layout.setMarginStart(ui.dp(6));
            ui.pad(button, 4, 7);
        }
        parent.addView(button, layout);
        button.setOnClickListener(v -> act(action));
        return button;
    }

    /** 为一组相关操作创建水平布局。 */
    private LinearLayout actions(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        parent.addView(row, ui.row(0));
        return row;
    }

    /** 计划修改后通知执行器停止失效实例，并要求服务重新计算计时。 */
    private void changed(String stopId) {
        if (stopId != null) AgentService.stopAutomation(this, stopId);
        AgentService.automationChanged(this);
        render(true);
    }

    /** 刷新状态后仅在页面仍可见时安排后续检查。 */
    private void refresh() {
        if (isFinishing() || !visible) return;
        render(false);
        main.postDelayed(poll, 1500);
    }

    /** 渲染最新状态。仅有记录或配置变化时才替换按钮，避免滚动和焦点跳动。 */
    private void render(boolean force) {
        AutomationView snapshot = AutomationScheduler.snapshot(this);
        boolean active = AgentService.allowed(this) && snapshot.enabled;
        long now = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        String summary = snapshot.unreadable ? "无法读取自动化计划，已暂停调度并保留原数据" :
            !snapshot.enabled ? "自动化已关闭" : !active ? "自动化已暂停，请先启用远控" :
            snapshot.running == null ? "自动化已启用" : "执行中  " + AutomationView.name(snapshot.running.moduleId);
        if (active) summary += "\n" + snapshot.next(now, elapsed);
        status.setText(summary);
        master.setChecked(snapshot.enabled);
        master.setEnabled(!snapshot.unreadable);
        AutomationJournal.Event newest = snapshot.history.isEmpty() ? null : snapshot.history.get(0);
        if (!force && newest == last && active == lastActive) return;
        last = newest;
        lastActive = active;
        showRuntime(snapshot, now, elapsed);
        showModules(snapshot, active, now, elapsed);
        history.setText(snapshot.recent());
    }

    /** 列出正在执行或等待的实例，停止按钮只针对选中的运行标识。 */
    private void showRuntime(AutomationView snapshot, long now, long elapsed) {
        runtime.removeAllViews();
        if (snapshot.running != null)
            button(runtime, "停止当前流程", ConsoleUi.Action.DANGER,
                () -> AgentService.stopAutomation(this, snapshot.running.runId));
        if (snapshot.queue.isEmpty()) return;
        ui.heading(runtime, "待执行  " + snapshot.queue.size(), 18);
        for (Job job : snapshot.queue) {
            String due = job.due <= elapsed ? "已到时间" : AutomationView.time(now + job.due - elapsed);
            info(runtime, AutomationView.name(job.moduleId) + "  ·  " + AutomationView.source(job.source) + "  ·  " + due);
            button(runtime, "取消本次", ConsoleUi.Action.NORMAL, () -> {
                AgentService.stopAutomation(this, job.runId);
                changed(null);
            });
        }
    }

    /** 所有注册模块都可独立手动运行和添加任意多条计划。 */
    private void showModules(AutomationView snapshot, boolean active, long now, long elapsed) {
        modules.removeAllViews();
        ui.heading(modules, "流程和计划", 18);
        info(modules, AgentService.autoStartOnBoot(this) ? "已启用开机自启。开机计划的修改从下次开机生效。" :
            "开机计划需在高级设置中打开“开机时自动启用远控”。");
        if (Build.VERSION.SDK_INT >= 31 && !getSystemService(AlarmManager.class).canScheduleExactAlarms()) {
            info(modules, "未获精确闹钟权限。服务运行时仍会精确定时，进程退出后系统只能用普通闹钟兜底，开机计划可能延迟。");
            button(modules, "设置精确闹钟权限", ConsoleUi.Action.NORMAL, this::openAlarmSettings);
        }
        for (AutomationModule module : AutomationRegistry.all()) {
            LinearLayout card = ui.column();
            ui.pad(card, 12, 14);
            card.setBackground(ui.surface(ConsoleUi.SURFACE, ConsoleUi.EDGE, 10));
            modules.addView(card, ui.row(10));
            ui.text(card, module.name(), 18, ConsoleUi.INK, true, 0);
            info(card, module.description());
            LinearLayout row = actions(card);
            button(row, "立即运行", ConsoleUi.Action.PRIMARY, () -> {
                AutomationScheduler.enqueuePhone(this, module.id());
                finish();
            }).setEnabled(active);
            button(row, "新增计划", ConsoleUi.Action.NORMAL, () -> edit(module, null));
            for (AutomationPlan plan : snapshot.plans) {
                if (!plan.moduleId.equals(module.id())) continue;
                String label = (plan.enabled ? "启用  ·  " : "停用  ·  ") + plan.describe(AutomationView.name(plan.predecessor));
                ui.text(card, label, 15, plan.enabled ? ConsoleUi.TEAL : ConsoleUi.MUTED, true, 16);
                String sample = snapshot.sampled(plan, now, elapsed);
                if (!sample.isEmpty()) info(card, sample);
                LinearLayout controls = actions(card);
                button(controls, plan.enabled ? "停用" : "启用", ConsoleUi.Action.NORMAL,
                    () -> changed(AutomationScheduler.put(this, plan.toggle())));
                button(controls, "修改", ConsoleUi.Action.NORMAL, () -> edit(module, plan));
                button(controls, "删除", ConsoleUi.Action.DANGER, () -> remove(plan));
            }
        }
        for (AutomationPlan plan : snapshot.plans) {
            if (AutomationRegistry.find(plan.moduleId) == null)
                button(modules, "删除已移除流程的计划 · " + plan.moduleId, ConsoleUi.Action.DANGER, () -> remove(plan));
        }
    }

    /** 编辑表单只在校验并保存成功后关闭。 */
    private void edit(AutomationModule module, AutomationPlan plan) {
        AutomationPlanDialog editor = new AutomationPlanDialog(this, ui, module, plan);
        AlertDialog window = editor.build();
        show(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> act(() -> {
            String stop = AutomationScheduler.put(this, editor.value());
            window.dismiss();
            changed(stop);
        }));
    }

    /** 删除前确认选中计划，保留同一模块的其他计划和历史记录。 */
    private void remove(AutomationPlan plan) {
        show(new AlertDialog.Builder(this).setTitle("删除这条计划？")
            .setMessage(plan.describe(AutomationView.name(plan.predecessor)) + "\n相关的排队和运行任务也会停止。")
            .setNegativeButton("取消", null).setPositiveButton("删除",
                (dialog, which) -> act(() -> changed(AutomationScheduler.delete(this, plan.id)))).create());
    }
}
