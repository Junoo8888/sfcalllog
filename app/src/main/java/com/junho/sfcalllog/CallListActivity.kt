package com.junho.sfcalllog

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 앱이 감지한 통화 목록 (폰 안 기록) — 세포 미등록 콜을 놓치지 않기 위해 */
class CallListActivity : Activity() {
    private var filter = "all"   // all / unregistered / arrange
    private lateinit var listBox: LinearLayout
    private lateinit var summary: android.widget.TextView
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val c = this
        val scroll = ScrollView(c).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val body = Ui.vbox(c, 20)
        scroll.addView(body)
        body.addView(Ui.text(c, "콜 리스트", 24f, Ui.TEXT, bold = true))
        summary = Ui.text(c, "", 13f, Ui.SUB)
        body.addView(summary, Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))

        val chips = Ui.hbox(c)
        listOf("all" to "전체", "unregistered" to "⚠ 세포 미등록", "arrange" to "🗓 어레인지").forEach { (k, label) ->
            chips.addView(Ui.chip(c, label) { filter = k; load() },
                LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 8) })
        }
        body.addView(chips, Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))

        listBox = Ui.vbox(c)
        body.addView(listBox, Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        io.execute {
            val all = CallStore.all(this)
            runOnUiThread { render(all) }
        }
    }

    private fun render(all: List<CallRecord>) {
        val unreg = all.count { it.status != CallRecord.STATUS_REGISTERED }
        summary.text = "폰에서 감지한 통화 ${all.size}건 · 세포 미등록 ${unreg}건 (대화록·피드백은 이 폰에만 저장)"
        val shown = when (filter) {
            "unregistered" -> all.filter { it.status != CallRecord.STATUS_REGISTERED }
            "arrange" -> all.filter { it.isArrange }
            else -> all
        }
        listBox.removeAllViews()
        if (shown.isEmpty()) {
            listBox.addView(Ui.text(this, "표시할 통화가 없어요.", 14f, Ui.SUB), Ui.lp(this, Ui.MATCH, Ui.WRAP, 12))
            return
        }
        val dayFmt = SimpleDateFormat("M/d (E)", Locale.KOREA)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.KOREA)
        shown.groupBy { dayFmt.format(Date(it.id)) }.forEach { (day, items) ->
            val u = items.count { it.status != CallRecord.STATUS_REGISTERED }
            listBox.addView(
                Ui.text(this, "$day · ${items.size}건" + (if (u > 0) " · 미등록 $u" else ""), 14f, Ui.SUB, bold = true),
                Ui.lp(this, Ui.MATCH, Ui.WRAP, 18)
            )
            for (r in items) listBox.addView(row(r, timeFmt), Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
        }
    }

    private fun row(r: CallRecord, timeFmt: SimpleDateFormat): View {
        val c = this
        val registered = r.status == CallRecord.STATUS_REGISTERED
        val box = Ui.vbox(c, 14).apply {
            background = Ui.rounded(c, if (registered) 0xFFFFFFFF.toInt() else 0xFFFFF4F4.toInt(), 14,
                if (registered) 0xFFE5E8EB.toInt() else 0xFFFFC9CC.toInt())
            setOnClickListener {
                startActivity(Intent(c, CallDetailActivity::class.java).putExtra("id", r.id))
            }
        }
        val name = r.leadName.ifBlank { r.contactName.ifBlank { r.brand.ifBlank { Phone.hyphen(r.number) } } }
        val badge = when (r.status) {
            CallRecord.STATUS_REGISTERED -> "✅ 등록"
            CallRecord.STATUS_SKIPPED -> "건너뜀"
            else -> "⚠ 미등록"
        }
        val top = Ui.hbox(c)
        top.addView(Ui.text(c, (if (r.isArrange) "🗓 " else "") + name, 16f, Ui.TEXT, bold = true),
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        top.addView(Ui.text(c, badge, 13f, if (registered) Ui.GREEN else Ui.RED, bold = true))
        box.addView(top)
        val kind = if (r.outgoing) "발신" else "수신"
        box.addView(Ui.text(c, "${timeFmt.format(Date(r.id))} · $kind · ${Ui.duration(r.durationSec)}" +
            (if (r.result.isNotBlank()) " · ${r.result}" else ""), 13f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 2))
        val preview = r.memo.lineSequence().firstOrNull { it.isNotBlank() && it.trim() != r.result } ?: r.aiNote
        if (!preview.isNullOrBlank()) {
            box.addView(Ui.text(c, preview.take(80), 13f, Ui.TEXT).apply { maxLines = 2 }, Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))
        }
        if (!r.feedback.isEmpty()) box.addView(Ui.text(c, "💬 콜 피드백 있음", 12f, Ui.BLUE), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))
        return box
    }
}

/** 통화 1건 상세: 요약, 콜 피드백, 어레인지록, 나/고객 대화록 */
class CallDetailActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getLongExtra("id", 0L)
        io.execute {
            val r = CallStore.get(this, id)
            runOnUiThread { if (r == null) finish() else render(r) }
        }
    }

    private fun section(body: LinearLayout, title: String): LinearLayout {
        val box = Ui.vbox(this, 14).apply { background = Ui.rounded(this@CallDetailActivity, 0xFFF9FAFB.toInt(), 14, 0xFFE5E8EB.toInt()) }
        box.addView(Ui.text(this, title, 15f, Ui.TEXT, bold = true))
        body.addView(box, Ui.lp(this, Ui.MATCH, Ui.WRAP, 14))
        return box
    }

    private fun copy(label: String, text: String) {
        getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        android.widget.Toast.makeText(this, "$label 복사됨", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun render(r: CallRecord) {
        val c = this
        val scroll = ScrollView(c).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val body = Ui.vbox(c, 20)
        scroll.addView(body)

        val name = r.leadName.ifBlank { r.contactName.ifBlank { r.brand.ifBlank { Phone.hyphen(r.number) } } }
        body.addView(Ui.text(c, (if (r.isArrange) "🗓 " else "") + name, 22f, Ui.TEXT, bold = true))
        val time = SimpleDateFormat("yyyy.M.d (E) HH:mm", Locale.KOREA).format(Date(r.id))
        body.addView(Ui.text(c, "📞 ${Phone.hyphen(r.number)} · ${if (r.outgoing) "발신" else "수신"} · ${Ui.duration(r.durationSec)} · $time",
            13f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))

        if (r.status == CallRecord.STATUS_REGISTERED) {
            body.addView(Ui.text(c, "✅ 세포 등록됨", 14f, Ui.GREEN, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
        } else {
            body.addView(Ui.button(c, "세포에 등록하기") {
                startActivity(r.info().toBundleExtras(Intent(c, LogCallActivity::class.java)))
            }, Ui.lp(c, Ui.MATCH, Ui.dp(c, 50), 12))
        }

        if (r.aiNote.isNotBlank()) body.addView(Ui.text(c, r.aiNote, 13f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))

        if (r.memo.isNotBlank()) {
            val s = section(body, if (r.isArrange) "어레인지록 (세포 기록)" else "요약 (세포 기록)")
            s.addView(Ui.text(c, r.memo, 14f, Ui.TEXT).apply { setTextIsSelectable(true) }, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
            s.addView(Ui.chip(c, "복사") { copy(if (r.isArrange) "어레인지록" else "요약", r.memo) }, Ui.lp(c, Ui.WRAP, Ui.WRAP, 8))
        }

        if (r.arrangeLog.isNotBlank() && r.arrangeLog != r.memo) {
            val s = section(body, "🗓 슬랙용 어레인지록")
            s.addView(Ui.text(c, r.arrangeLog, 14f, Ui.TEXT).apply { setTextIsSelectable(true) }, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
            s.addView(Ui.chip(c, "복사") { copy("어레인지록", r.arrangeLog) }, Ui.lp(c, Ui.WRAP, Ui.WRAP, 8))
        }

        val fb = r.feedback
        val ratio = r.talkRatio()
        if (!fb.isEmpty() || ratio != null) {
            val s = section(body, "💬 콜 피드백")
            ratio?.let {
                val tag = when { it >= 65 -> " — 내가 많이 말함"; it <= 35 -> " — 고객이 많이 말함"; else -> "" }
                s.addView(Ui.text(c, "말한 비율: 나 $it% · 고객 ${100 - it}%$tag", 13f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
            }
            if (fb.good.isNotEmpty()) {
                s.addView(Ui.text(c, "잘한 점", 14f, Ui.GREEN, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
                fb.good.forEach { s.addView(Ui.text(c, "• $it", 14f, Ui.TEXT), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4)) }
            }
            if (fb.improve.isNotEmpty()) {
                s.addView(Ui.text(c, "아쉬운 점", 14f, Ui.RED, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
                fb.improve.forEach { s.addView(Ui.text(c, "• $it", 14f, Ui.TEXT), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4)) }
            }
            if (fb.tryNext.isNotBlank()) {
                s.addView(Ui.text(c, "다음 콜에서 써볼 한 마디", 14f, Ui.BLUE, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
                s.addView(Ui.text(c, "\"${fb.tryNext}\"", 14f, Ui.TEXT), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))
            }
        }

        if (r.transcript.isNotEmpty()) {
            val s = section(body, "대화록 (나 / 고객) — 이 폰에만 저장")
            for ((who, line) in r.transcript) {
                val me = who == "나"
                val b = Ui.text(c, line, 14f, Ui.TEXT).apply {
                    background = Ui.rounded(c, if (me) 0xFFE8F3FF.toInt() else 0xFFFFFFFF.toInt(), 12, if (me) null else 0xFFE5E8EB.toInt())
                    setPadding(Ui.dp(c, 12), Ui.dp(c, 8), Ui.dp(c, 12), Ui.dp(c, 8))
                    setTextIsSelectable(true)
                }
                s.addView(Ui.text(c, who, 11f, if (me) Ui.BLUE else Ui.SUB, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
                s.addView(b, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply {
                    topMargin = Ui.dp(c, 2)
                    if (me) leftMargin = Ui.dp(c, 40) else rightMargin = Ui.dp(c, 40)
                })
            }
            s.addView(Ui.chip(c, "대화록 복사") { copy("대화록", r.transcript.joinToString("\n") { "${it.first}: ${it.second}" }) },
                Ui.lp(c, Ui.WRAP, Ui.WRAP, 10))
        }
        setContentView(scroll)
    }
}
