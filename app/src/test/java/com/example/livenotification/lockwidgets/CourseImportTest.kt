package com.example.livenotification.lockwidgets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 课表 JSON 导入：教务系统 `arrangedList` 的字段映射。
 *
 * 样例取自真实的教务导出（重庆文理），只截了三条，
 * 覆盖三种周次写法：逐周位图、不连续区间、单周。
 */
class CourseImportTest {

    private val json = """
        {
          "arrangedList": [
            {
              "dayOfWeek": 1,
              "beginSection": 5,
              "endSection": 6,
              "courseName": "大学体育3",
              "placeName": "NA区排球场（田径棚）",
              "campusName": "红河A区",
              "week": "11110111111111111",
              "beginTime": "14:30",
              "endTime": "16:10"
            },
            {
              "dayOfWeek": 3,
              "beginSection": 1,
              "endSection": 2,
              "courseName": "高等数学D1",
              "placeName": "N红河七阶; N红河七阶",
              "weekAndTeachers": "1-4周,6-17周[讲授]/张三"
            },
            {
              "dayOfWeek": 5,
              "beginSection": 7,
              "endSection": 8,
              "courseName": "形势与政策3",
              "placeName": "N知津-B301",
              "week": "00000101010000000"
            },
            {
              "dayOfWeek": null,
              "courseName": "坏数据：缺星期和节次"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun mapsArrangedList() {
        val result = CourseImport.fromJson(json)
        assertEquals(3, result!!.courses.size)
        assertEquals(1, result.skipped)
    }

    @Test
    fun readsWeekBitmap() {
        val first = CourseImport.fromJson(json)!!.courses[0]
        assertEquals(1, first.weekday)
        assertEquals(5, first.startPeriod)
        assertEquals(6, first.endPeriod)
        assertEquals("大学体育3", first.name)
        // 位图 "11110111111111111" -> 第 5 周没课
        val weeks = (first.weekRule as WidgetSchedule.WeekRule.Weeks).weeks
        assertEquals((1..4).toSet() + (6..17).toSet(), weeks)
        assertEquals("1-4,6-17周", WidgetSchedule.encodeWeekRule(first.weekRule))
    }

    @Test
    fun readsNonContiguousTextWeeks() {
        val math = CourseImport.fromJson(json)!!.courses[1]
        assertEquals("1-4,6-17周", WidgetSchedule.encodeWeekRule(math.weekRule))
        // 多个教室用分号分隔，只取第一个
        assertEquals("N红河七阶", math.location)
    }

    @Test
    fun rejectsNonJson() {
        assertNull(CourseImport.fromJson("周一 1-2 高等数学"))
        assertNull(CourseImport.fromJson(""))
    }

    @Test
    fun mergeSkipsDuplicates() {
        val existing = WidgetSchedule.parse("周一 1-2 高等数学 @A301 全周")
        val incoming = WidgetSchedule.parse("周一 1-2 高等数学 @A301 全周\n周二 3-4 线性代数 @A208 全周")
        val (merged, dup) = CourseImport.merge(existing, incoming)
        assertEquals(2, merged.size)
        assertEquals(1, dup)
        assertTrue(merged.any { it.name == "线性代数" })
    }

    @Test
    fun textImportKeepsFormat() {
        val result = CourseImport.fromText("周三 3-4 大学物理实验 @实验楼B区 双周")
        assertEquals(1, result.courses.size)
        assertEquals("双周", WidgetSchedule.encodeWeekRule(result.courses[0].weekRule))
    }

    /**
     * CollegeRescue 自己的存档：一门课带 slots[]，周次是对象。
     * 这条路径同时能带出 term.startDate —— 单双周要靠它算。
     */
    @Test
    fun readsCollegeRescueArchive() {
        val archive = """
            {
              "version": 1,
              "term": { "id": "t1", "name": "2026-2027 第一学期",
                        "startDate": "2026-09-07T00:00:00.000Z", "totalWeeks": 18 },
              "courses": [
                {
                  "id": "c1",
                  "name": "高等数学 A(1)",
                  "teacher": "刘老师",
                  "slots": [
                    { "weekday": 1, "startPeriod": 1, "endPeriod": 2,
                      "location": "博学楼 A302", "weekRule": { "type": "all" } },
                    { "weekday": 3, "startPeriod": 3, "endPeriod": 4,
                      "location": "博学楼 A302", "weekRule": { "type": "odd" } }
                  ]
                },
                {
                  "id": "c2",
                  "name": "大学物理",
                  "slots": [
                    { "weekday": 2, "startPeriod": 3, "endPeriod": 4,
                      "weekRule": { "type": "list", "weeks": [1, 2, 3, 6, 7] } }
                  ]
                }
              ]
            }
        """.trimIndent()

        val result = CourseImport.fromJson(archive)
        assertEquals(3, result!!.courses.size)
        assertEquals("2026-09-07", result.termStart)

        val math = result.courses.filter { it.name == "高等数学 A(1)" }
        assertEquals(2, math.size)
        assertEquals("全周", WidgetSchedule.encodeWeekRule(math[0].weekRule))
        assertEquals("单周", WidgetSchedule.encodeWeekRule(math[1].weekRule))
        assertEquals("博学楼A302", math[0].location)

        val physics = result.courses.first { it.name == "大学物理" }
        assertEquals(WidgetSchedule.WeekRule.Weeks(setOf(1, 2, 3, 6, 7)), physics.weekRule)
        assertEquals("1-3,6-7周", WidgetSchedule.encodeWeekRule(physics.weekRule))
    }
}
