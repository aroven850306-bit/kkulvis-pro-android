package com.ftp240.kkulvis

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.ftp240.kkulvis.ai.GeminiCoachEngine
import com.ftp240.kkulvis.ble.BleSensorManager
import com.ftp240.kkulvis.service.CoachingForegroundService
import com.ftp240.kkulvis.voice.VoiceCoachManager
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    // GitHub Secrets에서 빌드 시 자동 주입 (코드에 키 노출 없음!)
    private val geminiApiKey = BuildConfig.GEMINI_API_KEY
    private lateinit var bleManager: BleSensorManager
    private lateinit var voiceManager: VoiceCoachManager
    private lateinit var aiEngine: GeminiCoachEngine

    private var powerState by mutableIntStateOf(0)
    private var hrState by mutableIntStateOf(0)
    private var cadenceState by mutableIntStateOf(0)
    private var isRiding by mutableStateOf(false)
    private var reportSummary by mutableStateOf("백데이터 동기화 대기 중...")
    private var coachLog by mutableStateOf("🍯🤖 꿀비스 Kotlin 네이티브 앱이 준비되었습니다.")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { !it }.keys
        coachLog = if (denied.isEmpty()) {
            "✅ 모든 권한(BLE · 마이크 · 위치 · 알림) 허용 완료!"
        } else {
            "⚠️ 일부 권한이 거부되었습니다: ${denied.joinToString()}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        voiceManager = VoiceCoachManager(this)
        aiEngine = GeminiCoachEngine(geminiApiKey)
        bleManager = BleSensorManager(
            context = this,
            onHeartRate = { hr -> hrState = hr },
            onPower = { pwr -> powerState = pwr }
        )

        lifecycleScope.launch {
            reportSummary = aiEngine.fetchLatestReportSummary()
        }

        requestEssentialPermissions()

        setContent {
            KkulvisDarkDashboard()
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

    private fun startCoachingService() {
        val intent = Intent(this, CoachingForegroundService::class.java).apply {
            action = CoachingForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isRiding = true
        coachLog = "🟢 백그라운드 코칭 서비스 시작! 화면을 꺼도 유지됩니다."
        voiceManager.speak("라이딩을 시작합니다. 화면이 꺼져도 계속 코칭해 드릴게요.")
    }

    private fun stopCoachingService() {
        val intent = Intent(this, CoachingForegroundService::class.java).apply {
            action = CoachingForegroundService.ACTION_STOP
        }
        startService(intent)
        isRiding = false
        coachLog = "⏹️ 라이딩 및 백그라운드 서비스가 종료되었습니다."
        voiceManager.speak("수고하셨습니다. 라이딩을 종료합니다.")
    }

    private fun triggerVoiceQuestion() {
        coachLog = "🎙️ 듣는 중... 편하게 말씀하세요."
        voiceManager.startListening { spokenText ->
            coachLog = "🗣️ 질문: \"$spokenText\""
            lifecycleScope.launch {
                val reply = aiEngine.askCoach(
                    eventType = "RIDER_VOICE_QUESTION",
                    detail = spokenText,
                    reportSummary = reportSummary,
                    power = powerState,
                    hr = hrState,
                    cadence = cadenceState
                )
                coachLog = "🍯🤖 꿀비스: $reply"
                voiceManager.speak(reply)
            }
        }
    }

    private fun triggerImmediateBriefing() {
        lifecycleScope.launch {
            val reply = aiEngine.askCoach(
                eventType = "MANUAL_BRIEFING",
                detail = "현재 컨디션과 주행 흐름 브리핑 요청",
                reportSummary = reportSummary,
                power = powerState,
                hr = hrState,
                cadence = cadenceState
            )
            coachLog = "🍯🤖 꿀비스: $reply"
            voiceManager.speak(reply)
        }
    }

    @Composable
    private fun KkulvisDarkDashboard() {
        val bg = Color(0xFF07090E)
        val cardBg = Color(0xFF0F1420)
        val borderCol = Color(0xFF334155)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, Color(0xFF0EA5E9).copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                Text(
                    text = "🍯🤖 꿀비스 Pro · Native Kotlin",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Black
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = reportSummary,
                    color = Color(0xFF6EE7B7),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricCard("⚡ 파워", if (powerState > 0) "${powerState}W" else "--", Color(0xFF38BDF8), Modifier.weight(1f))
                MetricCard("❤️ 심박", if (hrState > 0) "$hrState" else "--", Color(0xFFFB7185), Modifier.weight(1f))
                MetricCard("🔄 케이던스", if (cadenceState > 0) "$cadenceState" else "--", Color(0xFFFBBF24), Modifier.weight(1f))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { startCoachingService() },
                    enabled = !isRiding,
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
                ) {
                    Text("▶️ 라이딩 시작", fontWeight = FontWeight.Bold, color = Color.White)
                }
                Button(
                    onClick = { stopCoachingService() },
                    enabled = isRiding,
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
                ) {
                    Text("⏹️ 종료", fontWeight = FontWeight.Bold, color = Color.White)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        bleManager.startScanForSensors()
                        coachLog = "🔍 BLE 파워/심박 센서 스캔 중..."
                    },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B))
                ) {
                    Text("📡 센서", fontSize = 12.sp, color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = { triggerVoiceQuestion() },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5))
                ) {
                    Text("🎙️ 무전", fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = { triggerImmediateBriefing() },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                ) {
                    Text("📢 브리핑", fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, borderCol, RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                Text(
                    text = coachLog,
                    color = Color(0xFFE2E8F0),
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
            }
        }
    }

    @Composable
    private fun MetricCard(label: String, value: String, valueColor: Color, modifier: Modifier) {
        Column(
            modifier = modifier
                .background(Color(0xFF0F1420), RoundedCornerShape(14.dp))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(14.dp))
                .padding(vertical = 14.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = label, color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = value, color = valueColor, fontSize = 26.sp, fontWeight = FontWeight.Black)
        }
    }

    override fun onDestroy() {
        voiceManager.release()
        super.onDestroy()
    }
}
