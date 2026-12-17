package com.powerbox.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject

/**
 * PowerBox 快递桌面小组件（2x2）。
 *
 * 展示最多 3 条待取快递（1 条主卡 + 2 条次卡）：
 * - 点击小组件主体 → 打开 PowerBox 快递管理页；
 * - 点击来源标签 → 直接跳转对应电商 App（DeepLink 优先，失败降级主界面，未安装兜底进快递页）。
 */
class ExpressWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val PREFS_NAME = "powerbox_prefs"
        private const val KEY_EXPRESS_ITEMS = "express_widget_items"
        private const val ACTION_EXPRESS = "com.powerbox.app.SHORTCUT_EXPRESS"
        private const val ACTION_OPEN_SOURCE = "com.powerbox.app.ACTION_EXPRESS_WIDGET_OPEN_SOURCE"
        private const val EXTRA_PACKAGE_NAME = "extra_package_name"
        private const val EXTRA_DEEP_LINK = "extra_deep_link"

        /**
         * 同步 Dart 侧推送的待取快递摘要列表（JSON 数组字符串）并刷新桌面小组件。
         */
        fun syncEntries(context: Context, itemsJson: String) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_EXPRESS_ITEMS, itemsJson).apply()
            updateAll(context)
        }

        /**
         * 刷新所有快递桌面小组件。
         */
        fun updateAll(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, ExpressWidgetProvider::class.java)
            val ids = appWidgetManager.getAppWidgetIds(component)
            if (ids.isEmpty()) return

            val items = loadItems(context)
            ids.forEach { updateWidget(context, appWidgetManager, it, items) }
        }

        private fun loadItems(context: Context): List<ExpressWidgetItem> {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_EXPRESS_ITEMS, null) ?: return emptyList()
            val result = mutableListOf<ExpressWidgetItem>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    result.add(
                        ExpressWidgetItem(
                            code = obj.optString("code", ""),
                            name = obj.optString("name", ""),
                            station = obj.optString("station", ""),
                            source = obj.optString("source", ""),
                            packageName = obj.optString("packageName", ""),
                            deepLink = obj.optString("deepLink", ""),
                        )
                    )
                }
            } catch (_: Exception) {
                return emptyList()
            }
            return result
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            items: List<ExpressWidgetItem>,
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_express)

            // 点击整个小组件 → 打开 PowerBox 快递管理页
            views.setOnClickPendingIntent(
                R.id.widget_express_root,
                openExpressPagePendingIntent(context),
            )

            views.setTextViewText(R.id.express_widget_count, items.size.toString())

            if (items.isEmpty()) {
                views.setViewVisibility(R.id.express_empty_container, View.VISIBLE)
                views.setViewVisibility(R.id.express_primary_container, View.GONE)
                views.setViewVisibility(R.id.express_divider, View.GONE)
                views.setViewVisibility(R.id.express_item_1, View.GONE)
                views.setViewVisibility(R.id.express_item_2, View.GONE)
                // 主卡容器外还有两个独立控件也要隐藏：驿站文字（express_primary_station
                // 不在主卡容器里，漏隐藏会遗留上次更新的驿站名，如"兔喜"）和
                // 多条模式的主卡取件码（express_primary_code_single，同样在容器外）
                views.setViewVisibility(R.id.express_primary_station, View.GONE)
                views.setViewVisibility(R.id.express_primary_code_single, View.GONE)
                manager.updateAppWidget(appWidgetId, views)
                return
            }

            views.setViewVisibility(R.id.express_empty_container, View.GONE)
            views.setViewVisibility(R.id.express_primary_container, View.VISIBLE)

            // 单条数据：数字放大、允许两行显示（第一行最多 4 字符，超出换行）、
            // 隐藏来源跳转标签（避免数字被截断），驿站等信息保持在底部；
            // 多条数据：维持原紧凑逻辑。
            // 字号按取件码长度自适应：短的用大字号，长的缩小，避免底部被截断。
            // 注意：只能用标准 action（setTextViewText / setViewVisibility /
            // setTextViewTextSize）。原先用 setInt("setMaxLines") 反射切换行数，
            // 澎湃OS 4 桌面对反射类 action 兼容性差（时钟组件真机验证会被丢弃），
            // 可能导致整包更新不生效——表现为增删数据后小组件迟迟不刷新；
            // 现改为两个 maxLines 固定的 TextView 靠可见性切换（见布局文件注释）。
            val single = items.size == 1
            val first = items[0]
            val primaryText = first.code.ifBlank { first.name.ifBlank { "未填写取件码" } }

            if (single) {
                // 主卡（第 1 条）：单条时按每行 4 字符强制换行，两条大字并排展示
                views.setViewVisibility(R.id.express_primary_code, View.VISIBLE)
                views.setViewVisibility(R.id.express_primary_code_single, View.GONE)
                views.setTextViewText(R.id.express_primary_code, wrapCodeLines(primaryText))
                views.setTextViewTextSize(
                    R.id.express_primary_code,
                    android.util.TypedValue.COMPLEX_UNIT_SP,
                    adaptiveSingleCodeSize(primaryText),
                )
            } else {
                // 多条模式：24sp 单行（字号/行数固定在 XML 里，无需运行时反射设置）
                views.setViewVisibility(R.id.express_primary_code, View.GONE)
                views.setViewVisibility(R.id.express_primary_code_single, View.VISIBLE)
                views.setTextViewText(R.id.express_primary_code_single, primaryText)
            }
            views.setTextViewText(R.id.express_primary_station, first.subtitle())
            views.setViewVisibility(
                R.id.express_primary_station,
                View.VISIBLE,
            )
            // 小组件中不再显示来源跳转标签，避免数字被截断
            views.setViewVisibility(R.id.express_primary_source, View.GONE)

            // 分割线与次卡
            val hasMore = items.size > 1
            views.setViewVisibility(R.id.express_divider, if (hasMore) View.VISIBLE else View.GONE)

            if (items.size >= 2) {
                val second = items[1]
                views.setViewVisibility(R.id.express_item_1, View.VISIBLE)
                views.setTextViewText(R.id.express_item_1_code, second.code.ifBlank { second.name })
                views.setTextViewText(R.id.express_item_1_station, second.subtitle())
                views.setViewVisibility(R.id.express_item_1_source, View.GONE)
            } else {
                views.setViewVisibility(R.id.express_item_1, View.GONE)
            }

            if (items.size >= 3) {
                val third = items[2]
                views.setViewVisibility(R.id.express_item_2, View.VISIBLE)
                views.setTextViewText(R.id.express_item_2_code, third.code.ifBlank { third.name })
                views.setTextViewText(R.id.express_item_2_station, third.subtitle())
                views.setViewVisibility(R.id.express_item_2_source, View.GONE)
            } else {
                views.setViewVisibility(R.id.express_item_2, View.GONE)
            }

            manager.updateAppWidget(appWidgetId, views)
        }

        /**
         * 单条数据时按内容长度自适应字号，保证两行内完整显示、不截断底部：
         * - 4 字符及以内：36sp 单行大字；
         * - 5-8 字符：32sp，两行（第一行 4 字符）；
         * - 9-12 字符：26sp；
         * - 更长：22sp，接近多条模式的紧凑字号。
         */
        private fun adaptiveSingleCodeSize(text: String): Float {
            return when (text.length) {
                in 0..4 -> 36f
                in 5..8 -> 32f
                in 9..12 -> 26f
                else -> 22f
            }
        }

        /**
         * 单条数据时在每 4 个字符后插入换行（第一行最多 4 字符），
         * 让「8-2-3012」这类长取件码按「8-2-」/「3012」两行展示。
         * 仅在 5-8 字符（刚好两行放得下）时换行；更长的码保持单行小字号，
         * 避免 3 行内容被 maxLines=2 截断。
         */
        private fun wrapCodeLines(text: String, perLine: Int = 4): String {
            if (text.length <= perLine || text.length > perLine * 2) return text
            return text.chunked(perLine).joinToString("\n")
        }

        private fun openExpressPagePendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_EXPRESS
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                200,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_OPEN_SOURCE) {
            val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)?.trim().orEmpty()
            val link = intent.getStringExtra(EXTRA_DEEP_LINK)?.trim().orEmpty()
            val launched = launchSourceApp(context, pkg, link)
            if (!launched) {
                // 未安装或跳转失败时兜底打开 PowerBox 快递页
                val fallback = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_EXPRESS
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                try {
                    context.startActivity(fallback)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun launchSourceApp(context: Context, packageName: String, deepLink: String): Boolean {
        if (packageName.isEmpty()) return false

        if (deepLink.isNotEmpty()) {
            try {
                val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (viewIntent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(viewIntent)
                    return true
                }
            } catch (_: Exception) {
            }
        }

        try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                return true
            }
        } catch (_: Exception) {
        }

        return false
    }

    private data class ExpressWidgetItem(
        val code: String,
        val name: String,
        val station: String,
        val source: String,
        val packageName: String,
        val deepLink: String,
    ) {
        fun subtitle(): String {
            val parts = listOf(name.trim(), station.trim()).filter { it.isNotEmpty() }
            return if (parts.isNotEmpty()) parts.joinToString(" · ") else "待取件"
        }
    }
}
