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
    val meeting: MeetingInfo = MeetingInfo()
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
        if (info.durationSec < Prefs(ctx).minAiSeconds) return null   // 너무 짧은 통화는 비용 절약을 위해 건너뜀
        val app = ctx.applicationContext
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
            }
        }
        return job
    }

    fun get(info: CallInfo): SummaryJob? = jobs[info.dateMillis]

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

    /** 1차 분석: 나/고객 구분, 요약, 결과 분류, 어레인지 판정, 담당자·미팅 정보 추출 */
    fun analyze(ctx: Context, segments: List<Segment>, callMillis: Long = System.currentTimeMillis()): CallSummary {
        val speakers = segments.map { it.speaker }.distinct()
        val transcript = segments.joinToString("\n") { "[${it.speaker}] ${it.text}" }
        val system = """
너는 아임웹(웹사이트 빌더·자사몰 구축 플랫폼) 브랜드전략팀 SDR의 통화 기록 담당이다.
입력은 CLOVA Speech가 받아쓰고 화자를 ${speakers.joinToString("/")}로 나눈 전화 통화 대화록이다.
아임웹 쪽 사람(SDR)을 "나", 상대방을 "고객"으로 판별한다. 화자 라벨이 섞여 보이면 문맥으로 판단한다.

원칙:
$COMMON_RULES

반드시 아래 JSON 하나만 출력한다. 설명·코드블록 없이.
{
  "me_speaker": "나에 해당하는 화자 라벨 (${speakers.joinToString(" 또는 ")})",
  "brand": "고객 브랜드명 (들린 그대로. 직접 언급이 없으면 이메일 도메인·사이트 주소 등 단서로 추정하고 '(추정)'을 붙임. 단서도 없으면 빈 문자열)",
  "company": "고객 법인명 (들린 경우만)",
  "customer_name": "고객 이름 (들린 경우만)",
  "customer_title": "고객 직함 (들린 경우만)",
  "customer_email": "고객 이메일 (들린 경우만)",
  "result": "${RESULTS.joinToString(" / ")} 중 하나",
  "summary": "세일즈포스 과업 메모용 2~4줄, 줄당 60자 안팎으로 짧게. 고객 현황(사용 플랫폼, 운영 방식), 고민, 관심도, 결정권자 여부, 합의 사항",
  "next_action": "합의된 다음 액션과 날짜 (없으면 빈 문자열)",
  "is_arrange": true 또는 false (고객이 아임웹과의 미팅/화상미팅/방문에 동의하고 일시가 잡혔거나 잡기로 한 경우만 true),
  "arrange_confidence": 0.0~1.0,
  "meeting": {"datetime": "YYYY-MM-DD HH:mm (통화 일시 기준으로 '다음주 화요일' 같은 표현을 실제 날짜로 계산. 계산이 애매하면 들린 그대로 + '확인 필요')", "type": "방문/화상/유선/미정", "place": "", "attendees": "", "agenda": ""}
}
""".trimIndent()

        val callDate = java.text.SimpleDateFormat("yyyy-MM-dd(E) HH:mm", java.util.Locale.KOREA).format(java.util.Date(callMillis))
        val text = call(ctx, system, "통화 일시: $callDate\n\n통화 대화록:\n$transcript", 4000)
        val o = parseJson(text)
        val me = o.optString("me_speaker")
        val t = segments.map { (if (it.speaker == me) "나" else "고객") to it.text }
        val m = o.optJSONObject("meeting")
        val result = o.optString("result").takeIf { it in RESULTS } ?: o.optString("result")
        return CallSummary(
            summary = o.optString("summary"),
            result = result,
            nextAction = o.optString("next_action"),
            transcript = t,
            brand = o.optString("brand").ifBlank { o.optString("company") },
            customerName = o.optString("customer_name"),
            customerTitle = o.optString("customer_title"),
            customerEmail = o.optString("customer_email"),
            isArrange = o.optBoolean("is_arrange", false),
            arrangeConfidence = o.optDouble("arrange_confidence", 0.0),
            meeting = MeetingInfo(
                m?.optString("datetime").orEmpty(), m?.optString("type").orEmpty(),
                m?.optString("place").orEmpty(), m?.optString("attendees").orEmpty(), m?.optString("agenda").orEmpty()
            )
        )
    }

    /** 2차: 세포 이력 + 이번 통화로 팀 양식 [미팅 어레인지 로그] 작성 */
    fun arrangeLog(ctx: Context, sfHistory: String, summary: CallSummary, callMillis: Long = System.currentTimeMillis()): String {
        val system = """
너는 아임웹 SDR이 미팅을 잡은 뒤 AE에게 넘기는 [미팅 어레인지 로그]를 쓴다.
AE가 최대한 많은 정보로 미팅을 준비할 수 있게, 그동안의 소통 맥락에 공백이 생기지 않도록 쓴다.

작성 원칙:
$COMMON_RULES
- 정보가 없거나 불확실한 칸은 공란. 추측으로 채우지 않는다.
- 모든 내용은 출처가 있어야 한다 (세일즈포스 날짜별 과업, 이번 통화).
- 특정 인물 이야기를 회사 전체로 일반화하지 않는다.
- 어레인지 경로는 세일즈포스 과업을 날짜순으로 빠짐없이 (부재중, 통화, 메일, 비짓, 거절, 재연락, 일정 변경까지) + 이번 통화.

양식 (그대로, 마크다운 없이 텍스트로):
[미팅 어레인지 로그]

- 사전리서치
    - 기업명:
    - 직원수:
    - 매출액/영업이익:
    - 투자 현황:
    - 카카오 플친 수:
    - 인스타 팔로워 수:
- 미팅 참석자
    - 이름:
    - 직무/직책:
    - 페르소나:
    - 어레인지 경로:
- 미팅 기대치(고객과 합의된 미팅 아젠다)
    - 일시:
    - 아젠다:
    - 고객이 축소/제외 요청한 것:
    - 미팅의 전제:
- 현황 및 페인포인트 or 후킹 메시지
    - 현황:
    - 페인포인트:
    - 후킹 메시지:
- SDR이 생각한 세일즈포인트 (스터디용)
    - 미팅 목표:
    - 공략 대상:
    - 연결 흐름:
    - 하지 말아야 할 것:
    - AE가 사실관계를 맞춰야 할 우리 측 발언:
""".trimIndent()
        val user = buildString {
            append("## 세일즈포스 기록\n").append(sfHistory.ifBlank { "(기록 없음)" }).append("\n\n")
            append("## 이번 통화 일시\n").append(java.text.SimpleDateFormat("yyyy-MM-dd(E) HH:mm", java.util.Locale.KOREA).format(java.util.Date(callMillis))).append("\n\n")
            append("## 이번 통화 요약\n").append(summary.memo()).append("\n\n")
            append("## 이번 통화 대화록\n").append(summary.transcriptText().take(30000))
        }
        return call(ctx, system, user, 8000).trim()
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
