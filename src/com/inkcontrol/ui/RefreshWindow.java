package com.inkcontrol.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.inkcontrol.core.Configuration;
import com.inkcontrol.core.FeatureCatalog;
import com.inkcontrol.core.FeatureDefinition;
import com.inkcontrol.platform.ApplicationServices;
import com.inkcontrol.platform.ConfigProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 「自动刷新」的悬浮窗：快捷面板长按那一格、桌面长按弹出的「刷新」快捷方式都直接开它，
 * 不再跳进墨控里翻到「自动刷新」分类页。
 *
 * <p>只放最常改的两块：总开关和节奏（触发次数／合并间隔／刷新前延时／周期性刷新）。
 * 触发方式（触摸／按键／识别阅读界面）与应用黑白名单属于「定一次就不动」的设置，留在墨控里；
 * 卡片最下面「详细设置」直接落到墨控的「自动刷新」页，两边改的是同一份配置。
 *
 * <p>读写都走 {@link ApplicationServices}，落的是墨控同一份 {@code configuration.txt}；
 * 写成功后发 {@code panel-toggle} 通知，停在墨控界面上时那边的页面也会跟着重读。
 *
 * <p>窗口是对话框式的：白底黑框卡片浮在当前界面之上，点卡片外面、按返回或「关闭」都关闭，
 * 不进最近任务、不留历史。面板（{@code InkPopWindow}）是盖在应用上面的系统悬浮窗，所以
 * 从面板进来时先由 {@code PanelHook} 收起它再开这里，否则卡片会被面板压住。
 */
public final class RefreshWindow extends Activity {
    /** 外部（面板 / 快捷方式）拉起时用的 action，只为让 dumpsys 里一眼认出来。 */
    public static final String ACTION = "com.inkcontrol.REFRESH_WINDOW";
    /** 这一组的根：总开关。节奏那几项都挂在它下面，关着时数值仍可先调。 */
    private static final String MASTER = "refresh.master";
    /** 节奏：都是数值项，点了弹单选列表。 */
    private static final String[] RHYTHM = {"refresh.interval", "refresh.debounce", "refresh.delay", "refresh.period"};
    /** 写盘 + root 应用要一两秒，跟界面线程分开；和「保存中」互斥用 {@code busy}。 */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private Ink ink;
    private ApplicationServices services;
    /** 当前落盘的那份配置；写成功后整份换掉，界面只按它画。 */
    private Configuration config;
    private String loadError = "";
    private boolean busy;
    /** 正在提交的那一项：提交期间按目标状态显示开关，结束后以新配置为准。 */
    private String pendingId = "";
    private boolean pendingEnabled;
    /** 设置列（滚动区）与它上次的位置：每次保存都会整张卡片重画，位置要接上。 */
    private ScrollView scroll;
    private int scrollAt;
    /** 当前卡片根视图：提交时只更新其中那一个控件，不整窗重建（E-Ink 整窗重建会闪一下）。 */
    private View cardRoot;

    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(UiLanguage.wrap(base));
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        services = new ApplicationServices(this);
        ink = new Ink(this);
        // 悬浮卡片自己画边框，窗口背景必须透明；墨水屏也不要那层变暗的遮罩，
        // 否则背景被压成灰色，A2 输出会全是网点。
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().setDimAmount(0f);
        setFinishOnTouchOutside(true);
        // 宽度不在这里定：对话框主题把窗口固定成 320dp 宽（实测 640px），setLayout 会被顶掉，
        // 所以卡片靠 render() 里的左右外边距收窄（各 15dp，卡片约 290dp）。
        load();
    }

    /** 每次打开都重读配置：墨控里刚改过的值要和这里一致。 */
    private void load() {
        WORKER.execute(() -> {
            Configuration next = null;
            String failure = "";
            try { next = services.configuration(); } catch (Exception error) { failure = reason(error); }
            Configuration loaded = next;
            String error = failure;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                config = loaded;
                loadError = error;
                render();
            });
        });
    }

    // ───────────────────────── 卡片骨架 ─────────────────────────

    private void render() {
        if (scroll != null) scrollAt = scroll.getScrollY();
        scroll = null;
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ink.box(Ink.PAPER, Ink.INK, 2, 14));
        card.setPadding(ink.dp(16), ink.dp(13), ink.dp(16), ink.dp(13));
        card.addView(header());
        card.addView(ink.rule(1));

        if (config == null && loadError.isEmpty()) card.addView(padded(note("正在读取设置…"), 14, 12));
        else if (config == null) card.addView(padded(note("读取失败：" + loadError), 14, 12));
        else {
            card.addView(scroller(body()));
            if (busy) card.addView(padded(note("正在保存…"), 4, 8));
        }
        // 最下面这一个出口：跳到墨控的「自动刷新」页，按需再调触发方式、黑白名单与看说明。
        // 做成右对齐的小胶囊，不占一条大按钮——卡片主要用来改数值和总开关。
        LinearLayout footer = new LinearLayout(this);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        footer.addView(slim("详细设置 ›", v -> details()), new LinearLayout.LayoutParams(-2, -2));
        card.addView(padded(footer, 4, 0));

        // 卡片左右各留 15dp：窗口本身是固定 320dp，收一圈之后卡片约 290dp。
        // 这一圈仍在窗口内，点它就是「点外面」，顺手关掉卡片。
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(ink.dp(15), 0, ink.dp(15), 0);
        outer.addView(card, new LinearLayout.LayoutParams(-1, -2));
        outer.setOnClickListener(v -> finish());
        card.setOnClickListener(v -> { });
        cardRoot = outer;
        setContentView(outer);

        // 墨水屏偶发「点了没画」：布局完成后补一次重绘，换页后不必再动一下屏幕。
        // 顺手把滚动位置接回原来的地方（保存后整张卡片是重建的）。
        View repaint = outer;
        repaint.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (scroll != null && scrollAt > 0) scroll.scrollTo(0, scrollAt);
            repaint.invalidate();
            repaint.requestLayout();
        }, 80);
    }

    /** 卡片里的一整列设置。 */
    private LinearLayout body() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, ink.dp(4), ink.dp(4), 0);
        body.addView(toggleRow(MASTER));
        // 卡片只有一列，不写「节奏」这种分组小标题——和 PanelWindow 的自动刷新页保持一致。
        for (String id : RHYTHM) body.addView(valueRow(id));
        return body;
    }

    /**
     * 内容超过屏幕时在卡片里滚动（收窄后正常不会滚）。窗口是 wrap_content 的，
     * 所以要给滚动区一个上限，免得极端情况下卡片长到屏幕外。
     */
    private ScrollView scroller(View content) {
        final int cap = Math.round(getResources().getDisplayMetrics().heightPixels * 0.72f);
        ScrollView scroller = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
            }
        };
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setScrollbarFadingEnabled(false);
        scroller.setVerticalScrollbarThumbDrawable(ink.solid(2));
        scroller.addView(content, new ViewGroup.LayoutParams(-1, -2));
        scroll = scroller;
        return scroller;
    }

    private View header() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, ink.dp(11));
        // 标题下面不再挂说明文字：卡片只放开关与取值，说明都在墨控里。
        row.addView(ink.text("自动刷新", 19, Ink.BOLD), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(ink.miniButton("关闭", v -> finish()));
        return row;
    }

    // ───────────────────────── 行 ─────────────────────────

    /** 一行「名称 + 开关」，整行都能点。 */
    private View toggleRow(String id) {
        FeatureDefinition feature = FeatureCatalog.get(id);
        boolean requested = config.requested(id);
        boolean shown = busy && id.equals(pendingId) ? pendingEnabled : requested;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ink.dp(44));
        row.setPadding(ink.dp(2), ink.dp(5), ink.dp(2), ink.dp(5));
        row.addView(ink.text(feature.title, 15, Ink.MEDIUM), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(switchFor(feature, shown));
        row.setContentDescription(ink.t(feature.title));
        row.setOnClickListener(v -> flip(id));
        return row;
    }

    /** 一行「名称 + 当前值 ▾」，点开单选列表。 */
    private View valueRow(String id) {
        FeatureDefinition feature = FeatureCatalog.get(id);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ink.dp(44));
        row.setPadding(ink.dp(2), ink.dp(5), ink.dp(2), ink.dp(5));
        row.addView(ink.text(feature.title, 15, Ink.MEDIUM), new LinearLayout.LayoutParams(0, -2, 1));
        TextView chip = ink.chip(Guide.optionName(feature, config.value(id)) + " ▾", false, v -> options(feature));
        chip.setTag("chip:" + id);
        row.addView(chip);
        row.setContentDescription(ink.t(feature.title + "，" + Guide.optionName(feature, config.value(id))));
        row.setOnClickListener(v -> options(feature));
        return row;
    }

    private TextView note(String value) { return ink.text(value, 11, Ink.REGULAR); }

    private View padded(View view, int topDp, int bottomDp) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, ink.dp(topDp), 0, ink.dp(bottomDp));
        wrap.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return wrap;
    }

    /**
     * 小号胶囊按钮：比 {@code ink.button()} 矮一档、字号小一号、宽度随文字（34dp / 13sp）。
     * 卡片本来就不高，底部那个「详细设置」是次要出口，不该占掉一大块。
     */
    private TextView slim(String label, View.OnClickListener click) {
        TextView view = ink.text(label, 13, Ink.MEDIUM);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(ink.dp(34));
        view.setPadding(ink.dp(14), ink.dp(6), ink.dp(14), ink.dp(6));
        view.setBackground(ink.pressable(ink.box(Ink.PAPER, Ink.INK, 1.5f, 17), ink.solid(17)));
        view.setTextColor(Ink.pressedColors(Ink.INK, Ink.PAPER));
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(click);
        return view;
    }

    /** 不让 CompoundButton 自己翻转：只有提交成功的更改才改变显示状态。 */
    private CompoundButton switchFor(FeatureDefinition feature, boolean shown) {
        CompoundButton toggle = new CompoundButton(this) {
            @Override public void toggle() { }
            @Override public CharSequence getAccessibilityClassName() { return Switch.class.getName(); }
        };
        toggle.setButtonDrawable(ink.switchDrawable());
        toggle.setChecked(shown);
        toggle.setContentDescription(ink.t(feature.title));
        toggle.setTag("switch:" + feature.id);
        toggle.setOnClickListener(v -> flip(feature.id));
        return toggle;
    }

    /** 跳到墨控的「自动刷新」页：触发方式、黑白名单与每项说明都在那儿。 */
    private void details() {
        Intent intent = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.CATEGORY_EXTRA, FeatureCatalog.get(MASTER).group)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(intent);
            finish();
        } catch (RuntimeException error) {
            Toast.makeText(this, ink.t("打不开墨控"), Toast.LENGTH_SHORT).show();
        }
    }

    // ───────────────────────── 提交 ─────────────────────────

    /** 拨一个开关：沿用当前取值，只改开／关。 */
    private void flip(String id) {
        if (busy) return;
        commit(id, !config.requested(id), config.value(id));
    }

    /**
     * 提交期间的乐观局部反馈：只改被点的那一个控件，不重建整窗。
     * E-Ink 上整窗 setContentView 会全刷两次（提交前 + 完成后），表现为卡片消失一下再出现；
     * 这里改成就地翻开关 / 改档位文字，保存成功就不再重绘。
     */
    private void preview(String id, Boolean enable, String value) {
        if (cardRoot == null) return;
        View sw = cardRoot.findViewWithTag("switch:" + id);
        if (sw instanceof CompoundButton && enable != null) {
            ((CompoundButton) sw).setChecked(enable);
            sw.jumpDrawablesToCurrentState();
        }
        View chip = cardRoot.findViewWithTag("chip:" + id);
        if (chip instanceof TextView && value != null) {
            FeatureDefinition feature = FeatureCatalog.get(id);
            ((TextView) chip).setText(Guide.optionName(feature, value) + " ▾");
        }
    }

    /**
     * 保存一项，{@code enable} 为 null 表示「只改取值、不动开关」。
     *
     * <p>语义与墨控里一致（见 {@code FeatureService.changeValue}）：总开关关着时改参数只落盘，
     * 不会因为「请先开启…」被拦，也不会顺手把这一项打开。
     */
    private void commit(String id, Boolean enable, String value) {
        if (busy) return;
        final FeatureDefinition feature = FeatureCatalog.get(id);
        final boolean keepOn = config.requested(id)
                && (feature.dependency.isEmpty() || config.enabled(feature.dependency));
        busy = true;
        pendingId = id;
        pendingEnabled = enable == null ? config.requested(id) : enable;
        // 只就地反馈被点的控件，不整窗重建（E-Ink 上整窗重建=卡片闪一下再出现）。
        preview(id, enable, value);
        WORKER.execute(() -> {
            String failure = "";
            try {
                if (enable == null) {
                    if (keepOn) services.change(id, true, value); else services.changeValue(id, value);
                } else services.change(id, enable, value);
            } catch (Exception error) {
                failure = applied(id, enable, value, error);
            }
            Configuration next = null;
            String readError = "";
            try { next = services.configuration(); } catch (Exception error) { readError = reason(error); }
            Configuration loaded = next;
            String problem = failure, loadFailure = readError;
            // 配置是在本进程写的，但停在墨控界面上时那边拿的是打开页面那一刻的快照：
            // 发这条通知让它重读重画，两边的开关样式才不会对不上。
            if (problem.isEmpty() && loaded != null) try {
                getContentResolver().notifyChange(
                        Uri.withAppendedPath(ConfigProvider.URI, "panel-toggle"), null);
            } catch (RuntimeException ignored) {
                // 通知发不出去不影响已经落盘的配置
            }
            runOnUiThread(() -> {
                busy = false;
                pendingId = "";
                if (isFinishing() || isDestroyed()) return;
                if (!problem.isEmpty()) {
                    // 失败：整窗回到落盘状态（罕见路径，闪一下可接受）。
                    if (loaded != null) { config = loaded; loadError = ""; }
                    render();
                    new AlertDialog.Builder(this)
                            .setTitle(ink.t("未完成")).setMessage(problem)
                            .setPositiveButton(ink.t("知道了"), null).show();
                    return;
                }
                if (loaded != null) config = loaded;
                if (!loadFailure.isEmpty()) loadError = loadFailure;
                // 成功：屏幕已在提交时就地更新；这里按落盘值再校准一次当前控件，
                // 但绝不整窗 render（那是 E-Ink 上"卡片消失一下再出现"的根因）。
                Boolean finalEnable = enable == null ? null : config.requested(id);
                preview(id, finalEnable, config.value(id));
            });
        });
    }

    /**
     * 写失败时区分两种：配置其实已经落盘、只是没能立即应用（后端没就绪、root 失败），
     * 和真的没写进去。前者要如实说「已保存但未应用」，别让人以为设置丢了。
     */
    private String applied(String id, Boolean enable, String value, Exception error) {
        try {
            Configuration saved = services.configuration();
            boolean wantOn = enable == null ? saved.requested(id) : enable;
            if (saved.requested(id) == wantOn && saved.value(id).equals(value))
                return "设置已保存，但未能立即应用：" + reason(error)
                        + "\n完成安装并完整重启后，可在墨控的「诊断」里重试应用。";
        } catch (Exception ignored) {
            // 连读都读不到就按原始错误报
        }
        return reason(error);
    }

    private static String reason(Throwable error) {
        String text = error.getMessage();
        return text == null || text.isEmpty() ? error.getClass().getSimpleName() : text;
    }

    // ───────────────────────── 取值单选 ─────────────────────────

    /**
     * 数值项的档位。排序照墨控里的规则：预设按数值从小到大，非数值档位（合并间隔的「关闭」）
     * 排在最后；已经手动输入过的值不在预设里，单独用「4次(自定义)」显示在最上面。
     */
    private void options(FeatureDefinition feature) {
        List<String> values = new ArrayList<>(feature.values);
        values.remove(FeatureDefinition.NUMBER_TOKEN);
        if (feature.acceptsNumber()) Collections.sort(values, (left, right) -> {
            Integer a = FeatureDefinition.number(left), b = FeatureDefinition.number(right);
            if (a == null || b == null) return a == null ? (b == null ? 0 : 1) : -1;
            return Integer.compare(a, b);
        });
        String current = config.value(feature.id);
        boolean custom = feature.acceptsNumber()
                && FeatureDefinition.number(current) != null && !values.contains(current);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, ink.dp(6), 0, ink.dp(6));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(ink.t(feature.title)).setView(list).create();
        if (feature.acceptsNumber()) {
            if (custom) list.addView(mark());
            list.addView(customItem(feature, dialog, custom ? current : ""));
            if (custom) list.addView(mark());
        }
        for (String value : values) {
            boolean selected = value.equals(current);
            if (selected) list.addView(mark());
            TextView item = ink.text(Guide.optionName(feature, value), 17, selected ? Ink.BOLD : Ink.REGULAR);
            item.setPadding(ink.dp(22), ink.dp(11), ink.dp(22), ink.dp(11));
            item.setMinHeight(ink.dp(44));
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setOnClickListener(v -> { dialog.dismiss(); commit(feature.id, null, value); });
            list.addView(item);
            if (selected) list.addView(mark());
        }
        dialog.show();
    }

    /** 选中项上下的粗线：墨水屏上靠描边表示选中，不用灰度底色。 */
    private View mark() {
        View line = new View(this);
        line.setBackgroundColor(Ink.INK);
        line.setLayoutParams(new LinearLayout.LayoutParams(-1, ink.dp(2)));
        return line;
    }

    private TextView customItem(FeatureDefinition feature, AlertDialog dialog, String current) {
        boolean custom = !current.isEmpty();
        TextView item = ink.text(custom ? Guide.optionName(feature, current) : "自定义", 17,
                custom ? Ink.BOLD : Ink.REGULAR);
        item.setPadding(ink.dp(22), ink.dp(11), ink.dp(22), ink.dp(11));
        item.setMinHeight(ink.dp(44));
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setContentDescription(ink.t("自定义 " + feature.title));
        item.setOnClickListener(v -> { dialog.dismiss(); customNumber(feature, custom ? current : ""); });
        return item;
    }

    /** 手动输入数值：范围与墨控一致（1–999）。 */
    private void customNumber(FeatureDefinition feature, String initial) {
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setText(initial);
        field.setHint(ink.t("1–999"));
        field.setSingleLine(true);
        field.setPadding(ink.dp(20), ink.dp(10), ink.dp(20), ink.dp(10));
        new AlertDialog.Builder(this)
                .setTitle(ink.t("自定义 " + feature.title))
                .setView(field)
                .setNegativeButton(ink.t("取消"), null)
                .setPositiveButton(ink.t("保存"), (dialog, which) -> {
                    Integer number = FeatureDefinition.number(field.getText().toString().trim());
                    if (number == null) {
                        Toast.makeText(this, ink.t("请输入 1–999 之间的整数"), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    commit(feature.id, null, String.valueOf(number));
                }).show();
    }
}
