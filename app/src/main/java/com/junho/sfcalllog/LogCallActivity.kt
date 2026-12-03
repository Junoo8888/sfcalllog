package com.junho.sfcalllog

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 2단계: 어떤 리드에 기록할지 고르고 결과 입력 → 세포 Task 생성 */
class LogCallActivity : Activity() {

    companion object {
        @Volatile var lastOpenedAt: Long = 0L

        /** 준호님 실제 기록 패턴에서 뽑은 자주 쓰는 결과 */
        val QUICK_RESULTS = listOf(
            "부재중", "타겟 아님, 퀄리파잉 탈락", "퀄리파잉 탈락", "기 어레인지 건",
            "후속 연락 예정", "미팅 어레인지", "담당자 연결 요청", "자료 발송 요청"
        )
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var info: CallInfo
    private lateinit var sf: SalesforceClient

    private lateinit var listBox: LinearLayout
    private lateinit var listTitle: TextView
    private lateinit var searchInput: EditText
    private lateinit var memo: EditText
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var saveBtn: View

    private lateinit var aiBox: LinearLayout
    private lateinit var aiStatus: TextView
    private lateinit var transcriptView: TextView
    private lateinit var transcriptToggle: TextView
    private lateinit var arrangeCheck: android.widget.CheckBox
    private var normalMemo: String = ""          // 어레인지 체크 해제 시 되돌릴 일반 요약
    private var arrangeGenerating = false
    private var aiJob: SummaryJob? = null
    private lateinit var arrangeBox: LinearLayout
    private lateinit var arrangeInfo: TextView
    private lateinit var arrangeBtnRow: LinearLayout
    private var arrangeLog: String? = null
    private var autoMemo: String = ""
    private var contactName: String? = null
    private var brandSearched = false
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    private var candidates: List<Candidate> = emptyList()
    private var selected: Candidate? = null
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastOpenedAt = System.currentTimeMillis()
        OverlayPrompt.dismiss(applicationContext)
        val ci = CallInfo.fromIntent(intent)
        if (ci == null) { finish(); return }
        info = ci
        sf = SalesforceClient(this)
        contactName = ContactLookup.name(this, info.number)
        io.execute { CallStore.ensure(this, info, contactName) }
        buildUi()

        if (!Prefs(this).isLoggedIn) {
            showStatus("세일즈포스 로그인이 필요해요. 앱 첫 화면에서 로그인해주세요.", Ui.RED)
            listTitle.text = "로그인 필요"
            return
        }
        if (info.durationSec <= 0 && info.outgoing) setAutoMemo("부재중")
        loadByPhone()
        startAi()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    // ───────────── 화면 ─────────────

    private fun buildUi() {
        val c = this
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val root = Ui.vbox(c).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val scroll = ScrollView(c).apply { isFillViewport = true }
        val body = Ui.vbox(c, 20)
        scroll.addView(body)

        // 통화 정보
        val time = SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(info.dateMillis))
        val kind = if (info.outgoing) "발신" else "수신"
        body.addView(Ui.text(c, "세포에 통화 기록", 22f, Ui.TEXT, bold = true))
        val who = contactName?.let { "$it (${Phone.hyphen(info.number)})" } ?: Phone.hyphen(info.number)
        body.addView(Ui.text(c, "📞 $who · $kind · ${Ui.duration(info.durationSec)} · $time", 14f, Ui.SUB),
            Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

        // 후보 목록
        val head = Ui.hbox(c)
        listTitle = Ui.text(c, "번호로 찾는 중…", 16f, Ui.TEXT, bold = true)
        head.addView(listTitle, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        progress = ProgressBar(c).apply { isIndeterminate = true }
        head.addView(progress, LinearLayout.LayoutParams(Ui.dp(c, 22), Ui.dp(c, 22)))
        body.addView(head, Ui.lp(c, Ui.MATCH, Ui.WRAP, 24))

        listBox = Ui.vbox(c)
        body.addView(listBox, Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))

        // 이름 검색
        val searchRow = Ui.hbox(c)
        searchInput = EditText(c).apply {
            hint = "회사·브랜드·담당자 이름 (예: 아임웹)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = Ui.rounded(c, Ui.GRAY_BG, 12)
            setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) { runNameSearch(); true } else false
            }
        }
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        searchRow.addView(Ui.button(c, "검색", primary = false) { runNameSearch() },
            LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 48)).apply { leftMargin = Ui.dp(c, 8) })
        body.addView(searchRow, Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))

        // AI 통화 요약
        aiBox = Ui.vbox(c, 14).apply {
            background = Ui.rounded(c, 0xFFF4F8FF.toInt(), 14, 0xFFD6E6FF.toInt())
            visibility = View.GONE
        }
        aiBox.addView(Ui.text(c, "🤖 통화 내용 AI 정리", 15f, Ui.BLUE, bold = true))
        aiStatus = Ui.text(c, "", 14f, Ui.SUB)
        aiBox.addView(aiStatus, Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))
        transcriptToggle = Ui.text(c, "▸ 대화록 보기", 14f, Ui.BLUE).apply {
            visibility = View.GONE
            setPadding(0, Ui.dp(c, 8), 0, 0)
            setOnClickListener {
                val show = transcriptView.visibility != View.VISIBLE
                transcriptView.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "▾ 대화록 접기" else "▸ 대화록 보기"
            }
        }
        aiBox.addView(transcriptToggle)
        transcriptView = Ui.text(c, "", 13f, Ui.TEXT).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        aiBox.addView(transcriptView, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        aiBox.addView(Ui.text(c, "대화록·콜 피드백은 폰에만 저장돼요 (콜 리스트에서 확인)", 12f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))
        body.addView(aiBox, Ui.lp(c, Ui.MATCH, Ui.WRAP, 24))

        // 어레인지 판정 시 나타나는 영역
        arrangeBox = Ui.vbox(c, 14).apply {
            background = Ui.rounded(c, 0xFFFFF8E6.toInt(), 14, 0xFFFFD98A.toInt())
            visibility = View.GONE
        }
        arrangeBox.addView(Ui.text(c, "🗓 AI가 어레인지로 판단했어요", 15f, 0xFFB26B00.toInt(), bold = true))
        arrangeInfo = Ui.text(c, "", 14f, Ui.TEXT)
        arrangeBox.addView(arrangeInfo, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        arrangeBtnRow = Ui.hbox(c)
        arrangeBtnRow.addView(Ui.button(c, "담당자 정보 → 리드 빈칸 채우기", primary = false) { fillLeadBlanks() },
            LinearLayout.LayoutParams(0, Ui.dp(c, 44), 1f))
        arrangeBox.addView(arrangeBtnRow, Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
        body.addView(arrangeBox, Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))

        // 어레인지 여부 (AI가 판단하면 자동 체크 — 직접 바꿀 수 있음)
        arrangeCheck = android.widget.CheckBox(c).apply {
            text = "🗓 어레인지 (미팅 잡힘) — 슬랙용 어레인지록으로 기록"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = Ui.rounded(c, 0xFFFFF8E6.toInt(), 12, 0xFFFFD98A.toInt())
            setPadding(Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 10))
            setOnCheckedChangeListener { _, on -> setArrangeMode(on) }
        }
        body.addView(arrangeCheck, Ui.lp(c, Ui.MATCH, Ui.WRAP, 24))

        // 결과 빠른 선택
        body.addView(Ui.text(c, "통화 결과", 16f, Ui.TEXT, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 20))
        val chipScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false }
        val chips = Ui.hbox(c)
        for (r in QUICK_RESULTS) {
            chips.addView(Ui.chip(c, r) { setMemoChip(r) },
                LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 8) })
        }
        chipScroll.addView(chips)
        body.addView(chipScroll, Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))

        memo = EditText(c).apply {
            hint = "메모 (세포 '설명'에 들어갑니다)"
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = Ui.rounded(c, Ui.GRAY_BG, 12)
            setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12))
        }
        body.addView(memo, Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))

        status = Ui.text(c, "", 14f, Ui.SUB)
        body.addView(status, Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))

        root.addView(scroll, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))

        // 하단 버튼
        val bottom = Ui.hbox(c).apply {
            val p = Ui.dp(c, 16)
            setPadding(p, Ui.dp(c, 8), p, p)
        }
        bottom.addView(Ui.button(c, "닫기", primary = false) { finish() },
            LinearLayout.LayoutParams(0, Ui.dp(c, 54), 1f))
        saveBtn = Ui.button(c, "세포에 등록") { save() }
        bottom.addView(saveBtn, LinearLayout.LayoutParams(0, Ui.dp(c, 54), 2f).apply { leftMargin = Ui.dp(c, 8) })
        root.addView(bottom, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))

        setContentView(root)
    }

    private fun setMemoChip(r: String) {
        val cur = memo.text.toString().trim()
        memo.setText(if (cur.isEmpty() || cur in QUICK_RESULTS) r else "$cur / $r")
        memo.setSelection(memo.text.length)
    }

    private fun renderList() {
        listBox.removeAllViews()
        if (candidates.isEmpty()) {
            listBox.addView(Ui.text(this, "찾은 결과가 없어요. 아래에 이름을 입력해 검색하세요.", 14f, Ui.SUB))
            return
        }
        for (cand in candidates) {
            val isSel = selected?.id == cand.id
            val row = Ui.vbox(this, 14).apply {
                background = Ui.rounded(this@LogCallActivity,
                    if (isSel) 0xFFE8F3FF.toInt() else 0xFFFFFFFF.toInt(), 14,
                    if (isSel) Ui.BLUE else 0xFFE5E8EB.toInt())
                setOnClickListener {
                    selected = cand
                    renderList()
                    hideKeyboard()
                }
            }
            val mark = if (isSel) "✓ " else ""
            val phoneTag = if (cand.viaPhone) "  📞" else ""
            row.addView(Ui.text(this, mark + cand.title + phoneTag, 16f, if (isSel) Ui.BLUE else Ui.TEXT, bold = true))
            row.addView(Ui.text(this, cand.subtitle, 13f, Ui.SUB), Ui.lp(this, Ui.MATCH, Ui.WRAP, 2))
            listBox.addView(row, Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
        }
    }

    private fun showStatus(msg: String, color: Int = Ui.SUB) {
        status.text = msg
        status.setTextColor(color)
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }

    // ───────────── AI 요약 ─────────────

    private fun setAutoMemo(text: String) {
        autoMemo = text
        memo.setText(text)
        memo.setSelection(memo.text.length)
    }

    private fun startAi() {
        val prefs = Prefs(this)
        if (!prefs.aiEnabled) return
        if (!CallSummarizer.isReady(this)) {
            aiBox.visibility = View.VISIBLE
            aiStatus.text = "AI 키가 비어 있어요. 앱 첫 화면 ④에서 클로바·Claude 키를 입력해주세요."
            aiStatus.setTextColor(Ui.RED)
            return
        }
        aiJob = CallSummarizer.get(info) ?: CallSummarizer.start(this, info)
        if (aiJob == null) {
            // 너무 짧은 통화는 비용 절약을 위해 AI 생략 — 사용자에게 이유를 보여줌
            aiBox.visibility = View.VISIBLE
            aiStatus.text = "통화가 ${info.durationSec}초라 AI 요약을 건너뛰었어요 (${prefs.minAiSeconds}초 미만 생략).\n" +
                "※ 통화 시간은 신호음 빼고 연결된 시간만 셉니다. 메모는 직접 입력하거나 결과 버튼을 눌러주세요."
            aiStatus.setTextColor(Ui.SUB)
            if (memo.text.isBlank()) setAutoMemo(if (info.durationSec <= 5) "부재중" else "")
            return
        }
        aiBox.visibility = View.VISIBLE
        pollAi()
    }

    private fun pollAi() {
        val job = aiJob ?: return
        if (isFinishing || isDestroyed) return
        if (!job.done) {
            aiStatus.text = job.status
            ui.postDelayed({ pollAi() }, 800)
            return
        }
        val r = job.result
        if (r == null) {
            aiStatus.text = job.error ?: "요약 실패"
            aiStatus.setTextColor(Ui.RED)
            return
        }
        val sec = ((job.finishedAt - job.startedAt) / 1000).coerceAtLeast(1)
        val split = if (job.sttMs > 0) " · 클로바 ${job.sttMs / 1000}초 + Claude ${job.aiMs / 1000}초" else ""
        aiStatus.text = "✓ 정리 완료 (총 ${sec}초$split)" + (if (r.brand.isNotBlank()) "\n들린 브랜드: ${r.brand}" else "") +
            "\n아래 메모에 넣었어요. 고칠 부분만 고치세요."
        if (r.isArrange) showArrange(r)
        // 아직 리드를 못 골랐으면 AI가 들은 브랜드로 자동 검색
        val brandTerm = r.brand.replace("(추정)", "").replace("추정", "").trim()
        if (selected == null && brandTerm.length >= 2 && !brandSearched) {
            brandSearched = true
            autoSearch(listOf(brandTerm), "🤖 AI가 들은 '${r.brand}'")
        }
        aiStatus.setTextColor(Ui.GREEN)
        if (r.arrangeLog.isNotBlank()) arrangeLog = r.arrangeLog
        // 사용자가 메모를 직접 쓰고 있었다면 덮어쓰지 않고 뒤에 붙임
        val cur = memo.text.toString()
        normalMemo = if (cur == autoMemo || cur.isBlank()) r.memo() else cur.trimEnd() + "\n\n" + r.memo()
        if (arrangeCheck.isChecked) setArrangeMode(true)
        else if (cur == autoMemo || cur.isBlank()) setAutoMemo(normalMemo) else memo.setText(normalMemo)
        if (r.isArrange && !arrangeCheck.isChecked) arrangeCheck.isChecked = true   // → 어레인지록으로 전환
        if (r.transcript.isNotEmpty()) {
            transcriptView.text = r.transcriptText()
            transcriptToggle.visibility = View.VISIBLE
        }
    }

    // ───────────── 어레인지 ─────────────

    private fun showArrange(r: CallSummary) {
        arrangeBox.visibility = View.VISIBLE
        val conf = (r.arrangeConfidence * 100).toInt()
        val who = listOf(r.customerName, r.customerTitle, r.customerEmail).filter { it.isNotBlank() }.joinToString(" / ")
        arrangeInfo.text = buildString {
            append("AI 확신도 $conf%\n")
            if (!r.meeting.isEmpty()) append(r.meeting.text()).append("\n")
            if (who.isNotBlank()) append("- 담당자: ").append(who)
        }.trim()
    }

    /** 어레인지 체크: 메모를 슬랙용 어레인지록으로 바꾸거나 원래 요약으로 되돌림 */
    private fun setArrangeMode(on: Boolean) {
        if (!on) {
            if (normalMemo.isNotBlank() && memo.text.toString() == autoMemo) setAutoMemo(normalMemo)
            return
        }
        val cur = memo.text.toString()
        if (cur != arrangeLog && cur.isNotBlank() && normalMemo.isBlank()) normalMemo = cur
        val log = arrangeLog
        when {
            !log.isNullOrBlank() -> setAutoMemo(log)
            aiJob != null && aiJob?.done != true -> showStatus("AI 정리가 끝나면 어레인지록으로 채워져요.", Ui.SUB)
            aiJob?.result?.transcript?.isNotEmpty() == true -> generateArrangeLog()
            else -> showStatus("통화 녹음 정리가 없어서 어레인지록은 직접 써주세요.", Ui.SUB)
        }
    }

    /** AI가 어레인지로 안 봤는데 직접 체크한 경우에만 추가 호출 (드묾) */
    private fun generateArrangeLog() {
        val r = aiJob?.result ?: return
        if (arrangeGenerating) return
        arrangeGenerating = true
        showStatus("어레인지록 쓰는 중… (10~20초)")
        val target = selected
        io.execute {
            val text = try {
                val history = target?.let { runCatching { sf.historyFor(it) }.getOrNull() } ?: ""
                ClaudeAnalyzer.slackArrangeLog(this, r.transcript, normalMemo.ifBlank { r.memo() }, history, info.dateMillis)
            } catch (e: Exception) {
                null.also { runOnUiThread { showStatus("어레인지록 작성 실패: ${e.message}", Ui.RED) } }
            }
            runOnUiThread {
                arrangeGenerating = false
                if (text.isNullOrBlank()) return@runOnUiThread
                arrangeLog = text
                CallStore.update(this, info) { it.arrangeLog = text }
                if (arrangeCheck.isChecked) { setAutoMemo(text); showStatus("어레인지록 완성 — 확인 후 등록하세요.", Ui.GREEN) }
            }
        }
    }

    private fun fillLeadBlanks() {
        val r = aiJob?.result ?: return
        val target = selected
        if (target == null || target.type != "Lead") {
            showStatus("리드를 선택했을 때만 채울 수 있어요.", Ui.RED); return
        }
        if (r.customerTitle.isBlank() && r.customerEmail.isBlank()) {
            showStatus("통화에서 들린 직함·이메일이 없어요.", Ui.SUB); return
        }
        io.execute {
            val msg = try { sf.fillLeadBlanks(target.id, r.customerTitle, r.customerEmail) }
            catch (e: Exception) { "채우기 실패: ${e.message}" }
            runOnUiThread { showStatus(msg, if (msg.startsWith("채우기 실패")) Ui.RED else Ui.GREEN) }
        }
    }

    // ───────────── 검색 ─────────────

    private fun loadByPhone() {
        val cached = OverlayPrompt.cachedCandidates
        if (OverlayPrompt.cachedNumber == info.number && cached != null) {
            onPhoneResult(cached)
            return
        }
        progress.visibility = View.VISIBLE
        io.execute {
            try {
                val found = sf.findByPhone(info.number)
                runOnUiThread { onPhoneResult(found) }
            } catch (e: Exception) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    listTitle.text = "번호 검색 실패"
                    showStatus("세포 연결 오류: ${e.message}", Ui.RED)
                    renderList()
                }
            }
        }
    }

    private fun onPhoneResult(found: List<Candidate>) {
        progress.visibility = View.GONE
        candidates = found
        selected = if (found.size == 1) found[0] else null
        listTitle.text = when {
            found.isEmpty() -> "번호로 찾은 리드 없음"
            found.size == 1 -> "이 리드가 맞나요?"
            else -> "번호로 ${found.size}건 찾음 — 골라주세요"
        }
        renderList()
        if (found.isEmpty() && contactName != null) {
            val terms = ContactLookup.searchTerms(contactName!!)
            if (terms.isNotEmpty()) {
                autoSearch(terms, "📇 연락처 '${contactName}'")
                return
            }
        }
        if (found.isEmpty()) {
            searchInput.requestFocus()
            searchInput.postDelayed({
                getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            }, 250)
        }
    }

    /** 자동 검색: 여러 검색어를 차례로 시도해 결과를 합침 (연락처 이름·AI가 들은 브랜드) */
    private fun autoSearch(terms: List<String>, label: String) {
        progress.visibility = View.VISIBLE
        listTitle.text = "$label 로 찾는 중…"
        io.execute {
            val merged = linkedMapOf<String, Candidate>()
            try {
                for (t in terms) {
                    for (c in sf.findByName(t)) merged.putIfAbsent(c.id, c)
                    if (merged.size >= 3) break
                }
            } catch (_: Exception) { }
            val found = merged.values.sortedByDescending { it.score }.take(10)
            runOnUiThread {
                progress.visibility = View.GONE
                if (found.isEmpty()) {
                    if (candidates.isEmpty()) {
                        listTitle.text = "$label 로도 못 찾음 — 이름을 입력하세요"
                        renderList()
                    }
                    return@runOnUiThread
                }
                if (selected != null) return@runOnUiThread   // 그사이 사용자가 직접 골랐으면 유지
                candidates = found
                selected = if (found.size == 1 || (found[0].score >= 0.9 && (found.getOrNull(1)?.score ?: 0.0) < 0.9)) found[0] else null
                listTitle.text = if (selected != null) "$label 로 찾음 — 맞나요?" else "$label 로 ${found.size}건 — 골라주세요"
                renderList()
            }
        }
    }

    private fun runNameSearch() {
        val q = searchInput.text.toString().trim()
        if (SalesforceClient.cleanTerm(q).length < 2) {
            showStatus("두 글자 이상 입력해주세요.", Ui.RED)
            return
        }
        hideKeyboard()
        progress.visibility = View.VISIBLE
        listTitle.text = "'$q' 검색 중…"
        showStatus("")
        io.execute {
            try {
                val found = sf.findByName(q)
                runOnUiThread {
                    progress.visibility = View.GONE
                    candidates = found
                    selected = if (found.size == 1) found[0] else null
                    listTitle.text = if (found.isEmpty()) "'$q' 비슷한 결과 없음" else "'$q' 검색 결과 ${found.size}건"
                    renderList()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    listTitle.text = "검색 실패"
                    showStatus("세포 연결 오류: ${e.message}", Ui.RED)
                }
            }
        }
    }

    // ───────────── 등록 ─────────────

    private fun save() {
        if (saving) return
        val target = selected
        if (target == null) {
            showStatus("먼저 위 목록에서 기록할 리드를 눌러 선택해주세요.", Ui.RED)
            return
        }
        val job = aiJob
        val untouched = memo.text.toString() == autoMemo
        when {
            // AI가 아직 정리 중인데 메모를 손대지 않고 등록하려는 경우
            job != null && !job.done && untouched -> {
                android.app.AlertDialog.Builder(this)
                    .setTitle("AI 요약이 아직 안 끝났어요")
                    .setMessage("${job.status}\n\n지금 등록해도 요약이 끝나면 이 과업에 자동으로 추가돼요.")
                    .setPositiveButton("기다리기", null)
                    .setNegativeButton("지금 등록") { _, _ -> doSave(target, appendLater = true) }
                    .show()
            }
            memo.text.isBlank() -> {
                android.app.AlertDialog.Builder(this)
                    .setTitle("메모가 비어 있어요")
                    .setMessage("내용 없이 그대로 등록할까요?")
                    .setPositiveButton("다시 확인", null)
                    .setNegativeButton("그대로 등록") { _, _ -> doSave(target, appendLater = false) }
                    .show()
            }
            else -> doSave(target, appendLater = false)
        }
    }

    private fun doSave(target: Candidate, appendLater: Boolean) {
        if (saving) return
        val isArrange = arrangeCheck.isChecked
        val description = memo.text.toString().trim().take(31000)
        saving = true
        saveBtn.isEnabled = false
        progress.visibility = View.VISIBLE
        showStatus("등록 중…")

        io.execute {
            try {
                val task = JSONObject().apply {
                    put("Subject", "Call")
                    put("TaskSubtype", "Call")
                    put("Type", "Call")
                    put("Status", "완료")
                    put("ActivityDate", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(info.dateMillis)))
                    put("Description", description)
                    put("CallType", if (info.outgoing) "Outbound" else "Inbound")
                    put("CallDurationInSeconds", info.durationSec)
                }
                when (target.type) {
                    "Lead" -> task.put("WhoId", target.id)
                    "Contact" -> {
                        task.put("WhoId", target.id)
                        target.accountId?.let { acc ->
                            task.put("WhatId", runCatching { sf.latestOpenOpportunity(acc) }.getOrNull() ?: acc)
                        }
                    }
                    "Account" -> task.put(
                        "WhatId",
                        runCatching { sf.latestOpenOpportunity(target.id) }.getOrNull() ?: target.id
                    )
                }
                val taskId = sf.createTask(task)
                CallStore.update(this, info) {
                    it.status = CallRecord.STATUS_REGISTERED
                    it.taskId = taskId
                    it.leadName = target.title + (if (target.personName.isNotBlank()) " · ${target.personName}" else "")
                    it.isArrange = isArrange
                    it.memo = description
                    it.needsSummary = appendLater
                    if (contactName != null && it.contactName.isBlank()) it.contactName = contactName!!
                }
                if (appendLater) CallSummarizer.flushPending(this, info)   // 그사이 끝났으면 바로 추가
                runOnUiThread {
                    if (isArrange && description.isNotBlank()) {
                        getSystemService(android.content.ClipboardManager::class.java)
                            ?.setPrimaryClip(android.content.ClipData.newPlainText("어레인지록", description))
                        Toast.makeText(this, "✓ 기록 완료 · 어레인지록 복사됨 — 슬랙에 붙여넣으세요", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "✓ ${target.title}에 기록 완료", Toast.LENGTH_SHORT).show()
                    }
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    saving = false
                    saveBtn.isEnabled = true
                    progress.visibility = View.GONE
                    showStatus("등록 실패: ${e.message}\n네트워크 확인 후 다시 눌러주세요.", Ui.RED)
                }
            }
        }
    }
}
