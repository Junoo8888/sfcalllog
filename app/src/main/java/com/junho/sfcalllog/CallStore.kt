package com.junho.sfcalllog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 콜 피드백 (Claude가 요약과 함께 한 번에 작성) */
data class CallFeedback(
    val good: List<String> = emptyList(),
    val improve: List<String> = emptyList(),
    val tryNext: String = ""
) {
    fun isEmpty() = good.isEmpty() && improve.isEmpty() && tryNext.isBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("good", JSONArray(good)).put("improve", JSONArray(improve)).put("try_next", tryNext)

    companion object {
        fun from(o: JSONObject?): CallFeedback {
            if (o == null) return CallFeedback()
            fun list(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
            return CallFeedback(list("good"), list("improve"), o.optString("try_next"))
        }
    }
}

/** 폰 안에만 저장되는 콜 기록 (대화 원문 포함 — 세포로는 보내지 않음) */
data class CallRecord(
    val id: Long,                       // 통화 시작 시각 (ms)
    val number: String,
    val durationSec: Int,
    val outgoing: Boolean,
    var contactName: String = "",
    var status: String = STATUS_NEW,    // new / registered / skipped
    var leadName: String = "",
    var taskId: String = "",
    var needsSummary: Boolean = false,  // 요약 전에 등록 → 요약 도착하면 과업에 자동 추가
    var isArrange: Boolean = false,
    var brand: String = "",
    var result: String = "",
    var memo: String = "",
    var arrangeLog: String = "",
    var feedback: CallFeedback = CallFeedback(),
    var transcript: List<Pair<String, String>> = emptyList(),
    var aiNote: String = ""             // AI 생략·실패 사유
) {
    fun info() = CallInfo(number, durationSec, outgoing, id)

    /** 말한 비율 (글자 수 기준) */
    fun talkRatio(): Int? {
        val me = transcript.filter { it.first == "나" }.sumOf { it.second.length }
        val all = transcript.sumOf { it.second.length }
        return if (all == 0) null else (me * 100 / all)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("number", number).put("durationSec", durationSec).put("outgoing", outgoing)
        .put("contactName", contactName).put("status", status).put("leadName", leadName).put("taskId", taskId)
        .put("needsSummary", needsSummary).put("isArrange", isArrange).put("brand", brand).put("result", result)
        .put("memo", memo).put("arrangeLog", arrangeLog).put("feedback", feedback.toJson()).put("aiNote", aiNote)
        .put("transcript", JSONArray().apply { transcript.forEach { put(JSONArray().put(it.first).put(it.second)) } })

    companion object {
        const val STATUS_NEW = "new"
        const val STATUS_REGISTERED = "registered"
        const val STATUS_SKIPPED = "skipped"

        fun from(o: JSONObject) = CallRecord(
            o.getLong("id"), o.optString("number"), o.optInt("durationSec"), o.optBoolean("outgoing", true),
            o.optString("contactName"), o.optString("status", STATUS_NEW), o.optString("leadName"), o.optString("taskId"),
            o.optBoolean("needsSummary"), o.optBoolean("isArrange"), o.optString("brand"), o.optString("result"),
            o.optString("memo"), o.optString("arrangeLog"), CallFeedback.from(o.optJSONObject("feedback")),
            o.optJSONArray("transcript")?.let { a ->
                (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.optString(0) to it.optString(1) } }
            } ?: emptyList(),
            o.optString("aiNote")
        )
    }
}

object CallStore {
    private const val MAX = 1500
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "calls.json")

    fun all(ctx: Context): List<CallRecord> = synchronized(lock) { read(ctx) }.sortedByDescending { it.id }

    fun get(ctx: Context, id: Long): CallRecord? = synchronized(lock) { read(ctx).firstOrNull { it.id == id } }

    /** 통화가 끝나면 기록 생성 (이미 있으면 그대로) */
    fun ensure(ctx: Context, info: CallInfo, contactName: String?): CallRecord = synchronized(lock) {
        val list = read(ctx)
        list.firstOrNull { it.id == info.dateMillis }?.let { return it }
        val r = CallRecord(info.dateMillis, info.number, info.durationSec, info.outgoing, contactName ?: "")
        list += r
        write(ctx, list)
        r
    }

    fun update(ctx: Context, info: CallInfo, block: (CallRecord) -> Unit) = synchronized(lock) {
        val list = read(ctx)
        val r = list.firstOrNull { it.id == info.dateMillis }
            ?: CallRecord(info.dateMillis, info.number, info.durationSec, info.outgoing).also { list += it }
        block(r)
        write(ctx, list)
    }

    private fun read(ctx: Context): MutableList<CallRecord> {
        val f = file(ctx)
        if (!f.exists()) return mutableListOf()
        return try {
            val a = JSONArray(f.readText())
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { runCatching { CallRecord.from(it) }.getOrNull() } }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun write(ctx: Context, list: List<CallRecord>) {
        val keep = list.sortedByDescending { it.id }.take(MAX)
        val a = JSONArray()
        keep.forEach { a.put(it.toJson()) }
        val f = file(ctx)
        val tmp = File(f.parentFile, "calls.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(f)
    }
}
