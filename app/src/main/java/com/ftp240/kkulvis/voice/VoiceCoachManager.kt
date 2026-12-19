package com.ftp240.kkulvis.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class VoiceCoachManager(private val context: Context) {

    companion object {
        // 이모지·그림문자·국기·변형 선택자·결합 문자(ZWJ) 범위
        private val EMOJI_REGEX = Regex(
            "[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{1F1E6}-\\x{1F1FF}" +
                "\\x{FE00}-\\x{FE0F}\\x{200D}\\x{20E3}\\x{E0020}-\\x{E007F}\\x{2300}-\\x{23FF}\\x{2190}-\\x{21FF}]"
        )

        /** 이모지 제거 (화면 로그·저장 기록·음성 모두에 사용) */
        fun stripEmoji(s: String): String = s.replace(EMOJI_REGEX, "")
    }
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var scoStartedByUs = false
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private val mainHandler = Handler(Looper.getMainLooper())

    // 설정에 저장된 호출어 목록 (MainActivity에서 갱신). 비슷한 발음은 WakeWordMatcher가 자동 인식
    var wakeWords: List<String> = listOf("꿀비스")

    // 마지막 인식 오류 코드 (0 = 정상). MainActivity가 백그라운드 마이크 차단 여부를 판단할 때 사용
    @Volatile var lastErrorCode: Int = 0
        private set

    // 휴대폰 자체(온디바이스) 음성 인식 사용 여부.
    // 구글 앱 인식기는 화면이 꺼지면 막히는 기기가 많아, 가능하면 휴대폰 내장 인식기를 먼저 씀.
    // 한국어 모델이 없거나 오류가 나면 자동으로 일반 인식기로 전환.
    private var preferOnDevice = true

    private fun createRecognizer(): SpeechRecognizer {
        if (preferOnDevice && android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                }
            } catch (_: Exception) {}
            preferOnDevice = false
        }
        return SpeechRecognizer.createSpeechRecognizer(context)
    }

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAttributes)
        .build()

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.KOREAN
                tts?.setSpeechRate(1.02f)
                tts?.setAudioAttributes(speechAttributes)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { onChunkFinished() }
                    // (두 인자짜리 onError는 기본 구현이 이 함수를 다시 부르므로 따로 재정의하지 않음 — 이중 카운트 방지)
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { onChunkFinished() }
                })
            }
        }
    }

    // ── 말하기 ──────────────────────────────────────────────
    // 끊김 방지 ①: 예전에는 매번 QUEUE_FLUSH라서 정기 브리핑·단계 전환 안내가 들어오면
    //              읽던 답변이 중간에 잘렸음 → 이제 기본은 앞 말이 끝난 뒤 이어서(QUEUE_ADD) 말함
    // 끊김 방지 ②: 긴 답변은 문장 단위로 나눠서 읽음 (TTS 엔진 길이 제한·중간 멈춤 방지)
    private val pendingChunks = AtomicInteger(0)
    private var utteranceSeq = 0

    private fun onChunkFinished() {
        if (pendingChunks.decrementAndGet() <= 0) {
            pendingChunks.set(0)
            audioManager.abandonAudioFocusRequest(focusRequest)
        }
    }

    /** 지금 말하고 있거나 읽을 문장이 남아 있으면 true */
    fun isSpeaking(): Boolean = pendingChunks.get() > 0 || tts?.isSpeaking == true

    /**
     * @param interrupt true면 읽던 말을 끊고 바로 말함 ("네! 후니훈." 같은 호출 응답)
     *                  false(기본)면 앞의 말이 끝난 뒤 이어서 말함
     */
    fun speak(text: String, interrupt: Boolean = false) {
        val engine = tts ?: return
        val chunks = splitForSpeech(text)
        if (chunks.isEmpty()) return
        unmuteBeepNow() // 혹시 효과음 숨김 중이면 즉시 해제 (말소리가 묻히지 않게)
        if (interrupt) {
            try { engine.stop() } catch (_: Exception) {}
            pendingChunks.set(0)
        }
        audioManager.requestAudioFocus(focusRequest)
        chunks.forEachIndexed { i, chunk ->
            pendingChunks.incrementAndGet()
            val mode = if (interrupt && i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = engine.speak(chunk, mode, null, "kkulvis_${utteranceSeq++}")
            if (result != TextToSpeech.SUCCESS) onChunkFinished()
        }
    }

    /** 말하던 것을 즉시 멈춤 (즉시무전 버튼을 눌렀을 때 등) */
    fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) {}
        pendingChunks.set(0)
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    // 문장 끝(. ! ? …)에서 나누고, 180자가 넘는 덩어리는 한 번 더 자름. 마크다운 기호는 읽지 않음
    private fun splitForSpeech(text: String): List<String> {
        val clean = stripEmoji(text)
            .replace(Regex("[*#`_>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()
        val sentences = clean.split(Regex("(?<=[.!?。…])\\s+")).filter { it.isNotBlank() }
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        for (s in sentences) {
            if (buf.isNotEmpty() && buf.length + s.length + 1 > 180) {
                out.add(buf.toString().trim())
                buf.clear()
            }
            if (s.length > 180) {
                s.chunked(180).forEach { out.add(it.trim()) }
            } else {
                buf.append(s).append(' ')
            }
        }
        if (buf.isNotBlank()) out.add(buf.toString().trim())
        return out
    }

    // ── '따릉' 효과음 끄기 ────────────────────────────────────
    // 음성 인식기가 켜지고 꺼질 때 내는 효과음은 앱에서 직접 끌 수 없어서,
    // 그 순간(시작/종료 직후 0.5초 정도)만 소리를 잠깐 음소거해서 숨김.
    // 계속 음소거하면 음악·내비 소리까지 막히므로 짧게만 막음.
    var muteRecognizerBeep = true
    private val beepStreams = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_SYSTEM,
        AudioManager.STREAM_NOTIFICATION
    )
    private var beepMuted = false
    private val unmuteRunnable = Runnable { unmuteBeepNow() }

    private fun muteBeep() {
        if (!muteRecognizerBeep || isSpeaking()) return
        mainHandler.removeCallbacks(unmuteRunnable)
        if (beepMuted) return
        beepStreams.forEach {
            try { audioManager.adjustStreamVolume(it, AudioManager.ADJUST_MUTE, 0) } catch (_: Exception) {}
        }
        beepMuted = true
    }

    private fun unmuteBeepLater(delayMs: Long) {
        mainHandler.removeCallbacks(unmuteRunnable)
        mainHandler.postDelayed(unmuteRunnable, delayMs)
    }

    private fun unmuteBeepNow() {
        mainHandler.removeCallbacks(unmuteRunnable)
        if (!beepMuted) return
        beepStreams.forEach {
            try { audioManager.adjustStreamVolume(it, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        }
        beepMuted = false
    }

    // ── 블루투스 이어폰 마이크 ──────────────────────────────────
    private fun enableBluetoothMicIfAvailable() {
        try {
            val hasBtMic = audioManager.availableCommunicationDevices.any {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (!hasBtMic && !audioManager.isBluetoothScoAvailableOffCall) return

            previousAudioMode = audioManager.mode
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (!audioManager.isBluetoothScoOn) {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                scoStartedByUs = true
            }
        } catch (_: Exception) {
        }
    }

    private fun restoreAudioRouting() {
        try {
            if (scoStartedByUs) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
                scoStartedByUs = false
            }
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {
        }
    }

    // ── 듣기 ───────────────────────────────────────────────
    fun startListening(emitOnWake: Boolean = true, onResult: (String) -> Unit) {
        muteBeep()                 // 시작 '따릉' 숨김
        stopListening()
        enableBluetoothMicIfAvailable()

        var delivered = false
        val usingOnDevice = preferOnDevice && android.os.Build.VERSION.SDK_INT >= 31
        fun emitOnce(text: String) {
            if (delivered) return
            delivered = true
            muteBeep()             // 종료 '따릉' 숨김
            unmuteBeepLater(600)
            restoreAudioRouting()
            onResult(text)
        }

        speechRecognizer = createRecognizer().apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    lastErrorCode = 0
                    emitOnce(text)
                }
                override fun onReadyForSpeech(params: Bundle?) { unmuteBeepLater(450) }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { muteBeep() }
                override fun onError(error: Int) {
                    lastErrorCode = error
                    // 온디바이스 인식기에서 언어 미지원/서버·클라이언트 오류가 나면 다음부터 일반 인식기로 전환
                    // 12 = LANGUAGE_NOT_SUPPORTED, 13 = LANGUAGE_UNAVAILABLE, 5 = CLIENT, 11 = SERVER_DISCONNECTED
                    if (usingOnDevice && error in listOf(5, 11, 12, 13)) preferOnDevice = false
                    // 에러 발생 시에도 빈 문자열을 반환해 호출부 루프가 멈추지 않도록 함
                    emitOnce("")
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isBlank()) return
                    // 호출어 대기 중일 때만: 호출어(또는 비슷한 발음)가 부분 인식에서 잡히면 즉시 콜백
                    // 질문을 듣는 중(emitOnWake=false)에는 문장이 끝날 때까지 기다림
                    if (emitOnWake && WakeWordMatcher.find(partial, wakeWords) != null) {
                        emitOnce(partial)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 음성 인식 전용 AGC/노이즈 억제 힌트 + 무음 판정 여유 시간(숨 고르기/선풍기 환경 대응)
            putExtra("android.speech.extra.AUDIO_SOURCE", android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            if (usingOnDevice) preferOnDevice = false
            lastErrorCode = -1
            emitOnce("")
        }
    }

    fun stopListening() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
            restoreAudioRouting()
        }
    }

    fun release() {
        stopListening()
        unmuteBeepNow()
        stopSpeaking()
        tts?.shutdown()
    }
}
