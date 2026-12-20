// SPDX-License-Identifier: Apache-2.0
package org.prismengine.studio

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.provider.AlarmClock
import android.text.format.DateFormat
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import java.io.File
import java.util.Calendar
import org.json.JSONObject
import org.prismengine.runtime.PrismSystemConfig

/**
 * 4x2 desktop clock widget driven by Prism's `system.clock_widget.v1` channel
 * (`/data/system/prism/active/clock_widget/config.json`).
 *
 * When the active theme provides custom background artwork and digit sprites (e.g. Nekoha Shizuku),
 * the widget composites them cleanly at the declared normalized coordinates and refreshes every
 * minute. When no `clock_widget` spec is staged (or `safe_mode.flag` is present), it falls back to
 * a clean native `TextClock` view so the widget is always legible and zero-overhead.
 */
class PrismClockWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            PrismSystemConfig.ACTION_THEME_CHANGED,
            ACTION_TICK,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_DATE_CHANGED,
            -> {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, PrismClockWidgetProvider::class.java))
                if (ids.isNotEmpty()) {
                    updateWidgets(context, manager, ids)
                }
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onDisabled(context: Context) {
        cancelTick(context)
    }

    private fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val spec = loadStagedSpec()
        val hasSpriteClock = spec != null && (spec.background != null || spec.digits.isNotEmpty())
        val rendered = if (hasSpriteClock) renderSpriteClock(context, spec!!) else null

        val clockClickIntent = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val clickPending = PendingIntent.getActivity(
            context,
            0,
            clockClickIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        for (id in ids) {
            val views = RemoteViews(context.packageName, R.layout.prism_clock_widget)
            views.setOnClickPendingIntent(R.id.prism_clock_root, clickPending)
            if (rendered != null) {
                views.setViewVisibility(R.id.prism_clock_canvas, View.VISIBLE)
                views.setViewVisibility(R.id.prism_clock_fallback, View.GONE)
                views.setImageViewBitmap(R.id.prism_clock_canvas, rendered)
            } else {
                views.setViewVisibility(R.id.prism_clock_canvas, View.GONE)
                views.setViewVisibility(R.id.prism_clock_fallback, View.VISIBLE)
                spec?.textColor?.let { views.setTextColor(R.id.prism_clock_fallback, it) }
            }
            manager.updateAppWidget(id, views)
        }

        if (rendered != null) {
            scheduleNextMinuteTick(context)
        } else {
            cancelTick(context)
        }
    }

    private data class StagedWidgetSpec(
        val background: File?,
        val digits: Map<String, File>,
        val textColor: Int?,
        val centerX: Float,
        val centerY: Float,
        val digitHeightFrac: Float,
    )

    private fun loadStagedSpec(): StagedWidgetSpec? {
        val root = File(PrismSystemConfig.SYSTEM_ACTIVE_DIR)
        if (File(root, PrismSystemConfig.SAFE_MODE_FLAG_FILE).exists()) return null
        val dir = File(File(root, "active"), "clock_widget")
        val cfg = File(dir, "config.json")
        if (!cfg.isFile) return null
        return runCatching {
            val json = JSONObject(cfg.readText())
            fun staged(path: String?): File? {
                if (path.isNullOrBlank()) return null
                val f = File(dir, path.substringAfterLast('/'))
                return f.takeIf { it.isFile }
            }
            val digits = linkedMapOf<String, File>()
            json.optJSONObject("digitImages")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    staged(obj.optString(k))?.let { digits[k] = it }
                }
            }
            val colorStr = json.optString("textColor", "").takeIf { it.startsWith("#") }
            val parsedColor = colorStr?.let { runCatching { Color.parseColor(it) }.getOrNull() }
            StagedWidgetSpec(
                background = staged(json.optString("background", "")),
                digits = digits,
                textColor = parsedColor,
                centerX = json.optDouble("clockCenterXFraction", 0.27).toFloat().coerceIn(0.05f, 0.95f),
                centerY = json.optDouble("clockCenterYFraction", 0.49).toFloat().coerceIn(0.10f, 0.90f),
                digitHeightFrac = json.optDouble("digitHeightFraction", 0.26).toFloat().coerceIn(0.12f, 0.60f),
            )
        }.onFailure {
            Log.w(TAG, "Failed to parse staged clock_widget config", it)
        }.getOrNull()
    }

    private fun renderSpriteClock(context: Context, spec: StagedWidgetSpec): Bitmap? {
        val bg = spec.background?.let { BitmapFactory.decodeFile(it.absolutePath) }
        val width = (bg?.width ?: 1024).coerceIn(480, 1280)
        val height = (bg?.height ?: 464).coerceIn(220, 640)
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (bg != null) {
            canvas.drawBitmap(bg, null, Rect(0, 0, width, height), paint)
            bg.recycle()
        }

        val cal = Calendar.getInstance()
        val is24 = DateFormat.is24HourFormat(context)
        val rawHour = if (is24) cal.get(Calendar.HOUR_OF_DAY) else {
            val h = cal.get(Calendar.HOUR)
            if (h == 0) 12 else h
        }
        val minute = cal.get(Calendar.MINUTE)
        val tokens = listOf(
            (rawHour / 10).toString(),
            (rawHour % 10).toString(),
            "colon",
            (minute / 10).toString(),
            (minute % 10).toString(),
        )

        val targetH = height * spec.digitHeightFrac
        val decoded = tokens.map { key ->
            spec.digits[key]?.let { BitmapFactory.decodeFile(it.absolutePath) }
        }
        if (decoded.all { it != null }) {
            val spacing = targetH * 0.06f
            val widths = decoded.map { bmp ->
                val b = bmp!!
                targetH * (b.width.toFloat() / b.height.coerceAtLeast(1).toFloat())
            }
            val totalW = widths.sum() + spacing * (widths.size - 1)
            var x = width * spec.centerX - totalW / 2f
            val top = height * spec.centerY - targetH / 2f
            decoded.forEachIndexed { idx, bmp ->
                val w = widths[idx]
                canvas.drawBitmap(bmp!!, null, RectF(x, top, x + w, top + targetH), paint)
                x += w + spacing
                bmp.recycle()
            }
        } else {
            decoded.forEach { it?.recycle() }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = spec.textColor ?: Color.parseColor("#FF82C0F9")
                textSize = targetH * 0.92f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            val text = String.format("%02d:%02d", rawHour, minute)
            val fm = textPaint.fontMetrics
            val baseline = height * spec.centerY - (fm.ascent + fm.descent) / 2f
            canvas.drawText(text, width * spec.centerX, baseline, textPaint)
        }
        return out
    }

    private fun scheduleNextMinuteTick(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val cal = Calendar.getInstance().apply {
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 1)
        }
        val pi = tickPendingIntent(context)
        val exactScheduled = if (alarm.canScheduleExactAlarms()) {
            runCatching {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC, cal.timeInMillis, pi)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!exactScheduled) {
            alarm.set(AlarmManager.RTC, cal.timeInMillis, pi)
        }
    }

    private fun cancelTick(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(tickPendingIntent(context))
    }

    private fun tickPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PrismClockWidgetProvider::class.java).apply { action = ACTION_TICK }
        return PendingIntent.getBroadcast(
            context,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val TAG = "PrismClockWidget"
        private const val ACTION_TICK = "org.prismengine.studio.action.CLOCK_WIDGET_TICK"
    }
}
