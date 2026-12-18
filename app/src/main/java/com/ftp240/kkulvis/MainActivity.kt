package com.ftp240.kkulvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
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
    private var reportSummaryState = mutableStateOf("2026-12-18 · CTL 30.2 / ATL 30.5 / TSB -0.3 (동기화 대기)")
    private var customApiKeyState = mutableStateOf("")
    private var selectedToneState = mutableStateOf("담백함")
    private var briefIntervalSecState = mutableIntStateOf(300)
    private val coachLogs = mutableStateListOf<CoachLogItem>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 저장된 설정 불러오기 (없으면 GitHub Secrets에서 주입된 BuildConfig 키 사용)
        val savedKey = prefs.getString("gemini_api_key", "") ?: ""
        customApiKeyState.value = savedKey.ifBlank { BuildConfig.GEMINI_API_KEY }
        selectedToneState.value = prefs.getString("coach_tone", "담백함") ?: "담백함"
        briefIntervalSecState.intValue = prefs.getInt("brief_interval_sec", 300)

        voiceManager = VoiceCoachManager(this)
        aiEngine = GeminiCoachEngine(customApiKeyState.value)
        bleManager = BleSensorManager(
            context = this,
            onHeartRate = { hr -> hrState.intValue = hr },
            onPower = { pwr -> powerState.intValue = pwr }
        )

        addLog("시스템", "순수 네이티브 꿀비스 Pro v6.0 준비 완료 (화면 꺼짐 코칭 지원)", Color(0xFF38BDF8))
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

    // latest_daily_report.html 직접 동기화
    private fun syncReportFromGitHub(silent: Boolean = false) {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                try {
                    val rawUrl = "https://raw.githubusercontent.com/aroven850306-bit/fitness-data-sync/main/latest_daily_report.html?t=${System.currentTimeMillis()}"
                    val html = URL(rawUrl).readText(Charsets.UTF_8)
                    val ctl = Regex("""CTL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.2"
                    val atl = Regex("""ATL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.5"
                    val tsb = Regex("""TSB[^0-9\-−]*([\-−]?[0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "-0.3"
                    val dateMatch = Regex("""202[0-9]-[0-9]{2}-[0-9]{2}""").find(html)?.value ?: "최신"
                    "$dateMatch · CTL $ctl / ATL $atl / TSB $tsb (latest_daily_report.html 연동)"
                } catch (e: Exception) {
                    aiEngine.fetchLatestReportSummary()
                }
            }
            reportSummaryState.value = summary
            if (!silent) {
                addLog("동기화", "latest_daily_report.html 반영 완료: $summary", Color(0xFF34D399))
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

    @Composable
    fun KkulvisNativeApp() {
        val workouts = remember { buildWorkouts() }
        var selectedTab by remember { mutableIntStateOf(0) } // 0: 실내, 1: 야외, 2: 설정
        var selectedWorkoutIdx by remember { mutableIntStateOf(0) }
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
            // 상단 헤더 카드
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
                            Text("Native v6.0", color = Color(0xFFE9D5FF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        if (isRiding && !isPaused) "🟢 코칭 중" else if (isPaused) "⏸ 일시정지" else "⏸ 대기 중",
                        color = if (isRiding && !isPaused) Color(0xFF6EE7B7) else Color(0xFFCBD5E1),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text("🇰🇷 $kstText", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "✅ ${reportSummaryState.value}",
                    color = Color(0xFF34D399),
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
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            if (selectedTab == 0) "📊 실시간 실내 계기판" else "⛰️ 실시간 야외 계기판",
                            color = Color(0xFF7DD3FC), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold
                        )
                        Text(formatSec(elapsedSec), color = Color(0xFF38BDF8), fontSize = 14.sp, fontWeight = FontWeight.Black)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MetricBox("⚡ 파워", if (power > 0) "$power" else "--", zoneLabel(power), Color(0xFF38BDF8), Modifier.weight(1f))
                        MetricBox("❤️ 심박", if (hr > 0) "$hr" else "--", if (hr > 0) "${(hr * 100 / 147)}%" else "--%", Color(0xFFFB7185), Modifier.weight(1f))
                        MetricBox("🔄 케이던스", if (cadence > 0) "$cadence" else "--", "88~92", Color(0xFFFBBF24), Modifier.weight(1f))
                        val efText = if (power > 0 && hr > 0) String.format("%.2f", power.toFloat() / hr) else "--"
                        MetricBox("📈 효율 EF", efText, "P/HR", Color(0xFF34D399), Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) { Text("▶️ 시작", fontSize = 12.sp, fontWeight = FontWeight.Black, color = Color.White) }

                        Button(
                            onClick = {
                                isPausedState.value = !isPausedState.value
                                voiceManager.speak(if (isPausedState.value) "일시정지합니다." else "재개합니다.")
                            },
                            enabled = isRiding,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) { Text(if (isPaused) "▶️ 재개" else "⏸ 정지", fontSize = 12.sp, fontWeight = FontWeight.Black, color = Color(0xFF07090E)) }

                        Button(
                            onClick = {
                                isRidingState.value = false
                                isPausedState.value = false
                                stopForegroundCoachingService()
                                voiceManager.speak("총 ${elapsedSecState.intValue / 60}분 라이딩을 종료합니다.")
                            },
                            enabled = isRiding,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) { Text("⏹ 종료", fontSize = 12.sp, fontWeight = FontWeight.Black, color = Color.White) }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // 실내 워크아웃 블록 카드
                if (selectedTab == 0) {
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
                            Text(
                                "변경 ▾",
                                color = Color(0xFFFBBF24), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    selectedWorkoutIdx = (selectedWorkoutIdx + 1) % workouts.size
                                    currentStepIdx = 0
                                    effectiveStepSec = 0
                                }
                            )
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
                    // 야외 상태 카드
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0F1420))
                            .border(1.dp, Color(0xFFD97706).copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                            .padding(12.dp)
                    ) {
                        Text("🗺️ 야외 주행 · 클라임 모드 대기", color = Color(0xFFFBBF24), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                        Spacer(Modifier.height(4.dp))
                        Text("고성 9.4% 업힐 대비: 화면이 꺼진 상태에서도 상단 고정 알림과 음성 브리핑이 유지됩니다.", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                    }
                }

                Spacer(Modifier.height(8.dp))

                // 코치 무전 & 실시간 로그 카드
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
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) { Text(if (isListening) "🔴 듣는 중" else "🎙️ 즉시 무전", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White) }

                        Button(
                            onClick = { askGemini("MANUAL_BRIEFING", "즉시 브리핑 요청") },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) { Text("📢 즉시 브리핑", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White) }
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
                        Button(onClick = { bleManager.startScanForSensors(); addLog("BLE", "심박·파워 센서 네이티브 스캔 시작", Color(0xFF38BDF8)) }, modifier = Modifier.fillMaxWidth()) {
                            Text("📡 BLE 심박 / 파워 센서 자동 연결")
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
                        Text("📊 데일리 리포트 백데이터", color = Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                        Text(reportSummaryState.value, color = Color(0xFFCBD5E1), fontSize = 11.sp)
                        Button(onClick = { syncReportFromGitHub(silent = false) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5)), modifier = Modifier.fillMaxWidth()) {
                            Text("🔄 GitHub 최신 리포트 동기화")
                        }
                    }
                }
            }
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
            Text(sub, color = Color(0xFF64748B), fontSize = 9.sp)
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
