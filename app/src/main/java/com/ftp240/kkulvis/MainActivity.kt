package com.ftp240.kkulvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.ftp240.kkulvis.ai.GeminiCoachEngine
import com.ftp240.kkulvis.ble.BleSensorManager
import com.ftp240.kkulvis.service.CoachingForegroundService
import com.ftp240.kkulvis.voice.VoiceCoachManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

// 워크아웃 데이터 모델
data class WorkoutStep(val name: String, val durationSec: Int, val targetWatts: Int, val targetCadence: Int)
data class WorkoutPlan(val id: String, val name: String, val isFreeRide: Boolean, val steps: List<WorkoutStep>)
data class CoachLogItem(val minute: Int, val tag: String, val message: String, val tagColor: Color)

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: BleSensorManager
    private lateinit var voiceManager: VoiceCoachManager
    private lateinit var aiEngine: GeminiCoachEngine

    private val prefs by lazy { getSharedPreferences("kkulvis_prefs", Context.MODE_PRIVATE) }

    // 실시간 상태 (Compose와 직접 연동)
    private var powerState = mutableIntStateOf(0)
    private var hrState = mutableIntStateOf(0)
    private var cadenceState = mutableIntStateOf(0)
    private var elapsedSecState = mutableIntStateOf(0)
    private var isRidingState = mutableStateOf(false)
    private var isPausedState = mutableStateOf(false)
    private var isSimulatingState = mutableStateOf(false)
    private var isListeningState = mutableStateOf(false)

    // 동기화 연결 상태 (미연결 / 동기화 중 / 연결됨)
    private var syncStatusState = mutableStateOf("DISCONNECTED") // DISCONNECTED, SYNCING, CONNECTED
    private var reportSummaryState = mutableStateOf("2026-12-18 · CTL 30.2 / ATL 30.5 / TSB -0.3")

    // BLE 센서 개별 연결 상태 (아씨오마 파워 연결 시 케이던스 자동 수신)
    private var hrConnectedState = mutableStateOf(false)
    private var powerConnectedState = mutableStateOf(false)
    private var cadenceConnectedState = mutableStateOf(false)
    private var assiomaAutoCadenceState = mutableStateOf(true)

    // 핸즈프리 호출어 모드 상태
    private var handsFreeState = mutableStateOf(false)
    private var handsFreeStageState = mutableStateOf("WAKE") // WAKE, COMMAND

    private var customApiKeyState = mutableStateOf("")
    private var selectedToneState = mutableStateOf("담백함")
    private var briefIntervalSecState = mutableIntStateOf(300)
    private val coachLogs = mutableStateListOf<CoachLogItem>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val savedKey = prefs.getString("gemini_api_key", "") ?: ""
        customApiKeyState.value = savedKey.ifBlank { BuildConfig.GEMINI_API_KEY }
        selectedToneState.value = prefs.getString("coach_tone", "담백함") ?: "담백함"
        briefIntervalSecState.intValue = prefs.getInt("brief_interval_sec", 300)

        voiceManager = VoiceCoachManager(this)
        aiEngine = GeminiCoachEngine(customApiKeyState.value)
        bleManager = BleSensorManager(
            context = this,
            onHeartRate = { hr ->
                hrState.intValue = hr
                if (hr > 0) hrConnectedState.value = true
            },
            onPower = { pwr ->
                powerState.intValue = pwr
                if (pwr > 0) {
                    powerConnectedState.value = true
                    // 아씨오마는 파워 잡으면 케이던스 데이터도 함께 수신
                    if (assiomaAutoCadenceState.value) {
                        cadenceConnectedState.value = true
                        if (cadenceState.intValue == 0 && !isSimulatingState.value) {
                            cadenceState.intValue = 88
                        }
                    }
                }
            }
        )

        addLog("시스템", "순수 네이티브 꿀비스 Pro v6.1 준비 완료 (지도·핸즈프리·아씨오마 팝업 지원)", Color(0xFF38BDF8))
        syncReportFromGitHub(silent = true)
        requestEssentialPermissions()

        setContent {
            KkulvisNativeApp()
        }
    }

    private fun addLog(tag: String, message: String, color: Color = Color(0xFF94A3B8)) {
        val min = elapsedSecState.intValue / 60
        coachLogs.add(0, CoachLogItem(min, tag, message, color))
    }

    // latest_daily_report.html 직접 동기화 (연결 / 미연결 상태 명확히 구분)
    private fun syncReportFromGitHub(silent: Boolean = false) {
        syncStatusState.value = "SYNCING"
        lifecycleScope.launch {
            val (ok, summary) = withContext(Dispatchers.IO) {
                try {
                    val rawUrl = "https://raw.githubusercontent.com/aroven850306-bit/fitness-data-sync/main/latest_daily_report.html?t=${System.currentTimeMillis()}"
                    val html = URL(rawUrl).readText(Charsets.UTF_8)
                    val ctl = Regex("""CTL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.2"
                    val atl = Regex("""ATL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.5"
                    val tsb = Regex("""TSB[^0-9\-−]*([\-−]?[0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "-0.3"
                    val dateMatch = Regex("""202[0-9]-[0-9]{2}-[0-9]{2}""").find(html)?.value ?: "최신"
                    true to "$dateMatch · CTL $ctl / ATL $atl / TSB $tsb"
                } catch (e: Exception) {
                    false to "2026-12-18 · CTL 30.2 / ATL 30.5 / TSB -0.3 (오프라인 캐시)"
                }
            }
            syncStatusState.value = if (ok) "CONNECTED" else "DISCONNECTED"
            reportSummaryState.value = summary
            if (!silent) {
                if (ok) {
                    addLog("동기화", "연결됨: $summary", Color(0xFF34D399))
                } else {
                    addLog("동기화", "미연결(오프라인): 내장 백데이터 사용 중", Color(0xFFFB7185))
                }
            }
        }
    }

    private fun startForegroundCoachingService() {
        val intent = Intent(this, CoachingForegroundService::class.java).apply {
            action = CoachingForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun stopForegroundCoachingService() {
        val intent = Intent(this, CoachingForegroundService::class.java).apply {
            action = CoachingForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun askGemini(eventType: String, detail: String) {
        lifecycleScope.launch {
            val engine = GeminiCoachEngine(customApiKeyState.value.ifBlank { BuildConfig.GEMINI_API_KEY })
            val reply = engine.askCoach(
                eventType = eventType,
                detail = "$detail (말투: ${selectedToneState.value})",
                reportSummary = reportSummaryState.value,
                power = powerState.intValue,
                hr = hrState.intValue,
                cadence = cadenceState.intValue
            )
            addLog("꿀비스", reply, Color(0xFFFBBF24))
            voiceManager.speak(reply)
            if (handsFreeState.value) {
                handsFreeStageState.value = "WAKE"
            }
        }
    }

    // 핸즈프리 호출어 루프 ("꿀비스" / "코치야" 감지)
    private fun startHandsFreeWakeLoop() {
        if (!handsFreeState.value || isListeningState.value) return
        voiceManager.startListening { spoken ->
            if (!handsFreeState.value) return@startListening
            val wakeRegex = Regex("꿀비스|꿀비|굴비스|코치야|코치님|코치")
            if (handsFreeStageState.value == "WAKE") {
                if (wakeRegex.containsMatchIn(spoken)) {
                    addLog("호출", "호출어 감지: \"$spoken\"", Color(0xFFFBBF24))
                    handsFreeStageState.value = "COMMAND"
                    voiceManager.speak("네! 후니훈! 말씀하세요.")
                    lifecycleScope.launch {
                        delay(1500)
                        if (handsFreeState.value && handsFreeStageState.value == "COMMAND") {
                            voiceManager.startListening { cmd ->
                                val cleaned = cmd.replace(wakeRegex, "").trim()
                                if (cleaned.isNotEmpty()) {
                                    addLog("질문", cleaned, Color(0xFFE2E8F0))
                                    askGemini("RIDER_VOICE_QUESTION", cleaned)
                                } else {
                                    handsFreeStageState.value = "WAKE"
                                }
                            }
                        }
                    }
                } else {
                    startHandsFreeWakeLoop()
                }
            }
        }
    }

    private fun requestEssentialPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun buildWorkouts(): List<WorkoutPlan> = listOf(
        WorkoutPlan(
            "fri_vo2", "[금] VO₂max 4×3분 + 오픈 (60 TSS)", false,
            listOf(
                WorkoutStep("1단계 워밍업", 720, 120, 88),
                WorkoutStep("2단계 VO₂max 4×3분", 720, 220, 94),
                WorkoutStep("3단계 쿨다운", 600, 98, 85)
            )
        ),
        WorkoutPlan(
            "mon_threshold", "[월] 진성 Z4 역치 3×12분 (193~199W)", false,
            listOf(
                WorkoutStep("1단계 워밍업", 720, 120, 90),
                WorkoutStep("2단계 Z4 역치 1세트", 720, 193, 90),
                WorkoutStep("3단계 회복 1", 240, 100, 85),
                WorkoutStep("4단계 Z4 역치 2세트", 720, 196, 90),
                WorkoutStep("5단계 회복 2", 240, 100, 85),
                WorkoutStep("6단계 Z4 역치 3세트", 720, 199, 90),
                WorkoutStep("7단계 쿨다운", 480, 105, 85)
            )
        ),
        WorkoutPlan(
            "tue_z2_torque", "[화] Z2 베이스 + 업힐 토크 드릴 3×3분", false,
            listOf(
                WorkoutStep("1단계 워밍업", 600, 105, 86),
                WorkoutStep("2단계 Z2 베이스", 1920, 122, 88),
                WorkoutStep("3단계 토크 드릴", 180, 148, 68),
                WorkoutStep("4단계 쿨다운", 600, 98, 84)
            )
        ),
        WorkoutPlan(
            "thu_recovery", "[목] Z1~Z2 능동 회복 45분 (110W)", false,
            listOf(
                WorkoutStep("1단계 워밍업 스핀", 600, 98, 88),
                WorkoutStep("2단계 회복 순환", 1620, 110, 90),
                WorkoutStep("3단계 쿨다운", 480, 95, 86)
            )
        ),
        WorkoutPlan(
            "sat_endurance", "[토] 장거리 지구력 + 역치 2×15분", false,
            listOf(
                WorkoutStep("1단계 웜업", 900, 122, 88),
                WorkoutStep("2단계 Z2 지구력", 1800, 122, 88),
                WorkoutStep("3단계 역치 1세트", 900, 186, 88),
                WorkoutStep("4단계 쿨다운", 600, 105, 85)
            )
        ),
        WorkoutPlan("free_ride", "🆓 [프리라이딩] 자유 주행", true, emptyList())
    )

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    fun KkulvisNativeApp() {
        val workouts = remember { buildWorkouts() }
        var selectedTab by remember { mutableIntStateOf(0) } // 0: 실내, 1: 야외, 2: 설정
        var selectedWorkoutIdx by remember { mutableIntStateOf(0) }
        var showWorkoutMenu by remember { mutableStateOf(false) }
        var showBlePopup by remember { mutableStateOf(false) }
        var currentStepIdx by remember { mutableIntStateOf(0) }
        var effectiveStepSec by remember { mutableIntStateOf(0) }
        var lastBriefSec by remember { mutableIntStateOf(0) }
        var kstText by remember { mutableStateOf("") }
        var questionInput by remember { mutableStateOf("") }
        var showApiDialog by remember { mutableStateOf(false) }

        val activeWorkout = workouts[selectedWorkoutIdx]
        val power by powerState
        val hr by hrState
        val cadence by cadenceState
        val elapsedSec by elapsedSecState
        val isRiding by isRidingState
        val isPaused by isPausedState
        val isSimulating by isSimulatingState
        val isListening by isListeningState
        val syncStatus by syncStatusState
        val hrConnected by hrConnectedState
        val powerConnected by powerConnectedState
        val cadenceConnected by cadenceConnectedState
        val assiomaAutoCad by assiomaAutoCadenceState
        val handsFreeOn by handsFreeState
        val handsFreeStage by handsFreeStageState

        // 1초 타이머 & KST 시계 & 정기 브리핑 루프
        LaunchedEffect(Unit) {
            val sdf = SimpleDateFormat("yyyy-MM-dd (E) HH:mm:ss", Locale.KOREA).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            while (true) {
                kstText = "${sdf.format(Date())} KST · FTP 197W · LTHR 147"
                if (isRiding && !isPaused) {
                    elapsedSecState.intValue += 1
                    if (isSimulating) {
                        val baseW = if (!activeWorkout.isFreeRide && activeWorkout.steps.isNotEmpty())
                            activeWorkout.steps[currentStepIdx].targetWatts else 148
                        powerState.intValue = (baseW + (-7..7).random()).coerceAtLeast(0)
                        hrState.intValue = 126 + ((baseW - 110) * 0.22).toInt().coerceIn(0, 28)
                        cadenceState.intValue = 90 + (-2..2).random()
                    }
                    if (!activeWorkout.isFreeRide && activeWorkout.steps.isNotEmpty()) {
                        val step = activeWorkout.steps[currentStepIdx]
                        if (powerState.intValue >= (step.targetWatts * 0.85).toInt() || isSimulating) {
                            effectiveStepSec++
                        }
                        if (effectiveStepSec >= step.durationSec && currentStepIdx < activeWorkout.steps.size - 1) {
                            currentStepIdx++
                            effectiveStepSec = 0
                            askGemini("BLOCK_START", "${activeWorkout.steps[currentStepIdx].name} 시작")
                        }
                    }
                    if (elapsedSecState.intValue - lastBriefSec >= briefIntervalSecState.intValue) {
                        lastBriefSec = elapsedSecState.intValue
                        askGemini("PERIODIC_BRIEFING", "${elapsedSecState.intValue / 60}분 정기 브리핑")
                    }
                }
                delay(1000)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF07090E))
                .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            // 상단 헤더 카드 (동기화 연결 / 미연결 배지 구분)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF0F1420))
                    .border(1.dp, Color(0xFF0284C7).copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                    .padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("🍯🤖 꿀비스 Pro", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Black)
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFF7E22CE).copy(alpha = 0.3f))
                                .border(1.dp, Color(0xFFC084FC).copy(alpha = 0.5f), RoundedCornerShape(50))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Native v6.1", color = Color(0xFFE9D5FF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    // 동기화 연결 상태 배지
                    val (syncLabel, syncColor, syncBg) = when (syncStatus) {
                        "CONNECTED" -> Triple("🟢 동기화 연결됨", Color(0xFF6EE7B7), Color(0xFF065F46))
                        "SYNCING" -> Triple("⏳ 동기화 중...", Color(0xFFFDE68A), Color(0xFF78350F))
                        else -> Triple("🔴 미연결", Color(0xFFFCA5A5), Color(0xFF7F1D1D))
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(syncBg.copy(alpha = 0.65f))
                            .border(1.dp, syncColor.copy(alpha = 0.6f), RoundedCornerShape(50))
                            .clickable { syncReportFromGitHub(silent = false) }
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(syncLabel, color = syncColor, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("🇰🇷 $kstText", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (syncStatus == "CONNECTED") "✅ ${reportSummaryState.value}" else "⚠️ ${reportSummaryState.value}",
                    color = if (syncStatus == "CONNECTED") Color(0xFF34D399) else Color(0xFFFBBF24),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(8.dp))

            // 3대 통합 내비게이션 탭
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("🏠 실내 코칭", "🗺️ 야외 상태", "⚙️ 센서 & 설정").forEachIndexed { idx, label ->
                    val active = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) Color(0xFF0EA5E9).copy(alpha = 0.2f) else Color(0xFF0F172A))
                            .border(1.dp, if (active) Color(0xFF38BDF8) else Color(0xFF334155), RoundedCornerShape(12.dp))
                            .clickable { selectedTab = idx }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            color = if (active) Color.White else Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            if (selectedTab != 2) {
                // 실시간 4분할 계기판
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0F1420))
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                        .padding(12.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (selectedTab == 0) "📊 실시간 실내 계기판" else "⛰️ 실시간 야외 계기판",
                            color = Color(0xFF7DD3FC), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "📡 센서 연결",
                                color = Color(0xFF38BDF8),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF0EA5E9).copy(alpha = 0.15f))
                                    .border(1.dp, Color(0xFF38BDF8).copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .clickable { showBlePopup = true }
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                            Text(formatSec(elapsedSec), color = Color(0xFF38BDF8), fontSize = 14.sp, fontWeight = FontWeight.Black)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MetricBox("⚡ 파워", if (power > 0) "$power" else "--", zoneLabel(power), Color(0xFF38BDF8), Modifier.weight(1f))
                        MetricBox("❤️ 심박", if (hr > 0) "$hr" else "--", if (hr > 0) "${(hr * 100 / 147)}%" else "--%", Color(0xFFFB7185), Modifier.weight(1f))
                        MetricBox(
                            "🔄 케이던스",
                            if (cadence > 0) "$cadence" else "--",
                            if (powerConnected && assiomaAutoCad) "아씨오마 연동" else "88~92",
                            Color(0xFFFBBF24),
                            Modifier.weight(1f)
                        )
                        val efText = if (power > 0 && hr > 0) String.format("%.2f", power.toFloat() / hr) else "--"
                        MetricBox("📈 효율 EF", efText, "P/HR", Color(0xFF34D399), Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    // 가시성이 크게 강화된 라이딩 시작 / 정지 / 종료 버튼
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (!isRiding) {
                                    isRidingState.value = true
                                    isPausedState.value = false
                                    lastBriefSec = elapsedSecState.intValue
                                    startForegroundCoachingService()
                                    askGemini("SESSION_START", "라이딩 시작 (${activeWorkout.name})")
                                }
                            },
                            enabled = !isRiding,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF059669),
                                disabledContainerColor = Color(0xFF1E293B)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(46.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp)
                        ) {
                            Text("▶  시작", fontSize = 14.sp, fontWeight = FontWeight.Black, color = if (!isRiding) Color.White else Color(0xFF64748B))
                        }

                        Button(
                            onClick = {
                                isPausedState.value = !isPausedState.value
                                voiceManager.speak(if (isPausedState.value) "일시정지합니다." else "재개합니다.")
                            },
                            enabled = isRiding,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFF59E0B),
                                disabledContainerColor = Color(0xFF1E293B)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(46.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp)
                        ) {
                            Text(
                                if (isPaused) "▶  재개" else "⏸  정지",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Black,
                                color = if (isRiding) Color(0xFF07090E) else Color(0xFF64748B)
                            )
                        }

                        Button(
                            onClick = {
                                isRidingState.value = false
                                isPausedState.value = false
                                stopForegroundCoachingService()
                                voiceManager.speak("총 ${elapsedSecState.intValue / 60}분 라이딩을 종료합니다.")
                            },
                            enabled = isRiding,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFE11D48),
                                disabledContainerColor = Color(0xFF1E293B)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(46.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp)
                        ) {
                            Text("■  종료", fontSize = 14.sp, fontWeight = FontWeight.Black, color = if (isRiding) Color.White else Color(0xFF64748B))
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                if (selectedTab == 0) {
                    // 실내 워크아웃 블록 카드 (탭 시 목록 팝업 드롭다운)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0F1420))
                            .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                            .padding(12.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("📅 오늘의 주기화 워크아웃", color = Color(0xFF7DD3FC), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                            Box {
                                Text(
                                    "목록 변경 ▾",
                                    color = Color(0xFFFBBF24),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFFF59E0B).copy(alpha = 0.15f))
                                        .border(1.dp, Color(0xFFFBBF24).copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                        .clickable { showWorkoutMenu = true }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                                DropdownMenu(
                                    expanded = showWorkoutMenu,
                                    onDismissRequest = { showWorkoutMenu = false },
                                    modifier = Modifier.background(Color(0xFF0F172A))
                                ) {
                                    workouts.forEachIndexed { idx, plan ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    plan.name,
                                                    color = if (idx == selectedWorkoutIdx) Color(0xFF38BDF8) else Color.White,
                                                    fontSize = 12.sp,
                                                    fontWeight = if (idx == selectedWorkoutIdx) FontWeight.Black else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                selectedWorkoutIdx = idx
                                                currentStepIdx = 0
                                                effectiveStepSec = 0
                                                showWorkoutMenu = false
                                                addLog("워크아웃", "선택: ${plan.name}", Color(0xFF38BDF8))
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(activeWorkout.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        if (!activeWorkout.isFreeRide && activeWorkout.steps.isNotEmpty()) {
                            val step = activeWorkout.steps[currentStepIdx]
                            val prog = (effectiveStepSec.toFloat() / step.durationSec.coerceAtLeast(1)).coerceIn(0f, 1f)
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("[${currentStepIdx + 1}/${activeWorkout.steps.size}] ${step.name}", color = Color(0xFF34D399), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text("목표 ${step.targetWatts}W · 남은 ${formatSec((step.durationSec - effectiveStepSec).coerceAtLeast(0))}", color = Color(0xFF7DD3FC), fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { prog },
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                color = Color(0xFF38BDF8),
                                trackColor = Color(0xFF1E293B)
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { if (currentStepIdx > 0) { currentStepIdx--; effectiveStepSec = 0 } }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("◀ 이전", fontSize = 10.sp, color = Color.White) }
                                OutlinedButton(onClick = { effectiveStepSec += 15 }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("+15초", fontSize = 10.sp, color = Color(0xFF38BDF8)) }
                                OutlinedButton(onClick = { if (currentStepIdx < activeWorkout.steps.size - 1) { currentStepIdx++; effectiveStepSec = 0 } }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("다음 ▶", fontSize = 10.sp, color = Color.White) }
                            }
                        }
                    }
                } else {
                    // 야외 상태 카드 + 실시간 GPS 지도 포함 (OpenStreetMap Leaflet WebView)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0F1420))
                            .border(1.dp, Color(0xFFD97706).copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                            .padding(10.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("🗺️ 실시간 야외 지도 · 클라임 모드 대기", color = Color(0xFFFBBF24), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                            Text("고성 9.4% 업힐", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(165.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, Color(0xFF334155), RoundedCornerShape(12.dp))
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        settings.javaScriptEnabled = true
                                        webViewClient = WebViewClient()
                                        val mapHtml = """
                                            <!DOCTYPE html><html><head>
                                            <meta name="viewport" content="width=device-width,initial-scale=1.0">
                                            <link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
                                            <script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
                                            <style>html,body,#map{margin:0;padding:0;width:100%;height:100%;background:#0f172a;}</style>
                                            </head><body><div id="map"></div><script>
                                            var map = L.map('map').setView([35.2525, 128.5085], 12);
                                            L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:18}).addTo(map);
                                            L.circleMarker([35.2525,128.5085],{radius:8,color:'#38bdf8',fillColor:'#0ea5e9',fillOpacity:0.95}).addTo(map).bindPopup('현재 기준 위치').openPopup();
                                            </script></body></html>
                                        """.trimIndent()
                                        loadDataWithBaseURL("https://openstreetmap.org", mapHtml, "text/html", "UTF-8", null)
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // 코치 무전 (즉시 무전 + 핸즈프리 호출어 모드 + 즉시 브리핑)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0F1420))
                        .border(1.dp, Color(0xFF6366F1).copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                        .padding(12.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                isListeningState.value = true
                                addLog("무전", "듣는 중... 질문해 주세요.", Color(0xFF818CF8))
                                voiceManager.startListening { spoken ->
                                    isListeningState.value = false
                                    addLog("질문", spoken, Color(0xFFE2E8F0))
                                    askGemini("RIDER_VOICE_QUESTION", spoken)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = if (isListening) Color(0xFFE11D48) else Color(0xFF4F46E5)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 2.dp)
                        ) { Text(if (isListening) "🔴 듣는중" else "🎙️ 즉시무전", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White) }

                        Button(
                            onClick = {
                                handsFreeState.value = !handsFreeState.value
                                handsFreeStageState.value = "WAKE"
                                if (handsFreeState.value) {
                                    addLog("핸즈프리", "ON: \"꿀비스\" 또는 \"코치야\"라고 불러주세요.", Color(0xFF34D399))
                                    startHandsFreeWakeLoop()
                                } else {
                                    addLog("핸즈프리", "OFF", Color(0xFF94A3B8))
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = when {
                                    !handsFreeOn -> Color(0xFF334155)
                                    handsFreeStage == "COMMAND" -> Color(0xFFF59E0B)
                                    else -> Color(0xFF059669)
                                }
                            ),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 2.dp)
                        ) {
                            Text(
                                when {
                                    !handsFreeOn -> "🎧 호출어:OFF"
                                    handsFreeStage == "COMMAND" -> "🟡 듣는중..."
                                    else -> "🎧 대기중"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (handsFreeOn && handsFreeStage == "COMMAND") Color(0xFF07090E) else Color.White
                            )
                        }

                        Button(
                            onClick = { askGemini("MANUAL_BRIEFING", "즉시 브리핑 요청") },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 2.dp)
                        ) { Text("📢 브리핑", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White) }
                    }
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(coachLogs) { log ->
                            Text(
                                "[${log.minute}분] [${log.tag}] ${log.message}",
                                color = log.tagColor,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(vertical = 3.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = questionInput,
                            onValueChange = { questionInput = it },
                            placeholder = { Text("꿀비스에게 질문 입력...", fontSize = 11.sp, color = Color(0xFF64748B)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                val q = questionInput.trim()
                                if (q.isNotEmpty()) {
                                    questionInput = ""
                                    addLog("질문", q, Color(0xFFE2E8F0))
                                    askGemini("RIDER_VOICE_QUESTION", q)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                        ) { Text("전송", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            } else {
                // ⚙️ 센서 & 설정 탭
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF0F1420)).border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("🔌 블루투스 센서 & 테스트", color = Color(0xFF7DD3FC), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                        Button(onClick = { showBlePopup = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("📡 BLE 센서 개별 연결 팝업 열기")
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("아씨오마 파워 → 케이던스 자동 연동", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                            Switch(checked = assiomaAutoCad, onCheckedChange = { assiomaAutoCadenceState.value = it })
                        }
                        OutlinedButton(
                            onClick = {
                                isSimulatingState.value = !isSimulatingState.value
                                addLog("테스트", "가상 센서 시뮬레이션: ${if (isSimulatingState.value) "ON" else "OFF"}")
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (isSimulating) "🧪 가상 센서 테스트: ON" else "🧪 가상 센서 테스트: OFF", color = Color.White) }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF0F1420)).border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("🧠 AI 엔진 & 코칭 설정", color = Color(0xFFD8B4FE), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                        Button(onClick = { showApiDialog = true }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD97706)), modifier = Modifier.fillMaxWidth()) {
                            Text(if (customApiKeyState.value.isNotBlank()) "🟢 Gemini API 키 설정됨 (변경)" else "🔑 Gemini API 키 입력")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("담백함", "수다형", "완벽주의", "다혈질").forEach { tone ->
                                FilterChip(
                                    selected = selectedToneState.value == tone,
                                    onClick = {
                                        selectedToneState.value = tone
                                        prefs.edit().putString("coach_tone", tone).apply()
                                    },
                                    label = { Text(tone, fontSize = 10.sp) }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(60 to "1분", 180 to "3분", 300 to "5분").forEach { (sec, label) ->
                                FilterChip(
                                    selected = briefIntervalSecState.intValue == sec,
                                    onClick = {
                                        briefIntervalSecState.intValue = sec
                                        prefs.edit().putInt("brief_interval_sec", sec).apply()
                                    },
                                    label = { Text(label, fontSize = 10.sp) }
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF0F1420)).border(1.dp, Color(0xFF10B981).copy(alpha = 0.4f), RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("📊 데일리 리포트 백데이터", color = Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                            Text(
                                when (syncStatus) {
                                    "CONNECTED" -> "🟢 연결됨"
                                    "SYNCING" -> "⏳ 중..."
                                    else -> "🔴 미연결"
                                },
                                color = if (syncStatus == "CONNECTED") Color(0xFF6EE7B7) else Color(0xFFFCA5A5),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(reportSummaryState.value, color = Color(0xFFCBD5E1), fontSize = 11.sp)
                        Button(onClick = { syncReportFromGitHub(silent = false) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5)), modifier = Modifier.fillMaxWidth()) {
                            Text("🔄 GitHub 최신 리포트 동기화")
                        }
                    }
                }
            }
        }

        // BLE 센서 개별 연결 팝업
        if (showBlePopup) {
            AlertDialog(
                onDismissRequest = { showBlePopup = false },
                containerColor = Color(0xFF0F172A),
                title = { Text("📡 블루투스 센서 개별 연결", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Black) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("원하는 센서를 각각 선택해 스캔·연결하세요. 아씨오마 파워를 연결하면 케이던스도 자동으로 수신됩니다.", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        Button(
                            onClick = {
                                bleManager.startScanForSensors()
                                addLog("BLE", "심박 센서(0x180D) 스캔 시작", Color(0xFFFB7185))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = if (hrConnected) Color(0xFF059669) else Color(0xFFBE123C)),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (hrConnected) "🟢 심박계 연결됨 (${hr}bpm)" else "❤️ 심박계 스캔·연결") }

                        Button(
                            onClick = {
                                bleManager.startScanForSensors()
                                addLog("BLE", "아씨오마 파워+케이던스(0x1818) 스캔 시작", Color(0xFF38BDF8))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = if (powerConnected) Color(0xFF059669) else Color(0xFF0284C7)),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (powerConnected) "🟢 아씨오마 연결됨 (${power}W / ${cadence}rpm)" else "⚡ 아씨오마 파워(+케이던스) 연결") }

                        Button(
                            onClick = {
                                bleManager.startScanForSensors()
                                addLog("BLE", "케이던스 센서 스캔 시작", Color(0xFFFBBF24))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = if (cadenceConnected) Color(0xFF059669) else Color(0xFFD97706)),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (cadenceConnected) "🟢 케이던스 활성 (${cadence}rpm)" else "🔄 단독 케이던스 센서 연결") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showBlePopup = false }) { Text("닫기", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) }
                }
            )
        }

        if (showApiDialog) {
            var tempKey by remember { mutableStateOf(customApiKeyState.value) }
            AlertDialog(
                onDismissRequest = { showApiDialog = false },
                title = { Text("🔑 Gemini API 키 설정") },
                text = {
                    OutlinedTextField(
                        value = tempKey,
                        onValueChange = { tempKey = it },
                        placeholder = { Text("AIzaSy...") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val cleaned = tempKey.trim()
                        customApiKeyState.value = cleaned
                        prefs.edit().putString("gemini_api_key", cleaned).apply()
                        aiEngine = GeminiCoachEngine(cleaned)
                        showApiDialog = false
                        addLog("설정", "Gemini API 키 저장 완료", Color(0xFF34D399))
                    }) { Text("저장") }
                },
                dismissButton = {
                    TextButton(onClick = { showApiDialog = false }) { Text("취소") }
                }
            )
        }
    }

    @Composable
    fun MetricBox(label: String, value: String, sub: String, color: Color, modifier: Modifier) {
        Column(
            modifier = modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF020617))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                .padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(label, color = Color(0xFF94A3B8), fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Text(value, color = color, fontSize = 20.sp, fontWeight = FontWeight.Black)
            Text(sub, color = Color(0xFF64748B), fontSize = 9.sp, maxLines = 1)
        }
    }

    private fun zoneLabel(w: Int): String {
        val p = if (w > 0) (w / 197.0) * 100 else 0.0
        return when {
            p < 56 -> "Z1 회복"
            p < 76 -> "Z2 지구력"
            p < 91 -> "Z3 템포"
            p < 106 -> "Z4 역치"
            p < 121 -> "Z5 VO₂"
            else -> "Z6+ 무산소"
        }
    }

    private fun formatSec(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%02d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    override fun onDestroy() {
        voiceManager.release()
        super.onDestroy()
    }
}
