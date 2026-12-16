package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.common.ConsoleUi;
import dev.lowlatency.remote.engine.AutomationModule;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 单个模块下的计划编辑器。表单只收集计划参数，保存、去重和循环校验由调度器统一完成。 */
final class AutomationPlanDialog {
    private final Activity activity;
    private final ConsoleUi ui;
    private final AutomationModule module;
    private final AutomationPlan original;
    private final List<String> choices = new ArrayList<>();
    private EditText first, last, wait;
    private RadioButton boot, daily, after;
    private CheckBox enabled, failure, firstBootOnly;
    private Spinner predecessor;
    private int minutes;

    /** 绑定目标模块，原计划为空时创建新计划。 */
    AutomationPlanDialog(Activity activity, ConsoleUi ui, AutomationModule module, AutomationPlan original) {
        this.activity = activity;
        this.ui = ui;
        this.module = module;
        this.original = original;
    }

    /** 提供有明确单位的整数编辑框，校验统一放在保存时。 */
    private EditText number(LinearLayout box, String label, int initial) {
        ui.text(box, label, 14, ConsoleUi.INK, true, 6);
        EditText field = new EditText(activity);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setSingleLine();
        field.setText(String.valueOf(initial));
        field.setContentDescription(label);
        field.setSelectAllOnFocus(true);
        ui.editor(field);
        box.addView(field, ui.row(4));
        return field;
    }

    /** 注册一个可由键盘或触摸选择的触发类型。 */
    private RadioButton choice(RadioGroup group, String label) {
        RadioButton radio = new RadioButton(activity);
        radio.setId(View.generateViewId());
        radio.setText(label);
        radio.setMinHeight(ui.dp(44));
        group.addView(radio);
        return radio;
    }

    /** 默认编辑器沿用每次开机自启的选项。 */
    AlertDialog build() {
        return build(false);
    }

    /** 由管理页指定当前模块是否提供每日首次开机选项。切换触发类型时整组隐藏。 */
    AlertDialog build(boolean offerFirstBootOnly) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout body = ui.column();
        ui.pad(body, 20, 8);
        scroll.addView(body);
        enabled = new CheckBox(activity);
        enabled.setText("启用这条计划");
        enabled.setChecked(original == null || original.enabled);
        body.addView(enabled);
        RadioGroup type = new RadioGroup(activity);
        body.addView(type);
        boot = choice(type, "开机自启后");
        daily = choice(type, "每天定时");
        after = choice(type, "跟随其他流程");
        LinearLayout range = ui.column(), clock = ui.column(), link = ui.column();
        body.addView(range);
        body.addView(clock);
        body.addView(link);
        String trigger = original == null ? AutomationPlan.BOOT : original.trigger;
        boolean isBoot = AutomationPlan.BOOT.equals(trigger) && original != null;
        boolean isAfter = AutomationPlan.AFTER.equals(trigger);
        first = number(range, "起点（分钟）", isBoot ? original.minutes : 5);
        last = number(range, "终点（分钟）", isBoot ? original.endMinutes : 5);
        ui.text(range, "填 0～30 的整数。起止相同为固定时间，否则在区间内随机到秒。等待期间保持可连接，会增加耗电。", 14, ConsoleUi.MUTED, false, 8);
        if (offerFirstBootOnly) {
            firstBootOnly = new CheckBox(activity);
            firstBootOnly.setText("仅在每天首次开机时运行");
            firstBootOnly.setChecked(isBoot && original.firstBootOnly);
            range.addView(firstBootOnly, ui.row(8));
            ui.text(range, "按手机本地日期判断。当天再次重启时，即使首次任务还在等待或已失败，也不会补跑。", 14, ConsoleUi.MUTED, false, 4);
        }
        minutes = AutomationPlan.DAILY.equals(trigger) ? original.minutes : 8 * 60;
        Button picker = new Button(activity);
        ui.button(picker, ConsoleUi.Action.NORMAL);
        clock.addView(picker, ui.row(8));
        picker.setText(AutomationPlan.hhmm(minutes));
        picker.setOnClickListener(v -> new TimePickerDialog(activity, (dialog, hour, minute) -> {
            minutes = hour * 60 + minute;
            picker.setText(AutomationPlan.hhmm(minutes));
        }, minutes / 60, minutes % 60, true).show());
        ui.text(clock, "使用手机时区，省电待机期间在下一次唤醒检查时执行，超过 30 分钟跳过。", 14, ConsoleUi.MUTED, false, 8);
        previous(link, isAfter);
        type.setOnCheckedChangeListener((group, checked) -> {
            range.setVisibility(checked == boot.getId() ? View.VISIBLE : View.GONE);
            clock.setVisibility(checked == daily.getId() ? View.VISIBLE : View.GONE);
            link.setVisibility(checked == after.getId() ? View.VISIBLE : View.GONE);
        });
        type.check(isAfter ? after.getId() : AutomationPlan.DAILY.equals(trigger) ? daily.getId() : boot.getId());
        return new AlertDialog.Builder(activity).setTitle((original == null ? "新增计划 · " : "修改计划 · ") + module.name())
            .setView(scroll).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
    }

    /** 列出可选的前序模块，排除当前模块并按稳定标识恢复已有选择。 */
    private void previous(LinearLayout box, boolean existing) {
        List<String> names = new ArrayList<>();
        for (AutomationModule other : AutomationRegistry.all()) {
            if (other.id().equals(module.id())) continue;
            names.add(other.name());
            choices.add(other.id());
        }
        if (choices.isEmpty()) {
            ui.text(box, "需要至少两个已注册的流程，当前没有可选前序。", 14, ConsoleUi.MUTED, false, 8);
            return;
        }
        ui.text(box, "前序流程", 14, ConsoleUi.INK, true, 6);
        predecessor = new Spinner(activity);
        predecessor.setAdapter(new ArrayAdapter<>(activity, android.R.layout.simple_spinner_dropdown_item, names));
        if (existing) predecessor.setSelection(Math.max(0, choices.indexOf(original.predecessor)));
        box.addView(predecessor, ui.row(6));
        wait = number(box, "结束后间隔（分钟，0 为立即）", existing ? original.minutes : 0);
        failure = new CheckBox(activity);
        failure.setText("前序失败时也执行");
        failure.setChecked(existing && original.includeFailure);
        box.addView(failure, ui.row(8));
        ui.text(box, "默认只跟随成功的定时流程。手动启动、主动停止和中断不会触发后续。重启会清除等待中的跟随任务。", 14, ConsoleUi.MUTED, false, 6);
    }

    /** 拒绝空白、越界和非整数输入。 */
    private int number(EditText field) {
        try {
            return Integer.parseInt(field.getText().toString().trim());
        } catch (NumberFormatException invalid) {
            field.requestFocus();
            throw new IllegalArgumentException("请填写有效的整数分钟");
        }
    }

    /** 将选中类型和相关字段转为单条计划，保留已有计划标识。 */
    AutomationPlan value() {
        String id = original == null ? UUID.randomUUID().toString() : original.id;
        boolean on = enabled.isChecked();
        if (boot.isChecked()) return new AutomationPlan(id, module.id(), on, AutomationPlan.BOOT,
            number(first), number(last), "", false, firstBootOnly != null && firstBootOnly.isChecked());
        if (daily.isChecked()) return new AutomationPlan(id, module.id(), on, AutomationPlan.DAILY,
            minutes, minutes, "", false);
        if (choices.isEmpty()) throw new IllegalArgumentException("没有可选的前序流程");
        return new AutomationPlan(id, module.id(), on, AutomationPlan.AFTER, number(wait), 0,
            choices.get(predecessor.getSelectedItemPosition()), failure.isChecked());
    }
}
