package com.powerbox.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.widget.RemoteViews
import androidx.core.content.ContextCompat

/**
 * PowerBox 时钟桌面小组件（2x2）。
 *
 * 上时、中分（大字号竖排），下排日期 + 星期 + 电量百分比（如 6日 周五 · 电量93%）。
 *
 * 时间怎么走（重要）：
 * - 时 / 分 / 日期 / 星期全部使用系统 TextClock：文本在 Launcher 进程内按
 *   TIME_TICK 自己更新，后台不可见时文本也已经是最新，返回桌面 / 解锁时第一帧
 *   draw 就是正确时间——这是消除"回桌面先看到 1 秒旧时间"的关键。
 * - 字体：时 / 分为 @font/honorsans_tc_heavy（官方 HONOR Sans TC Heavy，
 *   字重 900，完整 CJK 版静态字体）。真机验证澎湃OS 4 的 RemoteViews 可以
 *   加载应用内字体，且 textStyle / textScaleX / textFontWeight 都会生效，
 *   三者叠加即为最粗效果。字号由 @dimen/clock_time_text_size 控制。
 * - 电量由 WidgetRefreshReceiver 定时触发，组件添加 / 开机 / App 保存校准值时
 *   也会更新。电量本身变化很慢，秒级精度无意义。
 *
 * 点击：打开系统时钟应用（点击组件不再刷新数据）。
 */
class ClockWidgetProvider : AppWidgetProvider() {

    companion object {
        /** 常见系统时钟应用包名，按优先级排列（放在最前面的先尝试） */
        private val CLOCK_PACKAGES = listOf(
            "com.android.deskclock",              // 小米 HyperOS / MIUI（本机确认）与 AOSP
            "com.miui.clock",                     // 部分 MIUI 版本
            "com.google.android.deskclock",       // Google 时钟
            "com.coloros.clock",                  // OPPO
            "com.oneplus.deskclock",              // 一加
            "com.huawei.deskclock",               // 华为
            "com.sec.android.app.clockpackage",   // 三星
        )

        /** APP_CLOCK 分类（系统时钟的标准入口，部分机型支持） */
        private const val CATEGORY_APP_CLOCK = "android.intent.category.APP_CLOCK"

        /** 上次成功推送出去的电量，用于内容级去重（见 updateAll 注释） */
        private var lastPushedBattery = Int.MIN_VALUE

        /**
         * 刷新所有时钟小组件。
         *
         * @param force true 表示忽略内容去重，无条件推送一次。以下场景必须用 force：
         *              - 组件刚被添加 / 系统配置变化（onUpdate）；
         *              - 亮屏、解锁、切回桌面（Launcher 从后台恢复，可能丢过更新）。
         *
         * 内容级去重（电量没变就跳过）的意义：电池广播、定时闹钟、亮屏等多个来源
         * 会互相重叠，同一电量可能触发多次 updateAppWidget。每次推送都会让 Launcher
         * 重新 bind RemoteViews，在恢复期反而是负担；内容没变就没必要重复推。
         */
        fun updateAll(context: Context, force: Boolean = false) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, ClockWidgetProvider::class.java)
            val ids = appWidgetManager.getAppWidgetIds(component)
            if (ids.isEmpty()) return

            val battery = batteryPercent(context)
            // TextClock 模式下时间在 Launcher 进程内自走，应用侧只需在电量变化或
            // force 时重推，避免反复让 Launcher 重新 bind RemoteViews。
            if (!force && battery == lastPushedBattery) {
                return
            }
            lastPushedBattery = battery
            ids.forEach { updateWidget(context, appWidgetManager, it, battery) }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            battery: Int,
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_clock)

            // 日期由 TextClock 自己走时，这里不能再用 setTextViewText 覆盖，
            // 否则会打断 TextClock 的格式化显示。只更新电量这一段。
            // 参考图格式：6日 周五 电量95%（日期与电量之间用空格分隔，不用"·"）
            views.setTextViewText(
                R.id.clock_battery,
                "  电量${if (battery >= 0) "$battery%" else "--"}",
            )

            // 点击整个小组件 → 打开系统时钟应用
            views.setOnClickPendingIntent(
                R.id.widget_clock_root,
                clockClickPendingIntent(context),
            )

            manager.updateAppWidget(appWidgetId, views)
        }

        /**
         * 打开系统时钟：
         * 1. 先按 APP_CLOCK 分类解析（若系统里有应用声明），并排除 PowerBox 自己；
         * 2. 再按常见包名依次取启动 Intent；
         * 3. 都找不到时打开 PowerBox 本体。
         *
         * 注意：包名必须在 AndroidManifest 的 <queries> 里声明，否则 Android 11+ 的
         * 包可见性会让 getLaunchIntentForPackage 直接返回 null（这正是之前点击没反应的原因）。
         */
        private fun resolveClockIntent(context: Context): Intent {
            val implicit = Intent(Intent.ACTION_MAIN).apply {
                addCategory(CATEGORY_APP_CLOCK)
            }
            val info = try {
                context.packageManager.resolveActivity(
                    implicit,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            } catch (_: Exception) {
                null
            }
            if (info != null && info.activityInfo.packageName != context.packageName) {
                return Intent(implicit).apply {
                    component = ComponentName(info.activityInfo.packageName, info.activityInfo.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            CLOCK_PACKAGES.forEach { pkg ->
                context.packageManager.getLaunchIntentForPackage(pkg)?.let {
                    return it.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                }
            }

            // 找不到系统时钟：打开 PowerBox 本体（至少给用户一个可见反馈）
            return Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        /**
         * 打开系统时钟的 PendingIntent 缓存。
         *
         * resolveClockIntent 里要做 PackageManager 的包可见性/活动解析（可能耗时
         * 几十毫秒），但结果在进程生命周期内基本不变。缓存在这里，让亮屏、解锁
         * 这种"推送越早越好"的关键路径上只剩推送本身。
         * 用 FLAG_IMMUTABLE 即可（不需要 UPDATE_CURRENT，Intent 内容不随时间变化）。
         */
        private var cachedClockClickPendingIntent: PendingIntent? = null

        private fun clockClickPendingIntent(context: Context): PendingIntent {
            cachedClockClickPendingIntent?.let { return it }
            return PendingIntent.getActivity(
                context,
                6001,
                resolveClockIntent(context),
                PendingIntent.FLAG_IMMUTABLE,
            ).also { cachedClockClickPendingIntent = it }
        }

        /** 读取电量百分比（0-100），读不到返回 -1 */
        private fun batteryPercent(context: Context): Int {
            return try {
                val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val pct = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (pct in 0..100) pct else fallbackPercent(context)
            } catch (_: Exception) {
                fallbackPercent(context)
            }
        }

        /** 兜底：粘性 ACTION_BATTERY_CHANGED 的 level / scale */
        private fun fallbackPercent(context: Context): Int {
            return try {
                val intent = ContextCompat.registerReceiver(
                    context,
                    null,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                if (level >= 0 && scale > 0) level * 100 / scale else -1
            } catch (_: Exception) {
                -1
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        // 小组件添加/更新时，刷新并（重）排定时刷新。
        // 用 force：可能是刚添加的新组件（还没有任何内容），不能因内容去重被跳过；
        // 系统配置变化（字体/深色模式）也会走 onUpdate，同样需要强制重绘。
        WidgetTickScheduler.refreshSchedule(context)
        updateAll(context, force = true)
        // 确保前台服务在跑：负责电量变化 / 亮屏 / 回桌面的兜底刷新，
        // 组件存在就必须拉起服务（时/分数字由 Launcher 内 TextClock 自走时）
        startMonitorService(context)
    }

    override fun onDisabled(context: Context) {
        // 全部时钟小组件移除时：连同电池小组件一起判断是否还要保留定时刷新
        WidgetTickScheduler.refreshSchedule(context)
        super.onDisabled(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                startMonitorService(context)
                WidgetTickScheduler.refreshSchedule(context)
                // 开机后 Launcher 可能还是冷启动，强制推一次保证首屏就是正确时间
                updateAll(context, force = true)
            }
        }
        super.onReceive(context, intent)
    }

    /** 启动电池监控前台服务（Android 8+ 需要 startForegroundService） */
    private fun startMonitorService(context: Context) {
        val intent = Intent(context, BatteryMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
}
