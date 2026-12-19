package com.ftp240.kkulvis.voice

/**
 * 호출어 유사 발음 자동 인식기
 *
 * 음성 인식기가 "꿀비스"를 "굴비스", "쿨비스", "을비스", "꿀 비스"처럼 잘못 받아 적어도
 * 한글을 자모(ㄱ,ㅜ,ㄹ...) 단위로 쪼갠 뒤 발음이 비슷한 소리(ㄱ/ㄲ/ㅋ, ㅐ/ㅔ, ㅜ/ㅡ 등)는
 * 가깝게 계산해서 "얼마나 비슷한지" 점수를 매깁니다.
 * 사용자가 비슷한 말을 일일이 등록하지 않아도 자동으로 호출에 응답합니다.
 *
 * 네트워크/AI 호출 없이 휴대폰 안에서 즉시(1ms 미만) 계산되므로
 * Gemini 할당량을 쓰지 않고, 오프라인에서도 동작합니다.
 */
object WakeWordMatcher {

    /** 매칭 결과: 들은 문장 안에서 호출어로 판단된 구간과 그 뒤의 질문 */
    data class Match(
        val wakeWord: String,      // 설정된 호출어 (예: 꿀비스)
        val heardAs: String,       // 실제로 인식된 표현 (예: 굴비스)
        val score: Double,         // 0.0 = 완전 일치, 클수록 다름
        val isExact: Boolean,
        val remainder: String      // 호출어 뒤에 붙어 말한 질문
    )

    // 이 값보다 작으면 호출어로 인정 (0.34 ≈ 7자모 중 2.4개 차이까지 허용)
    var threshold = 0.34

    private const val SIMILAR_COST = 0.4

    private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private const val JONG = "\u0000ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"

    // 음성 인식기가 자주 헷갈리는 비슷한 소리 묶음
    private val similarGroups = listOf(
        "ㄱㄲㅋ", "ㄷㄸㅌ", "ㅂㅃㅍ", "ㅅㅆ", "ㅈㅉㅊ", "ㄴㄹ",
        "ㅐㅔ", "ㅒㅖ", "ㅚㅙㅞ", "ㅜㅡ", "ㅓㅗ", "ㅕㅛ", "ㅟㅢㅣ"
    )
    private val groupOf: Map<Char, Int> = buildMap {
        similarGroups.forEachIndexed { gi, g -> g.forEach { put(it, gi) } }
    }

    /** 한 글자를 자모 리스트로 분해 (초성 ㅇ은 소리가 없으므로 생략) */
    private fun decompose(c: Char): List<Char> {
        val code = c.code - 0xAC00
        if (code < 0 || code > 11171) return listOf(c.lowercaseChar())
        val cho = CHO[code / 588]
        val jung = JUNG[(code % 588) / 28]
        val jong = JONG[code % 28]
        return buildList {
            if (cho != 'ㅇ') add(cho)
            add(jung)
            if (jong != '\u0000') add(jong)
        }
    }

    private fun jamo(s: String): List<Char> = s.flatMap { decompose(it) }

    private fun subCost(a: Char, b: Char): Double = when {
        a == b -> 0.0
        groupOf[a] != null && groupOf[a] == groupOf[b] -> SIMILAR_COST
        else -> 1.0
    }

    /** 가중치 편집 거리 (비슷한 소리끼리는 0.4점, 다른 소리는 1점) */
    private fun distance(a: List<Char>, b: List<Char>): Double {
        if (a.isEmpty()) return b.size.toDouble()
        if (b.isEmpty()) return a.size.toDouble()
        var prev = DoubleArray(b.size + 1) { it.toDouble() }
        var cur = DoubleArray(b.size + 1)
        for (i in 1..a.size) {
            cur[0] = i.toDouble()
            for (j in 1..b.size) {
                cur[j] = minOf(
                    prev[j] + 1.0,
                    cur[j - 1] + 1.0,
                    prev[j - 1] + subCost(a[i - 1], b[j - 1])
                )
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.size]
    }

    /**
     * 들은 문장(heard)에서 호출어와 가장 비슷한 구간을 찾습니다.
     * 비슷한 구간이 없으면 null.
     */
    fun find(heard: String, wakeWords: List<String>): Match? {
        if (heard.isBlank()) return null
        // 공백을 뺀 글자들과 원래 문장 속 위치를 같이 기억 (질문 부분을 정확히 잘라내기 위해)
        val idx = heard.indices.filter { !heard[it].isWhitespace() && heard[it].isLetterOrDigit() }
        if (idx.isEmpty()) return null
        val chars = idx.map { heard[it] }

        var best: Match? = null
        for (raw in wakeWords) {
            val w = raw.filter { !it.isWhitespace() }
            if (w.isEmpty()) continue
            val wj = jamo(w)
            val n = w.length
            val sizes = (maxOf(1, n - 1)..(n + 1)).filter { it <= chars.size }
            // 호출어는 보통 문장 앞쪽에 오므로 앞부분(최대 6글자 오프셋)만 검사해 오인식을 줄임
            val maxStart = minOf(chars.size - 1, 6)
            for (size in sizes) {
                for (start in 0..maxStart) {
                    val end = start + size
                    if (end > chars.size) break
                    val piece = chars.subList(start, end).joinToString("")
                    val pj = jamo(piece)
                    val score = distance(pj, wj) / wj.size.coerceAtLeast(1)
                    // 앞에 다른 말이 붙어 있을수록 약간 불리하게 (예: "서비스" 같은 일반 단어 방지)
                    val adjusted = score + start * 0.02
                    if (adjusted < threshold && (best == null || adjusted < best.score)) {
                        val endInHeard = idx[end - 1] + 1
                        best = Match(
                            wakeWord = raw.trim(),
                            heardAs = heard.substring(idx[start], endInHeard),
                            score = adjusted,
                            isExact = score == 0.0,
                            remainder = heard.substring(endInHeard)
                                .replace(Regex("""^\s*(?:(?:야|아)(?=[\s,.!?~]|$))?[\s,.!?~]*"""), "")
                                .trim()
                        )
                    }
                }
            }
        }
        return best
    }

    /** 쉼표로 구분된 설정값을 호출어 목록으로 변환 */
    fun parse(setting: String): List<String> =
        setting.split(",").map { it.trim() }.filter { it.isNotBlank() }.ifEmpty { listOf("꿀비스") }
}
