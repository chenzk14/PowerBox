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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
 * 5. 时钟小组件走时：时/分/日期由 Launcher 进程内的 TextClock 自走时，本服务
 *    不需要分钟级推送。只在电量变化、亮屏 / 解锁 / 按 Home 回桌面时强制刷新
 *    一次电量等信息。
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

        /**
         * 亮屏/解锁/回桌面的强制推送去重窗口（毫秒）。
         *
         * SCREEN_ON 与 USER_PRESENT 在部分 ROM 上会几乎同时到达，300ms 内只推一次，
         * 避免两次无意义的 updateAppWidget 叠加放大 Launcher 负担。
         */
        private const val WAKE_PUSH_DEDUP_MS = 300L

        /**
         * 恢复期补推延迟（毫秒）。
         *
         * Launcher 从后台/冻结状态恢复需要时间，亮屏瞬间推过去的 RemoteViews
         * 可能还来不及落地。解冻完成后再补推一次，保证桌面可见时就是最新时间。
         */
        private const val REPUSH_DELAY_MS = 600L

        /**
         * 按 Home / 最近任务键时系统发送的广播（AOSP 自 1.0 起就有；API 31 起
         * 标记 deprecated，但系统仍在发送，第三方只能接收、不能发送）。
         * 用来感知"从其他应用切回桌面"，立即补推一次时钟。
         */
        @Suppress("DEPRECATION")
        private const val ACTION_CLOSE_SYSTEM_DIALOGS = Intent.ACTION_CLOSE_SYSTEM_DIALOGS
    }

    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "powerbox_battery_monitor"
    private val CHANNEL_NAME = "电池监控"
    private val CHANNEL_DESC = "桌面电池小组件实时刷新，低打扰，无声音无震动"

    private lateinit var batteryReceiver: BroadcastReceiver

    /** 时钟走时接收器：TIME_TICK / 改时间 / 改日期 / 改时区 */
    private lateinit var timeReceiver: BroadcastReceiver

    /** 亮屏接收器：亮屏瞬间立即强制刷新一次 */
    private lateinit var screenReceiver: BroadcastReceiver

    /** 最近一次亮屏/解锁/回桌面强制推送的 elapsedRealtime，用于 300ms 内去重 */
    private var lastWakePushElapsed = 0L

    /**
     * 恢复期补推任务：亮屏/解锁时 Launcher 可能还没完成解冻，
     * 等它恢复后再推一次，把"解冻期间丢掉的那次更新"补上。
     */
    private val repushHandler = Handler(Looper.getMainLooper())

    private val repushRunnable = Runnable {
        ClockWidgetProvider.updateAll(this@BatteryMonitorService, force = true)
    }

    /**
     * 立即把时钟小组件刷到最新（SCREEN_ON / USER_PRESENT / 回桌面共用）。
     *
     * 这里刻意无条件强推一次（force）：熄屏期间 Launcher 可能被冻结，
     * 桌面手里可能还是旧内容。亮屏/解锁时强推让 Launcher 解冻后直接 bind
     * 到正确时间；再延迟补推一次，抵消解冻期间丢掉的更新。
     */
    private fun ensureClockFresh(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakePushElapsed > WAKE_PUSH_DEDUP_MS) {
            lastWakePushElapsed = now
            ClockWidgetProvider.updateAll(context, force = true)
            // 恢复期补推：Launcher 解冻后再来一次，确保桌面可见时不会停在旧时间
            repushHandler.removeCallbacks(repushRunnable)
            repushHandler.postDelayed(repushRunnable, REPUSH_DELAY_MS)
        }
    }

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

        // 时钟走时：时/分/日期由 Launcher 进程内的 TextClock 自己走时，
        // 应用侧不需要 TIME_TICK 推送。只需监听改时间/日期/时区事件，
        // 保证改完时间立刻强制刷新一次（电量/日期兜底）。
        timeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_DATE_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    -> {
                        // 改时间/日期/时区：内容必须强制重推（去重 key 可能没变）
                        ClockWidgetProvider.updateAll(context, force = true)
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            timeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // 亮屏瞬间 + 解锁完成双触发：
        // - SCREEN_ON：亮屏时第一时间把最新电量/信息推给桌面（锁屏页就开推，
        //   不等解锁）；
        // - USER_PRESENT：解锁完成、桌面真正可见的时刻，再做一次校准；
        // - CLOSE_SYSTEM_DIALOGS：从其他应用按 Home/最近任务切回桌面时系统会发
        //   （reason=homekey），此时桌面刚回到前台，立即补推一次。
        // ensureClockFresh 内部用 300ms 窗口去重 + 延迟补推，重复到达不再加重 Launcher。
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON,
                    Intent.ACTION_USER_PRESENT,
                    -> ensureClockFresh(context)
                    ACTION_CLOSE_SYSTEM_DIALOGS -> {
                        // 只有按 Home / 最近任务回桌面才需要补推；通知栏、电源菜单等
                        // 关闭系统对话框也会发这个广播，reason 不同，过滤掉避免无谓推送。
                        val reason = intent?.getStringExtra("reason")
                        if (reason == null || reason == "homekey" || reason == "recentapps") {
                            ensureClockFresh(context)
                        }
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(ACTION_CLOSE_SYSTEM_DIALOGS)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // TextClock 在 Launcher 进程内自走时，只需在电量变化 / 亮屏 / 回桌面时刷新。
        ClockWidgetProvider.updateAll(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        // 每次 start 都按最新偏好应用一次；开关变化通过 ACTION_UPDATE_OVERLAY 触发
        applyOverlay()
        return START_STICKY
    }

    override fun onDestroy() {
        repushHandler.removeCallbacks(repushRunnable)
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
        try {
            unregisterReceiver(screenReceiver)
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
