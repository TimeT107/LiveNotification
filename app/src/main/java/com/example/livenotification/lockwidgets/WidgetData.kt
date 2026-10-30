package com.example.livenotification.lockwidgets

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 小组件展示的数据快照。第一步只接三类**真实**数据：电量、日期、下一个闹钟。
 *
 * 都在 SystemUI 进程里直接读，不需要跨进程、不需要额外权限：
 *  - 电量走 ACTION_BATTERY_CHANGED 的 sticky intent；
 *  - 闹钟走 AlarmManager.getNextAlarmClock()（SystemUI 是 system uid，能读）。
 */
class WidgetData(
    val batteryLevel: Float = 1f,
    val charging: Boolean = false,
    val nextAlarmAt: Long = -1L,
    val weekday: String = "",
    val monthDay: String = "",
    val dayNumber: String = ""
) {

    val hasAlarm: Boolean get() = nextAlarmAt > 0L

    /** 下一个闹钟的文案，如「明天 07:30」 */
    fun alarmText(): String {
        if (!hasAlarm) return "未设置"
        val alarm = Calendar.getInstance().apply { timeInMillis = nextAlarmAt }
        val now = Calendar.getInstance()
        val day = when {
            sameDay(alarm, now) -> "今天"
            sameDay(alarm, Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }) -> "明天"
            else -> SimpleDateFormat("E", Locale.SIMPLIFIED_CHINESE).format(alarm.time)
        }
        val time = SimpleDateFormat("HH:mm", Locale.SIMPLIFIED_CHINESE).format(alarm.time)
        return "$day $time"
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    companion object {
        private val WEEKDAYS = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

        fun read(ctx: Context): WidgetData {
            var level = 1f
            var charging = false
            runCatching {
                val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (intent != null) {
                    val lv = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    if (lv >= 0 && scale > 0) level = (lv.toFloat() / scale).coerceIn(0f, 1f)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                }
            }

            var alarmAt = -1L
            runCatching {
                val am = ctx.getSystemService(AlarmManager::class.java)
                alarmAt = am?.nextAlarmClock?.triggerTime ?: -1L
            }

            val now = Calendar.getInstance()
            val zh = Locale.SIMPLIFIED_CHINESE
            return WidgetData(
                batteryLevel = level,
                charging = charging,
                nextAlarmAt = alarmAt,
                weekday = WEEKDAYS[Math.floorMod(now.get(Calendar.DAY_OF_WEEK) - 1, 7)],
                monthDay = SimpleDateFormat("M月", zh).format(now.time),
                dayNumber = SimpleDateFormat("d", zh).format(now.time)
            )
        }
    }
}
