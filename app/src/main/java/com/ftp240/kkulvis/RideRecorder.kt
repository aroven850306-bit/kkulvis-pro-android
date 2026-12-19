package com.ftp240.kkulvis

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 라이딩 실시간 기록기
 *
 * 1초마다 파워·심박·케이던스·좌우밸런스·워크아웃 구간을 저장하고,
 * 코칭용으로 아래 분석을 즉시 계산합니다.
 *  - NP / IF / TSS / 일량(kJ)
 *  - 파워존·심박존 누적 시간
 *  - 구간(스텝)별 수행: 목표 대비 평균 파워 %, 목표 범위 유지율, 케이던스, 심박 변화
 *  - 최근 N분 1분 단위 흐름
 *  - 유산소 분리도(전반 vs 후반 Pw:HR)
 *  - 라이딩 중 나눈 모든 대화
 */
class RideRecorder(private val ftp: Double = 197.0) {

    data class Sample(
        val sec: Int, val power: Int, val hr: Int, val cad: Int,
        val balL: Double, val stepIdx: Int, val pedaling: Boolean
    )

    class StepStat(val idx: Int, val name: String, val targetW: Int, val targetCad: Int, val plannedSec: Int) {
        var sec = 0
        var pSum = 0L; var pCnt = 0
        var hSum = 0L; var hCnt = 0
        var cSum = 0L; var cCnt = 0
        var inTarget = 0
        var hrFirst = 0; var hrLast = 0
        var maxP = 0
        val avgP get() = if (pCnt > 0) (pSum / pCnt).toInt() else 0
        val avgH get() = if (hCnt > 0) (hSum / hCnt).toInt() else 0
        val avgC get() = if (cCnt > 0) (cSum / cCnt).toInt() else 0
        val pctOfTarget get() = if (targetW > 0 && avgP > 0) (avgP * 100.0 / targetW).roundToInt() else 0
        val inTargetPct get() = if (pCnt > 0) inTarget * 100 / pCnt else 0
    }

    data class DialogueEntry(val minute: Int, val role: String, val text: String)

    // 파워 7존 @FTP 197W 상한
    private val powerZoneUpper = intArrayOf(109, 148, 177, 207, 236, 295, Int.MAX_VALUE)
    // 심박 5존 @LTHR 147 상한
    private val hrZoneUpper = intArrayOf(118, 131, 137, 146, Int.MAX_VALUE)

    val samples = ArrayList<Sample>(4 * 3600)
    val stepStats = LinkedHashMap<Int, StepStat>()
    val dialogue = mutableListOf<DialogueEntry>()
    var workoutName = "자유 주행"
        private set
    var plannedSteps: List<WorkoutStep> = emptyList()
        private set
    var startedAtMs = 0L
        private set

    private val powerZoneSec = IntArray(7)
    private val hrZoneSec = IntArray(5)
    private val roll30 = ArrayDeque<Int>()
    private var roll30Sum = 0L
    private var np4Sum = 0.0
    private var np4Cnt = 0
    private var workJ = 0L
    private var movingSec = 0

    fun reset(name: String, steps: List<WorkoutStep>) {
        samples.clear(); stepStats.clear(); dialogue.clear()
        powerZoneSec.fill(0); hrZoneSec.fill(0)
        roll30.clear(); roll30Sum = 0; np4Sum = 0.0; np4Cnt = 0; workJ = 0; movingSec = 0
        workoutName = name
        plannedSteps = steps
        startedAtMs = System.currentTimeMillis()
    }

    /** 라이딩 도중 워크아웃을 바꾼 경우 이름/구간 정보만 교체 (이미 기록된 데이터는 유지) */
    fun updateWorkout(name: String, steps: List<WorkoutStep>) {
        if (name != workoutName) stepStats.clear() // 다른 워크아웃의 구간 통계가 섞이지 않도록
        workoutName = name
        plannedSteps = steps
    }

    fun addSample(sec: Int, power: Int, hr: Int, cad: Int, balL: Double, stepIdx: Int, step: WorkoutStep?) {
        val pedaling = power > 0 || cad > 0
        samples.add(Sample(sec, power, hr, cad, balL, stepIdx, pedaling))
        if (pedaling) movingSec++
        workJ += power.coerceAtLeast(0)

        // NP: 30초 이동평균의 4제곱 평균의 4제곱근
        roll30.addLast(power); roll30Sum += power
        if (roll30.size > 30) roll30Sum -= roll30.removeFirst()
        if (roll30.size == 30) {
            np4Sum += (roll30Sum / 30.0).pow(4); np4Cnt++
        }

        if (power > 0) powerZoneSec[powerZoneUpper.indexOfFirst { power <= it }]++
        if (hr > 0) hrZoneSec[hrZoneUpper.indexOfFirst { hr <= it }]++

        if (step != null && stepIdx >= 0) {
            val st = stepStats.getOrPut(stepIdx) {
                StepStat(stepIdx, step.name, step.targetWatts, step.targetCadence, step.durationSec)
            }
            st.sec++
            if (power > 0) {
                st.pSum += power; st.pCnt++
                if (power > st.maxP) st.maxP = power
                val tol = maxOf(10.0, step.targetWatts * 0.07)
                if (abs(power - step.targetWatts) <= tol) st.inTarget++
            }
            if (hr > 0) {
                st.hSum += hr; st.hCnt++
                if (st.hrFirst == 0) st.hrFirst = hr
                st.hrLast = hr
            }
            if (cad > 0) { st.cSum += cad; st.cCnt++ }
        }
    }

    fun addDialogue(minute: Int, role: String, text: String) {
        val clean = text.trim()
        if (clean.isNotEmpty()) dialogue.add(DialogueEntry(minute, role, clean))
    }

    // ── 계산 ───────────────────────────────────────────────
    fun elapsedSec(): Int = samples.lastOrNull()?.sec ?: 0
    fun movingSec(): Int = movingSec
    fun avgPower(): Int = samples.filter { it.power > 0 }.map { it.power }.average().let { if (it.isNaN()) 0 else it.toInt() }
    fun avgHr(): Int = samples.filter { it.hr > 0 }.map { it.hr }.average().let { if (it.isNaN()) 0 else it.toInt() }
    fun maxPower(): Int = samples.maxOfOrNull { it.power } ?: 0
    fun maxHr(): Int = samples.maxOfOrNull { it.hr } ?: 0
    fun normalizedPower(): Int = if (np4Cnt > 0) (np4Sum / np4Cnt).pow(0.25).roundToInt() else avgPower()
    fun intensityFactor(): Double = if (ftp > 0) normalizedPower() / ftp else 0.0
    fun tss(): Double {
        val s = elapsedSec()
        val ifv = intensityFactor()
        return if (s > 0) s / 3600.0 * ifv * ifv * 100.0 else 0.0
    }
    fun kj(): Double = workJ / 1000.0

    /** 유산소 분리도: 전반부와 후반부의 파워/심박 비율 차이 (%) — 20분 이상일 때만 의미 있음 */
    fun decouplingPct(): Double? {
        val valid = samples.filter { it.power > 0 && it.hr > 0 }
        if (valid.size < 20 * 60) return null
        val half = valid.size / 2
        val first = valid.subList(0, half)
        val second = valid.subList(half, valid.size)
        val r1 = first.sumOf { it.power }.toDouble() / first.sumOf { it.hr }
        val r2 = second.sumOf { it.power }.toDouble() / second.sumOf { it.hr }
        if (r1 <= 0) return null
        return (r1 - r2) / r1 * 100.0
    }

    private fun fmt(sec: Int): String {
        val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun zonesText(): String {
        val p = powerZoneSec.toList().mapIndexedNotNull { i, s -> if (s >= 30) "Z${i + 1} ${s / 60}분" else null }
        val h = hrZoneSec.toList().mapIndexedNotNull { i, s -> if (s >= 30) "HRZ${i + 1} ${s / 60}분" else null }
        return "파워존 ${if (p.isEmpty()) "-" else p.joinToString(", ")} | 심박존 ${if (h.isEmpty()) "-" else h.joinToString(", ")}"
    }

    fun stepLine(st: StepStat): String {
        val drift = if (st.hrFirst > 0 && st.hrLast > 0) "심박 ${st.hrFirst}→${st.hrLast}" else "심박 -"
        return "${st.idx + 1}. ${st.name} ${fmt(st.sec)}/${fmt(st.plannedSec)} | 목표 ${st.targetW}W → 평균 ${st.avgP}W(${st.pctOfTarget}%), " +
            "목표범위 유지 ${st.inTargetPct}% | 케이던스 ${st.avgC}(목표 ${st.targetCad}) | $drift"
    }

    /** 최근 N분 1분 단위 흐름 */
    fun minuteLines(lastN: Int): List<String> {
        if (samples.isEmpty()) return emptyList()
        val byMin = samples.groupBy { (it.sec - 1).coerceAtLeast(0) / 60 }
        return byMin.keys.sorted().takeLast(lastN).map { m ->
            val list = byMin[m].orEmpty()
            val p = list.filter { it.power > 0 }.map { it.power }.average()
            val h = list.filter { it.hr > 0 }.map { it.hr }.average()
            val c = list.filter { it.cad > 0 }.map { it.cad }.average()
            val b = list.filter { it.power > 0 }.map { it.balL }.average()
            fun n(v: Double) = if (v.isNaN()) "-" else v.roundToInt().toString()
            val bal = if (b.isNaN()) "-" else String.format(Locale.US, "%.1f", b)
            "${m + 1}분: ${n(p)}W / ${n(h)}bpm / ${n(c)}rpm / L$bal"
        }
    }

    /** 코칭 프롬프트에 넣을 라이딩 기록 분석 블록 */
    fun buildCoachingContext(currentStepIdx: Int, stepElapsedSec: Int): String {
        if (samples.isEmpty()) return ""
        val sb = StringBuilder()
        val dec = decouplingPct()
        sb.appendLine("[라이딩 기록 분석 — 1초 단위 실시간 기록 ${samples.size}개]")
        sb.appendLine(
            "- 경과 ${fmt(elapsedSec())} (페달링 ${fmt(movingSec)}) | 평균 ${avgPower()}W · NP ${normalizedPower()}W · " +
                "IF ${String.format(Locale.US, "%.2f", intensityFactor())} · TSS ${tss().roundToInt()} · ${String.format(Locale.US, "%.0f", kj())}kJ | " +
                "평균심박 ${avgHr()} (최대 ${maxHr()})"
        )
        sb.appendLine("- ${zonesText()}")
        sb.appendLine("- 유산소 분리도(전반 대비 후반 Pw:HR): ${dec?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "20분 이상 기록 후 계산"}")

        if (plannedSteps.isNotEmpty()) {
            val idx = currentStepIdx.coerceIn(0, plannedSteps.lastIndex)
            val cur = plannedSteps[idx]
            val next = plannedSteps.getOrNull(idx + 1)
            val totalPlanned = plannedSteps.sumOf { it.durationSec }
            val doneSec = plannedSteps.take(idx).sumOf { it.durationSec } + stepElapsedSec
            sb.appendLine("[워크아웃 진행] $workoutName")
            sb.appendLine(
                "- 현재 ${idx + 1}/${plannedSteps.size}단계 '${cur.name}' 목표 ${cur.targetWatts}W/${cur.targetCadence}rpm | " +
                    "구간 ${fmt(stepElapsedSec)}/${fmt(cur.durationSec)} (남은 ${fmt((cur.durationSec - stepElapsedSec).coerceAtLeast(0))}) | " +
                    "전체 ${doneSec * 100 / totalPlanned.coerceAtLeast(1)}% 진행" +
                    (next?.let { " | 다음: ${it.name} ${it.targetWatts}W ${fmt(it.durationSec)}" } ?: " | 마지막 구간")
            )
            stepStats[idx]?.let { sb.appendLine("- 현재 구간 수행: ${stepLine(it)}") }
            val done = stepStats.values.filter { it.idx != idx }
            if (done.isNotEmpty()) {
                sb.appendLine("[지난 구간 수행]")
                done.takeLast(8).forEach { sb.appendLine("- ${stepLine(it)}") }
            }
        }

        val mins = minuteLines(10)
        if (mins.isNotEmpty()) {
            sb.appendLine("[최근 ${mins.size}분 흐름 — 1분 평균]")
            mins.forEach { sb.appendLine("- $it") }
        }

        if (dialogue.isNotEmpty()) {
            sb.appendLine("[이번 라이딩 대화 기록]")
            dialogue.takeLast(10).forEach { sb.appendLine("- ${it.minute}분 ${it.role}: ${it.text.take(160)}") }
        }
        return sb.toString().trim()
    }

    /** 저장용 JSON (개별 라이딩 파일 / 실시간 임시 저장 공용) */
    fun toJson(dateStr: String, avgBal: Double, avgTe: Double, avgPs: Double): JSONObject {
        val avgP = avgPower(); val avgH = avgHr()
        val ef = if (avgP > 0 && avgH > 0) String.format(Locale.US, "%.2f", normalizedPower().toFloat() / avgH) else "-"
        val stepsSummary = stepStats.values.joinToString("\n") { stepLine(it) }
        val userQs = dialogue.filter { it.role == "나" }.map { it.text.take(40) }
        return JSONObject().apply {
            put("date", dateStr)
            put("workout", workoutName)
            put("duration_min", elapsedSec() / 60)
            put("moving_min", movingSec / 60)
            put("avg_power", avgP)
            put("max_power", maxPower())
            put("np", normalizedPower())
            put("if", String.format(Locale.US, "%.2f", intensityFactor()).toDouble())
            put("tss", tss().roundToInt())
            put("kj", kj().roundToInt())
            put("avg_hr", avgH)
            put("max_hr", maxHr())
            put("ef", ef)
            decouplingPct()?.let { put("decoupling_pct", String.format(Locale.US, "%.1f", it).toDouble()) }
            put("balance_left", String.format(Locale.US, "%.1f", avgBal).toDouble())
            put("te_left", String.format(Locale.US, "%.1f", avgTe).toDouble())
            put("ps_left", String.format(Locale.US, "%.1f", avgPs).toDouble())
            put("zones_text", zonesText())
            put("steps_summary", stepsSummary)
            put("steps", JSONArray().apply {
                stepStats.values.forEach { st ->
                    put(JSONObject().apply {
                        put("idx", st.idx + 1); put("name", st.name)
                        put("planned_sec", st.plannedSec); put("done_sec", st.sec)
                        put("target_w", st.targetW); put("avg_w", st.avgP); put("pct_of_target", st.pctOfTarget)
                        put("in_target_pct", st.inTargetPct); put("max_w", st.maxP)
                        put("target_cad", st.targetCad); put("avg_cad", st.avgC)
                        put("avg_hr", st.avgH); put("hr_start", st.hrFirst); put("hr_end", st.hrLast)
                    })
                }
            })
            // 1분 단위 흐름 전체 (나중에 코칭·분석에 재사용)
            put("minutes", JSONArray().apply { minuteLines(Int.MAX_VALUE).forEach { put(it) } })
            // 라이딩 중 나눈 대화 전체
            put("dialogue", JSONArray().apply {
                dialogue.forEach { d ->
                    put(JSONObject().apply { put("min", d.minute); put("role", d.role); put("text", d.text) })
                }
            })
            put(
                "notes",
                if (userQs.isEmpty()) "대화 ${dialogue.size}건" else "대화 ${dialogue.size}건 · 질문: ${userQs.joinToString(" / ")}"
            )
        }
    }
}
