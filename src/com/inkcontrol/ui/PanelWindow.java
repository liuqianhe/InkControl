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
import com.inkcontrol.platform.QuickPrefs;
import com.inkcontrol.platform.ThemePrefs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 快捷面板与桌面快捷方式共用的「小设置卡片」。
 *
 * <p>一个 Activity 里装五页：{@code pageanim}（翻页动画：总开关 + 选择翻页风格四项）、
 * {@code wave}（遮挡息屏：三项全显示）、{@code theme}（锁屏主题：纯文字列表、当前项高亮）、
 * {@code quick}（墨控快捷设置）、{@code refresh}（自动刷新：总开关 + 四项节奏，只在从
 * quick 进来时用——面板长按「自动刷新」仍开独立的 {@link RefreshWindow}）。
 * 页面之间只在同一个窗口里换内容，**任何时刻只有一张卡片**，不会出现两层悬浮窗叠在一起。
 *
 * <p>从 {@code quick} 进入某一页时记下来源，标题左侧出现「‹ 返回」，返回键也先回 quick；
 * 直接由面板或快捷方式打开的页面则只有「关闭」。
 *
 * <p>翻页动画 / 遮挡息屏 / 自动刷新 / 锁屏主题四页底部都有「详细设置」，分别落在墨控的
 * 「翻页动画」「合盖息屏」「自动刷新」「锁屏显示」分类页；只有「快捷设置」没有这个按钮。
 *
 * <p>读写走 {@link ApplicationServices}，与墨控共用 {@code configuration.txt}，写后发
 * {@code panel-toggle} 通知让停在前台的墨控界面重读。窗口是对话框式 Activity，点卡片外面、
 * 按返回或「关闭」都收起，不进最近任务。
 */
public final class PanelWindow extends Activity {
    public static final String ACTION = "com.inkcontrol.PANEL_WINDOW";
    public static final String EXTRA_PAGE = "page";
    public static final String PAGE_ANIM = "pageanim";
    public static final String PAGE_WAVE = "wave";
    public static final String PAGE_THEME = "theme";
    public static final String PAGE_QUICK = "quick";
    /** 从「快捷设置」进自动刷新时用的页，内容与面板长按打开的 {@link RefreshWindow} 一致。 */
    public static final String PAGE_REFRESH = "refresh";

    /** 翻页动画窗口只放「选择翻页风格」这一组，翻页操作与目标阅读器留在墨控。 */
    private static final String[] ANIM = {"pageanim.style", "pageanim.spacing", "pageanim.bands", "pageanim.debounce"};
    /** 自动刷新窗口只放总开关与节奏，触发方式与应用名单留在墨控。 */
    private static final String[] RHYTHM = {"refresh.interval", "refresh.debounce", "refresh.delay", "refresh.period"};
    private static final String THEME = "lock.style";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private Ink ink;
    private ApplicationServices services;
    private Configuration config;
    private String loadError = "";
    private String page = PAGE_QUICK;
    /** 是不是从「快捷设置」跳进来的：决定标题栏给「‹ 返回」还是「关闭」。 */
    private boolean fromQuick;
    private boolean busy;
    private String pendingId = "";
    private boolean pendingEnabled;
    private ScrollView scroll;
    private int scrollAt;
    /** 当前卡片根视图：提交时只更新其中那一个控件，不整窗重建（E-Ink 整窗重建会闪一下）。 */
    private View cardRoot;
    /** 主题页每一项的容器：初始高亮与提交后的局部高亮都用它，不依赖尚未赋值的 cardRoot。 */
    private final java.util.Map<String, LinearLayout> themeRows = new java.util.LinkedHashMap<>();

    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(UiLanguage.wrap(base));
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String requested = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PAGE);
        if (PAGE_ANIM.equals(requested) || PAGE_WAVE.equals(requested) || PAGE_THEME.equals(requested)
                || PAGE_REFRESH.equals(requested)) {
            page = requested;
        }
        services = new ApplicationServices(this);
        ink = new Ink(this);
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().setDimAmount(0f);
        // 卡片自己画边框；窗口背景必须透明，墨水屏也不要那层变暗的遮罩。
        setFinishOnTouchOutside(true);
        load();
    }

    /** 已经开着时又收到另一页：直接换内容，不再叠一个窗口。 */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String requested = intent == null ? null : intent.getStringExtra(EXTRA_PAGE);
        if (PAGE_ANIM.equals(requested) || PAGE_WAVE.equals(requested) || PAGE_THEME.equals(requested)
                || PAGE_QUICK.equals(requested) || PAGE_REFRESH.equals(requested)) {
            page = requested;
            fromQuick = false;
            scrollAt = 0;
            render();
        }
    }

    /** 每次打开都重读配置，和墨控里刚改过的值保持一致。 */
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
        if (hasDetails()) {
            LinearLayout footer = new LinearLayout(this);
            footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            footer.addView(slim("详细设置 ›", v -> details()), new LinearLayout.LayoutParams(-2, -2));
            card.addView(padded(footer, 4, 0));
        }

        // 左右各留 15dp：对话框主题把窗口固定成 320dp，靠这圈 padding 把卡片收窄；
        // 点这一圈就是「点外面」，顺手关掉卡片。
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(ink.dp(15), 0, ink.dp(15), 0);
        outer.addView(card, new LinearLayout.LayoutParams(-1, -2));
        outer.setOnClickListener(v -> finish());
        card.setOnClickListener(v -> { });
        cardRoot = outer;
        setContentView(outer);

        View repaint = outer;
        repaint.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (scroll != null && scrollAt > 0) scroll.scrollTo(0, scrollAt);
            repaint.invalidate();
            repaint.requestLayout();
        }, 80);
    }

    private String title() {
        if (PAGE_ANIM.equals(page)) return "翻页动画";
        if (PAGE_WAVE.equals(page)) return "遮挡息屏";
        if (PAGE_THEME.equals(page)) return "锁屏主题";
        if (PAGE_REFRESH.equals(page)) return "自动刷新";
        return "快捷设置";
    }

    private View header() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(0, 0, 0, ink.dp(11));
        // 从快捷设置进来时，「‹ 返回」单独占一行，别和标题挤在一起。
        if (fromQuick) {
            LinearLayout top = new LinearLayout(this);
            top.setPadding(0, 0, 0, ink.dp(6));
            top.addView(ink.miniButton("‹ 返回", v -> back()));
            header.addView(top);
        }
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 标题下面不挂说明文字：卡片只放开关与取值，说明都在墨控里。
        row.addView(ink.text(title(), 19, Ink.BOLD), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(ink.miniButton("关闭", v -> finish()));
        header.addView(row);
        return header;
    }

    /** 从快捷设置跳进来的页面：返回键与「‹ 返回」都回到快捷设置，而不是直接关窗。 */
    private void back() {
        if (fromQuick && !PAGE_QUICK.equals(page)) {
            page = PAGE_QUICK;
            fromQuick = false;
            scrollAt = 0;
            render();
            return;
        }
        finish();
    }

    @Override public void onBackPressed() {
        if (fromQuick && !PAGE_QUICK.equals(page)) { back(); return; }
        super.onBackPressed();
    }

    private LinearLayout body() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, ink.dp(4), ink.dp(4), 0);
        if (PAGE_ANIM.equals(page)) {
            body.addView(toggleRow("pageanim.master"));
            for (String id : ANIM) body.addView(valueRow(id));
        } else if (PAGE_REFRESH.equals(page)) {
            body.addView(toggleRow("refresh.master"));
            for (String id : RHYTHM) body.addView(valueRow(id));
        } else if (PAGE_WAVE.equals(page)) {
            body.addView(toggleRow("wave.lock"));
            body.addView(valueRow("wave.coverDelay"));
            body.addView(toggleRow("wave.wake"));
        } else if (PAGE_THEME.equals(page)) {
            body.addView(themeList());
        } else {
            // 哪些行显示由墨控里的「快捷设置项」勾选决定（纯界面偏好，不影响功能开关）。
            List<String> shown = QuickPrefs.visible(this);
            for (String id : shown) {
                if ("sys.wifi.sleep".equals(id) || "sys.screen.timeout".equals(id)) {
                    // 这两项主要是选档位（WLAN 休眠策略 / 亮屏时间），直接放档位行就地改。
                    body.addView(valueRow(id));
                } else {
                    body.addView(quick(id, quickTarget(id)));
                }
            }
            body.addView(ink.rule(1));
            body.addView(mottoRow());
        }
        return body;
    }

    /** 快捷页每一行点名称后要跳到的子页；返回 null 表示没有子页可跳。 */
    private String quickTarget(String id) {
        if ("wave.lock".equals(id)) return PAGE_WAVE;
        if ("lock.style".equals(id)) return PAGE_THEME;
        if ("refresh.master".equals(id)) return PAGE_REFRESH;
        if ("pageanim.master".equals(id)) return PAGE_ANIM;
        return null;
    }

    // ───────────────────────── 行 ─────────────────────────

    /** 一行「名称 + 开关」，整行点开关；名称由调用方决定是否另挂跳转。 */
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

    /** 快捷设置里的一行：点名称去对应页面，右侧开关仍是该项的总开关。 */
    private View quick(String id, String target) {
        FeatureDefinition feature = FeatureCatalog.get(id);
        boolean requested = config.requested(id);
        boolean shown = busy && id.equals(pendingId) ? pendingEnabled : requested;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ink.dp(46));
        row.setPadding(ink.dp(2), ink.dp(5), ink.dp(2), ink.dp(5));
        TextView name = ink.text(feature.title, 15, Ink.MEDIUM);
        name.setOnClickListener(v -> go(target));
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        if (THEME.equals(id)) {
            String value = config.value(THEME);
            TextView current = ink.text(Guide.optionName(feature, value), 12, Ink.REGULAR);
            current.setOnClickListener(v -> go(target));
            row.addView(withMargin(current, 8));
            TextView arrow = ink.text("›", 20, Ink.REGULAR);
            arrow.setOnClickListener(v -> go(target));
            row.addView(arrow);
        } else {
            row.addView(switchFor(feature, shown));
        }
        row.setContentDescription(ink.t(feature.title));
        row.setOnClickListener(v -> go(target));
        return row;
    }

    /** 从快捷设置跳去另一页：同一个窗口里换内容，标题栏随之出现「‹ 返回」。 */
    private void go(String target) {
        if (target == null) return;
        page = target;
        fromQuick = true;
        scrollAt = 0;
        render();
    }

    /** 这一页底部有没有「详细设置」；有的话滚动区要留出它的位置。 */
    private boolean hasDetails() {
        return PAGE_ANIM.equals(page) || PAGE_WAVE.equals(page) || PAGE_REFRESH.equals(page)
                || PAGE_THEME.equals(page);
    }

    /** 内容超过屏幕时在卡片里滚动；窗口 wrap_content，给滚动区一个高度上限。 */
    private ScrollView scroller(View content) {
        final float share = hasDetails() ? 0.64f : 0.72f;
        final int cap = Math.round(getResources().getDisplayMetrics().heightPixels * share);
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

    /** 锁屏主题：只列文字，当前项用矩形边框标出；点一行立即保存，窗口不关。 */
    private View themeList() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        List<String> values = ThemePrefs.visible(this);
        themeRows.clear();
        if (values.isEmpty()) {
            list.addView(padded(note("没有可选主题"), 10, 10));
            return list;
        }
        String current = config.value(THEME);
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            boolean selected = value.equals(current);
            // 每一项都自带边框背景：选中项黑框，其余纯白。切换时直接换背景 drawable，
            // 旧边框那一圈被白底重画擦掉，不会出现两条横线分别属于两个主题的错觉。
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setTag("theme:" + value);
            wrap.setBackground(themeBackground(selected));
            wrap.setPadding(ink.dp(6), ink.dp(2), ink.dp(6), ink.dp(2));
            TextView item = ink.text(Guide.optionName(FeatureCatalog.get(THEME), value), 16,
                    selected ? Ink.BOLD : Ink.REGULAR);
            item.setPadding(ink.dp(4), ink.dp(10), ink.dp(4), ink.dp(10));
            item.setMinHeight(ink.dp(44));
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setContentDescription(ink.t((selected ? "当前主题，" : "") + item.getText()));
            wrap.addView(item);
            list.addView(wrap, new LinearLayout.LayoutParams(-1, -2));
            themeRows.put(value, wrap);
            item.setOnClickListener(v -> {
                if (!busy && !value.equals(config.value(THEME))) commit(THEME, null, value);
            });
            if (i < values.size() - 1) list.addView(space(ink.dp(6)));
        }
        return list;
    }

    /** 当前项黑框、其余纯白无框；E-Ink 上必须重画白底才能擦掉旧边框。 */
    private android.graphics.drawable.Drawable themeBackground(boolean selected) {
        return selected ? ink.box(Ink.PAPER, Ink.INK, 2, 8)
                : new ColorDrawable(Ink.PAPER);
    }

    private View space(int height) {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(-1, height));
        return view;
    }

    /**
     * 只改主题列表的边框与字重，不碰配置、不重建窗口。
     * 提交时先乐观调用它给出反馈；保存完成后不再整窗 render，避免 E-Ink 二次全刷。
     */
    private void highlightTheme(String value) {
        for (java.util.Map.Entry<String, LinearLayout> entry : themeRows.entrySet()) {
            LinearLayout row = entry.getValue();
            boolean selected = entry.getKey().equals(value);
            row.setBackground(themeBackground(selected));
            TextView item = (TextView) row.getChildAt(0);
            item.setTypeface(selected ? Ink.BOLD : Ink.REGULAR);
            item.setContentDescription(ink.t((selected ? "当前主题，" : "") + item.getText()));
        }
    }

    /** 「刷新格言」：只响应单击，不挂长按。 */
    private View mottoRow() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ink.dp(46));
        row.setPadding(ink.dp(2), ink.dp(5), ink.dp(2), ink.dp(5));
        row.addView(ink.text("刷新格言", 15, Ink.MEDIUM), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(ink.text("换下一条 ›", 12, Ink.REGULAR));
        row.setContentDescription(ink.t("刷新格言"));
        row.setOnClickListener(v -> com.inkcontrol.features.lock.MottoCommand.request(this));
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

    private View withMargin(View view, int leftDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.leftMargin = ink.dp(leftDp);
        view.setLayoutParams(params);
        return view;
    }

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

    private View mark() {
        View line = new View(this);
        line.setBackgroundColor(Ink.INK);
        line.setLayoutParams(new LinearLayout.LayoutParams(-1, ink.dp(2)));
        return line;
    }

    /** 「详细设置」：跳到墨控对应的大功能页；窗口同时关掉。 */
    private void details() {
        String category = PAGE_ANIM.equals(page) ? "翻页动画"
                : PAGE_REFRESH.equals(page) ? "自动刷新"
                : PAGE_THEME.equals(page) ? "锁屏显示" : "合盖息屏";
        Intent intent = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.CATEGORY_EXTRA, category)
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

    private void flip(String id) {
        if (busy) return;
        commit(id, !config.requested(id), config.value(id));
    }

    /**
     * 提交期间的乐观局部反馈：只改被点的那一个控件，不重建整窗。
     * E-Ink 上整窗 setContentView 会全刷两次（提交前 + 完成后），表现为卡片消失一下再出现；
     * 这里改成就地翻开关 / 移高亮 / 改档位文字，保存成功就不再重绘。
     */
    private void preview(String id, Boolean enable, String value) {
        if (cardRoot == null) return;
        if (THEME.equals(id)) {
            if (value != null) highlightTheme(value);
            return;
        }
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

    /** {@code enable} 为 null：只改取值，不动开关（总开关关着改参数只落盘）。 */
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

    // ───────────────────────── 档位选择 ─────────────────────────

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
