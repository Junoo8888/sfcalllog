package com.junho.sfcalllog

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast

/** 첫 화면: 세일즈포스 연결 + 권한 설정 + 테스트 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = 0xFFFFFFFF.toInt()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun render() {
        val c = this
        val scroll = ScrollView(c).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val body = Ui.vbox(c, 20)
        scroll.addView(body)

        body.addView(Ui.text(c, "세포 콜로그", 26f, Ui.TEXT, bold = true))
        body.addView(Ui.text(c, "통화가 끝나면 세일즈포스에 바로 기록", 14f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 4))

        // 바로가기
        val unreg = try { CallStore.all(c).count { it.status == CallRecord.STATUS_NEW && System.currentTimeMillis() - it.id < 7 * 86400_000L } } catch (_: Exception) { 0 }
        val nav = Ui.hbox(c)
        nav.addView(Ui.button(c, "📋 콜 리스트" + if (unreg > 0) " ($unreg)" else "") { startActivity(Intent(c, CallListActivity::class.java)) },
            LinearLayout.LayoutParams(0, Ui.dp(c, 52), 1f))
        nav.addView(Ui.button(c, "📅 캘린더", primary = false) { startActivity(Intent(c, CallCalendarActivity::class.java)) },
            LinearLayout.LayoutParams(0, Ui.dp(c, 52), 1f).apply { leftMargin = Ui.dp(c, 8) })
        nav.addView(Ui.button(c, "🎯 목표", primary = false) { startActivity(Intent(c, GoalActivity::class.java)) },
            LinearLayout.LayoutParams(0, Ui.dp(c, 52), 1f).apply { leftMargin = Ui.dp(c, 8) })
        body.addView(nav, Ui.lp(c, Ui.MATCH, Ui.WRAP, 16))
        if (unreg > 0) body.addView(Ui.text(c, "⚠ 최근 7일 세포 미등록 통화 ${unreg}건", 13f, Ui.RED), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))

        // ① 세일즈포스 연결
        val sfCard = card(body, "① 세일즈포스 연결")
        if (prefs.isLoggedIn) {
            sfCard.addView(Ui.text(c, "✓ 연결됨" + (if (prefs.userName.isNotEmpty()) " · ${prefs.userName}" else ""), 15f, Ui.GREEN, bold = true))
            sfCard.addView(Ui.text(c, prefs.instanceUrl, 12f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 2))
            val row = Ui.hbox(c)
            row.addView(Ui.button(c, "다시 로그인", primary = false) { startLogin() }, LinearLayout.LayoutParams(0, Ui.dp(c, 46), 1f))
            row.addView(Ui.button(c, "로그아웃", primary = false) { prefs.logout(); render() },
                LinearLayout.LayoutParams(0, Ui.dp(c, 46), 1f).apply { leftMargin = Ui.dp(c, 8) })
            sfCard.addView(row, Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))
        } else {
            sfCard.addView(Ui.text(c, "Connected App 정보를 넣고 로그인하세요.", 14f, Ui.SUB))
            val key = input("Consumer Key", prefs.consumerKey, secret = false)
            val sec = input("Consumer Secret (없으면 비워두기)", prefs.consumerSecret, secret = true)
            val host = input("로그인 주소", prefs.loginHost, secret = false)
            sfCard.addView(key, Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
            sfCard.addView(sec, Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
            sfCard.addView(host, Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
            sfCard.addView(Ui.button(c, "저장하고 세일즈포스 로그인") {
                prefs.consumerKey = key.text.toString()
                prefs.consumerSecret = sec.text.toString()
                prefs.loginHost = host.text.toString()
                if (prefs.consumerKey.isEmpty()) toast("Consumer Key를 입력해주세요") else startLogin()
            }, Ui.lp(c, Ui.MATCH, Ui.dp(c, 50), 12))
            sfCard.addView(Ui.text(c, "Connected App 콜백 URL에 ${Prefs.REDIRECT_URI} 가 등록돼 있어야 합니다.", 12f, Ui.SUB),
                Ui.lp(c, Ui.MATCH, Ui.WRAP, 8))
        }

        // ② 권한
        val pCard = card(body, "② 폰 권한 (모두 ✓ 되어야 함)")
        permRow(pCard, "전화 상태 · 통화기록 읽기",
            granted(Manifest.permission.READ_PHONE_STATE) && granted(Manifest.permission.READ_CALL_LOG)) {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG), 1)
        }
        permRow(pCard, "다른 앱 위에 표시 (팝업)", Settings.canDrawOverlays(c)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        permRow(pCard, "연락처 읽기 (저장된 이름으로 브랜드 추정)", granted(Manifest.permission.READ_CONTACTS)) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 4)
        }
        val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(Manifest.permission.POST_NOTIFICATIONS)
        permRow(pCard, "알림 (팝업이 막힐 때 대신 알림)", notifOk) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            }
        }
        val pm = getSystemService(PowerManager::class.java)
        permRow(pCard, "배터리 사용 제한 없음", pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        // ③ 사용
        val uCard = card(body, "③ 사용")
        val sw = Switch(c).apply {
            text = "통화 끝나면 기록 여부 묻기"
            textSize = 15f
            isChecked = prefs.enabled
            setOnCheckedChangeListener { _, on -> prefs.enabled = on }
        }
        uCard.addView(sw, Ui.lp(c, Ui.MATCH, Ui.WRAP, 0))
        uCard.addView(Ui.button(c, "팝업 미리보기 (마지막 통화로)", primary = false) { previewPopup() },
            Ui.lp(c, Ui.MATCH, Ui.dp(c, 48), 12))
        uCard.addView(Ui.button(c, "마지막 통화 지금 기록하기", primary = false) { openLastCall() },
            Ui.lp(c, Ui.MATCH, Ui.dp(c, 48), 8))
        val ignored = prefs.ignoredNumbers.size
        if (ignored > 0) {
            uCard.addView(Ui.button(c, "'안 묻기' 번호 ${ignored}개 초기화", primary = false) {
                prefs.ignoredNumbers = emptySet(); render()
            }, Ui.lp(c, Ui.MATCH, Ui.dp(c, 48), 8))
        }

        // ④ 통화 내용 AI 요약
        val aCard = card(body, "④ 통화 내용 AI 처리")
        aCard.addView(Ui.text(c, "갤럭시 통화 녹음 → 클로바(화자 구분) → Claude(요약·어레인지 판정) → 세포 메모 자동 입력", 13f, Ui.SUB))
        val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        permRow(aCard, "통화 녹음 파일 읽기", granted(audioPerm)) {
            requestPermissions(arrayOf(audioPerm), 3)
        }
        aCard.addView(Ui.text(c, "클로바 (받아쓰기 + 화자 구분)", 14f, Ui.TEXT, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))
        val cUrl = input("CLOVA Invoke URL", prefs.clovaUrl, secret = false)
        aCard.addView(cUrl, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        val cSecret = input("CLOVA Secret Key", prefs.clovaSecret, secret = true)
        aCard.addView(cSecret, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        aCard.addView(Ui.text(c, "Claude (판정 · 요약 · 어레인지록)", 14f, Ui.TEXT, bold = true), Ui.lp(c, Ui.MATCH, Ui.WRAP, 12))
        val aKey = input("Claude API 키 (sk-ant-…)", prefs.claudeKey, secret = true)
        aCard.addView(aKey, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        val aWs = input("워크스페이스 ID (sk-ant-svc- 키일 때만, wrkspc_…)", prefs.claudeWorkspace, secret = false)
        aCard.addView(aWs, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        val aModel = input("모델 (비워두면 ${ClaudeAnalyzer.DEFAULT_MODEL})", prefs.claudeModel, secret = false)
        aCard.addView(aModel, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        val minSec = input("이보다 짧은 통화는 AI 생략 (초)", prefs.minAiSeconds.toString(), secret = false).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        aCard.addView(minSec, Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        val aiSw = Switch(c).apply {
            text = "통화 끝나면 AI 처리 켜기"
            textSize = 15f
            isChecked = prefs.aiEnabled
            setOnCheckedChangeListener { _, on -> prefs.aiEnabled = on }
        }
        aCard.addView(aiSw, Ui.lp(c, Ui.MATCH, Ui.WRAP, 10))
        aCard.addView(Ui.text(c, "대화록·콜 피드백은 이 폰에만 저장되고 세포에는 요약(어레인지면 어레인지록)만 들어가요.", 12f, Ui.SUB), Ui.lp(c, Ui.MATCH, Ui.WRAP, 6))
        aCard.addView(Ui.button(c, "저장하고 Claude 연결 테스트") { btn ->
            prefs.clovaUrl = cUrl.text.toString()
            prefs.clovaSecret = cSecret.text.toString()
            prefs.claudeKey = aKey.text.toString()
            prefs.claudeModel = aModel.text.toString()
            prefs.claudeWorkspace = aWs.text.toString()
            prefs.minAiSeconds = minSec.text.toString().toIntOrNull() ?: 15
            if (prefs.clovaUrl.isEmpty() || prefs.clovaSecret.isEmpty() || prefs.claudeKey.isEmpty()) {
                toast("클로바 URL·Secret, Claude 키를 모두 입력해주세요"); return@button
            }
            if (!prefs.claudeKey.startsWith("sk-ant-")) toast("Claude 키는 보통 sk-ant- 로 시작해요. 키 ID가 아닌 실제 키인지 확인해주세요")
            btn.isEnabled = false
            java.util.concurrent.Executors.newSingleThreadExecutor().execute {
                val msg = try {
                    val r = ClaudeAnalyzer.test(this)
                    prefs.aiEnabled = true
                    "✓ Claude 응답: $r (클로바는 첫 통화 때 확인돼요)"
                } catch (e: Exception) {
                    "연결 실패: ${e.message}"
                }
                runOnUiThread { toast(msg); render() }
            }
        }, Ui.lp(c, Ui.MATCH, Ui.dp(c, 48), 10))

        intent?.getStringExtra("loginMessage")?.let {
            body.addView(Ui.text(c, it, 13f, if (it.contains("실패")) Ui.RED else Ui.GREEN), Ui.lp(c, Ui.MATCH, Ui.WRAP, 16))
        }

        setContentView(scroll)
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val box = Ui.vbox(this, 16).apply { background = Ui.rounded(this@MainActivity, 0xFFF9FAFB.toInt(), 16, 0xFFE5E8EB.toInt()) }
        box.addView(Ui.text(this, title, 17f, Ui.TEXT, bold = true), Ui.lp(this, Ui.MATCH, Ui.WRAP, 0).apply { bottomMargin = Ui.dp(this@MainActivity, 8) })
        parent.addView(box, Ui.lp(this, Ui.MATCH, Ui.WRAP, 20))
        return box
    }

    private fun permRow(parent: LinearLayout, label: String, ok: Boolean, onFix: () -> Unit) {
        val row = Ui.hbox(this)
        row.addView(Ui.text(this, (if (ok) "✓  " else "✗  ") + label, 15f, if (ok) Ui.GREEN else Ui.TEXT),
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        if (!ok) row.addView(Ui.button(this, "설정") { onFix() }, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(this, 40)))
        parent.addView(row, Ui.lp(this, Ui.MATCH, Ui.WRAP, 8))
    }

    private fun input(hint: String, value: String, secret: Boolean): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        background = Ui.rounded(this@MainActivity, 0xFFFFFFFF.toInt(), 10, 0xFFE5E8EB.toInt())
        setPadding(Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 10), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 10))
    }

    private fun startLogin() {
        try {
            val url = SalesforceClient(this).buildAuthorizeUrl()
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("브라우저를 열 수 없어요: ${e.message}")
        }
    }

    private fun lastCallOrToast(): CallInfo? {
        if (!granted(Manifest.permission.READ_CALL_LOG)) { toast("먼저 통화기록 권한을 켜주세요"); return null }
        val info = CallLogReader.query(this)
        if (info == null) toast("통화기록이 없어요")
        return info
    }

    private fun previewPopup() {
        val info = lastCallOrToast() ?: return
        if (!Settings.canDrawOverlays(this)) { toast("'다른 앱 위에 표시' 권한을 먼저 켜주세요"); return }
        OverlayPrompt.show(applicationContext, info)
        moveTaskToBack(true)
    }

    private fun openLastCall() {
        val info = lastCallOrToast() ?: return
        startActivity(info.toBundleExtras(Intent(this, LogCallActivity::class.java)))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
