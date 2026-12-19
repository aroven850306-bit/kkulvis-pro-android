package com.ftp240.kkulvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Xml
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import com.ftp240.kkulvis.ai.GeminiCoachEngine
import com.ftp240.kkulvis.ble.BleSensorManager
import com.ftp240.kkulvis.ble.ScannedBleDevice
import com.ftp240.kkulvis.service.CoachingForegroundService
import com.ftp240.kkulvis.voice.VoiceCoachManager
import com.ftp240.kkulvis.voice.WakeWordMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

// 워크아웃 & 코칭 데이터 모델
data class WorkoutStep(val name: String, val durationSec: Int, val targetWatts: Int, val targetCadence: Int)
data class WorkoutPlan(val id: String, val name: String, val isFreeRide: Boolean, val steps: List<WorkoutStep>)
data class ReportScheduleItem(
    val dayHeader: String,
    val title: String,
    val tssText: String,
    val isDone: Boolean,
    val isToday: Boolean,
    val workoutPlan: WorkoutPlan? = null
)
data class OutdoorCourse(
    val id: String,
    val name: String,
    val summary: String,
    val points: List<GeoPoint>
)
data class CoachLogItem(val minute: Int, val tag: String, val message: String, val tagColor: Color)

// 개별 라이딩 파일 메타데이터 (filesDir/rides/*.json)
data class RideFileRecord(
    val fileName: String,
    val date: String,
    val workout: String,
    val durationMin: Int,
    val avgPower: Int,
    val maxPower: Int,
    val avgHr: Int,
    val maxHr: Int,
    val ef: String,
    val balanceLeft: Double,
    val teLeft: Double,
    val psLeft: Double,
    val notes: String,
    val np: Int = 0,
    val tss: Int = 0,
    val decoupling: String = "-",
    val stepsSummary: String = "",
    val dialogue: List<String> = emptyList()
)

// 계층 1 & 2: 리포트 풀 파싱(SSOT) + 장기 트렌드 분석 컨텍스트
data class FullReportContext(
    val date: String = "2026-12-18",
    val ctl: String = "30.2",
    val atl: String = "30.5",
    val tsb: String = "-0.3",
    val acwr: String = "1.01",
    val sleepHours: String = "6.23h",
    val sleepDebt: String = "-",
    val hrv: String = "29ms",
    val rhr: String = "50bpm",
    val readinessGrade: String = "B",
    val readinessScore: String = "-",
    val loadFocusSummary: String = "확인 중",
    val weeklyLoadSummary: String = "확인 중",
    val monthlyPhysioSummary: String = "확인 중",
    val eventPrepSummary: String = "D-106 · 고성 9.4% 업힐 대비",
    val lastRideSummary: String = "확인 중",
    val recentRidesHistory: String = "",
    val longTermTrendSummary: String = "추세 분석 대기 중"
) {
    fun toHeaderSummary(): String =
        "$date · 피트니스 $ctl / 피로도 $atl / 밸런스 $tsb · 준비도 $readinessGrade"

    fun toAiPromptBlock(): String = buildString {
        appendLine("[공식 기준치] FTP 197W(단기 205W+ / 최종 240W) | LTHR 147bpm | HRmax 173bpm")
        appendLine("[파워 7존 @197W] Z1 <110W | Z2 110~148W | Z3 149~177W | Z4 178~207W | Z5 208~236W | Z6 237~295W | Z7 >295W")
        appendLine("[심박 5존 @LTHR 147] HRZ1 <119 | HRZ2 119~131 | HRZ3 132~137 | HRZ4 138~146 | HRZ5 >=147")
        appendLine("[현재 상태 SSOT ($date)] 피트니스(CTL): $ctl | 피로도(ATL): $atl | 밸런스(TSB): $tsb | ACWR: $acwr")
        appendLine("[웰니스] 수면: $sleepHours (수면부채 $sleepDebt) | HRV: $hrv | RHR: $rhr | 준비도: ${readinessGrade}등급(${readinessScore}점)")
        appendLine("[가민 부하 포커스 3종] $loadFocusSummary")
        appendLine("[주간 부하 & 피로] $weeklyLoadSummary")
        appendLine("[월간 생리 & 효율] $monthlyPhysioSummary")
        appendLine("[대회 준비 & 체중/W/kg] $eventPrepSummary")
        appendLine("[장기 성장 추세 (GitHub 전체 데이터 기반)] $longTermTrendSummary")
        appendLine("[직전 라이딩] $lastRideSummary")
        if (recentRidesHistory.isNotBlank()) {
            appendLine("[최근 5회 라이딩 상세]\n$recentRidesHistory")
        }
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: BleSensorManager
    private lateinit var voiceManager: VoiceCoachManager
    private lateinit var aiEngine: GeminiCoachEngine
    private var cpuWakeLock: PowerManager.WakeLock? = null

    private val prefs by lazy { getSharedPreferences("kkulvis_prefs", Context.MODE_PRIVATE) }
    private val ridesDir by lazy {
        File(filesDir, "rides").apply { if (!exists()) mkdirs() }
    }
    // 1. 일상 대화 영구 저장 폴더 (날짜별 daily_chat_yyyyMMdd.json)
    private val chatsDir by lazy {
        File(filesDir, "chats").apply { if (!exists()) mkdirs() }
    }

    // 실시간 기본 센서 상태
    private var powerState = mutableIntStateOf(0)
    private var hrState = mutableIntStateOf(0)
    private var cadenceState = mutableIntStateOf(0)
    private var gradePctState = mutableDoubleStateOf(0.0) // 야외 경사도(%)
    private var elapsedSecState = mutableIntStateOf(0)
    private var isRidingState = mutableStateOf(false)
    private var isPausedState = mutableStateOf(false)
    private var isSimulatingState = mutableStateOf(false)
    private var isListeningState = mutableStateOf(false)
    private var handsFreeState = mutableStateOf(false)
    private var handsFreeStageState = mutableStateOf("WAKE")

    // 아씨오마 페달링 역학 실시간 상태 (좌측 기준, 우측 = 100 - leftBalance)
    private var balanceLeftState = mutableDoubleStateOf(51.5)
    private var torqueEffLeftState = mutableDoubleStateOf(74.8)
    private var pedalSmoothLeftState = mutableDoubleStateOf(21.1)

    // 현재 라이딩 실시간 누적 통계 (AI 코칭에 현재 상태 + 누적 데이터 동시 반영)
    private var ridePowerSum = 0L
    private var ridePowerCount = 0
    private var rideHrSum = 0L
    private var rideHrCount = 0
    private var rideMaxPower = 0
    private var rideMaxHr = 0
    private var rideBalSum = 0.0
    private var rideTeSum = 0.0
    private var ridePsSum = 0.0
    private var rideDynCount = 0
    // 최근 3분(180초) 실시간 추세 분석 버퍼 (파워/심박/케이던스/좌측밸런스)
    private val recentPowerBuf = ArrayDeque<Int>()
    private val recentHrBuf = ArrayDeque<Int>()
    private val recentCadBuf = ArrayDeque<Int>()
    private val recentBalBuf = ArrayDeque<Double>()
    private var activeWorkoutNameForAi = "자유 주행"
    private var activeStepNameForAi = "대기 중"
    private var activeOutdoorCourseState = mutableStateOf<OutdoorCourse?>(null)
    private var osmdroidMapViewRef: MapView? = null
    private var myLocationOverlayRef: MyLocationNewOverlay? = null

    // 실시간 라이딩 기록기 + 워크아웃 진행 상태
    // (화면과 AI 코칭이 같은 값을 보도록 Composable이 아니라 Activity에 보관)
    private val rideRecorder = RideRecorder(ftp = 197.0)
    private val currentStepIdxState = mutableIntStateOf(0)
    private val effectiveStepSecState = mutableIntStateOf(0)
    private var workoutCompleteAnnounced = false
    // 사용자가 직접 고른 워크아웃은 GitHub 동기화가 덮어쓰지 않도록 (라이딩 시작·앱 복귀 때 토요일 계획으로 되돌아가던 문제)
    private var userPickedWorkout = false
    // 라이딩 중 30초마다 임시 저장 (앱이 꺼져도 기록 복구)
    private val liveRideFile by lazy { File(filesDir, "ride_live.json") }

    private fun resetCurrentRideStats() {
        elapsedSecState.intValue = 0
        currentStepIdxState.intValue = 0
        effectiveStepSecState.intValue = 0
        workoutCompleteAnnounced = false
        ridePowerSum = 0L
        ridePowerCount = 0
        rideHrSum = 0L
        rideHrCount = 0
        rideMaxPower = 0
        rideMaxHr = 0
        rideBalSum = 0.0
        rideTeSum = 0.0
        ridePsSum = 0.0
        rideDynCount = 0
        recentPowerBuf.clear()
        recentHrBuf.clear()
        recentCadBuf.clear()
        recentBalBuf.clear()
    }

    private fun recordLiveSampleForCoaching(pwr: Int, hr: Int) {
        if (pwr > 0) {
            ridePowerSum += pwr
            ridePowerCount++
            if (pwr > rideMaxPower) rideMaxPower = pwr

            rideBalSum += balanceLeftState.doubleValue
            rideTeSum += torqueEffLeftState.doubleValue
            ridePsSum += pedalSmoothLeftState.doubleValue
            rideDynCount++

            recentPowerBuf.addLast(pwr)
            if (recentPowerBuf.size > 180) recentPowerBuf.removeFirst()
            recentBalBuf.addLast(balanceLeftState.doubleValue)
            if (recentBalBuf.size > 180) recentBalBuf.removeFirst()
        }
        if (hr > 0) {
            rideHrSum += hr
            rideHrCount++
            if (hr > rideMaxHr) rideMaxHr = hr

            recentHrBuf.addLast(hr)
            if (recentHrBuf.size > 180) recentHrBuf.removeFirst()
        }
        val cad = cadenceState.intValue
        if (cad > 0) {
            recentCadBuf.addLast(cad)
            if (recentCadBuf.size > 180) recentCadBuf.removeFirst()
        }
    }

    // 최근 30초 vs 직전 3분 실시간 추세/시그널 자동 계산
    private fun buildLiveTrendSignals(): String {
        if (recentPowerBuf.size < 20) return "- 추세 분석: 데이터 수집 초기 (20초 미만)"
        val p30 = recentPowerBuf.toList().takeLast(30).average()
        val p180 = recentPowerBuf.average()
        val pDiff = p30 - p180

        val h30 = if (recentHrBuf.isNotEmpty()) recentHrBuf.toList().takeLast(30).average() else 0.0
        val h180 = if (recentHrBuf.isNotEmpty()) recentHrBuf.average() else 0.0
        val hDiff = h30 - h180

        val c30 = if (recentCadBuf.isNotEmpty()) recentCadBuf.toList().takeLast(30).average() else 0.0
        val b30 = if (recentBalBuf.isNotEmpty()) recentBalBuf.toList().takeLast(30).average() else 50.0

        val flags = mutableListOf<String>()
        if (hDiff >= 4.0 && pDiff <= 8.0) flags.add("심박 드리프트 상승(+${String.format(Locale.US, "%.1f", hDiff)}bpm, 피로/탈수 주의)")
        if (pDiff <= -12.0) flags.add("파워 저하 추세(${String.format(Locale.US, "%.0f", pDiff)}W, 페이싱 점검)")
        if (pDiff >= 15.0) flags.add("최근 30초 급가속(+${String.format(Locale.US, "%.0f", pDiff)}W, 오버페이스 주의)")
        if (c30 in 1.0..74.9) flags.add("저케이던스(${String.format(Locale.US, "%.0f", c30)}rpm, 기어 1단 내릴 타이밍)")
        if (kotlin.math.abs(b30 - 50.0) >= 3.5) {
            flags.add("좌우 밸런스 쏠림(L ${String.format(Locale.US, "%.1f%%", b30)})")
        }
        val flagText = if (flags.isEmpty()) "안정적 리듬 유지 중" else flags.joinToString(" | ")
        return "- 실시간 추세(30초/3분): 파워 ${String.format(Locale.US, "%.0f", p30)}W/${String.format(Locale.US, "%.0f", p180)}W | 심박 ${String.format(Locale.US, "%.0f", h30)}/${String.format(Locale.US, "%.0f", h180)}bpm | 감지 시그널: $flagText"
    }

    // 라이딩 진행 중일 때 코치에게 넘길 누적 데이터 요약 블록 (FTP 197W 기준)
    private fun buildActiveRideCumulativeBlock(): String {
        if (!isRidingState.value && elapsedSecState.intValue <= 0 && ridePowerCount == 0) return ""
        val sec = elapsedSecState.intValue
        val min = sec / 60
        val avgP = if (ridePowerCount > 0) (ridePowerSum / ridePowerCount).toInt() else powerState.intValue
        val avgH = if (rideHrCount > 0) (rideHrSum / rideHrCount).toInt() else hrState.intValue
        val kj = (ridePowerSum / 1000.0) // 1초 샘플 기준 누적 kJ
        val ftp = 197.0
        val approxIf = if (avgP > 0) avgP / ftp else 0.0
        val approxTss = if (sec > 0 && approxIf > 0.0) (sec / 3600.0) * approxIf * approxIf * 100.0 else 0.0
        val avgEf = if (avgP > 0 && avgH > 0) String.format(Locale.US, "%.2f", avgP.toFloat() / avgH) else "-"
        val avgL = if (rideDynCount > 0) rideBalSum / rideDynCount else balanceLeftState.doubleValue
        val avgR = (100.0 - avgL).coerceIn(0.0, 100.0)
        val avgTe = if (rideDynCount > 0) rideTeSum / rideDynCount else torqueEffLeftState.doubleValue
        val avgPs = if (rideDynCount > 0) ridePsSum / rideDynCount else pedalSmoothLeftState.doubleValue
        val stateLabel = if (isRidingState.value) {
            if (isPausedState.value) "일시정지 중" else "진행 중"
        } else {
            "직전 세션 잔여 버퍼"
        }

        return buildString {
            appendLine("[진행 중 라이딩 누적 데이터 ($stateLabel)]")
            appendLine("- 경과: ${formatSec(sec)} (${min}분) | 워크아웃: $activeWorkoutNameForAi | 단계: $activeStepNameForAi")
            appendLine("- 누적 파워: 평균 ${avgP}W (최대 ${rideMaxPower}W) | 누적 일량: ${String.format(Locale.US, "%.1f", kj)}kJ | 근사 IF ${String.format(Locale.US, "%.2f", approxIf)} / 근사 TSS ${String.format(Locale.US, "%.0f", approxTss)}")
            appendLine("- 누적 심박/효율: 평균 ${avgH}bpm (최대 ${rideMaxHr}bpm) | 누적 EF $avgEf")
            appendLine("- 누적 페달링: L/R ${String.format(Locale.US, "%.1f:%.1f", avgL, avgR)} | TE ${String.format(Locale.US, "%.1f%%", avgTe)} | PS ${String.format(Locale.US, "%.1f%%", avgPs)}")
            appendLine(buildLiveTrendSignals())
        }.trim()
    }

    private fun buildCurrentRideSnapshot(): String {
        val status = when {
            isRidingState.value && isPausedState.value -> "라이딩 일시정지"
            isRidingState.value -> "라이딩 진행 중 (${formatSec(elapsedSecState.intValue)})"
            powerState.intValue > 0 || hrState.intValue > 0 -> "라이딩 시작 전 (센서 실시간 수신 대기 중)"
            else -> "라이딩 시작 전 (센서 대기 중)"
        }
        val avgP = if (ridePowerCount > 0) (ridePowerSum / ridePowerCount).toInt() else powerState.intValue
        val avgH = if (rideHrCount > 0) (rideHrSum / rideHrCount).toInt() else hrState.intValue
        val avgEf = if (avgP > 0 && avgH > 0) String.format(Locale.US, "%.2f", avgP.toFloat() / avgH) else "-"
        val curL = balanceLeftState.doubleValue
        val curR = (100.0 - curL).coerceIn(0.0, 100.0)
        val avgL = if (rideDynCount > 0) rideBalSum / rideDynCount else curL
        val avgR = (100.0 - avgL).coerceIn(0.0, 100.0)
        val avgTe = if (rideDynCount > 0) rideTeSum / rideDynCount else torqueEffLeftState.doubleValue
        val avgPs = if (rideDynCount > 0) ridePsSum / rideDynCount else pedalSmoothLeftState.doubleValue

        return buildString {
            appendLine("[현재 라이딩 실시간 상황] 상태: $status | 워크아웃: $activeWorkoutNameForAi | 현재 단계: $activeStepNameForAi")
            appendLine("- 순간 수치: 파워 ${powerState.intValue}W | 심박 ${hrState.intValue}bpm | 케이던스 ${cadenceState.intValue}rpm | 경사도 ${String.format(Locale.US, "%.1f%%", gradePctState.doubleValue)}")
            appendLine("- 누적 평균: 파워 ${avgP}W (최대 ${rideMaxPower}W) | 심박 ${avgH}bpm (최대 ${rideMaxHr}bpm) | EF $avgEf")
            appendLine("- 페달링 역학: L/R ${String.format(Locale.US, "%.1f:%.1f", avgL, avgR)} | TE ${String.format(Locale.US, "%.1f%%", avgTe)} | PS ${String.format(Locale.US, "%.1f%%", avgPs)}")
            appendLine(buildLiveTrendSignals())
        }
    }

    // 동기화 & 풀 파싱 컨텍스트
    private var syncStatusState = mutableStateOf("DISCONNECTED")
    private var reportContextState = mutableStateOf(FullReportContext())

    // 통합 성장 메모리 (개별 라이딩 파일 리스트 + 단기 대화 기억)
    private val sessionMemory = mutableListOf<String>()
    private val rideFileList = mutableStateListOf<RideFileRecord>()
    private var unifiedGrowthSummaryState = mutableStateOf("통합 성장 흐름 분석 중...")
    private var githubHistoryState = mutableStateOf("")

    // BLE 센서 개별 연결 상태 (아씨오마 파워 / 케이던스 각각 독립 센서로 취급)
    private var hrConnectedState = mutableStateOf(false)
    private var powerConnectedState = mutableStateOf(false)
    private var cadenceConnectedState = mutableStateOf(false)
    private var assiomaAutoCadenceState = mutableStateOf(false)
    private val scannedBleDevices = mutableStateListOf<ScannedBleDevice>()
    // 보고서에서 자동 파싱된 오늘의 워크아웃 & 주간 훈련 일정
    private var syncedReportWorkoutState = mutableStateOf<WorkoutPlan?>(null)
    private val syncedScheduleItems = mutableStateListOf<ReportScheduleItem>()
    // 파워 깜빡임(0W/패킷 드롭) 방지용 마지막 유효 수신 시각 및 값
    private var lastValidPowerMs = 0L
    private var lastValidPowerValue = 0
    private var lastValidCadenceMs = 0L
    private var wakeWordState = mutableStateOf("꿀비스")

    // 마이크 충돌 방지용 코루틴 Job
    private var handsFreeJob: Job? = null
    private var pttJob: Job? = null

    // API 키는 한 번 저장하면 바꾸기 전까지 ACTIVE 유지
    private var customApiKeyState = mutableStateOf("")
    private var geminiApiStatusState = mutableStateOf("UNSET")
    private var geminiApiDetailState = mutableStateOf("미설정")

    private var selectedToneState = mutableStateOf("담백함")
    private var briefIntervalSecState = mutableIntStateOf(300)
    private var aiBrainModeState = mutableStateOf("AUTO") // AUTO | FLASH | PRO
    private val coachLogs = mutableStateListOf<CoachLogItem>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    // 휴대폰 저장소에서 .gpx 파일 직접 선택 및 파싱 런처
    private val gpxPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadGpxFromUri(uri)
        }
    }

    // URI에서 실제 표시 파일명을 안전하게 추출하는 헬퍼 함수
    private fun getFileNameFromUri(uri: Uri): String {
        var name: String? = null
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) {
                    name = cursor.getString(nameIndex)
                }
            }
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported_file"
    }

    // 휴대폰 저장소에서 선택한 .gpx 파일을 파싱하여 야외 코스로 로드
    private fun loadGpxFromUri(uri: Uri) {
        lifecycleScope.launch {
            val fileName = getFileNameFromUri(uri)
            val parsedCourse = withContext(Dispatchers.IO) {
                try {
                    val points = mutableListOf<GeoPoint>()
                    var courseName: String? = null
                    contentResolver.openInputStream(uri)?.use { input ->
                        val parser = Xml.newPullParser()
                        parser.setInput(input, "UTF-8")
                        var eventType = parser.eventType
                        var inNameTag = false
                        while (eventType != XmlPullParser.END_DOCUMENT) {
                            when (eventType) {
                                XmlPullParser.START_TAG -> {
                                    when (parser.name.lowercase(Locale.US)) {
                                        "name" -> inNameTag = true
                                        "trkpt", "rtept" -> {
                                            val lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                                            val lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                                            if (lat != null && lon != null) {
                                                points.add(GeoPoint(lat, lon))
                                            }
                                        }
                                    }
                                }
                                XmlPullParser.TEXT -> {
                                    if (inNameTag && courseName == null) {
                                        val txt = parser.text?.trim()
                                        if (!txt.isNullOrBlank()) courseName = txt
                                    }
                                }
                                XmlPullParser.END_TAG -> {
                                    if (parser.name.equals("name", ignoreCase = true)) inNameTag = false
                                }
                            }
                            eventType = parser.next()
                        }
                    }
                    if (points.isEmpty()) return@withContext null
                    OutdoorCourse(
                        id = "gpx_${System.currentTimeMillis()}",
                        name = "📂 ${courseName ?: fileName.removeSuffix(".gpx")}",
                        summary = "GPX 로드 완료 · 포인트 ${points.size}개",
                        points = points
                    )
                } catch (_: Exception) {
                    null
                }
            }

            if (parsedCourse != null) {
                activeOutdoorCourseState.value = parsedCourse
                osmdroidMapViewRef?.let { mv ->
                    mv.controller.animateTo(parsedCourse.points.first())
                    mv.controller.setZoom(13.5)
                }
                addLog("GPX", "코스 로드 완료: ${parsedCourse.name} (${parsedCourse.points.size}개 좌표)", Color(0xFF34D399))
            } else {
                addLog("GPX", ".gpx 파일을 읽지 못했습니다. 유효한 GPX 파일인지 확인하세요.", Color(0xFFFB7185))
            }
        }
    }

    // 휴대폰 저장소에서 .zwo 워크아웃 파일 직접 선택 및 파싱 런처
    private val zwoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadZwoFromUri(uri)
        }
    }

    private fun loadZwoFromUri(uri: Uri) {
        lifecycleScope.launch {
            val fileName = getFileNameFromUri(uri)
            val parsedPlan = withContext(Dispatchers.IO) {
                try {
                    val steps = mutableListOf<WorkoutStep>()
                    var workoutName: String? = null
                    contentResolver.openInputStream(uri)?.use { input ->
                        val parser = Xml.newPullParser()
                        parser.setInput(input, "UTF-8")
                        var eventType = parser.eventType
                        var inNameTag = false
                        while (eventType != XmlPullParser.END_DOCUMENT) {
                            when (eventType) {
                                XmlPullParser.START_TAG -> {
                                    when (parser.name.lowercase(Locale.US)) {
                                        "name" -> inNameTag = true
                                        "warmup", "cooldown" -> {
                                            val dur = parser.getAttributeValue(null, "Duration")?.toIntOrNull() ?: 600
                                            val pLow = parser.getAttributeValue(null, "PowerLow")?.toDoubleOrNull() ?: 0.5
                                            val pHigh = parser.getAttributeValue(null, "PowerHigh")?.toDoubleOrNull() ?: 0.65
                                            val avgP = ((pLow + pHigh) / 2.0 * 197.0).toInt()
                                            val label = if (parser.name.equals("Warmup", true)) "웜업" else "쿨다운"
                                            steps.add(WorkoutStep(label, dur, avgP, 88))
                                        }
                                        "steadystate" -> {
                                            val dur = parser.getAttributeValue(null, "Duration")?.toIntOrNull() ?: 300
                                            val pwr = parser.getAttributeValue(null, "Power")?.toDoubleOrNull() ?: 0.75
                                            val cad = parser.getAttributeValue(null, "Cadence")?.toIntOrNull() ?: 88
                                            steps.add(WorkoutStep("지속 구간", dur, (pwr * 197.0).toInt(), cad))
                                        }
                                        "intervalst" -> {
                                            val repeat = parser.getAttributeValue(null, "Repeat")?.toIntOrNull() ?: 1
                                            val onDur = parser.getAttributeValue(null, "OnDuration")?.toIntOrNull() ?: 60
                                            val offDur = parser.getAttributeValue(null, "OffDuration")?.toIntOrNull() ?: 60
                                            val onPwr = parser.getAttributeValue(null, "OnPower")?.toDoubleOrNull() ?: 1.05
                                            val offPwr = parser.getAttributeValue(null, "OffPower")?.toDoubleOrNull() ?: 0.55
                                            val cad = parser.getAttributeValue(null, "Cadence")?.toIntOrNull() ?: 92
                                            for (r in 1..repeat) {
                                                steps.add(WorkoutStep("인터벌 온 ($r/$repeat)", onDur, (onPwr * 197.0).toInt(), cad))
                                                steps.add(WorkoutStep("인터벌 회복 ($r/$repeat)", offDur, (offPwr * 197.0).toInt(), 85))
                                            }
                                        }
                                    }
                                }
                                XmlPullParser.TEXT -> {
                                    if (inNameTag && workoutName == null) {
                                        val txt = parser.text?.trim()
                                        if (!txt.isNullOrBlank()) workoutName = txt
                                    }
                                }
                                XmlPullParser.END_TAG -> {
                                    if (parser.name.equals("name", ignoreCase = true)) inNameTag = false
                                }
                            }
                            eventType = parser.next()
                        }
                    }
                    if (steps.isEmpty()) return@withContext null
                    val totalMin = steps.sumOf { it.durationSec } / 60
                    WorkoutPlan(
                        id = "zwo_${System.currentTimeMillis()}",
                        name = "📂 ${workoutName ?: fileName.removeSuffix(".zwo")} (${totalMin}분)",
                        isFreeRide = false,
                        steps = steps
                    )
                } catch (_: Exception) {
                    null
                }
            }

            if (parsedPlan != null) {
                syncedReportWorkoutState.value = parsedPlan
                userPickedWorkout = true
                addLog("ZWO", "워크아웃 로드 완료: ${parsedPlan.name} (${parsedPlan.steps.size}단계)", Color(0xFF34D399))
            } else {
                addLog("ZWO", ".zwo 파일을 읽지 못했습니다. 유효한 Zwift 워크아웃 파일인지 확인하세요.", Color(0xFFFB7185))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // osmdroid 지도 캐시 및 User-Agent 초기화 (필수)
        Configuration.getInstance().load(
            applicationContext,
            getSharedPreferences("osmdroid_prefs", Context.MODE_PRIVATE)
        )
        Configuration.getInstance().userAgentValue = packageName

        // 앱이 켜져 있는 동안에는 화면이 꺼지지 않도록 유지
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val savedKey = prefs.getString("gemini_api_key", "") ?: ""
        customApiKeyState.value = savedKey.ifBlank { BuildConfig.GEMINI_API_KEY }
        if (customApiKeyState.value.isNotBlank()) {
            val persistedActive = prefs.getBoolean("gemini_api_active", true)
            if (persistedActive) {
                geminiApiStatusState.value = "ACTIVE"
                geminiApiDetailState.value = "활성 (저장된 API 키 유지 중)"
            }
        }
        selectedToneState.value = prefs.getString("coach_tone", "담백함") ?: "담백함"
        briefIntervalSecState.intValue = prefs.getInt("brief_interval_sec", 300)
        aiBrainModeState.value = prefs.getString("ai_brain_mode", "AUTO") ?: "AUTO"
        wakeWordState.value = (prefs.getString("wake_word", "꿀비스") ?: "꿀비스").ifBlank { "꿀비스" }

        recoverLiveRideIfAny()
        refreshRideFiles()

        voiceManager = VoiceCoachManager(this)
        voiceManager.wakeWords = WakeWordMatcher.parse(wakeWordState.value)
        aiEngine = GeminiCoachEngine(customApiKeyState.value)
        bleManager = BleSensorManager(
            context = this,
            onHeartRate = { hr ->
                hrState.intValue = hr
                if (hr > 0) hrConnectedState.value = true
            },
            onPower = { pwr ->
                val now = System.currentTimeMillis()
                if (pwr > 0) {
                    lastValidPowerValue = pwr
                    lastValidPowerMs = now
                    powerState.intValue = pwr
                    powerConnectedState.value = true
                } else if (now - lastValidPowerMs <= 3000L && lastValidPowerValue > 0) {
                    // 패킷이 순간적으로 0으로 튀거나 지연될 때(3초 이내) 직전 유효 파워 유지
                    powerState.intValue = lastValidPowerValue
                } else {
                    powerState.intValue = 0
                }
            },
            onCadence = { rpm ->
                val now = System.currentTimeMillis()
                if (rpm > 0) {
                    lastValidCadenceMs = now
                    cadenceState.intValue = rpm
                    cadenceConnectedState.value = true
                } else if (now - lastValidCadenceMs > 3000L) {
                    cadenceState.intValue = 0
                }
            },
            onBalanceLeft = { leftPct ->
                balanceLeftState.doubleValue = leftPct
            },
            onDeviceFound = { info ->
                runOnUiThread {
                    val idx = scannedBleDevices.indexOfFirst { it.address == info.address }
                    if (idx >= 0) {
                        scannedBleDevices[idx] = info
                    } else {
                        scannedBleDevices.add(info)
                    }
                }
            }
        )

        addLog("시스템", "꿀비스 Pro v8.3 (화면유지 + WakeLock + 보고서 워크아웃 자동연동 + 독립센서)", Color(0xFF38BDF8))
        syncReportFromGitHub(silent = true)
        requestEssentialPermissions()

        setContent {
            KkulvisNativeApp()
        }

        // 알림창의 [꿀비스 종료] 버튼으로 앱이 새로 열린 경우
        if (intent?.action == CoachingForegroundService.ACTION_EXIT_APP) {
            exitApp()
        }
    }

    // 앱이 떠 있는 상태에서 알림창의 [꿀비스 종료]를 누른 경우
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == CoachingForegroundService.ACTION_EXIT_APP) {
            exitApp()
        }
    }

    // ── 앱 완전 종료 ──────────────────────────────────────────
    // 라이딩 중이면 기록을 먼저 저장하고, 핸즈프리·마이크·음성·센서 스캔·포그라운드 서비스·WakeLock을
    // 모두 정리한 뒤 앱 프로세스까지 종료 (블루투스 센서 연결도 함께 끊김)
    private var isExiting = false

    private fun exitApp() {
        if (isExiting) return
        isExiting = true
        try {
            if (isRidingState.value) {
                isRidingState.value = false
                isPausedState.value = false
                saveRideToIndividualFile()
            }
            handsFreeState.value = false
            isListeningState.value = false
            isSimulatingState.value = false
            cancelAllVoiceLoops()
            voiceManager.stopSpeaking()
        } catch (_: Exception) {}
        try { bleManager.stopScan() } catch (_: Exception) {}
        releaseCpuWakeLock()
        try { stopService(Intent(this, CoachingForegroundService::class.java)) } catch (_: Exception) {}
        finishAndRemoveTask()
        // onDestroy(음성 엔진 해제)가 끝날 시간을 잠깐 준 뒤 프로세스 종료
        Handler(Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 500L)
    }

    override fun onResume() {
        super.onResume()
        syncReportFromGitHub(silent = true)
        refreshRideFiles()
    }

    private fun addLog(tag: String, message: String, color: Color = Color(0xFF94A3B8)) {
        val min = elapsedSecState.intValue / 60
        coachLogs.add(0, CoachLogItem(min, tag, message, color))
    }

    // 개별 라이딩 파일 목록 새로고침 & 전체 통합 성장 흐름 계산
    private fun refreshRideFiles() {
        val files = ridesDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        val loaded = mutableListOf<RideFileRecord>()
        for (f in files) {
            try {
                val o = JSONObject(f.readText(Charsets.UTF_8))
                loaded.add(
                    RideFileRecord(
                        fileName = f.name,
                        date = o.optString("date", "-"),
                        workout = o.optString("workout", "자유 주행"),
                        durationMin = o.optInt("duration_min", 0),
                        avgPower = o.optInt("avg_power", 0),
                        maxPower = o.optInt("max_power", 0),
                        avgHr = o.optInt("avg_hr", 0),
                        maxHr = o.optInt("max_hr", 0),
                        ef = o.optString("ef", "-"),
                        balanceLeft = o.optDouble("balance_left", 51.5),
                        teLeft = o.optDouble("te_left", 74.0),
                        psLeft = o.optDouble("ps_left", 20.5),
                        notes = o.optString("notes", "특이사항 없음"),
                        np = o.optInt("np", 0),
                        tss = o.optInt("tss", 0),
                        decoupling = if (o.has("decoupling_pct")) String.format(Locale.US, "%+.1f%%", o.optDouble("decoupling_pct")) else "-",
                        stepsSummary = o.optString("steps_summary", ""),
                        dialogue = o.optJSONArray("dialogue")?.let { arr ->
                            (0 until arr.length()).mapNotNull { i ->
                                arr.optJSONObject(i)?.let { d -> "${d.optInt("min")}분 ${d.optString("role")}: ${d.optString("text")}" }
                            }
                        } ?: emptyList()
                    )
                )
            } catch (_: Exception) {}
        }

        rideFileList.clear()
        rideFileList.addAll(loaded)
        updateUnifiedGrowthSummary()
    }

    private fun updateUnifiedGrowthSummary() {
        val rc = reportContextState.value
        val localCount = rideFileList.size
        val localTotalMin = rideFileList.sumOf { it.durationMin }
        val localAvgP = if (localCount > 0) rideFileList.map { it.avgPower }.filter { it > 0 }.average().takeIf { !it.isNaN() } else null
        val localAvgBal = if (localCount > 0) rideFileList.map { it.balanceLeft }.average() else null

        val localText = if (localCount > 0) {
            "앱 저장 파일 ${localCount}개(총 ${localTotalMin}분) | 평균 ${localAvgP?.toInt() ?: 0}W | 평균 좌우밸런스 ${String.format(Locale.US, "%.1f:%.1f", localAvgBal ?: 51.5, 100.0 - (localAvgBal ?: 51.5))}"
        } else {
            "아직 앱에 저장된 개별 라이딩 파일이 없습니다."
        }
        unifiedGrowthSummaryState.value = "${rc.longTermTrendSummary}\n• $localText"
    }

    // 라이딩 전체 기록(1분 흐름·구간별 수행·대화 전체 포함)을 JSON으로
    private fun buildRideJson(): JSONObject {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).apply {
            timeZone = TimeZone.getTimeZone("Asia/Seoul")
        }
        val startMs = if (rideRecorder.startedAtMs > 0) rideRecorder.startedAtMs else System.currentTimeMillis()
        val avgBal = if (rideDynCount > 0) rideBalSum / rideDynCount else balanceLeftState.doubleValue
        val avgTe = if (rideDynCount > 0) rideTeSum / rideDynCount else torqueEffLeftState.doubleValue
        val avgPs = if (rideDynCount > 0) ridePsSum / rideDynCount else pedalSmoothLeftState.doubleValue
        return rideRecorder.toJson(dateFmt.format(Date(startMs)), avgBal, avgTe, avgPs)
    }

    private fun rideStamp(ms: Long): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).apply {
        timeZone = TimeZone.getTimeZone("Asia/Seoul")
    }.format(Date(ms))

    // 개별 라이딩 파일(.json)로 저장
    private fun saveRideToIndividualFile() {
        val startMs = if (rideRecorder.startedAtMs > 0) rideRecorder.startedAtMs else System.currentTimeMillis()
        val fileName = "ride_${rideStamp(startMs)}.json"
        try {
            File(ridesDir, fileName).writeText(buildRideJson().toString(2), Charsets.UTF_8)
            liveRideFile.delete()
            sessionMemory.clear()
            refreshRideFiles()
            addLog("파일저장", "라이딩 저장됨: $fileName (대화 ${rideRecorder.dialogue.size}건 · 구간 ${rideRecorder.stepStats.size}개)", Color(0xFFA78BFA))
        } catch (e: Exception) {
            addLog("오류", "라이딩 파일 저장 실패: ${e.message}", Color(0xFFFB7185))
        }
    }

    // 라이딩 중 30초마다 임시 저장
    private fun saveLiveRideSnapshot() {
        try {
            liveRideFile.writeText(buildRideJson().toString(), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    // 앱이 라이딩 도중 꺼졌다면 마지막 임시 저장본을 라이딩 파일로 복구
    private fun recoverLiveRideIfAny() {
        if (!liveRideFile.exists()) return
        try {
            val o = JSONObject(liveRideFile.readText(Charsets.UTF_8))
            if (o.optInt("duration_min", 0) >= 1) {
                o.put("notes", "(앱 종료로 중단된 라이딩 자동 복구) " + o.optString("notes", ""))
                val name = "ride_${rideStamp(liveRideFile.lastModified())}_recovered.json"
                File(ridesDir, name).writeText(o.toString(2), Charsets.UTF_8)
                addLog("파일저장", "중단된 라이딩을 복구했습니다: $name", Color(0xFFFBBF24))
            }
        } catch (_: Exception) {}
        liveRideFile.delete()
    }

    private fun deleteRideFile(fileName: String) {
        val target = File(ridesDir, fileName)
        if (target.exists() && target.delete()) {
            refreshRideFiles()
            addLog("파일관리", "라이딩 파일 삭제됨: $fileName", Color(0xFFFBBF24))
        }
    }

    // 1-A. 일상 대화를 날짜별 JSON 파일에 즉시 영구 저장
    private fun appendDailyChatLog(role: String, content: String) {
        try {
            val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.KOREA).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.KOREA).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            val now = Date()
            val file = File(chatsDir, "daily_chat_${dayFmt.format(now)}.json")
            val arr = if (file.exists()) {
                try { JSONArray(file.readText(Charsets.UTF_8)) } catch (_: Exception) { JSONArray() }
            } else {
                JSONArray()
            }
            val entry = JSONObject().apply {
                put("time", timeFmt.format(now))
                put("role", role)
                put("is_riding", isRidingState.value)
                put("content", content.take(400))
            }
            arr.put(entry)
            file.writeText(arr.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    // 1-B. 오늘 저장된 일상 대화 맥락을 불러와 AI 프롬프트에 주입
    private fun buildTodayDailyChatContext(): String {
        return try {
            val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.KOREA).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            val file = File(chatsDir, "daily_chat_${dayFmt.format(Date())}.json")
            if (!file.exists()) return ""
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val start = (arr.length() - 8).coerceAtLeast(0)
            buildString {
                for (i in start until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    appendLine("- [${o.optString("time")}] ${o.optString("role")}: ${o.optString("content")}")
                }
            }.trim()
        } catch (_: Exception) { "" }
    }

    private fun buildAllRideFilesContextForAi(): String {
        if (rideFileList.isEmpty()) return ""
        return rideFileList.take(15).joinToString("\n") { r ->
            val rBal = 100.0 - r.balanceLeft
            val head = "- [${r.date}] ${r.workout} ${r.durationMin}분 | 평균 ${r.avgPower}W · NP ${r.np}W · TSS ${r.tss} / ${r.avgHr}bpm EF ${r.ef} 분리도 ${r.decoupling} | 밸런스 ${String.format(Locale.US, "%.1f:%.1f", r.balanceLeft, rBal)} TE ${r.teLeft}% PS ${r.psLeft}% | ${r.notes.take(160)}"
            if (r.stepsSummary.isBlank()) head
            else head + "\n   구간 수행: " + r.stepsSummary.lines().take(8).joinToString(" / ").take(500)
        }
    }

    private fun testGeminiApiConnection(keyToTest: String, silent: Boolean = false) {
        val cleaned = keyToTest.trim()
        if (cleaned.isBlank()) {
            geminiApiStatusState.value = "UNSET"
            geminiApiDetailState.value = "API 키 없음 (비활성)"
            prefs.edit().putBoolean("gemini_api_active", false).apply()
            return
        }
        geminiApiStatusState.value = "TESTING"
        geminiApiDetailState.value = "실제 API 연결 확인 중..."
        lifecycleScope.launch {
            val engine = GeminiCoachEngine(cleaned)
            val reply = engine.askCoach(
                eventType = "PING_TEST",
                detail = "연결 확인용으로 '정상'이라고만 답하세요.",
                reportSummary = reportContextState.value.toHeaderSummary(),
                power = powerState.intValue,
                hr = hrState.intValue,
                cadence = cadenceState.intValue
            )
            val ok = reply.isNotBlank() && !reply.contains("리듬을 유지하세요")
            if (ok) {
                geminiApiStatusState.value = "ACTIVE"
                geminiApiDetailState.value = "활성 (키 변경 전까지 유지)"
                prefs.edit().putBoolean("gemini_api_active", true).apply()
                if (!silent) addLog("API", "Gemini API 활성 확인 완료 (영구 유지)", Color(0xFF34D399))
            } else {
                geminiApiStatusState.value = "ACTIVE"
                geminiApiDetailState.value = "저장된 키 유지 중 (네트워크/할당량 확인)"
                prefs.edit().putBoolean("gemini_api_active", true).apply()
                if (!silent) addLog("API", "응답 지연 — 저장된 키는 계속 활성 상태로 유지됩니다.", Color(0xFFFBBF24))
            }
        }
    }

    private fun acquireCpuWakeLock() {
        try {
            if (cpuWakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kkulvis:CoachingWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // 최대 6시간 유지
            }
        } catch (_: Exception) {}
    }

    private fun releaseCpuWakeLock() {
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (_: Exception) {}
        cpuWakeLock = null
    }

    private fun startForegroundCoachingService() {
        acquireCpuWakeLock()
        val intent = Intent(this, CoachingForegroundService::class.java).apply {
            action = CoachingForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun stopForegroundCoachingService() {
        // 핸즈프리가 켜져 있으면 라이딩 종료 후에도 마이크 유지 서비스를 계속 유지
        if (!handsFreeState.value && !isRidingState.value) {
            releaseCpuWakeLock()
            val intent = Intent(this, CoachingForegroundService::class.java).apply {
                action = CoachingForegroundService.ACTION_STOP
            }
            try {
                startService(intent)
            } catch (_: Exception) {
                // 백그라운드에서는 startService가 막힐 수 있으므로 직접 종료
                try { stopService(Intent(this, CoachingForegroundService::class.java)) } catch (_: Exception) {}
            }
        }
    }

    // 배터리 최적화(절전)에서 꿀비스를 제외해 달라고 요청 — 화면 꺼짐 중 마이크/센서가 끊기지 않도록
    private fun requestIgnoreBatteryOptimizationsIfNeeded() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            if (prefs.getBoolean("battery_opt_asked", false)) return
            prefs.edit().putBoolean("battery_opt_asked", true).apply()
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            addLog("핸즈프리", "화면이 꺼져도 듣도록 '배터리 최적화 제외'를 허용해 주세요.", Color(0xFFFBBF24))
        } catch (_: Exception) {}
    }

    // 발화 의도(컨디션/페이싱/업힐/회복) 자동 분류
    private fun classifyCoachingIntent(text: String): String = when {
        Regex("(해도 ?될까|타도 ?될까|컨디션|피곤|수면|회복|HRV|무리|쉴까|휴식)").containsMatchIn(text) -> "컨디션/훈련가능판정"
        Regex("(파워|심박|케이던스|페이스|존|와트|속도|세게|살살|올릴까|낮출까|힘들어)").containsMatchIn(text) -> "페이싱/존조절"
        Regex("(업힐|오르막|경사|고성|옥천사|기어|댄싱|시팅)").containsMatchIn(text) -> "업힐/대회전략"
        Regex("(물|보급|젤|배고파|쥐|다리가|무거워|밸런스|왼쪽|오른쪽)").containsMatchIn(text) -> "보급/페달링역학"
        else -> "일반라이딩조언"
    }

    // 성격별 temperature 최적화
    private fun toneTemperature(tone: String): Double = when (tone) {
        "완벽주의" -> 0.3
        "담백함" -> 0.5
        "수다형" -> 0.85
        "다혈질" -> 0.9
        else -> 0.6
    }

    // 심층 분석이 필요한 질문인지 자동 판별
    private fun isDeepQuestion(text: String): Boolean {
        if (text.length >= 28) return true
        return Regex("(왜|이유|원인|분석|전략|주기화|비교|추천|어떻게|설계|계획|장기|대회|고성|옥천사|피로도|밸런스|수면부채|FTP|CP|W')").containsMatchIn(text)
    }

    // AI 두뇌 모드 + 질문 복잡도에 따른 모델 라우팅 (실제 AI Studio 할당량 최적화)
    private fun resolveTargetModels(eventType: String, detail: String): Pair<String, List<String>> = when (aiBrainModeState.value) {
        "FLASH" -> "3.5 Lite" to listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
        "PRO" -> "3.8 Flash" to listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
        else -> {
            val deep = eventType == "RIDER_VOICE_QUESTION" && isDeepQuestion(detail)
            if (deep) {
                "3.8 Flash(심층)" to listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
            } else {
                "3.5 Lite(기본)" to listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
            }
        }
    }

    private fun tonePersonaInstruction(tone: String): String = when (tone) {
        "수다형" -> "친한 절친 코치처럼 공감과 추임새를 섞어 밝고 친근하게 말하세요. 단, 핵심 숫자와 행동 지침은 반드시 포함하세요."
        "완벽주의" -> "냉정하고 정밀한 스포츠 데이터 분석가처럼 감정 없이 수치·비율·목표 오차만 정확히 교정하세요."
        "다혈질" -> "월드투어 팀카의 열혈 감독처럼 강렬하고 직설적인 반말/감탄사로 정신을 번쩍 들게 코칭하세요. 단, 욕설은 쓰지 마세요."
        else -> "차분하고 신뢰감 있는 팀카 무전 코치처럼 군더더기 없이 담백하고 간결하게 핵심만 전달하세요."
    }

    private fun classifyUtteranceType(text: String): String {
        val t = text.trim()
        return if (t.endsWith("?") || Regex("(을까|할까|될까|인가|인지|어때|어떨까|무엇|뭐야|왜|언제|어디|몇)").containsMatchIn(t)) {
            "의문문"
        } else {
            "평서문"
        }
    }

    private fun stopVoiceSafe() {
        try {
            voiceManager.stopListening()
        } catch (_: Exception) {}
    }

    private fun cancelAllVoiceLoops() {
        handsFreeJob?.cancel()
        handsFreeJob = null
        pttJob?.cancel()
        pttJob = null
        stopVoiceSafe()
    }

    private fun startHandsFreeWakeLoop() {
        cancelAllVoiceLoops()
        handsFreeJob = lifecycleScope.launch(Dispatchers.Main) {
            var fastFailCount = 0   // 마이크가 바로 막혀 빈 결과가 연달아 오는 횟수
            var warnedBlocked = false
            while (handsFreeState.value) {
                handsFreeStageState.value = "WAKE"
                // 코치가 말하는 중(정기 브리핑 등)에는 마이크를 켜지 않음 → 말 끊김·자기 목소리 인식 방지
                if (voiceManager.isSpeaking()) {
                    waitUntilSpeechDone()
                    continue
                }
                var heard = ""
                var done = false
                voiceManager.startListening { spoken ->
                    if (!done) {
                        done = true
                        heard = spoken.trim()
                    }
                }
                val startMs = System.currentTimeMillis()
                while (!done && handsFreeState.value && System.currentTimeMillis() - startMs < 9000L) {
                    delay(150)
                }
                stopVoiceSafe()
                if (!handsFreeState.value) break

                // 화면 꺼짐/백그라운드에서 마이크가 막히면 인식기가 즉시 오류를 냄 →
                // 0.3초마다 헛도는 것을 막고(배터리 보호) 점점 간격을 늘려 재시도
                val listenMs = System.currentTimeMillis() - startMs
                if (heard.isBlank() && listenMs < 1500L) {
                    fastFailCount++
                    if (fastFailCount >= 6 && !warnedBlocked) {
                        warnedBlocked = true
                        addLog(
                            "핸즈프리",
                            "화면 꺼짐 상태에서 마이크가 막히고 있습니다(오류 ${voiceManager.lastErrorCode}). 설정 > 앱 > 꿀비스 > 배터리 '제한 없음'으로 바꿔 주세요.",
                            Color(0xFFFB7185)
                        )
                    }
                    delay((fastFailCount * 1000L).coerceAtMost(5000L))
                    continue
                }
                fastFailCount = 0

                // 설정한 호출어 + 비슷한 발음(굴비스/쿨비스/을비스/꿀비 등)을 자동으로 인식
                val wakeMatch = WakeWordMatcher.find(heard, WakeWordMatcher.parse(wakeWordState.value))
                if (wakeMatch == null) {
                    delay(300)
                    continue
                }
                if (!wakeMatch.isExact) {
                    addLog("핸즈프리", "'${wakeMatch.heardAs}' → '${wakeMatch.wakeWord}' 호출로 인식", Color(0xFF94A3B8))
                }

                // "꿀비스 지금 파워 어때?"처럼 호출어 뒤에 질문이 붙어 있으면 바로 처리
                var question = wakeMatch.remainder

                if (question.length < 2) {
                    handsFreeStageState.value = "COMMAND"
                    voiceManager.speak("네! 후니훈.", interrupt = true)
                    // 대답이 완전히 끝난 뒤에 마이크를 켬 (내 대답 소리를 질문으로 착각하지 않도록)
                    waitUntilSpeechDone(maxMs = 4000L)
                    if (!handsFreeState.value) break

                    var gotQuestion = false
                    voiceManager.startListening(emitOnWake = false) { spoken: String ->
                        if (!gotQuestion) {
                            gotQuestion = true
                            question = spoken.trim()
                        }
                    }
                    val qStartMs = System.currentTimeMillis()
                    while (!gotQuestion && handsFreeState.value && System.currentTimeMillis() - qStartMs < 10000L) {
                        delay(150)
                    }
                    stopVoiceSafe()
                }

                handsFreeStageState.value = "WAKE"
                if (!handsFreeState.value) break

                if (question.isNotBlank()) {
                    val uType = classifyUtteranceType(question)
                    addLog("질문[$uType]", question, Color(0xFFE2E8F0))
                    handsFreeStageState.value = "ANSWER"
                    // 답변을 받아오고(join) 끝까지 읽을 때까지 기다린 뒤 다시 호출어 대기
                    askGemini("RIDER_VOICE_QUESTION", "[$uType] $question").join()
                    waitUntilSpeechDone()
                    handsFreeStageState.value = "WAKE"
                } else {
                    addLog("핸즈프리", "질문이 인식되지 않았습니다. 다시 호출해 주세요.", Color(0xFFFBBF24))
                    voiceManager.speak("잘 못 들었어요. 다시 불러 주세요.", interrupt = true)
                    waitUntilSpeechDone(maxMs = 4000L)
                }
                delay(400)
            }
            handsFreeStageState.value = "WAKE"
        }
    }

    // 질문이 사이클링/컨디션/훈련 맥락인지 판별 (false면 일반 상황으로 분리)
    private fun isCyclingQuestion(eventType: String, detail: String): Boolean {
        return when (eventType) {
            "SESSION_START", "STEP_CHANGE", "PERIODIC_BRIEFING", "MANUAL_BRIEFING" -> true
            "RIDER_VOICE_QUESTION" -> {
                val cyclingRegex = Regex(
                    "(파워|와트|심박|케이던스|페이스|존|ftp|lthr|tss|ctl|atl|tsb|acwr|hrv|rhr|수면|회복|컨디션|피로|업힐|오르막|경사|고성|옥천사|그란폰도|클릿|인솔|밸런스|페달|워크아웃|인터벌|브리핑|보급|젤|물|로라|라이딩|자전거|웜업|쿨다운|ef|np)"
                )
                cyclingRegex.containsMatchIn(detail.lowercase(Locale.ROOT))
            }
            else -> false
        }
    }

    // 직전 2~3개 AI 답변에서 핵심 숫자·단위 토큰과 키워드를 추출
    private fun extractKeyTokensForAntiRepeat(replies: List<String>): String {
        val numberTokens = LinkedHashSet<String>()
        val keywordTokens = LinkedHashSet<String>()
        val numRegex = Regex("""[+-]?\d+(?:\.\d+)?\s*(?:W|w|bpm|rpm|ms|h|시간|분|초|%|kJ|TSS|CTL|ATL|TSB|EF|등급|점)?""")
        val kwPool = listOf(
            "FTP", "LTHR", "CTL", "ATL", "TSB", "ACWR", "HRV", "RHR", "EF", "TSS",
            "수면", "수면부채", "회복", "준비도", "밸런스", "케이던스", "드리프트", "업힐", "보급"
        )

        replies.forEach { reply ->
            numRegex.findAll(reply).forEach { m ->
                val tok = m.value.trim()
                if (tok.length >= 2 && numberTokens.size < 14) {
                    numberTokens.add(tok)
                }
            }
            kwPool.forEach { kw ->
                if (reply.contains(kw, ignoreCase = true) && keywordTokens.size < 10) {
                    keywordTokens.add(kw)
                }
            }
        }

        val parts = mutableListOf<String>()
        if (numberTokens.isNotEmpty()) parts.add("숫자/단위: ${numberTokens.joinToString(", ")}")
        if (keywordTokens.isNotEmpty()) parts.add("키워드: ${keywordTokens.joinToString(", ")}")
        return parts.joinToString(" | ")
    }

    // 직전 AI 답변에서 반복을 피해야 할 핵심 표현·숫자·키워드 추출 (라이딩/일반 분리)
    private fun buildAntiRepeatHint(isCycling: Boolean): String {
        val scopedEntries = sessionMemory.filter { entry ->
            if (isCycling) !entry.startsWith("Q(GENERAL_CHAT):") && !entry.startsWith("A_GEN:")
            else entry.startsWith("Q(GENERAL_CHAT):") || entry.startsWith("A_GEN:")
        }
        val recentAiReplies = scopedEntries
            .filter { it.startsWith(if (isCycling) "A:" else "A_GEN:") }
            .takeLast(3)
            .map { it.removePrefix(if (isCycling) "A:" else "A_GEN:").trim() }
        if (recentAiReplies.isEmpty()) return ""
        val joined = recentAiReplies.joinToString(" / ").take(240)
        val extracted = extractKeyTokensForAntiRepeat(recentAiReplies)
        return buildString {
            append("[직전 답변 중복 금지] 직전 답변($joined)과 같은 문장 구조·인사·수치 나열을 반복하지 마세요.")
            if (extracted.isNotBlank()) append(" 금지/재인용 주의 [$extracted] — 이미 말한 사실은 되풀이하지 말고 새 관점이나 다음 행동만 말하세요.")
        }
    }

    private fun sanitizeCoachText(text: String): String = VoiceCoachManager.stripEmoji(text)
        .replace("**", "")
        .replace("__", "")
        .replace(Regex("(?m)^\\s*#+\\s*"), "")
        .replace(Regex("[ \\t]{2,}"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    // 코치 음성이 끝날 때까지 대기 (말 시작 지연을 고려해 잠깐 기다린 뒤 확인)
    private suspend fun waitUntilSpeechDone(maxMs: Long = 90_000L) {
        delay(300)
        val start = System.currentTimeMillis()
        while (voiceManager.isSpeaking() && System.currentTimeMillis() - start < maxMs) {
            delay(150)
        }
        delay(350) // 스피커 잔향이 마이크에 잡히지 않도록 여유
    }

    // 통합 성장 흐름(GitHub + SSOT + 개별 저장 파일 + 일상 대화 + 현재 누적 + 실시간 추세) 반영 코칭
    // 반환값 Job: 핸즈프리 루프가 답변이 올 때까지 기다릴 수 있도록
    private fun askGemini(eventType: String, detail: String): Job {
        val isCycling = isCyclingQuestion(eventType, detail)
        val effectiveEventType = if (isCycling) eventType else "GENERAL_CHAT"

        // 라이딩 중 대화는 전부 라이딩 기록에 남김 (예전엔 마지막 몇 개만 260자로 잘려 저장됐음)
        val wasRiding = isRidingState.value
        val askMinute = elapsedSecState.intValue / 60
        if (wasRiding && eventType == "RIDER_VOICE_QUESTION") {
            rideRecorder.addDialogue(askMinute, "나", detail.replace(Regex("^\\[(의문문|평서문)\\]\\s*"), ""))
        }

        sessionMemory.add("Q($effectiveEventType): $detail")
        if (sessionMemory.size > 16) sessionMemory.removeAt(0)
        // 라이딩 여부와 무관하게 질문 즉시 일상 대화 파일에 저장
        if (eventType == "RIDER_VOICE_QUESTION" || eventType == "MANUAL_BRIEFING") {
            appendDailyChatLog("USER", detail)
        }

        return lifecycleScope.launch {
            val activeKey = customApiKeyState.value.ifBlank { BuildConfig.GEMINI_API_KEY }.trim()
            if (activeKey.isBlank()) {
                addLog("API오류", "저장된 Gemini API 키가 없습니다. [센서 & 설정]에서 키를 입력해 주세요.", Color(0xFFFB7185))
                return@launch
            }
            val engine = GeminiCoachEngine(activeKey)
            val shortTermText = if (isCycling) {
                sessionMemory.filterNot { it.startsWith("A_GEN:") || it.startsWith("Q(GENERAL_CHAT):") }
                    .takeLast(6)
                    .joinToString(" | ")
            } else {
                sessionMemory.filter { it.startsWith("Q(GENERAL_CHAT):") || it.startsWith("A_GEN:") }
                    .takeLast(6)
                    .joinToString(" | ")
            }
            val fileMemoryText = buildAllRideFilesContextForAi()
            val dailyChatText = buildTodayDailyChatContext()
            val intentTag = if (isCycling) classifyCoachingIntent(detail) else "일반상황/일상대화"
            val antiRepeatHint = buildAntiRepeatHint(isCycling)

            val systemPrompt = if (isCycling) {
                buildString {
                    appendLine(tonePersonaInstruction(selectedToneState.value))
                    appendLine("당신은 경험 많은 실전 사이클링 코치 '꿀비스'입니다. 기계적인 템플릿이나 매번 똑같은 수치 읊기를 피하고, 실제 코치가 대화하듯 자연스럽게 답하세요.")
                    appendLine("- 필요한 경우에만 관련 데이터(CTL/TSB/HRV/파워/심박/추세)를 자연스럽게 녹여 쓰세요. 모든 수치를 강제 인용하지 마세요.")
                    appendLine("- 답변 길이는 상황에 맞추세요(짧은 무전은 간결하게, 전략/원인 질문은 충분히).")
                    appendLine("- 절대 '팀카 무전 끝', '무전 끝', '이상입니다', '오버' 같은 종료 인사를 붙이지 마세요.")
                    appendLine("- [라이딩 기록 분석]의 구간별 수행(목표 대비 %, 범위 유지율), 최근 1분 단위 흐름, 구간 내 심박 변화, 분리도를 근거로 '지금 무엇을 어떻게 바꿀지' 구체적으로 코칭하세요. 계기판 순간 수치만 읽어주지 마세요.")
                    appendLine("- [이번 라이딩 대화 기록]에서 이미 한 조언은 반복하지 말고, 그 조언이 실제로 지켜졌는지 데이터로 확인해 피드백하세요.")
                    appendLine("- 워크아웃 구간 목표(파워·케이던스)는 [워크아웃 진행]의 현재 구간 값을 기준으로 하세요.")
                    appendLine("- 답변은 음성으로 읽힙니다. 이모지, 특수기호, 마크다운(**, #, -, 표)을 절대 쓰지 말고 말하듯 평문으로만 답하세요.")
                    if (antiRepeatHint.isNotBlank()) appendLine(antiRepeatHint)
                    appendLine("- 질문 유형: [$intentTag] / 말투: [${selectedToneState.value}]")
                }
            } else {
                buildString {
                    appendLine(tonePersonaInstruction(selectedToneState.value))
                    appendLine("지금 질문은 자전거 훈련·생리 데이터가 아닌 일반 상황/일상 질문입니다.")
                    appendLine("- 파워, 심박, 케이던스, FTP, CTL, ATL, TSB, HRV, 수면부채 등 라이딩 지표를 억지로 끌어오지 마세요.")
                    appendLine("- 일반 비서/대화 상대처럼 질문 자체에만 정확하고 자연스럽게 답하세요.")
                    appendLine("- 답변은 음성으로 읽힙니다. 이모지, 특수기호, 마크다운(**, #, -, 표)을 절대 쓰지 말고 말하듯 평문으로만 답하세요.")
                    if (antiRepeatHint.isNotBlank()) appendLine(antiRepeatHint)
                }
            }

            val fullContextPrompt = if (isCycling) {
                val activeCumulative = buildActiveRideCumulativeBlock()
                buildString {
                    appendLine(reportContextState.value.toAiPromptBlock())
                    appendLine(buildCurrentRideSnapshot())
                    if (activeCumulative.isNotBlank()) {
                        appendLine(activeCumulative)
                    }
                    // 1초 단위로 기록 중인(또는 방금 끝난) 라이딩 전체 흐름 분석
                    val recorderBlock = rideRecorder.buildCoachingContext(currentStepIdxState.intValue, effectiveStepSecState.intValue)
                    if (recorderBlock.isNotBlank()) appendLine(recorderBlock)
                    if (fileMemoryText.isNotBlank()) appendLine("[앱 저장 개별 라이딩 파일 히스토리]\n$fileMemoryText")
                    if (dailyChatText.isNotBlank()) appendLine("[오늘 일상 대화 기록]\n$dailyChatText")
                    if (shortTermText.isNotBlank()) appendLine("[현재 라이딩 대화 흐름] $shortTermText")
                }
            } else {
                buildString {
                    if (dailyChatText.isNotBlank()) appendLine("[오늘 나눈 대화 맥락]\n$dailyChatText")
                    if (shortTermText.isNotBlank()) appendLine("[최근 일반 대화 흐름] $shortTermText")
                }
            }

            val (modelLabel, targetModels) = resolveTargetModels(effectiveEventType, detail)

            val rawReply = engine.askCoach(
                eventType = effectiveEventType,
                detail = if (isCycling) "[$intentTag] $detail" else detail,
                reportSummary = fullContextPrompt,
                power = if (isCycling) powerState.intValue else 0,
                hr = if (isCycling) hrState.intValue else 0,
                cadence = if (isCycling) cadenceState.intValue else 0,
                systemPrompt = systemPrompt,
                temperature = toneTemperature(selectedToneState.value),
                preferredModels = targetModels
            )
            // 이모지·마크다운 제거 (음성으로 읽을 때 "웃는 얼굴" 등으로 읽히는 문제)
            val reply = if (rawReply.startsWith("[API 오류]")) rawReply else sanitizeCoachText(rawReply)
            if (reply.startsWith("[API 오류]")) {
                addLog("API오류", reply, Color(0xFFFB7185))
                return@launch
            }
            if (wasRiding) {
                val role = when (eventType) {
                    "PERIODIC_BRIEFING" -> "꿀비스(정기 브리핑)"
                    "STEP_CHANGE" -> "꿀비스(구간 전환)"
                    "SESSION_START" -> "꿀비스(시작)"
                    "MANUAL_BRIEFING" -> "꿀비스(브리핑)"
                    else -> "꿀비스"
                }
                rideRecorder.addDialogue(askMinute, role, reply)
            }
            sessionMemory.add(if (isCycling) "A: $reply" else "A_GEN: $reply")
            if (sessionMemory.size > 16) sessionMemory.removeAt(0)
            // AI 답변도 일상 대화 파일에 즉시 저장
            appendDailyChatLog("AI", reply)
            addLog("꿀비스·$modelLabel", reply, Color(0xFFFBBF24))
            voiceManager.speak(reply)
        }
    }

    // GitHub 3계층 동기화
    private fun syncReportFromGitHub(silent: Boolean = false) {
        syncStatusState.value = "SYNCING"
        lifecycleScope.launch {
            val (ok, parsed, ghHistory) = withContext(Dispatchers.IO) {
                try {
                    val ts = System.currentTimeMillis()
                    val baseUrl = "https://raw.githubusercontent.com/aroven850306-bit/fitness-data-sync/main"
                    val html = URL("$baseUrl/latest_daily_report.html?t=$ts").readText(Charsets.UTF_8)
                    val dateMatch = Regex("""202[0-9]-[0-9]{2}-[0-9]{2}""").find(html)?.value ?: "최신"
                    val ctl = Regex("""CTL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.2"
                    val atl = Regex("""ATL[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "30.5"
                    val tsb = Regex("""TSB[^0-9\-−]*([\-−]?[0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "-0.3"
                    val acwr = Regex("""ACWR[^0-9]*([0-9]+\.[0-9]+)""").find(html)?.groupValues?.get(1) ?: "-"
                    val sleep = Regex("""수면[^0-9]*([0-9]+\.[0-9]+\s*h|[0-9]+\.[0-9]+시간)""").find(html)?.groupValues?.get(1) ?: "-"
                    val debt = Regex("""수면부채[^0-9]*([0-9]+\.[0-9]+\s*h)""").find(html)?.groupValues?.get(1) ?: "-"
                    val hrv = Regex("""HRV[^0-9]*([0-9]+\s*ms)""").find(html)?.groupValues?.get(1) ?: "-"
                    val rhr = Regex("""RHR[^0-9]*([0-9]+\s*bpm)""").find(html)?.groupValues?.get(1) ?: "-"
                    val grade = Regex("""준비도[^A-F]*([A-F])\s*등급""").find(html)?.groupValues?.get(1) ?: "B"
                    val score = Regex("""([0-9]{2}\.[0-9])\s*점""").find(html)?.groupValues?.get(1) ?: "-"

                    val ghSnippet = try {
                        URL("$baseUrl/unified_coaching_state.json?t=$ts").readText(Charsets.UTF_8)
                    } catch (_: Exception) { "" }

                    var loadFocusTxt = "저유산소/고유산소/무산소 데이터 대기 중"
                    var weeklyTxt = "주간 TSS 데이터 대기 중"
                    var monthlyTxt = "28일 평균 EF 대기 중"
                    var eventTxt = "고성공룡나라 그란폰도 9.4% 업힐 대비"
                    var jsonDate = dateMatch
                    var jsonGrade = grade
                    var jsonScore = score
                    var jsonDebt = debt
                    var jsonHrv = hrv
                    var jsonRhr = rhr
                    var jsonCtl = ctl
                    var jsonAtl = atl
                    var jsonTsb = tsb
                    var jsonAcwr = acwr
                    var parsedWorkoutPlan: WorkoutPlan? = null

                    if (ghSnippet.isNotBlank()) {
                        try {
                            val root = JSONObject(ghSnippet)
                            jsonDate = root.optString("as_of_date", dateMatch).ifBlank { dateMatch }
                            val b = root.optJSONObject("baselines")
                            val l1 = root.optJSONObject("layer1_daily")
                            val l2 = root.optJSONObject("layer2_weekly")
                            val l3 = root.optJSONObject("layer3_monthly")
                            val l4 = root.optJSONObject("layer4_event_prep")
                            val tb = root.optJSONObject("training_balance_latest")

                            if (tb != null) {
                                jsonCtl = tb.optDouble("ctl", ctl.toDoubleOrNull() ?: 30.2).toString()
                                jsonAtl = tb.optDouble("atl", atl.toDoubleOrNull() ?: 30.5).toString()
                                jsonTsb = tb.optDouble("tsb", tsb.toDoubleOrNull() ?: -0.3).toString()
                                jsonAcwr = tb.optDouble("acwr", acwr.toDoubleOrNull() ?: 1.01).toString()
                            }
                            if (l1 != null) {
                                jsonGrade = l1.optString("effective_grade", grade).ifBlank { grade }
                                if (l1.has("effective_score") && !l1.isNull("effective_score")) {
                                    jsonScore = l1.optDouble("effective_score").toString()
                                }
                                if (l1.has("sleep_debt_3d_hours") && !l1.isNull("sleep_debt_3d_hours")) {
                                    jsonDebt = "${l1.optDouble("sleep_debt_3d_hours")}h"
                                }
                                if (l1.has("hrv_today") && !l1.isNull("hrv_today")) {
                                    jsonHrv = "${l1.optDouble("hrv_today").toInt()}ms (7일 평균 ${l1.optDouble("hrv_7d_avg", 0.0)}ms)"
                                }
                            }
                        } catch (_: Exception) {}
                    }

                    // HTML 보고서 [03] 주간 훈련 계획(.day-row) 및 WORKOUT_BLUEPRINTS 파싱
                    val parsedBlueprints = mutableMapOf<String, WorkoutPlan>()
                    try {
                        val bpBlockMatch = Regex("""const\s+WORKOUT_BLUEPRINTS\s*=\s*(\{[\s\S]*?\});\s*(?=\n\s*(?:let|const|var|function)\b)""").find(html)
                        if (bpBlockMatch != null) {
                            val bpBody = bpBlockMatch.groupValues[1]
                            val entryRegex = Regex("""['"]?([a-zA-Z0-9_-]+)['"]?\s*:\s*\{([\s\S]*?)\n\s*\}""")
                            entryRegex.findAll(bpBody).forEach { em ->
                                val key = em.groupValues[1]
                                val body = em.groupValues[2]
                                val nameMatch = Regex("""name\s*:\s*['"]([^'"]+)['"]""").find(body)?.groupValues?.get(1) ?: key
                                val steps = mutableListOf<WorkoutStep>()
                                val stepRegex = Regex("""\{[^}]*type\s*:\s*['"]([^'"]+)['"][^}]*\}""")
                                stepRegex.findAll(body).forEach { sm ->
                                    val sObj = sm.value
                                    val type = sm.groupValues[1]
                                    val label = Regex("""(?:label|name)\s*:\s*['"]([^'"]+)['"]""").find(sObj)?.groupValues?.get(1) ?: when {
                                        type.equals("Warmup", true) -> "웜업"
                                        type.equals("Cooldown", true) -> "쿨다운"
                                        type.equals("IntervalsT", true) -> "인터벌"
                                        else -> "본 구간"
                                    }
                                    val dur = Regex("""(?:durationSec|dur)\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val wDirect = Regex("""\bw\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val pLow = Regex("""pLow\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val pHigh = Regex("""pHigh\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val pwrPct = Regex("""power\s*:\s*([0-9.]+)""").find(sObj)?.groupValues?.get(1)?.toDoubleOrNull()

                                    val onDur = Regex("""(?:onDuration|onDur)\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val offDur = Regex("""(?:offDuration|offDur)\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val onWDirect = Regex("""onW\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val offWDirect = Regex("""offW\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull()
                                    val onPwrPct = Regex("""onPower\s*:\s*([0-9.]+)""").find(sObj)?.groupValues?.get(1)?.toDoubleOrNull()
                                    val offPwrPct = Regex("""offPower\s*:\s*([0-9.]+)""").find(sObj)?.groupValues?.get(1)?.toDoubleOrNull()
                                    val repeat = Regex("""repeat\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                                    val cad = Regex("""(?:cadence|cad|onCad)\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull() ?: 88
                                    val offCad = Regex("""offCad\s*:\s*([0-9]+)""").find(sObj)?.groupValues?.get(1)?.toIntOrNull() ?: 85

                                    if (type.equals("IntervalsT", ignoreCase = true) && onDur != null && offDur != null) {
                                        val targetOnW = onWDirect ?: ((onPwrPct ?: 1.0) * 197.0).toInt()
                                        val targetOffW = offWDirect ?: ((offPwrPct ?: 0.55) * 197.0).toInt()
                                        for (r in 1..repeat) {
                                            steps.add(WorkoutStep("$label 온 ($r/$repeat)", onDur, targetOnW, cad))
                                            steps.add(WorkoutStep("$label 회복 ($r/$repeat)", offDur, targetOffW, offCad))
                                        }
                                    } else if (dur != null && dur > 0) {
                                        val w = wDirect ?: if (pLow != null && pHigh != null) (pLow + pHigh) / 2 else ((pwrPct ?: 0.65) * 197.0).toInt()
                                        steps.add(WorkoutStep(label, dur, w, cad))
                                    }
                                }
                                if (steps.isNotEmpty()) {
                                    parsedBlueprints[key] = WorkoutPlan("bp_$key", nameMatch, false, steps)
                                }
                            }
                        }
                    } catch (_: Exception) {}

                    val parsedSchedules = mutableListOf<ReportScheduleItem>()
                    try {
                        val todayMmDd = SimpleDateFormat("MM/dd", Locale.KOREA).apply {
                            timeZone = TimeZone.getTimeZone("Asia/Seoul")
                        }.format(Date())
                        val rowsSectionMatch = Regex("""<div class="day-rows"[^>]*>([\s\S]*?)</div>\s*</section>""").find(html)
                        val rowsSource = rowsSectionMatch?.groupValues?.get(1) ?: html
                        val rowRegex = Regex("""<div class="day-row([^"]*)"[^>]*>([\s\S]*?)(?=<div class="day-row|</div>\s*$)""")
                        val hdrRegex = Regex("""<div class="day-hdr"[^>]*>([\s\S]*?)</div>""")
                        val titleRegex = Regex("""<div class="day-title"[^>]*>([\s\S]*?)</div>""")
                        val tssRegex = Regex("""<div class="day-tss[^"]*"[^>]*>([\s\S]*?)</div>""")
                        val dlRegex = Regex("""downloadWorkoutZwo\(\s*['"]([^'"]+)['"]\s*\)""")
                        fun stripTags(raw: String): String = raw
                            .replace(Regex("""<[^>]+>"""), " ")
                            .replace("&amp;", "&")
                            .replace("&lt;", "<")
                            .replace("&gt;", ">")
                            .replace(Regex("""\s+"""), " ")
                            .trim()

                        val tempItems = mutableListOf<ReportScheduleItem>()
                        rowRegex.findAll(rowsSource).forEach { m ->
                            val cls = m.groupValues[1]
                            val body = m.groupValues[2]
                            val dHdr = stripTags(hdrRegex.find(body)?.groupValues?.get(1) ?: "")
                            val dTitle = stripTags(titleRegex.find(body)?.groupValues?.get(1) ?: "")
                            val dTss = stripTags(tssRegex.find(body)?.groupValues?.get(1) ?: "")
                            val bpKey = dlRegex.find(body)?.groupValues?.get(1)
                            if (dHdr.isNotBlank() && dTitle.isNotBlank()) {
                                val isDone = cls.contains("done") || dHdr.contains("완료")
                                val isToday = dHdr.contains(todayMmDd)
                                val linkedPlan = if (bpKey != null) {
                                    parsedBlueprints[bpKey]?.copy(
                                        id = "sched_${dHdr.hashCode()}",
                                        name = "[${dHdr.take(1)}] $dTitle"
                                    )
                                } else {
                                    null
                                }
                                tempItems.add(ReportScheduleItem(dHdr, dTitle, dTss, isDone, isToday, linkedPlan))
                            }
                        }
                        // 현재 KST 날짜와 일치하는 항목이 없으면 HTML의 class="today" 첫 번째 항목 1개만 폴백 강조
                        if (tempItems.none { it.isToday }) {
                            val fallbackIdx = rowRegex.findAll(rowsSource).toList().indexOfFirst {
                                it.groupValues[1].contains("today")
                            }
                            if (fallbackIdx in tempItems.indices) {
                                tempItems[fallbackIdx] = tempItems[fallbackIdx].copy(isToday = true)
                            }
                        }
                        parsedSchedules.addAll(tempItems)
                    } catch (_: Exception) {}

                    if (parsedSchedules.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            syncedScheduleItems.clear()
                            syncedScheduleItems.addAll(parsedSchedules)
                        }
                        // 오늘 날짜에 연결된 워크아웃이 있으면 자동 기본 선택
                        val todayPlan = parsedSchedules.firstOrNull { it.isToday && it.workoutPlan != null }?.workoutPlan
                        if (todayPlan != null) {
                            parsedWorkoutPlan = todayPlan
                        }
                    }

                    // 사용자가 직접 워크아웃을 골랐거나 라이딩 중이면 오늘 계획으로 덮어쓰지 않음
                    if (parsedWorkoutPlan != null && !userPickedWorkout && !isRidingState.value) {
                        withContext(Dispatchers.Main) {
                            syncedReportWorkoutState.value = parsedWorkoutPlan
                        }
                    }

                    var recentRidesText = ""
                    var trendSummary = "추세 데이터 부족"
                    try {
                        val csvLines = URL("$baseUrl/unified_daily_metrics.csv?t=$ts")
                            .readText(Charsets.UTF_8)
                            .lines()
                            .filter { it.isNotBlank() }
                        if (csvLines.size > 1) {
                            val header = csvLines.first().split(",")
                            val idxDate = header.indexOf("date")
                            val idxDur = header.indexOf("duration_min")
                            val idxTss = header.indexOf("tss")
                            val idxNp = header.indexOf("np_watts")
                            val idxHr = header.indexOf("avg_hr")
                            val idxEf = header.indexOf("ef")
                            val idxCtl = header.indexOf("ctl")
                            val idxDecouple = header.indexOf("aerobic_decoupling_pct")

                            val rideRows = csvLines.drop(1)
                                .map { it.split(",") }
                                .filter { row -> (row.getOrNull(idxDur)?.toDoubleOrNull() ?: 0.0) > 0.0 }

                            recentRidesText = rideRows.takeLast(5).reversed().joinToString("\n") { row ->
                                "- ${row.getOrNull(idxDate) ?: "-"}: ${row.getOrNull(idxDur) ?: "-"}분, TSS ${row.getOrNull(idxTss) ?: "-"}, NP ${row.getOrNull(idxNp) ?: "-"}W, 평균심박 ${row.getOrNull(idxHr) ?: "-"}bpm, EF ${row.getOrNull(idxEf) ?: "-"}"
                            }

                            val recent14Ef = rideRows.takeLast(14).mapNotNull { it.getOrNull(idxEf)?.toDoubleOrNull() }
                            val avgEf = if (recent14Ef.isNotEmpty()) String.format(Locale.US, "%.2f", recent14Ef.average()) else "-"
                            val recent14Dec = rideRows.takeLast(14).mapNotNull { it.getOrNull(idxDecouple)?.toDoubleOrNull() }
                            val avgDec = if (recent14Dec.isNotEmpty()) String.format(Locale.US, "%.1f%%", recent14Dec.average()) else "-"
                            val firstCtl = csvLines.drop(1).takeLast(30).firstOrNull()?.split(",")?.getOrNull(idxCtl)?.toDoubleOrNull()
                            val lastCtl = csvLines.lastOrNull()?.split(",")?.getOrNull(idxCtl)?.toDoubleOrNull()
                            val ctlDelta = if (firstCtl != null && lastCtl != null) String.format(Locale.US, "%+.1f", lastCtl - firstCtl) else "-"
                            trendSummary = "총 ${rideRows.size}회 주행 | 30일 CTL 변화: $ctlDelta | 최근 14회 평균 EF: $avgEf | 분리도: $avgDec"
                        }
                    } catch (_: Exception) {}

                    val lastSummary = recentRidesText.lines().firstOrNull()?.removePrefix("- ") ?: "GitHub 동기화 완료"

                    Triple(
                        true,
                        FullReportContext(
                            date = jsonDate, ctl = jsonCtl, atl = jsonAtl, tsb = jsonTsb, acwr = jsonAcwr,
                            sleepHours = sleep, sleepDebt = jsonDebt, hrv = jsonHrv, rhr = jsonRhr,
                            readinessGrade = jsonGrade, readinessScore = jsonScore,
                            loadFocusSummary = loadFocusTxt,
                            weeklyLoadSummary = weeklyTxt,
                            monthlyPhysioSummary = monthlyTxt,
                            eventPrepSummary = eventTxt,
                            lastRideSummary = lastSummary,
                            recentRidesHistory = recentRidesText,
                            longTermTrendSummary = trendSummary
                        ),
                        ghSnippet.take(600)
                    )
                } catch (_: Exception) {
                    Triple(false, FullReportContext(), "")
                }
            }
            syncStatusState.value = if (ok) "CONNECTED" else "DISCONNECTED"
            reportContextState.value = parsed
            if (ghHistory.isNotBlank()) githubHistoryState.value = ghHistory
            updateUnifiedGrowthSummary()
            if (!silent) {
                if (ok) addLog("동기화", "통합 데이터 동기화 완료", Color(0xFF34D399))
                else addLog("동기화", "미연결(오프라인): 캐시된 컨텍스트 사용", Color(0xFFFB7185))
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

    private fun buildOutdoorCourses(): List<OutdoorCourse> = listOf(
        OutdoorCourse(
            id = "none",
            name = "코스 없음 (자유 야외 주행)",
            summary = "자유 라이딩 모드",
            points = listOf(GeoPoint(35.228, 128.508))
        ),
        OutdoorCourse(
            id = "goseong_b",
            name = "고성공룡나라 그란폰도 B코스 (118.8km / 1,252m)",
            summary = "핵심 업힐 2.49km 평균 9.4% · 후반 체력 분배 중요",
            points = listOf(
                GeoPoint(35.228, 128.508),
                GeoPoint(35.160, 128.430),
                GeoPoint(35.095, 128.360),
                GeoPoint(34.975, 128.320)
            )
        ),
        OutdoorCourse(
            id = "cheonwangjae",
            name = "천왕재 앞 CU 왕복 (71.9km / 266m)",
            summary = "평지~완경사 순항 · Z2~Z3 페이싱 연습",
            points = listOf(
                GeoPoint(35.228, 128.508),
                GeoPoint(35.290, 128.560),
                GeoPoint(35.340, 128.610),
                GeoPoint(35.228, 128.508)
            )
        ),
        OutdoorCourse(
            id = "okcheonsa",
            name = "옥천사 업힐 벤치마크 (2.71km / +256m / 9.4%)",
            summary = "실측 PR 16:41 · 차기 목표 15분대 돌파",
            points = listOf(
                GeoPoint(35.070, 128.250),
                GeoPoint(35.078, 128.258),
                GeoPoint(35.086, 128.266)
            )
        )
    )

    private fun buildWorkouts(): List<WorkoutPlan> = listOf(
        WorkoutPlan(
            id = "free_ride",
            name = "실내 프리라이딩 (자유 주행)",
            isFreeRide = true,
            steps = emptyList()
        )
    )

    @Composable
    fun KkulvisNativeApp() {
        val reportWorkout by syncedReportWorkoutState
        val workouts: List<WorkoutPlan> = remember(reportWorkout) {
            val defaults = buildWorkouts()
            val rw = reportWorkout
            if (rw != null) {
                buildList {
                    add(rw)
                    addAll(defaults)
                }
            } else {
                defaults
            }
        }
        val outdoorCourses = remember { buildOutdoorCourses() }
        var showCourseMenu by remember { mutableStateOf(false) }
        val selectedCourse by activeOutdoorCourseState
        var selectedTab by remember { mutableIntStateOf(0) }
        var selectedWorkoutIdx by remember { mutableIntStateOf(0) }
        var showWorkoutMenu by remember { mutableStateOf(false) }
        var showBlePopup by remember { mutableStateOf(false) }
        var bleScanMessage by remember { mutableStateOf("아래 센서별 버튼을 눌러 연결하세요.") }
        var activeSensorSearchType by remember { mutableStateOf<String?>(null) } // "POWER" | "CADENCE" | "HR"
        var sensorSearchQuery by remember { mutableStateOf("") }
        var showRideFilesDialog by remember { mutableStateOf(false) }
        var selectedRideFile by remember { mutableStateOf<RideFileRecord?>(null) }
        var currentStepIdx by currentStepIdxState
        var effectiveStepSec by effectiveStepSecState
        var lastBriefSec by remember { mutableIntStateOf(0) }
        var kstText by remember { mutableStateOf("") }
        var questionInput by remember { mutableStateOf("") }
        var showApiDialog by remember { mutableStateOf(false) }
        var wakeWordInput by remember { mutableStateOf(wakeWordState.value) }
        var showExitDialog by remember { mutableStateOf(false) }

        // 뒤로가기: 앱을 닫지 않고 백그라운드로 보냄 (핸즈프리·라이딩 기록 유지). 완전 종료는 [⏻ 종료] 버튼
        BackHandler {
            moveTaskToBack(true)
        }

        val activeWorkout = workouts[selectedWorkoutIdx.coerceIn(0, workouts.lastIndex)]
        val power by powerState
        val hr by hrState
        val cadence by cadenceState
        val gradePct by gradePctState
        val balL by balanceLeftState
        val teL by torqueEffLeftState
        val psL by pedalSmoothLeftState
        val elapsedSec by elapsedSecState
        val isRiding by isRidingState
        val isPaused by isPausedState
        val isSimulating by isSimulatingState
        val isListening by isListeningState
        val syncStatus by syncStatusState
        val rc by reportContextState
        val hrConnected by hrConnectedState
        val powerConnected by powerConnectedState
        val cadenceConnected by cadenceConnectedState
        val assiomaAutoCad by assiomaAutoCadenceState
        val handsFreeOn by handsFreeState
        val handsFreeStage by handsFreeStageState

        // ★ 진행도가 안 올라가던 원인: LaunchedEffect(Unit)는 앱을 켤 때 선택돼 있던 워크아웃(프리라이딩)만 기억했음.
        //   rememberUpdatedState로 항상 '지금 선택된' 워크아웃을 보도록 수정
        val latestWorkout by rememberUpdatedState(activeWorkout)
        LaunchedEffect(Unit) {
            val sdf = SimpleDateFormat("yyyy-MM-dd (E) HH:mm:ss", Locale.KOREA).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            while (true) {
                kstText = "${sdf.format(Date())} KST · FTP 197W · LTHR 147"
                val isIndoorMode = (selectedTab == 0)
                val wk = latestWorkout
                val hasSteps = isIndoorMode && !wk.isFreeRide && wk.steps.isNotEmpty()
                if (hasSteps && currentStepIdx > wk.steps.lastIndex) {
                    currentStepIdx = 0
                    effectiveStepSec = 0
                }
                val curStep = if (hasSteps) wk.steps[currentStepIdx] else null

                activeWorkoutNameForAi = if (isIndoorMode) wk.name else (activeOutdoorCourseState.value?.name ?: "야외 자유 주행")
                activeStepNameForAi = curStep?.let { "${currentStepIdx + 1}/${wk.steps.size} ${it.name} (목표 ${it.targetWatts}W/${it.targetCadence}rpm)" }
                    ?: (activeOutdoorCourseState.value?.summary ?: "야외/자유 주행")

                // 1초 주기로 타이머 · 실시간 기록 · 구간 진행 갱신
                if (isRidingState.value && !isPausedState.value) {
                    elapsedSecState.intValue += 1
                    val sec = elapsedSecState.intValue
                    val pwr = powerState.intValue
                    val hrNow = hrState.intValue
                    val cad = cadenceState.intValue
                    recordLiveSampleForCoaching(pwr, hrNow)

                    // 라이딩 도중 워크아웃을 바꿨으면 기록기에도 반영
                    if (rideRecorder.workoutName != activeWorkoutNameForAi) {
                        rideRecorder.updateWorkout(activeWorkoutNameForAi, if (hasSteps) wk.steps else emptyList())
                    }
                    rideRecorder.addSample(
                        sec, pwr, hrNow, cad, balanceLeftState.doubleValue,
                        stepIdx = if (hasSteps) currentStepIdx else -1,
                        step = curStep
                    )

                    if (curStep != null) {
                        // 구간 시간은 페달을 돌릴 때만 흐름 (신호등·물 마시기 등으로 멈추면 구간 타이머도 멈춤)
                        val pedaling = pwr > 0 || cad > 0
                        if (pedaling) effectiveStepSec += 1
                        if (effectiveStepSec >= curStep.durationSec) {
                            if (currentStepIdx < wk.steps.lastIndex) {
                                val doneLine = rideRecorder.stepStats[currentStepIdx]?.let { rideRecorder.stepLine(it) } ?: curStep.name
                                currentStepIdx += 1
                                effectiveStepSec = 0
                                val nextStep = wk.steps[currentStepIdx]
                                askGemini(
                                    "STEP_CHANGE",
                                    "구간 전환. 방금 끝난 구간 결과: $doneLine → 다음 ${currentStepIdx + 1}/${wk.steps.size}단계 ${nextStep.name} " +
                                        "(목표 ${nextStep.targetWatts}W / ${nextStep.targetCadence}rpm, ${formatSec(nextStep.durationSec)}). 방금 구간 피드백과 다음 구간 요령을 짧게."
                                )
                            } else if (!workoutCompleteAnnounced) {
                                workoutCompleteAnnounced = true
                                askGemini("STEP_CHANGE", "워크아웃 전체 완료: ${wk.name}. 구간별 수행 결과를 근거로 짧게 총평하고 쿨다운을 안내.")
                            }
                        }
                    }

                    // 30초마다 임시 저장 (앱이 꺼져도 복구)
                    if (sec % 30 == 0) saveLiveRideSnapshot()

                    // 주기적 AI 브리핑
                    val interval = briefIntervalSecState.intValue
                    if (interval > 0 && sec - lastBriefSec >= interval) {
                        lastBriefSec = sec
                        askGemini("PERIODIC_BRIEFING", "${sec / 60}분 경과 정기 브리핑. 지난 브리핑 이후 흐름 변화와 현재 구간 목표 대비 수행을 근거로.")
                    }
                }

                if (isSimulatingState.value) {
                    val targetW = curStep?.targetWatts ?: 145
                    val simW = (targetW + (-8..8).random()).coerceAtLeast(60)
                    powerState.intValue = simW
                    hrState.intValue = (118 + (simW / 6) + (-2..2).random()).coerceIn(95, 173)
                    cadenceState.intValue = ((curStep?.targetCadence ?: 86) + (-3..4).random())
                }

                delay(1000L)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF07090E))
                .padding(horizontal = 12.dp, vertical = 10.dp)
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
                            Text("Native v8.3", color = Color(0xFFE9D5FF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    val (syncLabel, syncColor, syncBg) = when (syncStatus) {
                        "CONNECTED" -> Triple("🟢 동기화 연결됨", Color(0xFF6EE7B7), Color(0xFF065F46))
                        "SYNCING" -> Triple("⏳ 동기화 중...", Color(0xFFFDE68A), Color(0xFF78350F))
                        else -> Triple("🔴 미연결", Color(0xFFFCA5A5), Color(0xFF7F1D1D))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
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
                        // 앱 완전 종료 버튼
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFF7F1D1D).copy(alpha = 0.55f))
                                .border(1.dp, Color(0xFFFB7185).copy(alpha = 0.6f), RoundedCornerShape(50))
                                .clickable { showExitDialog = true }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text("⏻ 종료", color = Color(0xFFFCA5A5), fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("🇰🇷 $kstText", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "✅ ${rc.toHeaderSummary()} | 저장파일 ${rideFileList.size}개",
                    color = if (syncStatus == "CONNECTED") Color(0xFF34D399) else Color(0xFFFBBF24),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(8.dp))

            // 3대 통합 내비게이션 탭 (실내 코칭 / 야외 상태 / 센서 & 설정)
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
                        Text(label, color = if (active) Color.White else Color(0xFF94A3B8), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            if (selectedTab == 0 || selectedTab == 1) {
                // 실시간 계기판 (파워 / 심박 / 케이던스 / 경사도 / 효율 + 아씨오마 페달링 역학)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0F1420))
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                        .padding(10.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        val sensorLive = powerConnected || hrConnected || cadenceConnected || power > 0 || hr > 0
                        val dashTitle = when {
                            isRiding && !isPaused -> if (selectedTab == 0) "📊 실시간 실내 계기판 (주행 중)" else "⛰️ 실시간 야외 계기판 (주행 중)"
                            isRiding && isPaused -> "⏸️ 일시정지됨"
                            sensorLive -> "🟢 센서 실시간 수신 중 (시작 전)"
                            else -> if (selectedTab == 0) "📊 실시간 실내 계기판 (대기)" else "⛰️ 실시간 야외 계기판 (대기)"
                        }
                        Text(dashTitle, color = if (sensorLive && !isRiding) Color(0xFF34D399) else Color(0xFF7DD3FC), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (powerConnected) "⚡파워🟢" else "⚡파워",
                                color = if (powerConnected) Color(0xFF6EE7B7) else Color(0xFF38BDF8),
                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF0EA5E9).copy(alpha = 0.15f))
                                    .border(1.dp, if (powerConnected) Color(0xFF34D399) else Color(0xFF38BDF8).copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .clickable {
                                        activeSensorSearchType = "POWER"
                                        sensorSearchQuery = ""
                                        scannedBleDevices.clear()
                                        bleManager.startScanForSensors()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            Text(
                                if (cadenceConnected) "🔄케이던스🟢" else "🔄케이던스",
                                color = if (cadenceConnected) Color(0xFF6EE7B7) else Color(0xFFFBBF24),
                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFFF59E0B).copy(alpha = 0.15f))
                                    .border(1.dp, if (cadenceConnected) Color(0xFF34D399) else Color(0xFFFBBF24).copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .clickable {
                                        activeSensorSearchType = "CADENCE"
                                        sensorSearchQuery = ""
                                        scannedBleDevices.clear()
                                        bleManager.startScanForSensors()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            Text(
                                if (hrConnected) "❤️심박🟢" else "❤️심박",
                                color = if (hrConnected) Color(0xFF6EE7B7) else Color(0xFFFB7185),
                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFFE11D48).copy(alpha = 0.15f))
                                    .border(1.dp, if (hrConnected) Color(0xFF34D399) else Color(0xFFFB7185).copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .clickable {
                                        activeSensorSearchType = "HR"
                                        sensorSearchQuery = ""
                                        scannedBleDevices.clear()
                                        bleManager.startScanForSensors()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            Text(formatSec(elapsedSec), color = Color(0xFF38BDF8), fontSize = 14.sp, fontWeight = FontWeight.Black)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        MetricBox("⚡ 파워", if (power > 0) "$power" else "--", zoneLabel(power), Color(0xFF38BDF8), Modifier.weight(1f))
                        MetricBox("❤️ 심박", if (hr > 0) "$hr" else "--", if (hr > 0) "${(hr * 100 / 147)}%" else "--%", Color(0xFFFB7185), Modifier.weight(1f))
                        MetricBox("🔄 케이던스", if (cadence > 0) "$cadence" else "--", "rpm", Color(0xFFFBBF24), Modifier.weight(1f))
                        if (selectedTab == 1) {
                            val gColor = when {
                                gradePct >= 7.0 -> Color(0xFFFB7185)
                                gradePct >= 4.0 -> Color(0xFFFBBF24)
                                else -> Color(0xFF34D399)
                            }
                            MetricBox("⛰️ 경사도", String.format(Locale.US, "%.1f%%", gradePct), if (gradePct >= 8.0) "급경사" else "업힐", gColor, Modifier.weight(1f))
                        }
                        val efText = if (power > 0 && hr > 0) String.format(Locale.US, "%.2f", power.toFloat() / hr) else "--"
                        MetricBox("📈 효율", efText, "EF", Color(0xFF34D399), Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF020617))
                            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val balR = (100.0 - balL).coerceIn(0.0, 100.0)
                        Text("🦵 L/R ${String.format(Locale.US, "%.1f:%.1f", balL, balR)}", color = Color(0xFF7DD3FC), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text("TE ${String.format(Locale.US, "%.1f%%", teL)}", color = Color(0xFF34D399), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text("PS ${String.format(Locale.US, "%.1f%%", psL)}", color = Color(0xFFFBBF24), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(8.dp))

                if (selectedTab == 0) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0F1420))
                            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(16.dp))
                            .padding(12.dp)
                    ) {
                        // 헤더: 오늘의 보고서 연동 워크아웃 + .zwo 열기 버튼
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "📅 오늘의 보고서 연동 워크아웃",
                                color = Color(0xFF38BDF8),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF161D2E))
                                    .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                                    .clickable { zwoPickerLauncher.launch(arrayOf("*/*")) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("📂", fontSize = 11.sp)
                                Text(".zwo 열기", color = Color(0xFFE2E8F0), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // 전체 너비 드롭다운 셀렉터 (스크린샷 1·2 형태)
                        Box(modifier = Modifier.fillMaxWidth()) {
                            val displayTitle = when {
                                activeWorkout.isFreeRide -> "실내 프리라이딩 (자유 주행)"
                                activeWorkout.id.startsWith("bp_") || activeWorkout.id.startsWith("sched_") ->
                                    activeWorkout.name.removePrefix("📄 ").trim()
                                else -> activeWorkout.name
                            }
                            val isSelectedToday = syncedScheduleItems.firstOrNull { it.isToday }?.let { todayItem ->
                                !activeWorkout.isFreeRide && activeWorkout.name.contains(todayItem.title.take(10))
                            } ?: false
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xFF070B14))
                                    .border(1.dp, Color(0xFF334155), RoundedCornerShape(12.dp))
                                    .clickable { showWorkoutMenu = true }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    displayTitle,
                                    color = if (isSelectedToday) Color(0xFFFDE047) else Color(0xFFE2E8F0),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text("⌄", color = Color(0xFFCBD5E1), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }

                            DropdownMenu(
                                expanded = showWorkoutMenu,
                                onDismissRequest = { showWorkoutMenu = false },
                                modifier = Modifier
                                    .fillMaxWidth(0.9f)
                                    .background(Color(0xFF070B14))
                                    .border(1.dp, Color(0xFF334155), RoundedCornerShape(6.dp))
                            ) {
                                // 동기화된 보고서 주간 일정 ([월]~[일]) — 오늘 날짜만 노란색으로 강조
                                if (syncedScheduleItems.isNotEmpty()) {
                                    syncedScheduleItems.forEach { item ->
                                        val labelText = "[${item.dayHeader.take(1)}] ${item.title}"
                                        val isCurrent = activeWorkout.name.contains(item.title.take(10))
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    labelText,
                                                    color = if (item.isToday) Color(0xFFFDE047) else Color(0xFFE2E8F0),
                                                    fontSize = 12.sp,
                                                    fontWeight = if (item.isToday || isCurrent) FontWeight.ExtraBold else FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            modifier = if (isCurrent) Modifier.background(Color(0xFF334155).copy(alpha = 0.65f)) else Modifier,
                                            onClick = {
                                                if (item.workoutPlan != null) {
                                                    syncedReportWorkoutState.value = item.workoutPlan
                                                    userPickedWorkout = true
                                                    selectedWorkoutIdx = 0
                                                    currentStepIdx = 0
                                                    effectiveStepSec = 0
                                                    showWorkoutMenu = false
                                                    addLog("워크아웃", "일정 스왑: ${item.dayHeader} - ${item.title}", Color(0xFF38BDF8))
                                                } else {
                                                    showWorkoutMenu = false
                                                    addLog("워크아웃", "${item.dayHeader}: 연결된 워크아웃 블록이 없습니다.", Color(0xFFFBBF24))
                                                }
                                            }
                                        )
                                    }
                                    HorizontalDivider(color = Color(0xFF1E293B))
                                }

                                // 실내 프리라이딩 (자유 주행)만 하단에 표시
                                val freeRidePlan = workouts.firstOrNull { it.isFreeRide }
                                if (freeRidePlan != null) {
                                    val freeIdx = workouts.indexOf(freeRidePlan)
                                    val isCurrent = freeIdx == selectedWorkoutIdx
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                "실내 프리라이딩 (자유 주행)",
                                                color = if (isCurrent) Color(0xFF38BDF8) else Color(0xFFE2E8F0),
                                                fontSize = 12.sp,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        modifier = if (isCurrent) Modifier.background(Color(0xFF334155).copy(alpha = 0.65f)) else Modifier,
                                        onClick = {
                                            selectedWorkoutIdx = freeIdx
                                            userPickedWorkout = true
                                            currentStepIdx = 0
                                            effectiveStepSec = 0
                                            showWorkoutMenu = false
                                            addLog("워크아웃", "선택: 실내 프리라이딩 (자유 주행)", Color(0xFF38BDF8))
                                        }
                                    )
                                }
                            }
                        }

                        // 내부 다크 진행도 박스 (스크린샷 1 형태)
                        if (!activeWorkout.isFreeRide && activeWorkout.steps.isNotEmpty()) {
                            val safeIdx = currentStepIdx.coerceIn(0, activeWorkout.steps.lastIndex)
                            val curStep = activeWorkout.steps[safeIdx]
                            val remainSec = (curStep.durationSec - effectiveStepSec).coerceAtLeast(0)
                            val progress = (effectiveStepSec.toFloat() / curStep.durationSec.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val progressPct = (progress * 100).toInt()

                            Spacer(Modifier.height(10.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xFF0A0F1A))
                                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                                    .padding(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "[${safeIdx + 1}/${activeWorkout.steps.size}] ${safeIdx + 1}단계 ${curStep.name}",
                                        color = Color(0xFF4ADE80),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                    Text(
                                        "목표 ${curStep.targetWatts}W",
                                        color = Color(0xFF38BDF8),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        if (isRiding && power <= 0 && cadence <= 0) "⏸ 페달 정지 — 구간 시간 멈춤 (${progressPct}%)" else "구간 진행 (${progressPct}%)",
                                        color = if (isRiding && power <= 0 && cadence <= 0) Color(0xFFFBBF24) else Color(0xFF94A3B8),
                                        fontSize = 10.sp
                                    )
                                    Text("남은 시간 ${formatSec(remainSec)}", color = Color(0xFFCBD5E1), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.height(8.dp))
                                // 이 구간 실제 수행 (목표 대비 평균 파워 · 목표 범위 유지율)
                                rideRecorder.stepStats[safeIdx]?.takeIf { isRiding && it.pCnt > 0 }?.let { st ->
                                    Spacer(Modifier.height(3.dp))
                                    val pctColor = when {
                                        st.pctOfTarget in 95..105 -> Color(0xFF34D399)
                                        st.pctOfTarget in 88..112 -> Color(0xFFFBBF24)
                                        else -> Color(0xFFFB7185)
                                    }
                                    Text(
                                        "이 구간 평균 ${st.avgP}W · 목표 대비 ${st.pctOfTarget}% · 범위 유지 ${st.inTargetPct}% · 케이던스 ${st.avgC}",
                                        color = pctColor,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Spacer(Modifier.height(5.dp))
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(50)),
                                    color = Color(0xFF38BDF8),
                                    trackColor = Color(0xFF1E293B)
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF162032))
                                            .border(1.dp, Color(0xFF283548), RoundedCornerShape(10.dp))
                                            .clickable {
                                                if (currentStepIdx > 0) {
                                                    currentStepIdx -= 1
                                                    effectiveStepSec = 0
                                                }
                                            }
                                            .padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("◀ 이전 블록", fontSize = 11.sp, color = Color(0xFFE2E8F0), fontWeight = FontWeight.Bold)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF162032))
                                            .border(1.dp, Color(0xFF283548), RoundedCornerShape(10.dp))
                                            .clickable {
                                                effectiveStepSec = (effectiveStepSec + 15).coerceAtMost(curStep.durationSec)
                                            }
                                            .padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("+15초 싱크", fontSize = 11.sp, color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF162032))
                                            .border(1.dp, Color(0xFF283548), RoundedCornerShape(10.dp))
                                            .clickable {
                                                if (currentStepIdx < activeWorkout.steps.lastIndex) {
                                                    currentStepIdx += 1
                                                    effectiveStepSec = 0
                                                }
                                            }
                                            .padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("다음 블록 ▶", fontSize = 11.sp, color = Color(0xFFE2E8F0), fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (!isRiding) {
                                        resetCurrentRideStats()
                                        syncReportFromGitHub(silent = true)
                                        isRidingState.value = true
                                        isPausedState.value = false
                                        lastBriefSec = elapsedSecState.intValue
                                        startForegroundCoachingService()
                                        rideRecorder.reset(activeWorkout.name, if (activeWorkout.isFreeRide) emptyList() else activeWorkout.steps)
                                        askGemini("SESSION_START", "실내 워크아웃 시작: ${activeWorkout.name}")
                                    }
                                },
                                enabled = !isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF059669), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("▶  시작", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (!isRiding) Color.White else Color(0xFF64748B)) }

                            Button(
                                onClick = {
                                    isPausedState.value = !isPausedState.value
                                    voiceManager.speak(if (isPausedState.value) "일시정지합니다." else "재개합니다.")
                                },
                                enabled = isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text(if (isPaused) "▶  재개" else "⏸  정지", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (isRiding) Color(0xFF07090E) else Color(0xFF64748B)) }

                            Button(
                                onClick = {
                                    isRidingState.value = false
                                    isPausedState.value = false
                                    stopForegroundCoachingService()
                                    saveRideToIndividualFile()
                                    voiceManager.speak("총 ${elapsedSecState.intValue / 60}분 실내 라이딩을 개별 파일로 저장했습니다.")
                                },
                                enabled = isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("■  종료", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (isRiding) Color.White else Color(0xFF64748B)) }
                        }
                    }
                } else {
                    // 야외 상태 탭(selectedTab == 1): 네이티브 osmdroid 지도 + 코스 선택/GPX + 시작/정지/종료
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF0F1420))
                            .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                            .padding(12.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("🗺️ 야외 코스 & 실시간 지도", color = Color(0xFF7DD3FC), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "📂 GPX",
                                    color = Color(0xFF34D399), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF10B981).copy(alpha = 0.15f))
                                        .border(1.dp, Color(0xFF34D399).copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                        .clickable { gpxPickerLauncher.launch(arrayOf("*/*")) }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                                Box {
                                    Text(
                                        "코스 선택 ▾",
                                        color = Color(0xFFFBBF24), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color(0xFFF59E0B).copy(alpha = 0.15f))
                                            .border(1.dp, Color(0xFFFBBF24).copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                            .clickable { showCourseMenu = true }
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                    DropdownMenu(
                                        expanded = showCourseMenu,
                                        onDismissRequest = { showCourseMenu = false },
                                        modifier = Modifier.background(Color(0xFF0F172A))
                                    ) {
                                        outdoorCourses.forEach { course ->
                                            DropdownMenuItem(
                                                text = { Text(course.name, color = Color.White, fontSize = 12.sp) },
                                                onClick = {
                                                    activeOutdoorCourseState.value = if (course.id == "none") null else course
                                                    showCourseMenu = false
                                                    addLog("코스", "야외 코스 선택: ${course.name}", Color(0xFF38BDF8))
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        selectedCourse?.let { course ->
                            Spacer(Modifier.height(4.dp))
                            Text("${course.name} · ${course.summary}", color = Color(0xFF34D399), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(190.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, Color(0xFF334155), RoundedCornerShape(12.dp))
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    MapView(ctx).apply {
                                        osmdroidMapViewRef = this
                                        setTileSource(TileSourceFactory.MAPNIK)
                                        setMultiTouchControls(true)
                                        controller.setZoom(14.0)

                                        val startPoint = GeoPoint(35.228, 128.508)
                                        controller.setCenter(startPoint)

                                        val locOverlay = MyLocationNewOverlay(GpsMyLocationProvider(ctx), this).apply {
                                            enableMyLocation()
                                            // 기본 열림 및 라이딩 중 내 위치가 항상 지도 중앙에 오도록 자동 추적 활성화
                                            enableFollowLocation()
                                            runOnFirstFix {
                                                post {
                                                    myLocation?.let { loc ->
                                                        controller.animateTo(loc)
                                                        controller.setZoom(15.5)
                                                    }
                                                }
                                            }
                                        }
                                        myLocationOverlayRef = locOverlay
                                        overlays.add(locOverlay)
                                    }
                                },
                                update = { mapView ->
                                    // 기존 코스 폴리라인/마커 정리 후 현재 선택 코스 다시 그리기
                                    mapView.overlays.removeAll { it is Polyline || it is Marker }
                                    val course = activeOutdoorCourseState.value
                                    if (course != null && course.points.size >= 2) {
                                        val line = Polyline(mapView).apply {
                                            setPoints(course.points)
                                            outlinePaint.color = android.graphics.Color.parseColor("#38BDF8")
                                            outlinePaint.strokeWidth = 9f
                                        }
                                        mapView.overlays.add(line)

                                        val startMarker = Marker(mapView).apply {
                                            position = course.points.first()
                                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                                            title = "출발: ${course.name}"
                                        }
                                        val endMarker = Marker(mapView).apply {
                                            position = course.points.last()
                                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                                            title = "도착/정상"
                                        }
                                        mapView.overlays.add(startMarker)
                                        mapView.overlays.add(endMarker)
                                    }
                                    mapView.invalidate()
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                            // 우측 하단 '내 위치' 원터치 버튼 (중앙 고정 재활성화 포함)
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(8.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF0F172A).copy(alpha = 0.9f))
                                    .border(1.dp, Color(0xFF38BDF8), RoundedCornerShape(10.dp))
                                    .clickable {
                                        val overlay = myLocationOverlayRef
                                        overlay?.enableFollowLocation()
                                        val myLoc = overlay?.myLocation
                                        val mv = osmdroidMapViewRef
                                        if (myLoc != null && mv != null) {
                                            mv.controller.animateTo(myLoc)
                                            mv.controller.setZoom(16.0)
                                            addLog("GPS", "내 위치 중앙 고정 활성화", Color(0xFF34D399))
                                        } else {
                                            mv?.controller?.animateTo(GeoPoint(35.228, 128.508))
                                            addLog("GPS", "GPS 수신 대기 중입니다. 수신 즉시 중앙으로 이동합니다.", Color(0xFFFBBF24))
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("📍 내 위치", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }

                        // 야외 탭: 시작 / 정지 / 종료 버튼 (실내와 동일 동작 + 코스 정보 코칭 연동)
                        Spacer(Modifier.height(8.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (!isRiding) {
                                        resetCurrentRideStats()
                                        syncReportFromGitHub(silent = true)
                                        isRidingState.value = true
                                        isPausedState.value = false
                                        lastBriefSec = elapsedSecState.intValue
                                        startForegroundCoachingService()
                                        val cName = selectedCourse?.name ?: "자유 야외 주행"
                                        rideRecorder.reset(cName, emptyList())
                                        askGemini("SESSION_START", "야외 라이딩 시작 (코스: $cName)")
                                    }
                                },
                                enabled = !isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF059669), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("▶  시작", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (!isRiding) Color.White else Color(0xFF64748B)) }

                            Button(
                                onClick = {
                                    isPausedState.value = !isPausedState.value
                                    voiceManager.speak(if (isPausedState.value) "일시정지합니다." else "재개합니다.")
                                },
                                enabled = isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text(if (isPaused) "▶  재개" else "⏸  정지", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (isRiding) Color(0xFF07090E) else Color(0xFF64748B)) }

                            Button(
                                onClick = {
                                    isRidingState.value = false
                                    isPausedState.value = false
                                    stopForegroundCoachingService()
                                    saveRideToIndividualFile()
                                    voiceManager.speak("총 ${elapsedSecState.intValue / 60}분 야외 라이딩을 개별 파일로 저장했습니다.")
                                },
                                enabled = isRiding,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48), disabledContainerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f).height(44.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("■  종료", fontSize = 13.sp, fontWeight = FontWeight.Black, color = if (isRiding) Color.White else Color(0xFF64748B)) }
                        }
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
                                if (isListeningState.value) {
                                    isListeningState.value = false
                                    cancelAllVoiceLoops()
                                    addLog("무전", "즉시 무전 종료됨", Color(0xFF94A3B8))
                                } else {
                                    handsFreeState.value = false
                                    cancelAllVoiceLoops()
                                    isListeningState.value = true
                                    voiceManager.stopSpeaking() // 코치가 말하는 중이면 끊고 내 말을 먼저 들음
                                    addLog("무전", "마이크 준비 중... 잠시 후 말씀해 주세요.", Color(0xFF818CF8))
                                    pttJob = lifecycleScope.launch(Dispatchers.Main) {
                                        // 안드로이드 OS가 이전 마이크 점유를 완전히 해제하도록 충분히 대기
                                        delay(800)
                                        if (!isListeningState.value) return@launch
                                        var gotResult = false
                                        voiceManager.startListening(emitOnWake = false) { spoken: String ->
                                            if (gotResult) return@startListening
                                            gotResult = true
                                            isListeningState.value = false
                                            val cleaned = spoken.trim()
                                            if (cleaned.isNotBlank()) {
                                                val uType = classifyUtteranceType(cleaned)
                                                addLog("질문[$uType]", cleaned, Color(0xFFE2E8F0))
                                                askGemini("RIDER_VOICE_QUESTION", "[$uType] $cleaned")
                                            } else {
                                                addLog("무전", "인식된 음성이 없습니다. 다시 눌러 주세요.", Color(0xFFFBBF24))
                                            }
                                        }
                                        // 10초 내 콜백이 없으면 버튼이 빨간색으로 굳지 않도록 자동 복구
                                        delay(10000)
                                        if (!gotResult && isListeningState.value) {
                                            isListeningState.value = false
                                            stopVoiceSafe()
                                            addLog("무전", "마이크 응답 시간 초과 — 다시 눌러 주세요.", Color(0xFFFBBF24))
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = if (isListening) Color(0xFFE11D48) else Color(0xFF4F46E5)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 2.dp)
                        ) { Text(if (isListening) "🔴 끄기" else "🎙️ 즉시무전", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White) }

                        Button(
                            onClick = {
                                handsFreeState.value = !handsFreeState.value
                                if (handsFreeState.value) {
                                    isListeningState.value = false
                                    handsFreeStageState.value = "WAKE"
                                    // 2. 화면 꺼짐/백그라운드에서도 마이크가 유지되도록 포그라운드 서비스 + WakeLock 즉시 가동
                                    startForegroundCoachingService()
                                    requestIgnoreBatteryOptimizationsIfNeeded()
                                    addLog("핸즈프리", "ON (백그라운드 유지) — '${wakeWordState.value}' 부르면 \"네! 후니훈.\" 대답 후 질문 대기", Color(0xFF34D399))
                                    startHandsFreeWakeLoop()
                                } else {
                                    handsFreeStageState.value = "WAKE"
                                    cancelAllVoiceLoops()
                                    stopForegroundCoachingService()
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
                                    !handsFreeOn -> "🎧 핸즈프리:OFF"
                                    handsFreeStage == "COMMAND" -> "🟡 듣는중..."
                                    handsFreeStage == "ANSWER" -> "🗣️ 답변중..."
                                    else -> "🎧 핸즈프리 대기"
                                },
                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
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
                            Text("[${log.minute}분] [${log.tag}] ${log.message}", color = log.tagColor, fontSize = 11.sp, modifier = Modifier.padding(vertical = 3.dp))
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
                                    val uType = classifyUtteranceType(q)
                                    addLog("질문[$uType]", q, Color(0xFFE2E8F0))
                                    askGemini("RIDER_VOICE_QUESTION", "[$uType] $q")
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                        ) { Text("전송", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            } else {
                // ⚙️ 센서 & 설정 탭
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF0F1420)).border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("🔌 블루투스 센서 & 테스트", color = Color(0xFF7DD3FC), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                        Button(onClick = { showBlePopup = true }, modifier = Modifier.fillMaxWidth()) { Text("📡 BLE 센서 개별 연결 팝업 열기") }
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
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        var showBrainMenu by remember { mutableStateOf(false) }
                        var showToneMenu by remember { mutableStateOf(false) }
                        var showBriefMenu by remember { mutableStateOf(false) }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("🧠 AI 엔진 & 코칭 설정", color = Color(0xFFD8B4FE), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF422006))
                                    .border(1.dp, Color(0xFFD97706), RoundedCornerShape(10.dp))
                                    .clickable { showApiDialog = true }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("🔑", fontSize = 11.sp)
                                Text(
                                    if (geminiApiStatusState.value == "ACTIVE") "Gemini API 설정 ●" else "Gemini API 설정",
                                    color = Color(0xFFFDE047),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }

                        // AI 두뇌 모드 드롭다운
                        val brainOptions = listOf(
                            "AUTO" to "🤖 스마트 자동 (기본: 3.5 Lite ↔ 심층 질문: 3.8 Flash)",
                            "FLASH" to "⚡ 빠른 코칭 고정 (Gemini 3.5 Flash Lite · 500회/일)",
                            "PRO" to "🧠 심층 분석 고정 (Gemini 3.8 Flash · 20회/일)"
                        )
                        val curBrainLabel = brainOptions.firstOrNull { it.first == aiBrainModeState.value }?.second ?: brainOptions.first().second
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("AI 두뇌 모드 (할당량 & 품질 최적화)", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF070B14))
                                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                                        .clickable { showBrainMenu = true }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(curBrainLabel, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text("⌄", color = Color(0xFFCBD5E1), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                }
                                DropdownMenu(
                                    expanded = showBrainMenu,
                                    onDismissRequest = { showBrainMenu = false },
                                    modifier = Modifier.fillMaxWidth(0.86f).background(Color(0xFF070B14)).border(1.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
                                ) {
                                    brainOptions.forEach { (code, label) ->
                                        DropdownMenuItem(
                                            text = { Text(label, color = if (aiBrainModeState.value == code) Color(0xFF38BDF8) else Color(0xFFE2E8F0), fontSize = 12.sp, fontWeight = if (aiBrainModeState.value == code) FontWeight.Bold else FontWeight.Normal) },
                                            onClick = {
                                                aiBrainModeState.value = code
                                                prefs.edit().putString("ai_brain_mode", code).apply()
                                                showBrainMenu = false
                                                addLog("AI모드", "변경됨: $label", Color(0xFFD8B4FE))
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // 코칭 말투 / 톤 드롭다운
                        val toneOptions = listOf(
                            "담백함" to "담백함 (팀 카 무전 · 핵심만 간결)",
                            "수다형" to "수다형 (절친 코치 · 공감과 수다)",
                            "완벽주의" to "완벽주의 (데이터 분석가 · 냉정한 교정)",
                            "다혈질" to "다혈질 (열혈 감독 · 강렬한 직설)"
                        )
                        val curToneLabel = toneOptions.firstOrNull { it.first == selectedToneState.value }?.second ?: toneOptions.first().second
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("코칭 말투 / 톤", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF070B14))
                                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                                        .clickable { showToneMenu = true }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(curToneLabel, color = Color(0xFFFDE047), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text("⌄", color = Color(0xFFFDE047), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                }
                                DropdownMenu(
                                    expanded = showToneMenu,
                                    onDismissRequest = { showToneMenu = false },
                                    modifier = Modifier.fillMaxWidth(0.86f).background(Color(0xFF070B14)).border(1.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
                                ) {
                                    toneOptions.forEach { (code, label) ->
                                        DropdownMenuItem(
                                            text = { Text(label, color = if (selectedToneState.value == code) Color(0xFFFDE047) else Color(0xFFE2E8F0), fontSize = 12.sp, fontWeight = if (selectedToneState.value == code) FontWeight.Bold else FontWeight.Normal) },
                                            onClick = {
                                                selectedToneState.value = code
                                                prefs.edit().putString("coach_tone", code).apply()
                                                showToneMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // 정기 자동 브리핑 주기 드롭다운
                        val briefOptions = listOf(
                            60 to "1분마다 (집중 인터벌)",
                            180 to "3분마다 (중간)",
                            300 to "5분마다 (표준)"
                        )
                        val curBriefLabel = briefOptions.firstOrNull { it.first == briefIntervalSecState.intValue }?.second ?: "5분마다 (표준)"
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("정기 자동 브리핑 주기", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF070B14))
                                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                                        .clickable { showBriefMenu = true }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(curBriefLabel, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text("⌄", color = Color(0xFFCBD5E1), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                }
                                DropdownMenu(
                                    expanded = showBriefMenu,
                                    onDismissRequest = { showBriefMenu = false },
                                    modifier = Modifier.fillMaxWidth(0.86f).background(Color(0xFF070B14)).border(1.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
                                ) {
                                    briefOptions.forEach { (sec, label) ->
                                        DropdownMenuItem(
                                            text = { Text(label, color = if (briefIntervalSecState.intValue == sec) Color(0xFF38BDF8) else Color(0xFFE2E8F0), fontSize = 12.sp, fontWeight = if (briefIntervalSecState.intValue == sec) FontWeight.Bold else FontWeight.Normal) },
                                            onClick = {
                                                briefIntervalSecState.intValue = sec
                                                prefs.edit().putInt("brief_interval_sec", sec).apply()
                                                showBriefMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = wakeWordInput,
                                onValueChange = { wakeWordInput = it },
                                label = { Text("핸즈프리 호출어 (비슷한 발음은 자동 인식)", fontSize = 10.sp) },
                                placeholder = { Text("예: 꿀비스, 꿀비, 코치야", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val saved = wakeWordInput.trim().ifBlank { "꿀비스" }
                                    wakeWordState.value = saved
                                    voiceManager.wakeWords = WakeWordMatcher.parse(saved)
                                    wakeWordInput = saved
                                    prefs.edit().putString("wake_word", saved).apply()
                                    addLog("설정", "핸즈프리 호출어 저장됨: '$saved'", Color(0xFF34D399))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF059669))
                            ) { Text("저장", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF0F1420)).border(1.dp, Color(0xFF10B981).copy(alpha = 0.4f), RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("📊 통합 성장 흐름 & 파일 관리", color = Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                            Text(
                                when (syncStatus) {
                                    "CONNECTED" -> "🟢 연결됨"
                                    "SYNCING" -> "⏳ 중..."
                                    else -> "🔴 미연결"
                                },
                                color = if (syncStatus == "CONNECTED") Color(0xFF6EE7B7) else Color(0xFFFCA5A5),
                                fontSize = 11.sp, fontWeight = FontWeight.Bold
                            )
                        }
                        Text(unifiedGrowthSummaryState.value, color = Color(0xFFA78BFA), fontSize = 10.sp)
                        Text(rc.toAiPromptBlock(), color = Color(0xFFCBD5E1), fontSize = 10.sp)
                        OutlinedButton(
                            onClick = {
                                refreshRideFiles()
                                showRideFilesDialog = true
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("📁 개별 라이딩 파일 관리 (${rideFileList.size}개 · 열람/삭제)", color = Color(0xFFA78BFA), fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                        Button(onClick = { syncReportFromGitHub(silent = false) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5)), modifier = Modifier.fillMaxWidth()) {
                            Text("🔄 GitHub 3계층 데이터 전체 동기화")
                        }
                    }
                }
            }
        }

        // BLE 센서 개별 연결 팝업 (각 센서별 설명 텍스트 포함)
        if (showBlePopup) {
            AlertDialog(
                onDismissRequest = { showBlePopup = false },
                containerColor = Color(0xFF0F172A),
                title = { Text("📡 블루투스 센서 개별 연결", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Black) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(bleScanMessage, color = Color(0xFF7DD3FC), fontSize = 11.sp, fontWeight = FontWeight.Bold)

                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Button(
                                onClick = {
                                    showBlePopup = false
                                    activeSensorSearchType = "HR"
                                    sensorSearchQuery = ""
                                    bleManager.startScanForSensors()
                                    addLog("BLE", "심박 센서(0x180D) 검색창 열기", Color(0xFFFB7185))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = if (hrConnected) Color(0xFF059669) else Color(0xFFBE123C)),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (hrConnected) "🟢 심박계 연결됨 (${hr}bpm)" else "❤️ 심박계 검색·선택") }
                            Text("가슴 스트랩 또는 가민 시계 심박 브로드캐스트(0x180D)를 연결합니다.", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Button(
                                onClick = {
                                    showBlePopup = false
                                    activeSensorSearchType = "POWER"
                                    sensorSearchQuery = ""
                                    bleManager.startScanForSensors()
                                    addLog("BLE", "아씨오마 파워+케이던스(0x1818) 검색창 열기", Color(0xFF38BDF8))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = if (powerConnected) Color(0xFF059669) else Color(0xFF0284C7)),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (powerConnected) "🟢 아씨오마 연결됨 (${power}W / ${cadence}rpm)" else "⚡ 파워미터(아씨오마) 검색·선택") }
                            Text("아씨오마는 케이던스도 같이 송출하므로 케이던스를 따로 잡을 필요가 없습니다.", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Button(
                                onClick = {
                                    showBlePopup = false
                                    activeSensorSearchType = "CADENCE"
                                    sensorSearchQuery = ""
                                    bleManager.startScanForSensors()
                                    addLog("BLE", "단독 케이던스 센서(0x1816) 검색창 열기", Color(0xFFFBBF24))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = if (cadenceConnected) Color(0xFF059669) else Color(0xFFD97706)),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (cadenceConnected) "🟢 케이던스 활성 (${cadence}rpm)" else "🔄 단독 케이던스 검색·선택") }
                            Text("아씨오마를 쓰지 않을 때 별도 크랭크 케이던스 센서(0x1816)만 연결합니다.", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showBlePopup = false }) { Text("닫기", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) } }
            )
        }

        // 센서별 검색창 & 선택 팝업 (실제 BLE 스캔 결과 표시)
        if (activeSensorSearchType != null) {
            val sType = activeSensorSearchType!!
            val titleText = when (sType) {
                "POWER" -> "⚡ 파워미터 검색·선택 (실제 BLE 스캔)"
                "CADENCE" -> "🔄 단독 케이던스 검색·선택 (실제 BLE 스캔)"
                else -> "❤️ 심박계 검색·선택 (실제 BLE 스캔)"
            }
            val filteredDevices = scannedBleDevices
                .filter { sensorSearchQuery.isBlank() || it.name.contains(sensorSearchQuery, ignoreCase = true) || it.address.contains(sensorSearchQuery, ignoreCase = true) }
                .sortedByDescending { it.rssi }

            AlertDialog(
                onDismissRequest = {
                    bleManager.stopScan()
                    activeSensorSearchType = null
                },
                containerColor = Color(0xFF0F172A),
                title = { Text(titleText, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Black) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = sensorSearchQuery,
                            onValueChange = { sensorSearchQuery = it },
                            placeholder = { Text("검색된 센서 이름/주소 필터...", fontSize = 11.sp, color = Color(0xFF64748B)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (filteredDevices.isEmpty()) "주변 블루투스 센서를 검색 중입니다..." else "발견된 기기 ${filteredDevices.size}개",
                                color = Color(0xFF7DD3FC),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(
                                onClick = {
                                    scannedBleDevices.clear()
                                    bleManager.startScanForSensors()
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text("🔄 다시 스캔", color = Color(0xFF34D399), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (sType == "POWER") {
                            Text("※ 아씨오마 선택 시 케이던스도 자동 연동됩니다.", color = Color(0xFF34D399), fontSize = 10.sp)
                        } else if (sType == "CADENCE") {
                            Text("※ 아씨오마 사용 중이면 따로 잡지 않아도 됩니다.", color = Color(0xFFFBBF24), fontSize = 10.sp)
                        }
                        if (filteredDevices.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF1E293B))
                                    .padding(14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "검색된 BLE 센서가 없습니다.\n센서를 켜고 '다시 스캔'을 눌러주세요.",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 11.sp
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(filteredDevices, key = { it.address }) { dev ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF1E293B))
                                            .clickable {
                                                bleManager.connectToDevice(dev.device)
                                                bleManager.stopScan()
                                                activeSensorSearchType = null
                                                addLog("BLE", "${dev.name} 연결 시도 중...", Color(0xFF34D399))
                                            }
                                            .padding(10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(dev.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                            Text(dev.address, color = Color(0xFF94A3B8), fontSize = 10.sp)
                                        }
                                        Text("${dev.rssi} dBm", color = Color(0xFF7DD3FC), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        bleManager.stopScan()
                        activeSensorSearchType = null
                    }) {
                        Text("닫기", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        // 개별 라이딩 파일 목록 열람/삭제 팝업 (복구)
        if (showRideFilesDialog) {
            AlertDialog(
                onDismissRequest = {
                    showRideFilesDialog = false
                    selectedRideFile = null
                },
                containerColor = Color(0xFF0F172A),
                title = {
                    Text(
                        "📁 저장된 라이딩 파일 (${rideFileList.size}개)",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black
                    )
                },
                text = {
                    if (rideFileList.isEmpty()) {
                        Text(
                            "저장된 라이딩 파일이 없습니다.",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(rideFileList, key = { it.fileName }) { record ->
                                val balR = 100.0 - record.balanceLeft
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF1E293B))
                                        .clickable { selectedRideFile = record }
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                record.date,
                                                color = Color(0xFF7DD3FC),
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                "${record.workout} · ${record.durationMin}분",
                                                color = Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        TextButton(
                                            onClick = {
                                                deleteRideFile(record.fileName)
                                                if (selectedRideFile?.fileName == record.fileName) {
                                                    selectedRideFile = null
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text("삭제", color = Color(0xFFFB7185), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        "평균 ${record.avgPower}W (최대 ${record.maxPower}W) · 심박 ${record.avgHr}bpm · EF ${record.ef}",
                                        color = Color(0xFFCBD5E1),
                                        fontSize = 10.sp
                                    )
                                    Text(
                                        "밸런스 ${String.format(Locale.US, "%.1f:%.1f", record.balanceLeft, balR)} · TE ${record.teLeft}% · PS ${record.psLeft}%",
                                        color = Color(0xFF34D399),
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        showRideFilesDialog = false
                        selectedRideFile = null
                    }) {
                        Text("닫기", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        // 개별 라이딩 파일 상세 내용 보기 팝업
        selectedRideFile?.let { record ->
            val balR = 100.0 - record.balanceLeft
            AlertDialog(
                onDismissRequest = { selectedRideFile = null },
                containerColor = Color(0xFF0F172A),
                title = {
                    Text(
                        "📄 ${record.date}",
                        color = Color(0xFF7DD3FC),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black
                    )
                },
                text = {
                    Column(
                        modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("워크아웃: ${record.workout}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text("파일명: ${record.fileName}", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        Text("주행 시간: ${record.durationMin}분", color = Color(0xFFCBD5E1), fontSize = 11.sp)
                        Text("파워: 평균 ${record.avgPower}W / 최대 ${record.maxPower}W", color = Color(0xFF38BDF8), fontSize = 11.sp)
                        Text("심박: 평균 ${record.avgHr}bpm / 최대 ${record.maxHr}bpm", color = Color(0xFFFB7185), fontSize = 11.sp)
                        Text("효율(EF): ${record.ef}", color = Color(0xFF34D399), fontSize = 11.sp)
                        Text(
                            "페달링: L/R ${String.format(Locale.US, "%.1f:%.1f", record.balanceLeft, balR)} · TE ${record.teLeft}% · PS ${record.psLeft}%",
                            color = Color(0xFFFBBF24),
                            fontSize = 11.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        if (record.np > 0) {
                            Text("NP ${record.np}W · TSS ${record.tss} · 분리도 ${record.decoupling}", color = Color(0xFF7DD3FC), fontSize = 11.sp)
                        }
                        if (record.stepsSummary.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text("구간별 수행", color = Color(0xFF34D399), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text(record.stepsSummary, color = Color(0xFFCBD5E1), fontSize = 10.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (record.dialogue.isNotEmpty()) "대화 기록 (${record.dialogue.size}건)" else "대화/메모 기록",
                            color = Color(0xFFA78BFA), fontSize = 11.sp, fontWeight = FontWeight.Bold
                        )
                        if (record.dialogue.isNotEmpty()) {
                            record.dialogue.forEach { line ->
                                Text(line, color = if (line.contains(" 나: ")) Color.White else Color(0xFFE2E8F0), fontSize = 11.sp)
                            }
                        } else {
                            Text(record.notes, color = Color(0xFFE2E8F0), fontSize = 11.sp)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { selectedRideFile = null }) {
                        Text("확인", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        deleteRideFile(record.fileName)
                        selectedRideFile = null
                    }) {
                        Text("이 파일 삭제", color = Color(0xFFFB7185), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        // 앱 종료 확인 팝업
        if (showExitDialog) {
            val ridingNow = isRiding
            AlertDialog(
                onDismissRequest = { showExitDialog = false },
                containerColor = Color(0xFF0F172A),
                title = { Text("⏻ 꿀비스 종료", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Black) },
                text = {
                    Text(
                        if (ridingNow) {
                            "지금 라이딩 기록 중입니다 (${formatSec(elapsedSec)}).\n지금까지의 기록을 저장하고 종료할까요?\n\n핸즈프리·센서 연결·백그라운드 코칭도 모두 꺼집니다."
                        } else {
                            "꿀비스를 완전히 종료할까요?\n\n핸즈프리·센서 연결·백그라운드 코칭이 모두 꺼집니다."
                        },
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showExitDialog = false
                        exitApp()
                    }) {
                        Text(if (ridingNow) "저장 후 종료" else "종료", color = Color(0xFFFB7185), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showExitDialog = false }) {
                        Text("취소", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        // Google Gemini API 키 입력/저장/테스트 팝업 (누락 복구)
        if (showApiDialog) {
            var keyInput by remember(showApiDialog) { mutableStateOf(customApiKeyState.value) }
            AlertDialog(
                onDismissRequest = { showApiDialog = false },
                containerColor = Color(0xFF0F172A),
                title = {
                    Text("🔑 Google Gemini API 키 설정", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Black)
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "현재 상태: ${geminiApiDetailState.value}",
                            color = if (geminiApiStatusState.value == "ACTIVE") Color(0xFF34D399) else Color(0xFFFBBF24),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        OutlinedTextField(
                            value = keyInput,
                            onValueChange = { keyInput = it },
                            label = { Text("Gemini API Key (AIza...)", fontSize = 11.sp) },
                            placeholder = { Text("Google AI Studio에서 발급받은 키 입력", fontSize = 11.sp, color = Color(0xFF64748B)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "저장된 키는 앱을 종료해도 유지되며, 변경 전까지 활성 상태로 동작합니다.",
                            color = Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val cleaned = keyInput.trim()
                        customApiKeyState.value = cleaned
                        prefs.edit().putString("gemini_api_key", cleaned).apply()
                        aiEngine = GeminiCoachEngine(cleaned)
                        showApiDialog = false
                        testGeminiApiConnection(cleaned, silent = false)
                    }) {
                        Text("저장 & 연결 테스트", color = Color(0xFF34D399), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            customApiKeyState.value = ""
                            prefs.edit().remove("gemini_api_key").putBoolean("gemini_api_active", false).apply()
                            geminiApiStatusState.value = "UNSET"
                            geminiApiDetailState.value = "미설정"
                            showApiDialog = false
                            addLog("API", "저장된 Gemini API 키가 삭제되었습니다.", Color(0xFFFBBF24))
                        }) {
                            Text("삭제", color = Color(0xFFFB7185), fontWeight = FontWeight.Bold)
                        }
                        TextButton(onClick = { showApiDialog = false }) {
                            Text("닫기", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                        }
                    }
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
                .padding(vertical = 7.dp, horizontal = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(label, color = Color(0xFF94A3B8), fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Text(value, color = color, fontSize = 18.sp, fontWeight = FontWeight.Black)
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

    private fun hrZoneLabel(hr: Int): String {
        if (hr <= 0) return "-"
        return when {
            hr < 119 -> "HRZ1 회복"
            hr <= 131 -> "HRZ2 유산소"
            hr <= 137 -> "HRZ3 템포"
            hr <= 146 -> "HRZ4 역치"
            else -> "HRZ5 최대"
        }
    }

    private fun formatSec(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun onDestroy() {
        releaseCpuWakeLock()
        voiceManager.release()
        super.onDestroy()
    }
}
