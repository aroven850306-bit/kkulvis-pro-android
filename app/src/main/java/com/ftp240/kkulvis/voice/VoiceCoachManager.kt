package com.ftp240.kkulvis.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class VoiceCoachManager(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var scoStartedByUs = false
    private var previousAudioMode = AudioManager.MODE_NORMAL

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

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .build()

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.KOREAN
                tts?.setSpeechRate(1.02f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { audioManager.abandonAudioFocusRequest(focusRequest) }
                    override fun onError(utteranceId: String?) { audioManager.abandonAudioFocusRequest(focusRequest) }
                })
            }
        }
    }

    fun speak(text: String) {
        audioManager.requestAudioFocus(focusRequest)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "kkulvis_utterance")
    }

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

    fun startListening(emitOnWake: Boolean = true, onResult: (String) -> Unit) {
        stopListening()
        enableBluetoothMicIfAvailable()

        var delivered = false
        val usingOnDevice = preferOnDevice && android.os.Build.VERSION.SDK_INT >= 31
        fun emitOnce(text: String) {
            if (delivered) return
            delivered = true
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
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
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
        tts?.shutdown()
    }
}
