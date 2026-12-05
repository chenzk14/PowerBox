package com.powerbox.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PowerBox 时钟桌面小组件（2x2）。
 *
 * 上时、中分（大字号竖排），下排日期 + 星期 + 电量百分比（如 6日 周五 · 电量93%）。
 *
 * 时间怎么走（重要）：
 * - 日期 / 星期仍使用系统 TextClock 控件（Launcher 进程里收 TIME_TICK 自动重绘）。
 * - 时 / 分改为应用侧自绘位图：澎湃OS 4 后续更新把 RemoteViews 的 setFloat
 *   （setTextScaleX 拉宽）/ setInt（setPaintFlags 伪粗体）反射动作也丢弃了，
 *   只有把字画进位图才不依赖 Launcher 的文字渲染。
 * - 自绘位图的走时：主通道是 BatteryMonitorService 前台服务里注册的 TIME_TICK
 *   接收器（系统每分钟精准广播，与桌面 TextClock 同款机制，不受闹钟策略限制）；
 *   WidgetTickScheduler 的每分钟闹钟保留作休眠期兜底（非精确闹钟会被系统合并，
 *   熄屏时时钟不可见无影响，亮屏后 TIME_TICK 最多 1 分钟追回）。
 *   （更早的方案：时/分也用 TextClock + AlarmManager 每分钟刷新：Android 14+
 *   新安装应用的 SCHEDULE_EXACT_ALARM 默认不授予，setExactAndAllowWhileIdle
 *   抛 SecurityException，导致时间一直不动。）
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

        /**
         * 时间数字的横向拉宽倍数，自绘位图时通过 Paint.textScaleX 设置。
         * （历史：曾用 setFloat 反射调 TextView.setTextScaleX，因为 XML 的
         *   android:textScaleX 会被澎湃OS 4.0 的 Launcher 丢弃（真机验证
         *   1.15 / 1.50 均无效）；澎湃OS 4 后续版本连 setFloat 反射也丢弃了，
         *   所以现在改为自绘位图时直接设置在 Paint 上。）调大更扁宽。
         */
        private const val TIME_TEXT_SCALE_X = 1.2f

        /**
         * 是否叠加「伪粗体」（Paint.FAKE_BOLD_TEXT_FLAG）。
         * 澎湃OS 4.0 的 Launcher 同样会丢弃 XML 里的 textStyle / textFontWeight，
         * 且无法加载 @font/ 自定义字体（官方原版 Archivo Black 实测也回退细体），
         * （历史：曾靠 setInt 反射调 setPaintFlags，澎湃OS 4 后续版本也丢弃了，
         *   现改为自绘位图时直接设置在 Paint 上。）true=粗，false=不加粗。
         */
        private const val TIME_FAKE_BOLD = false

        /**
         * 究极粗的描边强度（占字号比例）：自绘位图时在伪粗体之上再叠加
         * FILL_AND_STROKE 描边，把笔画进一步加粗，得到"究极粗"效果。
         */
        private const val TIME_BOLD_STROKE_RATIO = 0.02f

        fun updateAll(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, ClockWidgetProvider::class.java)
            val ids = appWidgetManager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            ids.forEach { updateWidget(context, appWidgetManager, it) }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_clock)

            // 日期由 TextClock 自己走时，这里不能再用 setTextViewText 覆盖，
            // 否则会打断 TextClock 的格式化显示。只更新电量这一段。
            // 参考图格式：6日 周五 电量95%（日期与电量之间用空格分隔，不用"·"）
            val battery = batteryPercent(context)
            views.setTextViewText(
                R.id.clock_battery,
                "  电量${if (battery >= 0) "$battery%" else "--"}",
            )

            // 时 / 分数字：应用侧自绘"拉宽 + 究极粗"位图后交给 ImageView 显示。
            // 澎湃OS 4 后续更新把 RemoteViews 的 setFloat（setTextScaleX）/
            // setInt（setPaintFlags 伪粗体）反射动作也丢弃了，XML 层的
            // textScaleX / textStyle / textFontWeight / @font/ 自定义字体更是
            // 早就被丢弃，只有把字画进位图才稳：绘制发生在 PowerBox 自己的
            // 进程里，用 Paint 完成拉宽 + 加粗，不依赖 Launcher 的文字渲染。
            // 每分钟由 WidgetRefreshReceiver 触发重画（电量本就每分钟刷新）。
            val timeColor = ContextCompat.getColor(context, R.color.clock_text)
            val linePx = context.resources.getDimensionPixelSize(R.dimen.clock_time_bitmap_height)
            views.setImageViewBitmap(
                R.id.clock_hour,
                renderTimeBitmap(formatTime(context, R.string.clock_format_hour), linePx, timeColor),
            )
            views.setImageViewBitmap(
                R.id.clock_minute,
                renderTimeBitmap(formatTime(context, R.string.clock_format_minute), linePx, timeColor),
            )

            // 点击整个小组件 → 打开系统时钟应用
            views.setOnClickPendingIntent(
                R.id.widget_clock_root,
                PendingIntent.getActivity(
                    context,
                    6001,
                    resolveClockIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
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

        /** 按资源里的时间格式串（HH / mm）格式化当前时间 */
        private fun formatTime(context: Context, resId: Int): String {
            return SimpleDateFormat(context.getString(resId), Locale.getDefault()).format(Date())
        }

        /**
         * 把一行时间数字渲染成"拉宽 + 究极粗"的位图。
         * 位图在 PowerBox 进程内用 Paint 绘制，不走 Launcher 的文字渲染，
         * 所以澎湃OS 4 无论怎么丢弃 textScaleX / textStyle / 自定义字体都不影响显示。
         * linePx 为目标字形高度（px），时 / 分两行统一按此高度绘制。
         */
        private fun renderTimeBitmap(text: String, linePx: Int, color: Int): Bitmap {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                // this. 前缀：避免与同名参数 color 遮蔽冲突
                this.color = color
                typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                // 先用基准字号量出字形高度，再等比换算到目标行高，保证时/分两行一样大
                textSize = 100f
                val probe = Rect()
                getTextBounds(text, 0, text.length, probe)
                textSize = 100f * linePx / probe.height().coerceAtLeast(1)
                // 横向拉宽（效果等同旧方案的 TextView.setTextScaleX）
                textScaleX = TIME_TEXT_SCALE_X
                // 究极粗：伪粗体 + FILL_AND_STROKE 描边，双层加粗笔画
                isFakeBoldText = TIME_FAKE_BOLD
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = textSize * TIME_BOLD_STROKE_RATIO
            }
            val bounds = Rect()
            paint.getTextBounds(text, 0, text.length, bounds)
            // pad 同时容纳描边外扩（strokeWidth / 2）和留白，避免笔画被裁掉
            val pad = (paint.strokeWidth + 2f).toInt()
            val width = (paint.measureText(text) + pad * 2).toInt().coerceAtLeast(1)
            val height = bounds.height() + pad * 2
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawText(text, pad.toFloat(), (pad - bounds.top).toFloat(), paint)
            return bitmap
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
        // 小组件添加/更新时，刷新并（重）排定时刷新
        WidgetTickScheduler.refreshSchedule(context)
        updateAll(context)
        // 确保前台服务在跑：服务里注册的 TIME_TICK 接收器负责时/分数字的
        // 每分钟精准走时（闹钟只是休眠期的兜底），组件存在就必须拉起服务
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
                updateAll(context)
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
