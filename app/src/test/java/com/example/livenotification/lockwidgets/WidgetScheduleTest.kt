package com.example.livenotification.lockwidgets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * 课程表数据层：解析 / 序列化 / 周次 / 下一节课。
 *
 * 这些是锁屏组件和课程表界面**共用**的逻辑 —— 界面写回去的文本必须还能被
 * 原样解析回来（[format] 和 [parse] 必须是互逆的），否则用户在课程表界面
 * 改一次课，锁屏上的课就会变形。
 */
class WidgetScheduleTest {

    @Test
    fun parseBasicLine() {
        val courses = WidgetSchedule.parse("周一 1-2 高等数学 @A301 全周")
        assertEquals(1, courses.size)
        val c = courses[0]
        assertEquals(1, c.weekday)
        assertEquals(1, c.startPeriod)
        assertEquals(2, c.endPeriod)
        assertEquals("高等数学", c.name)
        assertEquals("A301", c.location)
        assertEquals(WidgetSchedule.WeekRule.All, c.weekRule)
    }

    @Test
    fun parseWeekRules() {
        assertEquals(
            WidgetSchedule.WeekRule.Odd,
            WidgetSchedule.parse("周三 1-2 大学物理 单周")[0].weekRule,
        )
        assertEquals(
            WidgetSchedule.WeekRule.Even,
            WidgetSchedule.parse("周三 1-2 大学物理 双周")[0].weekRule,
        )
        assertEquals(
            WidgetSchedule.WeekRule.Range(3, 8),
            WidgetSchedule.parse("周五 5-6 形势与政策 3-8周")[0].weekRule,
        )
    }

    /** 教务系统那种不连续周次不能退化成区间（否则期末周会凭空多一节课） */
    @Test
    fun discontinuousWeeksAreKept() {
        val rule = WidgetSchedule.parse("周一 5-6 大学体育 1-4,6-17周")[0].weekRule
        assertTrue(rule is WidgetSchedule.WeekRule.Weeks)
        val weeks = (rule as WidgetSchedule.WeekRule.Weeks).weeks
        assertEquals((1..4).toSet() + (6..17).toSet(), weeks)
        assertEquals("1-4,6-17周", WidgetSchedule.encodeWeekRule(rule))
    }

    @Test
    fun formatParseRoundTrip() {
        val text = """
            周一 1-2 高等数学 @A301 全周
            周一 5-6 大学英语 @文科楼B204 全周
            周三 1-2 大学物理 @理科楼C105 单周
            周三 1-2 大学物理习题 @理科楼C105 双周
            周日 9-10 晚自习 1-4,6-17周
            周五 3-4 程序设计 1-8周
        """.trimIndent()
        val first = WidgetSchedule.parse(text)
        assertEquals(6, first.size)

        // format 会按「星期 + 起始节」重排，所以拿排好序的版本比对
        val sorted = first.sortedWith(compareBy({ it.weekday }, { it.startPeriod }))
        val again = WidgetSchedule.parse(WidgetSchedule.format(first))
        assertEquals(sorted, again)
        // 再写一遍必须一模一样（幂等），否则每次进设置页都在改文件
        assertEquals(WidgetSchedule.format(first), WidgetSchedule.format(again))
    }

    @Test
    fun blockHelpers() {
        assertEquals(1, WidgetSchedule.blockIndexOf(1))
        assertEquals(1, WidgetSchedule.blockIndexOf(2))
        assertEquals(3, WidgetSchedule.blockIndexOf(5))
        assertEquals(5, WidgetSchedule.blockIndexOf(10))
        assertEquals(5, WidgetSchedule.blockCount)
        assertEquals("08:10-09:50", WidgetSchedule.blockRangeText(1))
        assertEquals("19:20-21:00", WidgetSchedule.blockRangeText(5))
    }

    /** 2026-09-07 是周一：第 1 周周一上午的课，应该被认成"正在上/下一节" */
    @Test
    fun nextOccurrenceOnMonday() {
        val courses = WidgetSchedule.parse("周一 1-2 高等数学 @A301 全周")
        val monday = Calendar.getInstance().apply {
            set(2026, Calendar.SEPTEMBER, 7, 7, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val occ = WidgetSchedule.next(courses, "2026-09-07", monday)
        assertNotNull(occ)
        assertEquals("高等数学", occ!!.course.name)
        assertEquals(1, occ.blockIndex)
        assertTrue(occ.sameDay)
        assertEquals("08:10", WidgetSchedule.timeText(occ.startAt))
        assertEquals("09:50", WidgetSchedule.timeText(occ.endAt))
    }

    /** 单周课在双周不该出现 */
    @Test
    fun oddWeekCourseSkippedOnEvenWeek() {
        val courses = WidgetSchedule.parse("周一 1-2 大学物理 单周")
        // 2026-09-14 是第 2 周的周一
        val secondMonday = Calendar.getInstance().apply {
            set(2026, Calendar.SEPTEMBER, 14, 7, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val occ = WidgetSchedule.next(courses, "2026-09-07", secondMonday)
        // 第 2 周没有，下一次是第 3 周的周一（09-21）
        assertNotNull(occ)
        assertEquals(21, Calendar.getInstance().apply { timeInMillis = occ!!.startAt }
            .get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun weekIndexNowRespectsTermStart() {
        val monday = Calendar.getInstance().apply {
            set(2026, Calendar.SEPTEMBER, 21, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals(3, WidgetSchedule.weekIndexNow("2026-09-07", monday))
        // 没填学期就不按周次过滤
        assertEquals(0, WidgetSchedule.weekIndexNow("", monday))
    }
}
