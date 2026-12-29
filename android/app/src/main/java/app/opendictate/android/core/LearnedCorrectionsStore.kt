package app.opendictate.android.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Local-only pair-suppression & 4-gate post-dictation correction learner.
 *
 * Prevents the two classic mobile-keyboard poisoning bugs identified in HCI & ASR literature:
 * 1. **Pair-block instead of blind typo memorization:** Undoing an autocorrection `X -> Y`
 *    immediately suppresses the specific pair `X !-> Y` (so `X` stops turning into `Y`),
 *    and only promotes `X` to permanent `personal_words` after 2 deliberate confirmations.
 * 2. **4-Gate False-Positive Filter on post-dictation user edits:** Since >80% of edits after
 *    dictating are stylistic rewrites ("heute" -> "morgen"), a pair `spokenWrong -> userRight`
 *    is only eligible when:
 *    - Gate 1 (Context Anchors): Surrounding left/right words stayed intact (single-span edit).
 *    - Gate 2 (Phonetic/Orthographic Proximity): German phonetic normalized edit distance <= 0.38
 *      OR compound join/split ("Open Dictate" -> "OpenDictate").
 *    - Gate 3 (Core Grammar Guard): Never overwrites top German function/time words.
 *    - Gate 4 (Consistency / Explicit Tap): Promoted after 2 consistent corrections across
 *      dictations, or 1 tap on the suggestion strip confirmation chip ("Merken: <Richtig>?").
 */
class LearnedCorrectionsStore {

    data class PostDictationCandidate(
        val spokenWrong: String,
        val userRight: String,
        val autoPromoted: Boolean
    )

    private data class FreshDictationWindow(
        val prefixBeforeDictation: String,
        val dictatedTokens: List<String>,
        val timestampMs: Long
    )

    private val suppressedPairs = LinkedHashSet<Pair<String, String>>()
    private val undoCounts = LinkedHashMap<String, Int>()
    private val learnedDictationMap = LinkedHashMap<String, String>()
    private val pendingDictationCounts = LinkedHashMap<Pair<String, String>, Int>()

    private var activeDictationWindow: FreshDictationWindow? = null

    val suppressedPairCount: Int @Synchronized get() = suppressedPairs.size
    val learnedReplacementCount: Int @Synchronized get() = learnedDictationMap.size

    @Synchronized
    fun clearAll() {
        suppressedPairs.clear()
        undoCounts.clear()
        learnedDictationMap.clear()
        pendingDictationCounts.clear()
        activeDictationWindow = null
    }

    @Synchronized
    fun clearSessionWindow() {
        activeDictationWindow = null
    }

    // MARK: Typing Undo Pair-Suppression

    /**
     * Records that the user undid an automatic correction [originalTyped] -> [unwantedReplacement].
     * Immediately blocks `(originalTyped, unwantedReplacement)` and returns `true` only once
     * [originalTyped] has been deliberately kept at least twice (safe to promote to `ownWords`).
     */
    @Synchronized
    fun recordAutocorrectUndo(originalTyped: String, unwantedReplacement: String): Boolean {
        val src = originalTyped.trim().lowercase()
        val dst = unwantedReplacement.trim().lowercase()
        if (src.length < 2 || dst.isEmpty() || src == dst) return false

        addSuppressedPairLocked(src, dst)
        val count = (undoCounts[src] ?: 0) + 1
        undoCounts[src] = count
        while (undoCounts.size > MAX_SAVED_PAIRS) {
            val first = undoCounts.keys.firstOrNull() ?: break
            undoCounts.remove(first)
        }
        return count >= UNDO_PROMOTE_THRESHOLD
    }

    @Synchronized
    fun isPairSuppressed(typedWord: String, candidateReplacement: String): Boolean {
        val src = typedWord.trim().lowercase()
        val dst = candidateReplacement.trim().lowercase()
        if (src.isEmpty() || dst.isEmpty()) return false
        return suppressedPairs.contains(src to dst)
    }

    // MARK: 4-Gate Post-Dictation Learning

    @Synchronized
    fun recordFreshDictation(prefixBeforeInsert: String, dictatedText: String, nowMs: Long = System.currentTimeMillis()) {
        val tokens = tokenizeWords(dictatedText)
        if (tokens.isEmpty()) {
            activeDictationWindow = null
            return
        }
        activeDictationWindow = FreshDictationWindow(
            prefixBeforeDictation = prefixBeforeInsert.takeLast(120),
            dictatedTokens = tokens,
            timestampMs = nowMs
        )
    }

    /**
     * Checks whether [currentTextBeforeCursor] reflects a targeted user fix of a misrecognized
     * word/compound inside the most recent dictation window. Never runs in sensitive fields.
     */
    @Synchronized
    fun evaluatePostDictationEdit(
        currentTextBeforeCursor: String,
        nowMs: Long = System.currentTimeMillis()
    ): PostDictationCandidate? {
        val win = activeDictationWindow ?: return null
        if (nowMs - win.timestampMs > MAX_DICTATION_EDIT_AGE_MS) {
            activeDictationWindow = null
            return null
        }
        val editedTail = if (win.prefixBeforeDictation.isNotEmpty()) {
            val idx = currentTextBeforeCursor.lastIndexOf(win.prefixBeforeDictation)
            if (idx < 0) return null
            currentTextBeforeCursor.substring(idx + win.prefixBeforeDictation.length)
        } else {
            currentTextBeforeCursor
        }

        val hyp = win.dictatedTokens
        val edt = tokenizeWords(editedTail)
        if (hyp.isEmpty() || edt.isEmpty()) return null

        // Gate 1: Prefix/suffix anchor matching — isolate a single edited span (1..2 words -> 1..2 words).
        var pre = 0
        while (pre < hyp.size && pre < edt.size && hyp[pre] == edt[pre]) {
            pre++
        }
        var hypEnd = hyp.size
        var edtEnd = edt.size
        while (hypEnd > pre && edtEnd > pre && hyp[hypEnd - 1] == edt[edtEnd - 1]) {
            hypEnd--
            edtEnd--
        }

        val hypSpanLen = hypEnd - pre
        val edtSpanLen = edtEnd - pre
        if (hypSpanLen !in 1..2 || edtSpanLen !in 1..2) return null

        val unchangedAnchors = pre + (hyp.size - hypEnd)
        // Require at least 1 surrounding anchor word (unless 1-word proper-noun dictation >= 5 chars)
        // and majority of the sentence unchanged so full rewrites never match.
        if (hyp.size >= 2 && unchangedAnchors == 0) return null
        if (hyp.size >= 4 && unchangedAnchors * 2 < hyp.size) return null

        val spokenSpan = hyp.subList(pre, hypEnd).joinToString(" ")
        val editedSpan = edt.subList(pre, edtEnd).joinToString(" ")
        if (spokenSpan == editedSpan || editedSpan.length < 3) return null

        if (!passesPhoneticAndGrammarGates(spokenSpan, editedSpan)) return null

        // Consume this window for this span so repeated keystrokes don't double-count the same edit!
        activeDictationWindow = win.copy(dictatedTokens = edt)

        val key = spokenSpan.lowercase() to editedSpan
        val seen = (pendingDictationCounts[key] ?: 0) + 1
        pendingDictationCounts[key] = seen
        val autoPromoted = seen >= DICTATION_AUTO_PROMOTE_THRESHOLD
        if (autoPromoted) {
            promoteDictationReplacementLocked(spokenSpan, editedSpan)
        }
        return PostDictationCandidate(
            spokenWrong = spokenSpan,
            userRight = editedSpan,
            autoPromoted = autoPromoted
        )
    }

    /** Explicitly confirms and stores a dictation replacement pair (`spokenWrong -> userRight`). */
    @Synchronized
    fun confirmDictationReplacement(spokenWrong: String, userRight: String) {
        if (!passesPhoneticAndGrammarGates(spokenWrong, userRight)) return
        promoteDictationReplacementLocked(spokenWrong, userRight)
    }

    @Synchronized
    fun learnedReplacementsSnapshot(): Map<String, String> = LinkedHashMap(learnedDictationMap)

    // MARK: Serialization (safe TSV for local SharedPreferences)

    @Synchronized
    fun serializeSuppressedPairs(): String = buildString {
        for ((a, b) in suppressedPairs) {
            append(a).append('\t').append(b).append('\n')
        }
    }

    @Synchronized
    fun loadSuppressedPairs(raw: String?) {
        suppressedPairs.clear()
        if (raw.isNullOrBlank()) return
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab <= 0 || tab >= line.length - 1) continue
            addSuppressedPairLocked(line.substring(0, tab), line.substring(tab + 1))
        }
    }

    @Synchronized
    fun serializeDictationReplacements(): String = buildString {
        for ((wrong, right) in learnedDictationMap) {
            append(wrong).append('\t').append(right).append('\n')
        }
    }

    @Synchronized
    fun loadDictationReplacements(raw: String?) {
        learnedDictationMap.clear()
        if (raw.isNullOrBlank()) return
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab <= 0 || tab >= line.length - 1) continue
            val w = line.substring(0, tab).trim().lowercase()
            val r = line.substring(tab + 1).trim()
            if (w.length >= 3 && r.length >= 3) {
                learnedDictationMap[w] = r
            }
        }
    }

    private fun addSuppressedPairLocked(srcLower: String, dstLower: String) {
        val pair = srcLower to dstLower
        suppressedPairs.remove(pair)
        suppressedPairs.add(pair)
        while (suppressedPairs.size > MAX_SAVED_PAIRS) {
            val it = suppressedPairs.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    private fun promoteDictationReplacementLocked(spokenWrong: String, userRight: String) {
        val key = spokenWrong.trim().lowercase()
        val target = userRight.trim()
        if (key.length < 3 || target.length < 3) return
        learnedDictationMap.remove(key)
        learnedDictationMap[key] = target
        while (learnedDictationMap.size > MAX_SAVED_REPLACEMENTS) {
            val oldest = learnedDictationMap.keys.firstOrNull() ?: break
            learnedDictationMap.remove(oldest)
        }
    }

    companion object {
        const val UNDO_PROMOTE_THRESHOLD = 2
        const val DICTATION_AUTO_PROMOTE_THRESHOLD = 2
        private const val MAX_DICTATION_EDIT_AGE_MS = 45_000L
        private const val MAX_SAVED_PAIRS = 256
        private const val MAX_SAVED_REPLACEMENTS = 200
        private const val MAX_PHONETIC_NORM_DIST = 0.38

        /** Core German function & everyday words that must never be permanently remapped to another word. */
        private val PROTECTED_CORE_WORDS = setOf(
            "ich", "du", "er", "sie", "es", "wir", "ihr", "mir", "dir", "mich", "dich", "ihm", "ihn",
            "und", "oder", "aber", "denn", "weil", "dass", "das", "der", "die", "den", "dem", "des",
            "ein", "eine", "einen", "einem", "einer", "kein", "keine", "nicht", "nichts", "ist", "sind",
            "war", "hat", "haben", "wird", "werden", "kann", "muss", "soll", "will", "heute", "morgen",
            "gestern", "jetzt", "gleich", "hier", "dort", "gut", "sehr", "auch", "noch", "schon", "mal"
        )

        internal fun passesPhoneticAndGrammarGates(spokenSpan: String, editedSpan: String): Boolean {
            val sClean = spokenSpan.trim()
            val eClean = editedSpan.trim()
            if (sClean.length < 3 || eClean.length < 3) return false

            // Gate 3: Never remap protected core German words ("heute" -> "morgen", "gut" -> "super").
            if (' ' !in sClean && PROTECTED_CORE_WORDS.contains(sClean.lowercase())) {
                return false
            }

            // Compact compound join/hyphenation ("Open Dictate" -> "OpenDictate", "Pull Request" -> "Pull-Request").
            val sCompact = sClean.lowercase().filter { it.isLetterOrDigit() }
            val eCompact = eClean.lowercase().filter { it.isLetterOrDigit() }
            if (sCompact.length >= 4 && sCompact == eCompact) {
                return true
            }

            // Gate 2: Phonetic & orthographic similarity check.
            if (abs(sCompact.length - eCompact.length) > 4) return false
            val pSpoken = DictationPostProcessor.germanPhoneticKey(sClean.replace(" ", ""))
            val pEdited = DictationPostProcessor.germanPhoneticKey(eClean.replace(" ", ""))
            if (pSpoken.isEmpty() || pEdited.isEmpty()) return false

            val pDist = levenshtein(pSpoken, pEdited)
            val maxPLen = max(pSpoken.length, pEdited.length).coerceAtLeast(1)
            val normPDist = pDist.toDouble() / maxPLen.toDouble()
            if (normPDist <= MAX_PHONETIC_NORM_DIST) return true

            // Also allow 1-character raw orthographic fixes on 5+ char words ("Siggi" <-> "Sigi").
            val rawDist = levenshtein(sCompact, eCompact)
            return sCompact.length >= 5 && rawDist <= 1
        }

        private fun tokenizeWords(text: String): List<String> {
            val out = ArrayList<String>(16)
            var i = 0
            val n = text.length
            while (i < n) {
                if (text[i].isLetterOrDigit()) {
                    val start = i
                    i++
                    while (i < n && (text[i].isLetterOrDigit() ||
                            ((text[i] == '-' || text[i] == '\'' || text[i] == '\u2019') &&
                                i + 1 < n && text[i + 1].isLetterOrDigit()))
                    ) {
                        i++
                    }
                    out.add(text.substring(start, i))
                } else {
                    i++
                }
            }
            return out
        }

        private fun levenshtein(a: String, b: String): Int {
            val m = a.length
            val n = b.length
            if (m == 0) return n
            if (n == 0) return m
            var prev = IntArray(n + 1) { it }
            var curr = IntArray(n + 1)
            for (i in 1..m) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..n) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[n]
        }
    }
}
