/*
 * Copyright 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.nlp.autocorrect

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.ui.graphics.vector.ImageVector
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Simple dictionary based autocorrect for Russian and English.
 *
 * Every language knows a large list of valid word forms and a pool of the most frequent words that are used as
 * correction candidates. A typed word that is neither known nor in the user dictionary is compared to the pool
 * using a weighted Damerau-Levenshtein distance. Typical mistakes are cheap: neighbouring keys, letters that sound
 * alike (unstressed vowels, voiced/voiceless consonants), doubled letters and the soft sign.
 */
object Autocorrect {
    private const val PREFS_NAME = "ru_autocorrect"
    private const val PREF_ENABLED = "enabled"

    private const val MAX_CANDIDATES = 6
    private const val SEARCH_TIME_BUDGET_NS = 250_000_000L
    private const val MIN_AUTO_COUNT = 50

    // A known word that is rare (below DOMINATED_MAX_COUNT) is treated as a typo, if a close word
    // is at least DOMINANCE_RATIO times more frequent. The dictionaries are built from subtitles and
    // contain a lot of typos with very low counts.
    private const val DOMINATED_MAX_COUNT = 500
    private const val DOMINANCE_RATIO = 60
    private const val MIN_DOMINANT_COUNT = 2000

    // Corrections that need more than one cheap edit are only applied to common words and only if the
    // best candidate clearly beats the runner-up.
    private const val AMBIGUITY_MARGIN = 1.0

    // How much one unit of distance weighs against the (logarithmic) word frequency.
    private const val COST_WEIGHT = 7.0

    class Correction(
        /** The word as it was typed. */
        val original: String,
        /** Ranked corrections, already cased like [original]. The first one is applied automatically. */
        val candidates: List<String>,
    )

    private class LangConfig(
        val code: String,
        val assetPath: String,
        val userFile: String,
        val keyRows: Array<String>,
        /** Matches a whole word that can be autocorrected. */
        val wordRegex: Regex,
        /** Matches if the text ends with a letter of this language. */
        val endRegex: Regex,
        /** Names, brands etc. that are not (or rarely) in the frequency dictionary. */
        val extraWords: List<String>,
        /** Typed (lowercase) -> replacement. Applied regardless of the dictionary, e.g. dont -> don't. */
        val forced: Map<String, String>,
        /** Added to the distance if a candidate of a different length starts with another letter. */
        val firstLetterPenalty: Double,
        val poolSize: Int,
        /** Largest weighted distance that is searched for candidates. */
        val searchCutoff: Double,
        /** Pairs of letters that are often confused (they sound alike) and the cost of substituting one by the other. */
        val phonetic: List<Pair<String, Double>>,
        /** Letters that are cheap to insert or delete (e.g. the Russian soft sign). */
        val softLetters: String,
        /** Highest distance for automatic correction of words with 4 letters. */
        val autoCostShort: Double,
        /** Highest distance for automatic correction of words with 5-6 letters. */
        val autoCostMedium: Double,
        /** Highest distance for automatic correction of words with 7+ letters. */
        val autoCostLong: Double,
        /** First letter of the alphabet, used for the letter bit masks. */
        val maskBase: Char,
    )

    /**
     * Russian words that are written with a hyphen, typed without it: что-то, кто-нибудь, кое-как, по-русски,
     * во-первых. The keys are the words without the hyphen (lowercase, ё replaced by е).
     */
    private fun ruHyphenForced(): Map<String, String> {
        val result = HashMap<String, String>()
        fun add(plain: String, hyphenated: String) {
            result[plain.replace('ё', 'е')] = hyphenated
        }

        val questionWords = listOf(
            "кто", "что", "где", "куда", "откуда", "когда", "как", "какой", "какая", "какое", "какие", "какого",
            "какому", "каким", "каком", "какую", "каких", "какими", "чей", "чья", "чьё", "чьи", "чьего", "чьему",
            "чьим", "зачем", "почему", "сколько", "который", "которая", "которое", "которые", "кого", "чего",
            "кому", "чему", "кем", "чем", "ком", "чём", "отчего", "насколько",
        )
        for (w in questionWords) {
            for (suffix in listOf("то", "либо", "нибудь")) {
                add(w + suffix, "$w-$suffix")
            }
        }

        val koeWords = listOf(
            "кто", "что", "где", "куда", "откуда", "когда", "как", "какой", "какая", "какое", "какие", "кого",
            "чего", "кому", "чему", "кем", "чем", "ком", "чём",
        )
        for (w in koeWords) add("кое$w", "кое-$w")

        val poLanguages = listOf(
            "русски", "английски", "китайски", "немецки", "французски", "испански", "итальянски", "японски",
            "корейски", "арабски", "украински", "польски", "фински", "шведски", "турецки", "грузински", "армянски",
            "еврейски", "татарски", "белорусски", "казахски", "человечески", "дружески", "братски", "детски",
            "хозяйски", "свойски", "женски", "мужски", "отечески", "матерински",
        )
        for (a in poLanguages) add("по$a", "по-$a")

        val poForms = listOf(
            "моему", "твоему", "своему", "нашему", "вашему", "ихнему", "другому", "разному", "новому", "старому",
            "прежнему", "видимому", "настоящему", "быстрому", "тихому", "честному", "хорошему", "плохому",
            "доброму", "любому", "всякому", "иному", "взрослому",
        )
        for (f in poForms) add("по$f", "по-$f")

        add("вопервых", "во-первых")
        add("вовторых", "во-вторых")
        add("втретьих", "в-третьих")
        add("вчетвертых", "в-четвёртых")
        add("впятых", "в-пятых")
        add("вшестых", "в-шестых")
        add("вседьмых", "в-седьмых")
        add("ввосьмых", "в-восьмых")
        add("вдевятых", "в-девятых")
        add("вдесятых", "в-десятых")
        add("попрежнему", "по-прежнему")
        add("седня", "сегодня")
        return result
    }

    private val configs: Map<String, LangConfig> = linkedMapOf(
        "ru" to LangConfig(
            code = "ru",
            assetPath = "ru_autocorrect/ru_words.txt",
            userFile = "ru_user_words.txt",
            keyRows = arrayOf("йцукенгшщзхъ", "фывапролджэ", "ячсмитьбю"),
            wordRegex = Regex("[А-Яа-яЁё]+"),
            endRegex = Regex("[А-Яа-яЁё]$"),
            extraWords = listOf(
                "телеграм", "телеграма", "ватсап", "вотсап", "вайбер", "инстаграм", "ютуб", "гугл", "яндекс",
                "вконтакте", "тикток", "сбербанк", "сбер", "озон", "авито", "алиса", "вайлдберриз", "андроид",
                "айфон", "вайфай", "ковдор", "ковдора", "ковдору", "ковдором", "ковдоре", "ковдорский",
                "ковдорская", "ковдорского", "ковдорском", "мурманск", "мурманска", "мурманске", "мурманская",
                "мурманской", "мончегорск", "апатиты", "оленегорск", "кировск", "ловозеро", "полярные", "зори",
                "гок", "тэц", "ппр", "лот",
                "ваще", "ничо", "спс", "пжл", "збс", "лол", "кек", "мда", "кринж", "хз", "имхо", "ништяк",
                "чел", "чуваки", "жесть", "прикол", "норм", "окей", "канеш", "ладненько", "блин", "ништяк",
            ),
            forced = mapOf(
                "вобщем" to "в общем", "вообщем" to "в общем", "вобще" to "вообще", "тоесть" to "то есть",
                "незнаю" to "не знаю", "сдесь" to "здесь", "севодня" to "сегодня", "сегодя" to "сегодня",
                "сёдня" to "сегодня", "пожалуйсто" to "пожалуйста", "пожалуста" to "пожалуйста",
                "пожалста" to "пожалуйста", "пожайлуста" to "пожалуйста", "спосибо" to "спасибо",
                "спасиба" to "спасибо", "здраствуйте" to "здравствуйте", "здраствуй" to "здравствуй",
                "канешно" to "конечно", "конешно" to "конечно", "карочи" to "короче", "корочи" to "короче",
                "чтоли" to "что ли", "потомучто" to "потому что", "чтото" to "что-то", "чтонибудь" to "что-нибудь",
                "когдато" to "когда-то", "кудато" to "куда-то", "гдето" to "где-то", "почемуто" to "почему-то",
                "ктото" to "кто-то", "какойто" to "какой-то", "ктонибудь" to "кто-нибудь",
                "гденибудь" to "где-нибудь", "вродебы" to "вроде бы", "изза" to "из-за", "изпод" to "из-под",
                "всетаки" to "всё-таки", "всеравно" to "всё равно", "извените" to "извините",
                "извеняюсь" to "извиняюсь", "нормално" to "нормально", "щяс" to "щас",
                "вобчем" to "в общем", "учавствовать" to "участвовать", "учавствую" to "участвую",
                "учавствуем" to "участвуем", "ихний" to "их", "еёный" to "её",
            ) + ruHyphenForced(),
            firstLetterPenalty = 0.0,
            poolSize = 200_000,
            searchCutoff = 2.6,
            phonetic = listOf(
                "ао" to 0.35, "еи" to 0.35, "ея" to 0.5, "иы" to 0.5, "эе" to 0.4, "юу" to 0.6, "яа" to 0.5,
                "бп" to 0.45, "вф" to 0.45, "гк" to 0.45, "дт" to 0.45, "жш" to 0.45, "зс" to 0.45,
                "чщ" to 0.5, "шщ" to 0.5, "цс" to 0.6, "чш" to 0.6, "тц" to 0.6, "ьъ" to 0.3,
            ),
            softLetters = "ьъ",
            autoCostShort = 1.2,
            autoCostMedium = 1.8,
            autoCostLong = 2.6,
            maskBase = 'а',
        ),
        "en" to LangConfig(
            code = "en",
            assetPath = "en_autocorrect/en_words.txt",
            userFile = "en_user_words.txt",
            keyRows = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm"),
            wordRegex = Regex("[A-Za-z][A-Za-z']*"),
            endRegex = Regex("[A-Za-z]$"),
            extraWords = listOf(
                "whatsapp", "telegram", "youtube", "iphone", "ipad", "android", "google", "facebook", "instagram",
                "tiktok", "twitter", "netflix", "amazon", "spotify", "discord", "snapchat", "linkedin", "wifi",
                "bluetooth", "email", "emails", "online", "app", "apps", "ok", "okay", "chatgpt", "gmail", "paypal",
                "bitcoin", "usb", "pdf", "sms", "gps", "btw", "thx", "thnx", "pls", "plz", "lol", "omg",
                "idk", "imo", "imho", "fyi", "asap", "tbh", "brb", "np", "ty", "ttyl", "rofl", "lmao",
                "wtf", "afaik", "diy", "eta", "faq", "dm", "pm",
            ),
            forced = mapOf(
                "i" to "I", "i'm" to "I'm", "i'll" to "I'll", "i've" to "I've", "i'd" to "I'd",
                "im" to "I'm", "ive" to "I've",
                "dont" to "don't", "cant" to "can't", "wont" to "won't", "doesnt" to "doesn't",
                "didnt" to "didn't", "isnt" to "isn't", "arent" to "aren't", "wasnt" to "wasn't",
                "werent" to "weren't", "hasnt" to "hasn't", "havent" to "haven't", "hadnt" to "hadn't",
                "couldnt" to "couldn't", "wouldnt" to "wouldn't", "shouldnt" to "shouldn't",
                "youre" to "you're", "theyre" to "they're", "thats" to "that's", "whats" to "what's",
                "hes" to "he's", "shes" to "she's", "weve" to "we've", "theyve" to "they've",
                "youve" to "you've", "youll" to "you'll", "theyll" to "they'll", "theres" to "there's",
                "heres" to "here's", "whos" to "who's",
                // very common misspellings the distance search can not resolve reliably
                "wich" to "which", "whcih" to "which", "tommorow" to "tomorrow", "tomorow" to "tomorrow",
                "tommorrow" to "tomorrow", "definatly" to "definitely", "definately" to "definitely",
                "definitly" to "definitely", "occured" to "occurred", "occurence" to "occurrence",
                "restraunt" to "restaurant", "ocassion" to "occasion", "unforgetable" to "unforgettable",
                "alot" to "a lot", "wierd" to "weird", "recieve" to "receive", "adress" to "address",
                "seperate" to "separate", "untill" to "until", "thier" to "their", "becuase" to "because",
                "beleive" to "believe", "freind" to "friend", "calender" to "calendar", "truely" to "truly",
                "teh" to "the", "taht" to "that", "adn" to "and", "jsut" to "just",
            ),
            firstLetterPenalty = 0.4,
            poolSize = 100_000,
            searchCutoff = 2.0,
            phonetic = emptyList(),
            softLetters = "",
            autoCostShort = 1.0,
            autoCostMedium = 1.0,
            autoCostLong = 1.0,
            maskBase = 'a',
        ),
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var enabled = true
        private set

    private val correctors = ConcurrentHashMap<String, Corrector>()

    fun supports(lang: String): Boolean = configs.containsKey(lang)

    fun wordRegex(lang: String): Regex? = configs[lang]?.wordRegex

    fun endRegex(lang: String): Regex? = configs[lang]?.endRegex

    fun isReady(lang: String): Boolean = enabled && correctors[lang]?.ready == true

    /**
     * Starts loading the dictionaries on a background thread. Safe to call multiple times.
     */
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext ?: context
        appContext = ctx
        try {
            enabled = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, true)
        } catch (_: Exception) {
        }
        Thread({
            for (cfg in configs.values) {
                val corrector = Corrector(cfg)
                correctors[cfg.code] = corrector
                corrector.load(ctx)
            }
        }, "autocorrect-load").apply {
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    fun toggle() {
        enabled = !enabled
        val ctx = appContext ?: return
        try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
        showToast(if (enabled) "Автозамена включена" else "Автозамена выключена")
    }

    fun showToast(text: String) {
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Adds [word] to the user dictionary of [lang], so it is never corrected again.
     */
    fun learn(lang: String, word: String) {
        val ctx = appContext ?: return
        correctors[lang]?.learn(ctx, word)
    }

    /**
     * Returns a correction for [typed] or null, if the word is fine or no confident correction exists.
     */
    fun correct(lang: String, typed: String): Correction? {
        if (!enabled) return null
        return correctors[lang]?.correct(typed)
    }

    private class Corrector(private val cfg: LangConfig) {
        @Volatile
        var ready = false

        private var knownCounts: Map<String, Int> = emptyMap()
        private var poolWords: Array<String> = emptyArray()
        private var poolNorm: Array<String> = emptyArray()
        private var poolCounts: IntArray = IntArray(0)
        private var poolMasks: IntArray = IntArray(0)
        private val userWords: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val userWordsLock = Any()

        // Keyboard geometry used for the "neighbouring key" substitution cost.
        private val keyX = HashMap<Char, Double>()
        private val keyY = HashMap<Char, Int>()

        // Substitution costs for letters that sound alike, key = a * 65536 + b (both directions).
        private val phoneticCost = HashMap<Int, Double>()

        init {
            val offsets = doubleArrayOf(0.0, 0.25, 0.75)
            for ((y, row) in cfg.keyRows.withIndex()) {
                for ((x, c) in row.withIndex()) {
                    keyX[c] = x + offsets[y]
                    keyY[c] = y
                }
            }
            for ((pair, cost) in cfg.phonetic) {
                if (pair.length != 2) continue
                phoneticCost[pair[0].code * 65536 + pair[1].code] = cost
                phoneticCost[pair[1].code * 65536 + pair[0].code] = cost
            }
        }

        private fun norm(s: String): String {
            val lower = s.lowercase()
            return if (cfg.code == "ru") lower.replace('ё', 'е') else lower
        }

        private fun mask(s: String): Int {
            var m = 0
            for (ch in s) {
                val k = ch - cfg.maskBase
                if (k in 0..31) m = m or (1 shl k)
            }
            return m
        }

        fun load(ctx: Context) {
            try {
                val knownMap = HashMap<String, Int>(300_000)
                val words = ArrayList<String>(cfg.poolSize)
                val counts = ArrayList<Int>(cfg.poolSize)
                val keys = ArrayList<String>(cfg.poolSize)
                ctx.assets.open(cfg.assetPath).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val sep = line.lastIndexOf(' ')
                        if (sep <= 0) continue
                        val word = line.substring(0, sep)
                        val count = line.substring(sep + 1).toIntOrNull() ?: continue
                        val nk = norm(word)
                        val prevCount = knownMap[nk]
                        if (prevCount == null || count > prevCount) knownMap[nk] = count
                        if (words.size < cfg.poolSize && !cfg.forced.containsKey(nk)) {
                            words.add(word)
                            counts.add(count)
                            keys.add(nk)
                        }
                    }
                }
                // The tables of typical misspellings and hyphenated words take part in the fuzzy search as well,
                // so that e.g. "чкото" finds "что-то".
                for ((typo, fixed) in cfg.forced) {
                    if (typo.length < 5 || !typo.all { it.isLetter() }) continue
                    words.add(fixed)
                    counts.add(300_000)
                    keys.add(norm(typo))
                }
                for (extra in cfg.extraWords) knownMap[norm(extra)] = 5000
                for (replacement in cfg.forced.values) knownMap[norm(replacement)] = 1_000_000
                try {
                    val file = File(ctx.filesDir, cfg.userFile)
                    if (file.exists()) {
                        file.forEachLine { line ->
                            val w = line.trim()
                            if (w.isNotEmpty()) userWords.add(norm(w))
                        }
                    }
                } catch (_: Exception) {
                }
                knownCounts = knownMap
                poolWords = words.toTypedArray()
                poolNorm = keys.toTypedArray()
                poolCounts = counts.toIntArray()
                poolMasks = IntArray(words.size) { mask(poolNorm[it]) }
                ready = true
            } catch (_: Throwable) {
                ready = false
            }
        }

        fun learn(ctx: Context, word: String) {
            val key = norm(word)
            if (key.isEmpty() || !userWords.add(key)) return
            Thread {
                try {
                    synchronized(userWordsLock) {
                        File(ctx.filesDir, cfg.userFile).appendText(key + "\n", Charsets.UTF_8)
                    }
                } catch (_: Exception) {
                }
            }.start()
        }

        fun correct(typed: String): Correction? {
            if (!ready) return null
            if (typed.isEmpty() || typed.length > 24) return null
            if (typed.length >= 2 && typed.all { it.isUpperCase() }) return null
            val target = norm(typed)
            if (userWords.contains(target)) return null

            val forcedWord = cfg.forced[target]
            if (forcedWord != null) {
                val out = if (typed.first().isUpperCase()) {
                    forcedWord.replaceFirstChar { it.uppercaseChar() }
                } else {
                    forcedWord
                }
                return if (out == typed) null else Correction(typed, listOf(out))
            }

            if (typed.length < 3) return null
            if (typed.contains('\'')) return null

            val ownCount: Int? = knownCounts[target]
            // Frequent known words are always fine.
            if (ownCount != null && ownCount >= DOMINATED_MAX_COUNT) return null

            val len = target.length
            val tMask = mask(target)
            val cutoff = cfg.searchCutoff
            val maxBits = when {
                len >= 8 -> 8
                len >= 6 -> 6
                else -> 4
            }
            val gapsA = DoubleArray(len) { gapIn(target, it) }
            val hits = ArrayList<Hit>()
            val bufSize = len + 4
            val rowA = DoubleArray(bufSize)
            val rowB = DoubleArray(bufSize)
            val rowC = DoubleArray(bufSize)
            val words = poolWords
            val norms = poolNorm
            val counts = poolCounts
            val masks = poolMasks
            // The pool is sorted by frequency, so stopping early still keeps the most likely candidates.
            val deadline = System.nanoTime() + SEARCH_TIME_BUDGET_NS
            for (i in norms.indices) {
                if ((i and 1023) == 0 && System.nanoTime() > deadline) break
                val cand = norms[i]
                val dl = cand.length - len
                if (dl < -2 || dl > 2) continue
                if (Integer.bitCount(masks[i] xor tMask) > maxBits) continue
                var d = distance(target, cand, gapsA, cutoff, rowA, rowB, rowC)
                if (d <= 0.0 || d > cutoff) continue
                if (cfg.firstLetterPenalty > 0.0 && cand.length != len && cand[0] != target[0]) {
                    d += cfg.firstLetterPenalty
                    if (d > cutoff) continue
                }
                hits.add(Hit(words[i], cand, d, counts[i], ln(counts[i].toDouble() + 1.0) - COST_WEIGHT * d))
            }
            if (hits.isEmpty()) return null
            hits.sortByDescending { it.score }

            val auto: Hit
            if (ownCount == null) {
                val allowed = when {
                    len <= 3 -> 1.0
                    len <= 4 -> cfg.autoCostShort
                    len <= 6 -> cfg.autoCostMedium
                    else -> cfg.autoCostLong
                }
                // A candidate is a real word, if it is frequent enough or at least not a typo of a much more
                // frequent word (the dictionaries contain many typos with low counts).
                var typoChecks = 0
                fun isRealWord(h: Hit): Boolean {
                    if (h.count >= DOMINATED_MAX_COUNT) return true
                    if (h.count < MIN_AUTO_COUNT || typoChecks >= 8) return false
                    typoChecks++
                    return !isTypoVariant(h.norm, h.count)
                }
                val eligible = ArrayList<Hit>()
                for (h in hits) {
                    if (eligible.size >= 8) break
                    if (len <= 3 && h.count < 3000) continue
                    if (h.cost > 1.0 && (h.cost > allowed || looksLikeOtherForm(target, h.norm))) continue
                    // Rare target words are only accepted if they are very close to what was typed.
                    if (h.cost > 0.9 && h.count < MIN_DOMINANT_COUNT) continue
                    if (!isRealWord(h)) continue
                    eligible.add(h)
                }
                if (eligible.isEmpty()) return null
                val single = eligible.firstOrNull { it.cost <= 1.0 }
                if (single != null) {
                    auto = single
                } else {
                    // Only multi-edit candidates: take the closest ones (by distance), then the most frequent.
                    val minCost = eligible.minOf { it.cost }
                    val tier = eligible.filter { it.cost <= minCost + 0.3 }
                    auto = tier.first()
                    // Several about equally good candidates: do not guess.
                    val second = tier.getOrNull(1)
                    // (For longer words a wrong guess is cheap: the strip offers the other variants.)
                    if (len <= 5 && second != null && second.score > auto.score - AMBIGUITY_MARGIN) return null
                    // A clearly closer word that is just too rare for automatic use: do not guess a worse one.
                    if (hits.take(40).any { it.cost < auto.cost - 0.3 && isRealWord(it) }) return null
                }
            } else {
                // Known but rare word: only correct it, if a very close word is much more frequent.
                auto = hits.firstOrNull {
                    it.cost <= 1.0 && it.norm[0] == target[0] && it.count >= MIN_DOMINANT_COUNT &&
                        it.count.toLong() >= DOMINANCE_RATIO.toLong() * ownCount
                } ?: return null
            }

            val ordered = ArrayList<Hit>()
            ordered.add(auto)
            for (h in hits) {
                if (ordered.size >= MAX_CANDIDATES) break
                if (h !== auto) ordered.add(h)
            }
            val capitalize = typed.first().isUpperCase()
            val candidates = ordered.map { applyCase(it.word, capitalize) }.distinct()
            return Correction(typed, candidates)
        }

        /**
         * True, if the two words differ only in the last three letters. For Russian this is usually another word
         * form of the same word (not a typo), so multi-edit corrections are not applied then.
         */
        private fun looksLikeOtherForm(a: String, b: String): Boolean {
            val limit = min(a.length, b.length)
            var common = 0
            while (common < limit && a[common] == b[common]) common++
            return common >= a.length - 3 && common >= b.length - 3
        }

        /**
         * True, if [norm] looks like a typo of another, much more frequent word: one edit away and the same first
         * letter (people rarely mistype the first letter, and words like город / огород are different words).
         */
        private fun isTypoVariant(norm: String, count: Int): Boolean {
            val len = norm.length
            val tMask = mask(norm)
            val gapsA = DoubleArray(len) { gapIn(norm, it) }
            val rowA = DoubleArray(len + 4)
            val rowB = DoubleArray(len + 4)
            val rowC = DoubleArray(len + 4)
            val minCount = maxOf(MIN_DOMINANT_COUNT.toLong(), DOMINANCE_RATIO.toLong() * count)
            val norms = poolNorm
            val counts = poolCounts
            val masks = poolMasks
            for (i in norms.indices) {
                if (counts[i].toLong() < minCount) continue
                val cand = norms[i]
                if (abs(cand.length - len) > 1) continue
                if (cand[0] != norm[0]) continue
                if (Integer.bitCount(masks[i] xor tMask) > 2) continue
                val d = distance(norm, cand, gapsA, 1.0, rowA, rowB, rowC)
                if (d > 0.0 && d <= 1.0) return true
            }
            return false
        }

        private fun applyCase(word: String, capitalize: Boolean): String {
            return if (capitalize) word.replaceFirstChar { it.uppercaseChar() } else word
        }

        private class Hit(val word: String, val norm: String, val cost: Double, val count: Int, val score: Double)

        private fun substitutionCost(a: Char, b: Char): Double {
            if (a == b) return 0.0
            var best = 1.0
            val ax = keyX[a]
            val bx = keyX[b]
            val ay = keyY[a]
            val by = keyY[b]
            if (ax != null && bx != null && ay != null && by != null) {
                if (abs(ay - by) <= 1 && abs(ax - bx) <= 1.0) best = 0.6
            }
            val ph = phoneticCost[a.code * 65536 + b.code]
            if (ph != null && ph < best) best = ph
            return best
        }

        /**
         * Cost of inserting or deleting the letter at [idx] of [s]: apostrophes, soft letters and doubled letters
         * are cheap, because these are the letters people most often forget or add.
         */
        private fun gapIn(s: String, idx: Int): Double {
            val c = s[idx]
            if (c == '\'') return 0.5
            if (cfg.softLetters.indexOf(c) >= 0) return 0.7
            if ((idx > 0 && s[idx - 1] == c) || (idx + 1 < s.length && s[idx + 1] == c)) return 0.5
            return 1.0
        }

        /**
         * Weighted optimal string alignment distance. Returns a value greater than [cutoff] as soon as it is clear
         * that the distance exceeds it.
         */
        private fun distance(
            a: String,
            b: String,
            gapsA: DoubleArray,
            cutoff: Double,
            buf0: DoubleArray,
            buf1: DoubleArray,
            buf2: DoubleArray,
        ): Double {
            val n = a.length
            val m = b.length
            if (abs(n - m) > cutoff) return cutoff + 1.0
            var p2 = buf0
            var p1 = buf1
            var c = buf2
            val gapsB = DoubleArray(m) { gapIn(b, it) }
            p1[0] = 0.0
            for (j in 1..m) p1[j] = p1[j - 1] + gapsB[j - 1]
            var col0 = 0.0
            for (i in 1..n) {
                val ca = a[i - 1]
                col0 += gapsA[i - 1]
                c[0] = col0
                var rowMin = c[0]
                for (j in 1..m) {
                    val cb = b[j - 1]
                    var v = p1[j - 1] + substitutionCost(ca, cb)
                    val del = p1[j] + gapsA[i - 1]
                    if (del < v) v = del
                    val ins = c[j - 1] + gapsB[j - 1]
                    if (ins < v) v = ins
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        val tr = p2[j - 2] + 0.9
                        if (tr < v) v = tr
                    }
                    c[j] = v
                    if (v < rowMin) rowMin = v
                }
                if (rowMin > cutoff) return cutoff + 1.0
                val tmp = p2
                p2 = p1
                p1 = c
                c = tmp
            }
            return p1[m]
        }
    }
}

/**
 * One of (up to) three words shown in the suggestion strip after an autocorrection:
 * slot 0 = the typed word, slot 1 = the applied correction, slot 2 = an alternative correction.
 */
data class CorrectionCandidate(
    val slot: Int,
    override val text: CharSequence,
    val selected: Boolean,
) : SuggestionCandidate {
    override val secondaryText: CharSequence? = if (selected) "●" else null
    override val confidence: Double = 1.0
    override val isEligibleForAutoCommit: Boolean = false
    override val isEligibleForUserRemoval: Boolean = false
    override val icon: ImageVector? = null
    override val sourceProvider: SuggestionProvider? = null
}
