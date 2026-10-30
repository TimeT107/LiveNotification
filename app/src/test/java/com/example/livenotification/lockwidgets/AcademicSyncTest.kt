package com.example.livenotification.lockwidgets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 教务接口响应的解析。
 *
 * 样本按 `getMyScheduleDetail.do` 的真实结构裁剪（字段名、周次位图、地点分号都一样），
 * 目的不是测 JSON 库，而是锁住三件事：
 *   1. 能钻进 `datas.getMyScheduleDetail.arrangedList` 这层壳；
 *   2. 周次位图 `"11110111111111111"` 要变成「第 5 周不上」而不是笼统的全周；
 *   3. `getTermWeeks` 的 startDate 能带出来，否则单双周全错位。
 */
class AcademicSyncTest {

    private fun body() = """
        {"code":"0","datas":{"getMyScheduleDetail":{
          "arrangedList":[
            {"courseName":"[本]大学体育3","placeName":"NA区排球场（田径棚）; NA区排球场",
             "dayOfWeek":2,"beginSection":5,"endSection":6,
             "week":"11110111111111111",
             "weeksAndTeachers":"1-4周,6-17周[讲授]/丁智鹏[主讲]",
             "beginTime":"14:30","endTime":"16:10"},
            {"courseName":"[实]数字逻辑电路","placeName":"N格致-B302",
             "dayOfWeek":4,"beginSection":1,"endSection":2,
             "week":"11111111111111111",
             "weeksAndTeachers":"1-17周[实验]/邹永康[主讲]"}
          ],
          "notArrangeList":[{"courseName":"毕业设计","dayOfWeek":null,"beginSection":null}]
        }}}
    """.trimIndent()

    private fun captured() = """
        [
          {"url":"https://jwfw.cqwu.edu.cn/jwapp/sys/kbbpapp/api/schoolCalendar/getTermWeeks.do",
           "body":"{\"datas\":{\"getTermWeeks\":[{\"startDate\":\"2026-09-07 00:00:00\",\"term\":\"2026-2027-1\"}]}}"},
          {"url":"https://jwfw.cqwu.edu.cn/jwapp/sys/kbapp/api/wdkbcx/getMyScheduleDetail.do",
           "body":${org.json.JSONObject.quote(body())}}
        ]
    """.trimIndent()

    /** 真实回传格式（COLLECT_JS）：{url, captured:[...]}，顶层是对象不是数组 */
    private fun capturedReal() = """
        {"url":"https://jwfw.cqwu.edu.cn/jwapp/sys/homeapp/home/index.html#/wdkbxx",
         "captured":[
           {"url":"https://jwfw.cqwu.edu.cn/jwapp/sys/kbapp/api/wdkbcx/getMyScheduleDetail.do",
            "body":${org.json.JSONObject.quote(body())}}
         ]}
    """.trimIndent()

    @Test
    fun parsesArrangedListAndTerm() {
        val snapshot = AcademicSync.parse(captured())
        assertNotNull(snapshot)
        val courses = snapshot!!.courses

        // 两条已排课；notArrangeList 里没时间的课不该出现
        assertEquals(2, courses.size)
        assertEquals("2026-09-07", snapshot.termStart)

        val sport = courses.first { it.name.contains("大学体育") }
        // [本] 前缀要去掉
        assertEquals("大学体育3", sport.name)
        assertEquals(2, sport.weekday)
        assertEquals(5, sport.startPeriod)
        assertEquals(6, sport.endPeriod)
        // 地点只留第一段
        assertEquals("NA区排球场（田径棚）", sport.location)
        // 第 5 周没课
        assertTrue(sport.weekRule is WidgetSchedule.WeekRule.Weeks)
        assertTrue(!WidgetSchedule.matchesWeek(sport.weekRule, 5))
        assertTrue(WidgetSchedule.matchesWeek(sport.weekRule, 6))

        // [实] 转成「（实验）」
        val lab = courses.first { it.name.contains("数字逻辑") }
        assertEquals("数字逻辑电路（实验）", lab.name)
        assertEquals(WidgetSchedule.WeekRule.All, lab.weekRule)

        // 老师从 weeksAndTeachers 提取
        assertEquals("丁智鹏", sport.teacher)
        assertEquals("邹永康", lab.teacher)
    }

    @Test
    fun returnsNullWhenNothingCaptured() {
        assertNull(AcademicSync.parse("[]"))
        assertNull(AcademicSync.parse(""))
        assertNull(AcademicSync.parse("[{\"url\":\"x\",\"body\":\"{}\"}]"))
    }

    @Test
    fun parsesRealCollectFormat() {
        // 真实回传是 {url, captured:[...]} 对象壳，必须也能解析出课表
        val snapshot = AcademicSync.parse(capturedReal())
        assertNotNull(snapshot)
        assertEquals(2, snapshot!!.courses.size)
    }

    /** 接口抓不到时，domText 兜底：从课表 DOM 卡片提取的文本行 */
    private fun capturedDomOnly(): String {
        val domText = "周一 08:10-09:50 [本]大学英语A3032班 @N知津-A101 #亢莉\n" +
            "周二 19:20-21:55 [本][实]大学物理实验C @N格术-B512 #王东"
        return "{\"url\":\"https://jwfw.cqwu.edu.cn/jwapp/sys/homeapp/home/index.html#/\"," +
            "\"captured\":[]," +
            "\"domText\":${org.json.JSONObject.quote(domText)}}"
    }

    @Test
    fun parsesDomTextFallback() {
        val snapshot = AcademicSync.parse(capturedDomOnly())
        assertNotNull(snapshot)
        val courses = snapshot!!.courses
        assertEquals(2, courses.size)

        val eng = courses.first { it.name.contains("大学英语") }
        assertEquals(1, eng.weekday)
        assertEquals(1, eng.startPeriod)   // 08:10 -> 第1节
        assertEquals(2, eng.endPeriod)     // 09:50 -> 第2节
        assertEquals("N知津-A101", eng.location)
        assertEquals("亢莉", eng.teacher)

        val lab = courses.first { it.name.contains("大学物理实验") }
        assertEquals(2, lab.weekday)
        assertEquals(9, lab.startPeriod)   // 19:20 -> 第9节
        assertEquals(10, lab.endPeriod)    // 21:55 -> 第10节（含实验3小节，落到大课5）
        assertEquals("王东", lab.teacher)
    }
}
