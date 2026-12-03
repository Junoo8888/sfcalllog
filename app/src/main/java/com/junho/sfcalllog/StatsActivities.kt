package com.junho.sfcalllog

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlin.math.ceil

/** 세포 기준 활동 데이터 (콜 과업 + 내가 만든 옵티 = 어레인지) */
object SalesStats {
    private val KST = ZoneId.of("Asia/Seoul")

    /** 콜 1건: 날짜 + 고객 키(리드/연락처 단위) */
    data class Act(val date: LocalDate, val key: String)

    data class Data(val acts: List<Act>, val arranges: List<LocalDate>, val loadedAt: Long)

    @Volatile private var cache: Data? = null

    private fun toDate(iso: String): LocalDate? = try {
        Instant.parse(iso.replace("+0000", "Z").let { if (it.length > 20 && it[19] == '.') it else it }).atZone(KST).toLocalDate()
    } catch (_: Exception) {
        try { java.time.OffsetDateTime.parse(iso, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")).atZoneSameInstant(KST).toLocalDate() } catch (_: Exception) { null }
    }

    /** 최근 약 4개월치를 세포에서 읽음 (5분간 캐시) */
    fun load(ctx: Context, force: Boolean = false): Data {
        cache?.let { if (!force && System.currentTimeMillis() - it.loadedAt < 5 * 60_000) return it }
        val sf = SalesforceClient(ctx)
        val me = sf.myUserId()
        if (me.isEmpty()) throw IllegalStateException("세일즈포스 사용자 정보를 못 읽었어요. 다시 로그인해주세요.")
        val acts = sf.queryAll(
            "SELECT Id, CreatedDate, WhoId, WhatId FROM Task WHERE OwnerId = '$me' AND TaskSubtype = 'Call' " +
                "AND CreatedDate = LAST_N_DAYS:130 ORDER BY CreatedDate"
        ).mapNotNull { o ->
            val d = toDate(o.optStr("CreatedDate")) ?: return@mapNotNull null
            val key = o.optStr("WhoId").ifBlank { o.optStr("WhatId").ifBlank { o.optStr("Id") } }
            Act(d, key)
        }
        val arr = sf.queryAll(
            "SELECT CreatedDate FROM Opportunity WHERE CreatedById = '$me' AND CreatedDate = LAST_N_DAYS:130"
        ).mapNotNull { toDate(it.optStr("CreatedDate")) }
        return Data(acts, arr, System.currentTimeMillis()).also { cache = it }
    }

    fun today(): LocalDate = LocalDate.now(KST)

    fun businessDaysBetween(from: LocalDate, toInclusive: LocalDate): Int {
        var n = 0
        var d = from
        while (!d.isAfter(toInclusive)) {
            if (d.dayOfWeek != DayOfWeek.SATURDAY && d.dayOfWeek != DayOfWeek.SUNDAY) n++
            d = d.plusDays(1)
        }
        return n
    }

    /** 기간 안의 활동 수 / 유니크 고객 수 / 어레인지 수 */
    fun range(d: Data, from: LocalDate, to: LocalDate): Triple<Int, Int, Int> {
        val a = d.acts.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
        val arr = d.arranges.count { !it.isBefore(from) && !it.isAfter(to) }
        return Triple(a.size, a.map { it.key }.distinct().size, arr)
    }
}

/** 콜 캘린더: 일·주·월 활동량과 유니크 고객 수 */
class CallCalendarActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var month: YearMonth = YearMonth.now(ZoneId.of("Asia/Seoul"))
    private var data: SalesStats.Data? = null
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        content = Ui.vbox(this, 16)
        scroll.addView(content)
        setContentView(scroll)
        load(false)
    }

    private fun load(force: Boolean) {
        content.removeAllViews()
        content.addView(Ui.text(this, "콜 캘린더", 24f, Ui.TEXT, bold = true))
        content.addView(Ui.text(this, "세일즈포스에서 불러오는 중…", 14f, Ui.SUB), Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
        io.execute {
            try {
                val d = SalesStats.load(this, force)
                runOnUiThread { data = d; render() }
            } catch (e: Exception) {
                runOnUiThread {
                    content.addView(Ui.text(this, "불러오기 실패: ${e.message}", 14f, Ui.RED), Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
                }
            }
        }
    }

    private fun statLine(label: String, t: Triple<Int, Int, Int>): View {
        val row = Ui.hbox(this).apply {
            background = Ui.rounded(this@CallCalendarActivity, 0xFFF9FAFB.toInt(), 12, 0xFFE5E8EB.toInt())
            setPadding(Ui.dp(this@CallCalendarActivity, 14), Ui.dp(this@CallCalendarActivity, 12), Ui.dp(this@CallCalendarActivity, 14), Ui.dp(this@CallCalendarActivity, 12))
        }
        row.addView(Ui.text(this, label, 14f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        row.addView(Ui.text(this, "활동 ${t.first} · 유니크 ${t.second}" + (if (t.third > 0) " · 🗓${t.third}" else ""), 14f, Ui.TEXT))
        return row
    }

    private fun render() {
        val d = data ?: return
        val c = this
        content.removeAllViews()
        val head = Ui.hbox(c)
        head.addView(Ui.text(c, "콜 캘린더", 24f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        head.addView(Ui.chip(c, "새로고침") { load(true) })
        content.addView(head)
        content.addView(Ui.text(c, "세포 콜 과업 기준 · 유니크 = 리드/연락처 단위 · 🗓 = 내가 만든 옵티(어레인지)", 12f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))

        val today = SalesStats.today()
        val weekStart = today.with(DayOfWeek.MONDAY)
        content.addView(statLine("오늘", SalesStats.range(d, today, today)), Ui.lp(c, Ui.MATCH, Ui.WRAP, 14))
        content.addView(statLine("이번 주", SalesStats.range(d, weekStart, today)), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        content.addView(statLine("이번 달", SalesStats.range(d, today.withDayOfMonth(1), today)), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

        // 월 이동
        val nav = Ui.hbox(c)
        nav.addView(Ui.chip(c, "◀") { month = month.minusMonths(1); render() })
        nav.addView(Ui.text(c, "${month.year}년 ${month.monthValue}월", 18f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        nav.addView(Ui.chip(c, "▶") { month = month.plusMonths(1); render() })
        content.addView(nav, Ui.lp(c, Ui.MATCH, Ui.WRAP, 22))

        // 요일 헤더 (월~일)
        val week = Ui.hbox(c)
        listOf("월", "화", "수", "목", "금", "토", "일").forEach {
            week.addView(Ui.text(c, it, 12f, Ui.SUB, bold = true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }
        content.addView(week, Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))

        val byDay = d.acts.groupBy { it.date }
        val arrByDay = d.arranges.groupingBy { it }.eachCount()
        var cursor = month.atDay(1).with(DayOfWeek.MONDAY)
        val last = month.atEndOfMonth()
        while (!cursor.isAfter(last)) {
            val row = Ui.hbox(c)
            for (i in 0 until 7) {
                val day = cursor.plusDays(i.toLong())
                val inMonth = day.monthValue == month.monthValue
                val acts = byDay[day].orEmpty()
                val cell = Ui.vbox(c).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 6))
                    val bg = when {
                        day == today -> 0xFFE8F3FF.toInt()
                        acts.isNotEmpty() && inMonth -> 0xFFF9FAFB.toInt()
                        else -> 0xFFFFFFFF.toInt()
                    }
                    background = Ui.rounded(c, bg, 8)
                }
                cell.addView(Ui.text(c, if (inMonth) "${day.dayOfMonth}" else "", 12f, if (day == today) Ui.BLUE else Ui.SUB, bold = day == today)
                    .apply { gravity = Gravity.CENTER })
                if (inMonth && acts.isNotEmpty()) {
                    cell.addView(Ui.text(c, "${acts.size}", 14f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER })
                    cell.addView(Ui.text(c, "유${acts.map { it.key }.distinct().size}", 10f, Ui.SUB).apply { gravity = Gravity.CENTER })
                }
                if (inMonth && (arrByDay[day] ?: 0) > 0) {
                    cell.addView(Ui.text(c, "🗓${arrByDay[day]}", 10f, 0xFFB26B00.toInt()).apply { gravity = Gravity.CENTER })
                }
                row.addView(cell, LinearLayout.LayoutParams(0, Ui.dp(c, 72), 1f).apply { setMargins(Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2)) })
            }
            content.addView(row, Ui.lp(c, Ui.MATCH, Ui.WRAP, 0))
            cursor = cursor.plusWeeks(1)
        }
        content.addView(Ui.text(c, "칸: 활동 수 / 유 = 유니크 고객 수", 11f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

        // 주차별 + 월 합계
        content.addView(Ui.text(c, "${month.monthValue}월 주차별", 16f, Ui.TEXT, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 20))
        var ws = month.atDay(1).with(DayOfWeek.MONDAY)
        val fmt = DateTimeFormatter.ofPattern("M/d")
        while (!ws.isAfter(last)) {
            val from = if (ws.isBefore(month.atDay(1))) month.atDay(1) else ws
            val to = ws.plusDays(6).let { if (it.isAfter(last)) last else it }
            content.addView(statLine("${from.format(fmt)}~${to.format(fmt)}", SalesStats.range(d, from, to)), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
            ws = ws.plusWeeks(1)
        }
        content.addView(statLine("${month.monthValue}월 전체", SalesStats.range(d, month.atDay(1), last)), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
        if (month.atDay(1).isBefore(today.minusDays(125))) {
            content.addView(Ui.text(c, "※ 최근 약 4개월치만 불러와요.", 11f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        }
    }
}

/** 목표 달성: 월 어레인지 목표 → 최근 8주 전환율로 필요한 유니크·활동량 역산 */
class GoalActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        content = Ui.vbox(this, 20)
        scroll.addView(content)
        setContentView(scroll)
        load(false)
    }

    private fun load(force: Boolean) {
        content.removeAllViews()
        content.addView(Ui.text(this, "목표 달성", 24f, Ui.TEXT, bold = true))
        content.addView(Ui.text(this, "세일즈포스에서 불러오는 중…", 14f, Ui.SUB), Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
        io.execute {
            try {
                val d = SalesStats.load(this, force)
                runOnUiThread { render(d) }
            } catch (e: Exception) {
                runOnUiThread { content.addView(Ui.text(this, "불러오기 실패: ${e.message}", 14f, Ui.RED), Ui.lp(this, Ui.MATCH, Ui.WRAP, 8)) }
            }
        }
    }

    private fun card(title: String): LinearLayout {
        val box = Ui.vbox(this, 16).apply { background = Ui.rounded(this@GoalActivity, 0xFFF9FAFB.toInt(), 16, 0xFFE5E8EB.toInt()) }
        box.addView(Ui.text(this, title, 16f, Ui.TEXT, bold = true))
        content.addView(box, Ui.lp(this, Ui.MATCH, Ui.WRAP, 16))
        return box
    }

    private fun bar(parent: LinearLayout, label: String, now: Int, target: Int) {
        val row = Ui.hbox(this)
        row.addView(Ui.text(this, label, 14f, Ui.TEXT), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        val done = target > 0 && now >= target
        row.addView(Ui.text(this, "$now / $target" + if (done) " ✓" else "", 14f, if (done) Ui.GREEN else Ui.TEXT, bold = true))
        parent.addView(row, Ui.lp(this, Ui.MATCH, Ui.WRAP, 10))
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxOf(target, 1)
            progress = minOf(now, max)
        }
        parent.addView(pb, Ui.lp(this, Ui.MATCH, Ui.dp(this, 10), 4))
    }

    private fun render(d: SalesStats.Data) {
        val c = this
        val prefs = Prefs(c)
        content.removeAllViews()
        val head = Ui.hbox(c)
        head.addView(Ui.text(c, "목표 달성", 24f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        head.addView(Ui.chip(c, "새로고침") { load(true) })
        content.addView(head)

        // 목표 입력
        val goalRow = Ui.hbox(c)
        val goalInput = EditText(c).apply {
            hint = "월 어레인지 목표 (건)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(if (prefs.monthlyArrangeGoal > 0) prefs.monthlyArrangeGoal.toString() else "")
            background = Ui.rounded(c, Ui.GRAY_BG, 12)
            setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12))
        }
        goalRow.addView(goalInput, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        goalRow.addView(Ui.button(c, "저장") {
            prefs.monthlyArrangeGoal = goalInput.text.toString().toIntOrNull() ?: 0
            render(d)
        }, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 48)).apply { leftMargin = Ui.dp(c, 8) })
        content.addView(goalRow, Ui.lp(c, Ui.MATCH, Ui.WRAP, 14))

        val today = SalesStats.today()
        val monthStart = today.withDayOfMonth(1)
        val monthEnd = today.withDayOfMonth(today.lengthOfMonth())
        val (mAct, mUniq, mArr) = SalesStats.range(d, monthStart, today)
        val (tAct, tUniq, _) = SalesStats.range(d, today, today)

        // 최근 8주 기준 전환율
        val (bAct, bUniq, bArr) = SalesStats.range(d, today.minusDays(56), today.minusDays(1))
        val goal = prefs.monthlyArrangeGoal

        val now = card("이번 달 현황 (${today.monthValue}월)")
        bar(now, "어레인지", mArr, goal)
        now.addView(Ui.text(c, "활동 $mAct · 유니크 $mUniq", 14f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))

        val base = card("최근 8주 내 전환율")
        if (bArr == 0 || bUniq == 0) {
            base.addView(Ui.text(c, "최근 8주 어레인지 기록이 없어 계산할 수 없어요.", 14f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
            return
        }
        val uniqPerArr = bUniq.toDouble() / bArr
        val actPerUniq = bAct.toDouble() / bUniq
        base.addView(Ui.text(c, "유니크 ${bUniq}곳 → 어레인지 ${bArr}건 (${"%.1f".format(bArr * 100.0 / bUniq)}%)\n" +
            "어레인지 1건 = 유니크 약 ${"%.0f".format(uniqPerArr)}곳 = 활동 약 ${"%.0f".format(uniqPerArr * actPerUniq)}건",
            14f, Ui.TEXT), Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
        base.addView(Ui.text(c, "※ 오늘 콜이 2~3주 뒤 어레인지로 이어지기도 해서 참고용이에요.", 12f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

        if (goal <= 0) {
            content.addView(Ui.text(c, "월 어레인지 목표를 넣으면 필요한 활동량을 계산해드려요.", 14f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 16))
            return
        }

        val remainArr = goal - mArr
        val remainDays = SalesStats.businessDaysBetween(today, monthEnd)
        val elapsedDays = maxOf(SalesStats.businessDaysBetween(monthStart, today), 1)
        val plan = card("남은 기간 계획 (영업일 ${remainDays}일)")
        if (remainArr <= 0) {
            plan.addView(Ui.text(c, "🎉 이번 달 목표 달성! (${mArr}/${goal})", 16f, Ui.GREEN, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
        } else {
            val needUniq = ceil(remainArr * uniqPerArr).toInt()
            val needAct = ceil(needUniq * actPerUniq).toInt()
            val days = maxOf(remainDays, 1)
            val dayUniq = ceil(needUniq.toDouble() / days).toInt()
            val dayAct = ceil(needAct.toDouble() / days).toInt()
            plan.addView(Ui.text(c, "남은 어레인지 ${remainArr}건 → 유니크 ${needUniq}곳 · 활동 ${needAct}건 필요", 14f, Ui.TEXT),
                Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
            plan.addView(Ui.text(c, "하루 기준: 유니크 ${dayUniq}곳 · 활동 ${dayAct}건", 16f, Ui.BLUE, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

            val todayCard = card("오늘")
            bar(todayCard, "유니크 고객", tUniq, dayUniq)
            bar(todayCard, "활동", tAct, dayAct)

            // 지금 페이스대로 가면?
            val paceUniq = mUniq.toDouble() / elapsedDays
            val projected = mArr + (paceUniq * remainDays / uniqPerArr)
            val pace = card("지금 페이스라면")
            pace.addView(Ui.text(c, "하루 평균 유니크 ${"%.0f".format(paceUniq)}곳 → 월말 예상 어레인지 약 ${"%.0f".format(projected)}건 (목표 $goal)",
                14f, if (projected >= goal) Ui.GREEN else Ui.RED), Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
        }
    }
}
