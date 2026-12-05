package com.powerbox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 电池监控前台服务。
 *
 * 职责：
 * 1. 常驻前台（状态栏显示一条低打扰通知），保证进程不被 HyperOS Greezer 杀掉，
 *    从而能可靠接收系统 ACTION_BATTERY_CHANGED 广播。
 * 2. 每次电池状态变化（充电/放电、电量、温度、电压、电流变化）刷新桌面电池小组件，
 *    最小间隔 10 秒（充电时广播很密集，全量刷新会加重桌面重建 RemoteViews）。
 * 3. 开机后由 BatteryWidgetProvider / ClockWidgetProvider 的 BOOT_COMPLETED 启动本服务。
 * 4. 可选：按住一个 1x1 的全透明悬浮窗，进一步降低进程被系统回收的优先级。
 * 5. 监听系统 TIME_TICK（每分钟一次，与桌面 TextClock 同款走时机制），精准刷新
 *    时钟小组件的自绘时/分数字——非精确闹钟在休眠时会被系统合并延迟，会出现
 *    分钟级误差，TIME_TICK 不受闹钟策略限制，是实时走时的关键。
 *
 * 前台服务类型用 specialUse 而不是 dataSync：
 * Android 15/16 对 dataSync 有「24 小时内累计最多 6 小时」的硬限制，超时后系统
 * 会要求服务停止，当天无法再次启动；specialUse 没有该时长限制。
 *
 * 与闹钟方案对比：HyperOS 对后台闹钟策略严格（Android 14+ 新安装应用的
 * SCHEDULE_EXACT_ALARM 默认不授予），前台服务是目前可靠的实时刷新手段。
 *
 * 通知：低打扰渠道 powerbox_battery_monitor，文案「PowerBox 电池监控运行中」/
 * 「桌面电池小组件实时刷新中」。
 */
class BatteryMonitorService : Service() {

    companion object {
        /** 重新读取悬浮窗开关并立即应用（开关变化时由 Activity 发来） */
        const val ACTION_UPDATE_OVERLAY = "com.powerbox.app.ACTION_UPDATE_OVERLAY"

        /** 与 MainActivity 共用同一份原生偏好 */
        private const val PREFS_NAME = "powerbox_prefs"
        private const val KEY_FLOATING_KEEP_ALIVE = "floating_keep_alive"

        /**
         * 桌面小组件刷新的最小间隔（毫秒）。
         *
         * 充电时 ACTION_BATTERY_CHANGED 可能几秒触发一次，每次都全量 updateAppWidget
         * 会让桌面反复重建 RemoteViews，是字号被桌面按新配置重新排版、看起来突然变大的诱因。
         * 电量/温度/电流这类慢变量 10 秒刷新一次完全够用。
         */
        private const val WIDGET_REFRESH_MIN_INTERVAL_MS = 10_000L
    }

    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "powerbox_battery_monitor"
    private val CHANNEL_NAME = "电池监控"
    private val CHANNEL_DESC = "桌面电池小组件实时刷新，低打扰，无声音无震动"

    private lateinit var batteryReceiver: BroadcastReceiver

    /** 时钟走时接收器：TIME_TICK / 改时间 / 改日期 / 改时区 */
    private lateinit var timeReceiver: BroadcastReceiver

    /** 上次刷新小组件的 elapsedRealtime；负值保证第一次电池广播一定放行 */
    private var lastWidgetRefreshElapsed = -WIDGET_REFRESH_MIN_INTERVAL_MS

    /** 1x1 透明悬浮窗；null 表示当前没有挂载 */
    private var overlayView: View? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    // 电池状态变化：节流后刷新电池小组件和时钟小组件的电量
                    // （充电时该广播可能几秒一次，全量刷新会加重桌面重建 RemoteViews）
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastWidgetRefreshElapsed < WIDGET_REFRESH_MIN_INTERVAL_MS) {
                        return
                    }
                    lastWidgetRefreshElapsed = now
                    BatteryWidgetProvider.updateAll(context)
                    ClockWidgetProvider.updateAll(context)
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        // ACTION_BATTERY_CHANGED 是粘性广播，需用 registerReceiver 接收；应用进程存活期间有效
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // 时钟小组件实时走时：监听系统每分钟一次的 TIME_TICK（桌面 TextClock 就是
        // 靠它走时，精准且不受 HyperOS 闹钟策略限制；非精确闹钟在休眠时会被系统
        // 合并延迟，导致自绘的时/分数字出现分钟级误差）。
        // 改时间/日期/时区时系统会暂停 TIME_TICK 并直接派发对应广播，一并监听，
        // 保证改完时间立刻刷新。熄屏时组件不可见，跳过刷新省电，亮屏后下一个
        // TIME_TICK（最多 1 分钟）会自动把时间追回来。
        timeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_TIME_TICK -> {
                        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                        if (pm.isInteractive) {
                            ClockWidgetProvider.updateAll(context)
                        }
                    }
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_DATE_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    -> ClockWidgetProvider.updateAll(context)
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            timeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        // 每次 start 都按最新偏好应用一次；开关变化通过 ACTION_UPDATE_OVERLAY 触发
        applyOverlay()
        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlay()
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
            // 忽略
        }
        try {
            unregisterReceiver(timeReceiver)
        } catch (_: Exception) {
            // 忽略
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 按偏好和权限决定是否挂载 1x1 透明悬浮窗。
     *
     * 说明：
     * - 悬浮窗只能降低进程被回收的优先级，进程已被杀后它无法复活；
     * - 1x1、alpha=0.01、不可触摸/不可聚焦，尽量做到用户无感；
     * - alpha 不用 0：完全透明的窗口在部分 ROM 上会被当作不可见，反而失去意义。
     */
    private fun applyOverlay() {
        val enabled = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_FLOATING_KEEP_ALIVE, false)
        if (enabled && canDrawOverlays()) {
            addOverlay()
        } else {
            removeOverlay()
        }
    }

    private fun addOverlay() {
        if (overlayView != null) return
        if (!canDrawOverlays()) return

        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 0.01f
        }

        val view = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        try {
            manager.addView(view, params)
            overlayView = view
        } catch (_: Exception) {
            // 权限被撤销或 ROM 拒绝：静默失败，下次 start 再试
            overlayView = null
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        try {
            val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            manager.removeView(view)
        } catch (_: Exception) {
            // 窗口可能已被系统移除，忽略
        }
        overlayView = null
    }

    /** Android 6.0 以下没有悬浮窗特殊权限，直接视为可用 */
    private fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = CHANNEL_DESC
                // 低打扰：无声音、无震动、无呼吸灯、不弹出锁屏
                setSound(null, null)
                setVibrationPattern(null)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val clickIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_battery_monitor)
            .setContentTitle("PowerBox 电池监控运行中")
            .setContentText("桌面电池小组件实时刷新中")
            .setContentIntent(clickIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .build()
    }
}
