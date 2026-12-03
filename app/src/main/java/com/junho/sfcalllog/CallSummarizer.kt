package com.junho.sfcalllog

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** 미팅 어레인지 정보 (어레인지로 판정된 통화) */
data class MeetingInfo(
    val datetime: String = "",
    val type: String = "",
    val place: String = "",
    val attendees: String = "",
    val agenda: String = ""
) {
    fun isEmpty() = listOf(datetime, type, place, attendees, agenda).all { it.isBlank() }
    fun text(): String = listOf(
        "일시" to datetime, "방식" to type, "장소" to place, "참석자" to attendees, "아젠다" to agenda
    ).filter { it.second.isNotBlank() }.joinToString("\n") { "- ${it.first}: ${it.second}" }
}

/** 통화 분석 결과 */
data class CallSummary(
    val summary: String,
    val result: String,
    val nextAction: String,
    val transcript: List<Pair<String, String>>,   // (나/고객, 말)
    val brand: String = "",
    val customerName: String = "",
    val customerTitle: String = "",
    val customerEmail: String = "",
    val isArrange: Boolean = false,
    val arrangeConfidence: Double = 0.0,
    val meeting: MeetingInfo = MeetingInfo(),
    val feedback: CallFeedback = CallFeedback(),
    val arrangeLog: String = ""
) {
    /** 세포 과업 '설명' 칸에 들어갈 메모 */
    fun memo(): String = buildString {
        if (result.isNotBlank() && result != "기타") append(result).append("\n")
        append(summary.trim())
        if (nextAction.isNotBlank()) append("\n다음 액션: ").append(nextAction.trim())
        val who = listOf(customerName, customerTitle, customerEmail).filter { it.isNotBlank() }
        if (who.isNotEmpty()) append("\n담당자: ").append(who.joinToString(" / "))
        if (isArrange && !meeting.isEmpty()) append("\n\n[미팅]\n").append(meeting.text())
    }.trim()

    fun transcriptText(): String = transcript.joinToString("\n") { "${it.first}: ${it.second}" }
}

/** 통화 1건 처리 상태 */
class SummaryJob {
    val startedAt: Long = System.currentTimeMillis()
    @Volatile var finishedAt: Long = 0L
    @Volatile var status: String = "통화 녹음 파일 찾는 중…"
    @Volatile var done: Boolean = false
    @Volatile var result: CallSummary? = null
    @Volatile var error: String? = null
    @Volatile var sttMs: Long = 0L
    @Volatile var aiMs: Long = 0L
}

/**
 * 통화 녹음 → [CLOVA Speech: 글자 + 화자분리] → [Claude: 나/고객 구분, 요약, 어레인지 판정, 담당자 추출]
 */
object CallSummarizer {
    private val io = Executors.newFixedThreadPool(2)
    private val jobs = ConcurrentHashMap<Long, SummaryJob>()

    fun isReady(ctx: Context): Boolean {
        val p = Prefs(ctx)
        return p.aiEnabled && p.clovaUrl.isNotBlank() && p.clovaSecret.isNotBlank() && p.claudeKey.isNotBlank()
    }

    /** 통화가 끝나자마자 백그라운드로 시작 (같은 통화는 한 번만) */
    fun start(ctx: Context, info: CallInfo): SummaryJob? {
        if (!isReady(ctx)) return null
        val app = ctx.applicationContext
        if (info.durationSec < Prefs(ctx).minAiSeconds) {            // 너무 짧은 통화는 비용 절약을 위해 건너뜀
            CallStore.update(app, info) { it.aiNote = "통화 ${info.durationSec}초 — AI 생략" }
            return null
        }
        jobs[info.dateMillis]?.let { return it }
        val job = SummaryJob()
        jobs[info.dateMillis] = job
        io.execute {
            try {
                val rec = waitForRecording(app, info, job)
                if (rec == null) {
                    job.error = "통화 녹음 파일을 못 찾았어요. 갤럭시 '통화 자동 녹음'이 켜져 있는지, 앱의 '통화 녹음 파일 읽기' 권한이 있는지 확인해주세요."
                } else {
                    job.status = "클로바가 받아쓰는 중… (화자 구분)"
                    val t0 = System.currentTimeMillis()
                    val segments = ClovaSpeech.recognize(app, rec.uri, rec.name)
                    job.sttMs = System.currentTimeMillis() - t0
                    if (segments.isEmpty()) {
                        job.result = CallSummary("부재중 또는 음성 없음", "부재중", "", emptyList())
                    } else {
                        job.status = "Claude가 통화 내용 정리 중…"
                        val t1 = System.currentTimeMillis()
                        job.result = ClaudeAnalyzer.analyze(app, segments, info.dateMillis)
                        job.aiMs = System.currentTimeMillis() - t1
                    }
                }
            } catch (e: Exception) {
                job.error = "AI 처리 실패: ${e.message}"
            } finally {
                job.finishedAt = System.currentTimeMillis()
                job.done = true
                saveToStore(app, info, job)
                flushPending(app, info)
            }
        }
        return job
    }

    fun get(info: CallInfo): SummaryJob? = jobs[info.dateMillis]

    /** 결과를 폰 안 콜 기록에 저장 (대화 원문·피드백은 폰에만) */
    private fun saveToStore(ctx: Context, info: CallInfo, job: SummaryJob) {
        val r = job.result
        CallStore.update(ctx, info) { rec ->
            if (r == null) { rec.aiNote = job.error ?: "AI 처리 실패"; return@update }
            rec.aiNote = ""
            rec.brand = r.brand
            rec.result = r.result
            if (rec.status != CallRecord.STATUS_REGISTERED) rec.memo = r.memo()
            rec.feedback = r.feedback
            rec.transcript = r.transcript
            if (r.arrangeLog.isNotBlank()) rec.arrangeLog = r.arrangeLog
            if (r.isArrange && rec.status != CallRecord.STATUS_REGISTERED) rec.isArrange = true
        }
    }

    private val flushLock = Any()

    /**
     * 요약이 끝나기 전에 등록한 과업 → 요약이 도착하면 과업 설명에 자동으로 붙임
     * (등록 화면에서 "지금 등록"을 골랐을 때)
     */
    fun flushPending(ctx: Context, info: CallInfo) = synchronized(flushLock) {
        val rec = CallStore.get(ctx, info.dateMillis) ?: return@synchronized
        if (!rec.needsSummary || rec.taskId.isBlank()) return@synchronized
        val r = jobs[info.dateMillis]?.takeIf { it.done }?.result ?: return@synchronized
        val add = if (rec.isArrange && r.arrangeLog.isNotBlank()) r.arrangeLog else r.memo()
        try {
            SalesforceClient(ctx).appendTaskDescription(rec.taskId, add)
            CallStore.update(ctx, info) { it.needsSummary = false; it.memo = add }
        } catch (_: Exception) {
        }
    }

    // ───────────── 녹음 파일 찾기 ─────────────

    private data class Recording(val uri: Uri, val name: String, val size: Long)

    private fun waitForRecording(ctx: Context, info: CallInfo, job: SummaryJob): Recording? {
        repeat(30) { i ->                     // 저장·인덱싱이 늦을 수 있어 1초 간격, 최대 30초 대기
            findRecording(ctx, info)?.let { return it }
            job.status = "통화 녹음 파일 찾는 중… (${i + 1}초)"
            Thread.sleep(1000)
        }
        return null
    }

    private fun findRecording(ctx: Context, info: CallInfo): Recording? {
        val col = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val pathCol = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH
        else @Suppress("DEPRECATION") MediaStore.MediaColumns.DATA
        val startSec = info.dateMillis / 1000
        val endSec = startSec + info.durationSec
        val proj = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE, pathCol
        )
        return try {
            ctx.contentResolver.query(
                col, proj,
                "$pathCol LIKE ? AND ${MediaStore.MediaColumns.DATE_MODIFIED} >= ?",
                arrayOf("%Call%", (startSec - 30).toString()),
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val modified = c.getLong(2)
                    val size = c.getLong(3)
                    if (size <= 0) continue
                    if (modified > endSec + 600) continue      // 너무 늦게 생긴 파일은 다른 통화
                    return Recording(ContentUris.withAppendedId(col, c.getLong(0)), c.getString(1) ?: "call.m4a", size)
                }
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }
}

/** 클로바가 돌려준 발화 1개 */
data class Segment(val speaker: String, val text: String, val startMs: Long)

/** CLOVA Speech 장문 인식 (로컬 파일 업로드, 동기 방식) */
object ClovaSpeech {
    /** 업계 단어를 잘 알아듣게 하는 키워드 (계정이 바뀌어도 앱이 매번 같이 보냄) */
    private const val BOOST = "아임웹, 카페24, 식스샵, 고도몰, 메이크샵, 자사몰, 스마트스토어, 세일즈포스, 상세페이지, 어레인지, 미팅, 이전, 호스팅, 수수료, 쇼핑몰, 브랜드몰"

    fun recognize(ctx: Context, uri: Uri, fileName: String): List<Segment> {
        val p = Prefs(ctx)
        val base = p.clovaUrl.trim().trimEnd('/')
        val params = JSONObject()
            .put("language", "ko-KR")
            .put("completion", "sync")
            .put("wordAlignment", false)
            .put("fullText", true)
            .put("noiseFiltering", true)
            .put("diarization", JSONObject().put("enable", true).put("speakerCountMin", 2).put("speakerCountMax", 2))
            .put("boostings", JSONArray().put(JSONObject().put("words", BOOST)))

        val boundary = "----sfcalllog" + System.currentTimeMillis()
        val conn = (URL("$base/recognizer/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20000
            readTimeout = 300000          // 긴 통화는 인식에 시간이 걸릴 수 있음
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("X-CLOVASPEECH-API-KEY", p.clovaSecret.trim())
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            DataOutputStream(conn.outputStream).use { out ->
                fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"params\"")
                line("Content-Type: application/json; charset=UTF-8")
                line("")
                line(params.toString())
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"media\"; filename=\"${fileName.replace("\"", "")}\"")
                line("Content-Type: application/octet-stream")
                line("")
                ctx.contentResolver.openInputStream(uri)?.use { it.copyTo(out) }
                    ?: throw IllegalStateException("녹음 파일을 열 수 없어요")
                line("")
                line("--$boundary--")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(body).optString("message", body.take(200)) } catch (_: Exception) { body.take(200) }
                throw IllegalStateException(when (code) {
                    401, 403 -> "클로바 Secret Key를 확인해주세요 ($msg)"
                    404 -> "클로바 Invoke URL을 확인해주세요 ($msg)"
                    else -> "클로바 오류 $code: $msg"
                })
            }
            val o = JSONObject(body)
            val result = o.optString("result")
            if (result.isNotEmpty() && result != "COMPLETED") {
                throw IllegalStateException("클로바 인식 실패: ${o.optString("message", result)}")
            }
            val segs = mutableListOf<Segment>()
            o.optJSONArray("segments")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val text = s.optString("text").trim()
                    if (text.isEmpty()) continue
                    val spk = s.optJSONObject("speaker")
                    val label = spk?.optString("name")?.takeIf { it.isNotBlank() }
                        ?: spk?.optString("label")?.takeIf { it.isNotBlank() } ?: "?"
                    segs += Segment(label, text, s.optLong("start"))
                }
            }
            if (segs.isEmpty() && o.optString("text").isNotBlank()) segs += Segment("?", o.optString("text"), 0)
            return segs
        } finally {
            conn.disconnect()
        }
    }
}

/** Claude 호출 (Anthropic Messages API) */
object ClaudeAnalyzer {
    private const val API = "https://api.anthropic.com/v1/messages"
    const val DEFAULT_MODEL = "claude-sonnet-5-5"

    private val RESULTS = listOf(
        "부재중", "타겟 아님, 퀄리파잉 탈락", "퀄리파잉 탈락", "기 어레인지 건", "후속 연락 예정",
        "미팅 어레인지", "담당자 연결 요청", "자료 발송 요청", "기타"
    )

    private val COMMON_RULES = """
- 음성 인식 오류 교정: 카페 14/64/입사 → 카페24, 아이맵/im앱/im맵/아이웹 → 아임웹(우리 회사), 드럽 → 드롭 등. 확신 없는 고유명사는 "(추정)"을 붙인다.
- 고객 발언과 우리 측(아임웹) 발언을 반드시 구분한다. 우리 측 추측·일반론을 고객 사실처럼 쓰지 않는다.
- 해석이나 요약 라벨을 고객 말처럼 쓰지 않는다. 원래 맥락을 유지한다.
- 애매한 수치/표현은 단정하지 말고 "확인 필요"로 남긴다.
- 말투: "~함", "~했음", "~라고 함" 같은 줄임체.
""".trimIndent()

    /** 슬랙 어레인지록: 준호님이 실제로 팀 채널에 남기는 형식 (AI 티 안 나게) */
    val SLACK_STYLE = """
[미팅어레인지 록] 작성법 — SDR이 팀 슬랙 채널에 직접 쓰는 메모처럼 쓴다.

형식 예시 (가상의 브랜드, 형식만 참고):
[미팅어레인지 록]
• 브랜드: 오로라리빙 (리빙 소품)
• 현 호스팅: 카페24 (처음부터 카페24로 구축)
• 월거래액: 약 8천 (담당자 구두, 확인 필요)
• 미팅 일시: 12/8(화) 14:00 / 성수 사무실 방문
• 미팅 참석자
    ◦ 오로라리빙: 김OO 대표(결정권자), 이OO 팀장(실무)
    ◦ 아임웹: 엄준호(SDR), AE

니즈
1. 상세페이지 수정
    a. 외주 맡기면 건당 일주일씩 걸림
    b. "제가 바꾸고 싶은 게 있어도 지금 못 바꿔요"
2. 수수료
    a. 큰 차이 아니면 굳이 옮겨야 하나 하는 입장

우려사항
• 이전 중 주문·회원 데이터 누락 걱정

제안 (준호가 말한 것)
• 노코드라 팀장님이 직접 수정 가능하다고 전달
• 이전 시 데이터 이관 지원, 수수료 비교 자료는 미팅 때 지참하기로 함

쓰는 규칙:
- 통화(와 세일즈포스 기록)에 나온 사실만 쓴다. 정보가 없는 항목은 줄째로 뺀다. 빈칸을 남기지 않는다.
- 문장은 짧게, "~함", "~상태", "~단계", "~입장" 같은 메모체. 존댓말 보고서체 금지.
- 고객 원발화는 판을 바꾸는 것만 1~3개 따옴표로.
- 우리 측이 한 말(약속, 수치, 혜택)은 '제안' 아래에만 쓰고 고객 사실과 섞지 않는다.
- 금지: 이모지, **굵게**, # 제목, "핵심", "요약하자면", "결론적으로", "인사이트", "시사점", "~것으로 보입니다", "~할 수 있습니다", AI가 썼다는 표시.
- 숫자·이름·날짜는 들린 그대로. 불확실하면 "(확인 필요)".
- 불릿은 • 와 들여쓴 ◦ 를 쓴다 (슬랙에 그대로 붙여넣을 수 있게).
""".trimIndent()

    private val FEEDBACK_GUIDE = """
콜 피드백은 SDR 코치 입장에서 쓴다. 이 콜의 목표는 미팅 어레인지 또는 다음 접점 확보.
보는 포인트: 오프닝 후킹, 고객 현황 질문, 결정권자 확인, 이의 제기 대응, 다음 액션·일정 확보, 말을 너무 많이 하진 않았는지.
- good: 잘한 점 1~2개. 통화 속 구체적 장면 근거. 칭찬용 빈말 금지.
- improve: 아쉬운 점 1~3개. "무엇을 → 어떻게 바꾸면" 형태로 구체적으로.
- try_next: 다음 비슷한 콜에서 그대로 써볼 실제 멘트 한 문장.
부재중·10초 내 거절처럼 판단할 내용이 없으면 빈 배열과 빈 문자열.
""".trimIndent()

    /**
     * 한 번의 호출로: 나/고객 판별, 과업 요약, 결과 분류, 담당자·미팅 정보,
     * 콜 피드백, 그리고 어레인지면 슬랙용 어레인지록까지
     */
    fun analyze(ctx: Context, segments: List<Segment>, callMillis: Long = System.currentTimeMillis()): CallSummary {
        val speakers = segments.map { it.speaker }.distinct()
        val transcript = segments.joinToString("\n") { "[${it.speaker}] ${it.text}" }
        val system = """
너는 아임웹(웹사이트 빌더·자사몰 구축 플랫폼) 브랜드전략팀 SDR의 통화 기록 담당이다.
입력은 CLOVA Speech가 받아쓰고 화자를 ${speakers.joinToString("/")}로 나눈 전화 통화 대화록이다.
아임웹 쪽 사람(SDR)을 "나", 상대방을 "고객"으로 판별한다. 화자 라벨이 섞여 보이면 문맥으로 판단한다.

원칙:
$COMMON_RULES

$FEEDBACK_GUIDE

$SLACK_STYLE

반드시 아래 JSON 하나만 출력한다. 설명·코드블록 없이.
{
  "me_speaker": "나에 해당하는 화자 라벨 (${speakers.joinToString(" 또는 ")})",
  "brand": "고객 브랜드명 (들린 그대로. 직접 언급이 없으면 이메일 도메인·사이트 주소 등 단서로 추정하고 '(추정)'을 붙임. 단서도 없으면 빈 문자열)",
  "company": "고객 법인명 (들린 경우만)",
  "customer_name": "고객 이름 (들린 경우만)",
  "customer_title": "고객 직함 (들린 경우만)",
  "customer_email": "고객 이메일 (들린 경우만)",
  "result": "${RESULTS.joinToString(" / ")} 중 하나",
  "summary": "세일즈포스 과업 메모용 2~4줄, 줄당 60자 안팎. 고객 현황, 고민, 관심도, 결정권자 여부, 합의 사항. 메모체(~함)",
  "next_action": "합의된 다음 액션과 날짜 (없으면 빈 문자열)",
  "is_arrange": true 또는 false (고객이 아임웹과의 미팅/화상미팅/방문에 동의하고 일시가 잡혔거나 잡기로 한 경우만 true),
  "arrange_confidence": 0.0~1.0,
  "meeting": {"datetime": "YYYY-MM-DD HH:mm (통화 일시 기준으로 '다음주 화요일' 같은 표현을 실제 날짜로 계산. 애매하면 들린 그대로 + '확인 필요')", "type": "방문/화상/유선/미정", "place": "", "attendees": "", "agenda": ""},
  "feedback": {"good": ["..."], "improve": ["..."], "try_next": "..."},
  "arrange_log": "is_arrange가 true일 때만 위 [미팅어레인지 록] 작성법대로. 아니면 빈 문자열"
}
""".trimIndent()

        val callDate = java.text.SimpleDateFormat("yyyy-MM-dd(E) HH:mm", java.util.Locale.KOREA).format(java.util.Date(callMillis))
        val text = call(ctx, system, "통화 일시: $callDate\n\n통화 대화록:\n$transcript", 7000)
        val o = parseJson(text)
        val me = o.optString("me_speaker")
        val t = segments.map { (if (it.speaker == me) "나" else "고객") to it.text }
        val m = o.optJSONObject("meeting")
        val result = o.optString("result").takeIf { it in RESULTS } ?: o.optString("result")
        val isArr = o.optBoolean("is_arrange", false)
        return CallSummary(
            summary = o.optString("summary"),
            result = result,
            nextAction = o.optString("next_action"),
            transcript = t,
            brand = o.optString("brand").ifBlank { o.optString("company") },
            customerName = o.optString("customer_name"),
            customerTitle = o.optString("customer_title"),
            customerEmail = o.optString("customer_email"),
            isArrange = isArr,
            arrangeConfidence = o.optDouble("arrange_confidence", 0.0),
            meeting = MeetingInfo(
                m?.optString("datetime").orEmpty(), m?.optString("type").orEmpty(),
                m?.optString("place").orEmpty(), m?.optString("attendees").orEmpty(), m?.optString("agenda").orEmpty()
            ),
            feedback = CallFeedback.from(o.optJSONObject("feedback")),
            arrangeLog = if (isArr) o.optString("arrange_log").trim() else ""
        )
    }

    /**
     * 어레인지 체크를 직접 했는데 AI가 어레인지로 안 본 경우에만 쓰는 추가 호출 (드묾).
     * 세포 이력이 있으면 함께 참고.
     */
    fun slackArrangeLog(ctx: Context, transcript: List<Pair<String, String>>, memo: String, sfHistory: String, callMillis: Long): String {
        val system = "너는 아임웹 SDR이다. 방금 통화로 미팅이 잡혔고, 팀 슬랙 채널에 남길 어레인지록을 쓴다.\n\n원칙:\n$COMMON_RULES\n\n$SLACK_STYLE\n\n어레인지록 본문만 출력한다."
        val user = buildString {
            append("## 통화 일시\n").append(java.text.SimpleDateFormat("yyyy-MM-dd(E) HH:mm", java.util.Locale.KOREA).format(java.util.Date(callMillis))).append("\n\n")
            if (sfHistory.isNotBlank()) append("## 세일즈포스 기록\n").append(sfHistory.take(20000)).append("\n\n")
            if (memo.isNotBlank()) append("## 통화 메모\n").append(memo).append("\n\n")
            append("## 대화록\n").append(transcript.joinToString("\n") { "${it.first}: ${it.second}" }.take(30000))
        }
        return call(ctx, system, user, 6000).trim()
    }

    /** 설정 화면 '연결 테스트' */
    fun test(ctx: Context): String {
        val r = call(ctx, "짧게 답한다.", "'연결 성공'이라고만 답해줘.", 20)
        return r.trim().take(40)
    }

    private fun call(ctx: Context, system: String, user: String, maxTokens: Int): String {
        val p = Prefs(ctx)
        val body = JSONObject()
            .put("model", p.claudeModel.ifBlank { DEFAULT_MODEL })
            .put("max_tokens", maxTokens)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20000
            readTimeout = 180000
            setRequestProperty("x-api-key", p.claudeKey.trim())
            setRequestProperty("anthropic-version", "2023-06-01")
            p.claudeWorkspace.takeIf { it.isNotBlank() }?.let { setRequestProperty("anthropic-workspace-id", it) }
            setRequestProperty("content-type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(txt).optJSONObject("error")?.optString("message") ?: txt.take(200) } catch (_: Exception) { txt.take(200) }
                throw IllegalStateException(when (code) {
                    401 -> "Claude API 키를 확인해주세요 (sk-ant-로 시작하는 값) — $msg"
                    400 -> if (msg.contains("workspace")) "서비스 계정 키는 워크스페이스 ID가 필요해요. 설정에 wrkspc_… 입력 또는 일반 키(sk-ant-api03-) 사용" else "Claude 요청 오류: $msg"
                    404 -> "Claude 모델 이름을 확인해주세요 — $msg"
                    429 -> "Claude 사용량 한도 초과 — 잠시 후 다시 ($msg)"
                    529, 503 -> "Claude 서버가 혼잡해요 — 잠시 후 다시"
                    else -> "Claude 오류 $code: $msg"
                })
            }
            val content = JSONObject(txt).optJSONArray("content") ?: JSONArray()
            return buildString {
                for (i in 0 until content.length()) {
                    val c = content.optJSONObject(i) ?: continue
                    if (c.optString("type") == "text") append(c.optString("text"))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseJson(text: String): JSONObject {
        val s = text.indexOf('{')
        val e = text.lastIndexOf('}')
        if (s < 0 || e <= s) throw IllegalStateException("Claude 응답을 읽지 못했어요: ${text.take(150)}")
        return JSONObject(text.substring(s, e + 1))
    }
}
