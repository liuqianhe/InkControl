package com.inkcontrol.platform;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「墨控快捷设置」页显示哪些快捷项的界面偏好。
 *
 * <p>纯界面偏好，不进功能配置、不参与后端校验，所以和主题排序一样放在设备保护存储的
 * SharedPreferences 里。存的是功能 id（见 {@link #ALL}）以逗号连接的序列；用户勾掉的行
 * 不再出现在快捷设置卡片里，但功能本身的配置与开关状态一概不变，重新勾上就回来。
 */
public final class QuickPrefs {
    private static final String FILE = "quick-prefs";
    private static final String VISIBLE = "visible";

    /** 快捷设置页可显示的全部行，顺序即出厂默认顺序；新项加在末尾，旧偏好读不到会自动补上。 */
    public static final String[] ALL = {
            "wave.lock", "lock.style", "refresh.master", "pageanim.master",
            "sys.wifi.sleep", "sys.screen.timeout"
    };

    private static SharedPreferences prefs(Context context) {
        return context.createDeviceProtectedStorageContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 当前显示的行；没存过＝全部。严格按用户勾选，按 {@link #ALL} 的固定顺序返回，认不出的 id 丢掉。 */
    public static List<String> visible(Context context) {
        String saved = prefs(context).getString(VISIBLE, null);
        Set<String> allowed = new LinkedHashSet<>(Arrays.asList(ALL));
        if (saved == null) return new ArrayList<>(allowed);
        List<String> result = new ArrayList<>();
        for (String id : saved.split(",", -1)) if (allowed.contains(id) && !result.contains(id)) result.add(id);
        return result;
    }

    /** 是否在页面里显示某一行。 */
    public static boolean shows(Context context, String id) { return visible(context).contains(id); }

    /** 保存显示的行；调用方保证至少留一行。按目录顺序写，写盘顺序与勾选先后无关。 */
    public static void save(Context context, List<String> ids) {
        Set<String> picked = new LinkedHashSet<>(ids);
        List<String> clean = new ArrayList<>();
        for (String id : ALL) if (picked.contains(id)) clean.add(id);
        prefs(context).edit().putString(VISIBLE, String.join(",", clean)).commit();
    }
}
