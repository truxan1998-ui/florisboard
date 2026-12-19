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
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Dictionary based autocorrect for Russian and English.
 *
 * The approach follows what AOSP LatinIME / Gboard-like keyboards do: a "spatial model" (how likely is it that a
 * key was hit instead of the intended one, based on the real distance between the keys on the layout) combined with
 * a "language model" (how frequent is the word). Words are compared with a weighted Damerau-Levenshtein distance:
 * - substituting a letter by one that is close on the keyboard is cheap, the cost grows with the distance,
 * - letters that sound alike (unstressed vowels, voiced/voiceless consonants) are cheap as well,
 * - doubled letters, apostrophes and the Russian soft sign are cheap to insert or delete,
 * - swapped neighbours cost a bit less than a full edit.
 * The word list comes from the AOSP dictionaries ("verified" words) and a subtitles frequency list (slang).
 */
object Autocorrect {
    private const val PREFS_NAME = "ru_autocorrect"
    private const val PREF_ENABLED = "enabled"

    private const val MAX_CANDIDATES = 6
    private const val SEARCH_TIME_BUDGET_NS = 250_000_000L

    // An unverified word (only in the subtitles list) with a count below this is probably a typo.
    private const val SUSPECT_MAX_COUNT = 500

    // Candidates that are not verified must be at least this frequent to count as real words, and rare
    // candidates are only accepted if they are very close to what was typed.
    private const val REAL_WORD_MIN_COUNT = 2000
    private const val COMMON_WORD_COUNT = 15000
    private const val FAR_COST = 1.8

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
        /** x offsets of the key rows (in key widths) */
        val rowOffsets: DoubleArray,
        /** Matches a whole word that can be autocorrected. */
        val wordRegex: Regex,
        /** Matches if the text ends with a letter of this language. */
        val endRegex: Regex,
        /** Names, brands etc. that are not (or rarely) in the dictionaries. */
        val extraWords: List<String>,
        /** Typed (lowercase) -> replacement. Applied regardless of the dictionary, e.g. dont -> don't. */
        val forced: Map<String, String>,
        /** Added to the distance if a candidate of a different length starts with another letter. */
        val firstLetterPenalty: Double,
        val poolSize: Int,
        /** Largest weighted distance that is always searched. */
        val searchCutoff: Double,
        /** For longer words the searched distance grows by this much per letter (up to 4.2). */
        val proximityScale: Double,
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
            rowOffsets = doubleArrayOf(0.0, 0.5, 1.5),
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
                "чел", "чуваки", "жесть", "прикол", "норм", "окей", "канеш", "ладненько", "блин", "щас",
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
                "учавствуем" to "участвуем", "ихний" to "их",
            ) + ruHyphenForced(),
            firstLetterPenalty = 0.0,
            poolSize = 400_000,
            searchCutoff = 2.6,
            proximityScale = 0.62,
            phonetic = listOf(
                "ао" to 0.35, "еи" to 0.35, "ея" to 0.5, "иы" to 0.5, "эе" to 0.4, "юу" to 0.6, "яа" to 0.5,
                "бп" to 0.45, "вф" to 0.45, "гк" to 0.45, "дт" to 0.45, "жш" to 0.45, "зс" to 0.45,
                "чщ" to 0.5, "шщ" to 0.5, "цс" to 0.6, "чш" to 0.6, "тц" to 0.6, "ьъ" to 0.3,
            ),
            softLetters = "ьъ",
            autoCostShort = 1.4,
            autoCostMedium = 2.4,
            autoCostLong = 3.6,
        ),
        "en" to LangConfig(
            code = "en",
            assetPath = "en_autocorrect/en_words.txt",
            userFile = "en_user_words.txt",
            keyRows = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm"),
            rowOffsets = doubleArrayOf(0.0, 0.5, 1.5),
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
            poolSize = 300_000,
            searchCutoff = 2.0,
            proximityScale = 0.45,
            phonetic = emptyList(),
            softLetters = "",
            autoCostShort = 1.0,
            autoCostMedium = 1.6,
            autoCostLong = 2.4,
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
     *
     * [offsets] optionally holds, for every typed letter, where the key was hit (dx, dy relative to the key center,
     * in key widths / heights). This is what makes a hit at the edge of a key point to the neighbour key.
     */
    fun correct(lang: String, typed: String, offsets: FloatArray? = null): Correction? {
        if (!enabled) return null
        return correctors[lang]?.correct(typed, offsets)
    }

    private class Corrector(private val cfg: LangConfig) {
        @Volatile
        var ready = false

        // word -> count * 2 + (1 if verified)
        private var known: Map<String, Int> = emptyMap()
        private var poolWords: Array<String> = emptyArray()
        private var poolNorm: Array<String> = emptyArray()
        private var poolCounts: IntArray = IntArray(0)
        private var poolVerified: BooleanArray = BooleanArray(0)
        private val userWords: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val userWordsLock = Any()

        // Spatial model: substitution cost between two letters, indexed by the char code (letters of the layout only).
        private val letterIndex = IntArray(0x500) { -1 }
        private var subTable: Array<DoubleArray> = emptyArray()
        private var keyXs = DoubleArray(0)
        private var keyYs = DoubleArray(0)
        private var phoneticTable: Array<DoubleArray> = emptyArray()

        init {
            val chars = ArrayList<Char>()
            val xs = ArrayList<Double>()
            val ys = ArrayList<Double>()
            for ((y, row) in cfg.keyRows.withIndex()) {
                for ((x, c) in row.withIndex()) {
                    letterIndex[c.code] = chars.size
                    chars.add(c)
                    xs.add(x + cfg.rowOffsets[y])
                    ys.add(y * ROW_HEIGHT)
                }
            }
            val n = chars.size
            keyXs = DoubleArray(n) { xs[it] }
            keyYs = DoubleArray(n) { ys[it] }
            val phon = Array(n) { DoubleArray(n) { 1.0 } }
            val table = Array(n) { DoubleArray(n) }
            for (i in 0 until n) {
                for (j in 0 until n) {
                    if (i == j) continue
                    val d = hypot(xs[i] - xs[j], ys[i] - ys[j])
                    table[i][j] = min(1.0, SUB_BASE + SUB_SLOPE * d)
                }
            }
            for ((pair, cost) in cfg.phonetic) {
                if (pair.length != 2) continue
                val a = letterIndex[pair[0].code]
                val b = letterIndex[pair[1].code]
                if (a < 0 || b < 0) continue
                if (cost < phon[a][b]) {
                    phon[a][b] = cost
                    phon[b][a] = cost
                }
                if (cost < table[a][b]) {
                    table[a][b] = cost
                    table[b][a] = cost
                }
            }
            subTable = table
            phoneticTable = phon
        }

        private fun norm(s: String): String {
            val lower = s.lowercase()
            return if (cfg.code == "ru") lower.replace('ё', 'е') else lower
        }

        fun load(ctx: Context) {
            try {
                val knownMap = HashMap<String, Int>(400_000)
                val words = ArrayList<String>(cfg.poolSize)
                val counts = ArrayList<Int>(cfg.poolSize)
                val verified = ArrayList<Boolean>(cfg.poolSize)
                val keys = ArrayList<String>(cfg.poolSize)
                // The tables of typical misspellings and hyphenated words take part in the fuzzy search as well,
                // so that e.g. "чкото" finds "что-то".
                for ((typo, fixed) in cfg.forced) {
                    if (typo.length < 5 || !typo.all { it.isLetter() }) continue
                    words.add(fixed)
                    counts.add(300_000)
                    verified.add(true)
                    keys.add(norm(typo))
                }
                ctx.assets.open(cfg.assetPath).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val parts = line.split(' ')
                        if (parts.size < 2) continue
                        val word = parts[0]
                        val count = parts[1].toIntOrNull() ?: continue
                        val isVerified = parts.size > 2 && parts[2] == "v"
                        val nk = norm(word)
                        val encoded = (count shl 1) or (if (isVerified) 1 else 0)
                        val prev = knownMap[nk]
                        if (prev == null || (encoded and 1) > (prev and 1) || (encoded shr 1) > (prev shr 1)) {
                            knownMap[nk] = encoded
                        }
                        if (words.size < cfg.poolSize && !cfg.forced.containsKey(nk)) {
                            words.add(word)
                            counts.add(count)
                            verified.add(isVerified)
                            keys.add(nk)
                        }
                    }
                }
                for (extra in cfg.extraWords) knownMap[norm(extra)] = (5000 shl 1) or 1
                for (replacement in cfg.forced.values) knownMap[norm(replacement)] = (1_000_000 shl 1) or 1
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
                known = knownMap
                poolWords = words.toTypedArray()
                poolNorm = keys.toTypedArray()
                poolCounts = counts.toIntArray()
                poolVerified = verified.toBooleanArray()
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

        fun correct(typed: String, offsets: FloatArray?): Correction? {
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

            val info: Int? = known[target]
            val ownCount = if (info != null) info shr 1 else 0
            val ownVerified = info != null && (info and 1) == 1
            // Verified words and common words are always fine.
            if (info != null && (ownVerified || ownCount >= SUSPECT_MAX_COUNT)) return null
            // A known but rare, unverified word: most likely a typo that got into the subtitles list.
            val suspect = info != null

            val len = target.length
            val cutoff = max(cfg.searchCutoff, min(len * cfg.proximityScale, 4.2))
            val gapsA = DoubleArray(len) { gapIn(target, it) }
            val idxA = IntArray(len) { letterIdx(target[it]) }
            val touchRows = buildTouchRows(idxA, offsets)
            val hits = ArrayList<Hit>()
            val bufSize = len + 4
            val rowA = DoubleArray(bufSize)
            val rowB = DoubleArray(bufSize)
            val rowC = DoubleArray(bufSize)
            val words = poolWords
            val norms = poolNorm
            val counts = poolCounts
            val verifiedFlags = poolVerified
            // The pool is sorted by frequency, so stopping early still keeps the most likely candidates.
            val deadline = System.nanoTime() + SEARCH_TIME_BUDGET_NS
            for (i in norms.indices) {
                if ((i and 1023) == 0 && System.nanoTime() > deadline) break
                val cand = norms[i]
                val dl = cand.length - len
                if (dl < -2 || dl > 2) continue
                var d = distance(target, cand, idxA, touchRows, gapsA, cutoff, rowA, rowB, rowC)
                if (d <= 0.0 || d > cutoff) continue
                if (cfg.firstLetterPenalty > 0.0 && cand.length != len && cand[0] != target[0]) {
                    d += cfg.firstLetterPenalty
                    if (d > cutoff) continue
                }
                hits.add(
                    Hit(words[i], cand, d, counts[i], verifiedFlags[i], ln(counts[i].toDouble() + 1.0) - COST_WEIGHT * d)
                )
            }
            if (hits.isEmpty()) return null
            hits.sortByDescending { it.score }

            val auto: Hit
            if (suspect) {
                // Close, much more common real word with the same first letter.
                auto = hits.firstOrNull {
                    it.cost <= 1.0 && it.norm[0] == target[0] && (it.verified || it.count >= COMMON_WORD_COUNT) &&
                        it.count.toLong() >= 10L * ownCount
                } ?: return null
            } else {
                val allowed = when {
                    len <= 3 -> 1.0
                    len == 4 -> cfg.autoCostShort
                    len <= 6 -> cfg.autoCostMedium
                    else -> cfg.autoCostLong
                }
                val eligible = ArrayList<Hit>()
                for (h in hits) {
                    if (eligible.size >= 10) break
                    if (len <= 3 && h.count < 3000) continue
                    if (!(h.verified || h.count >= REAL_WORD_MIN_COUNT)) continue
                    if (h.cost > 1.0 && (h.cost > allowed || looksLikeOtherForm(target, h.norm))) continue
                    // Rare (but verified) target words are only accepted for a single edit.
                    if (h.cost > 1.0 && h.count < REAL_WORD_MIN_COUNT) continue
                    // Far-off guesses (almost every letter wrong) must at least be common words.
                    if (h.cost > FAR_COST && h.count < COMMON_WORD_COUNT) continue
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
                    // Several about equally good candidates for a short word: do not guess.
                    // (For longer words a wrong guess is cheap: the strip offers the other variants.)
                    val second = tier.getOrNull(1)
                    if (len <= 5 && second != null && second.score > auto.score - AMBIGUITY_MARGIN) return null
                    // A clearly closer real word that is just too rare for automatic use: do not guess a worse one.
                    if (hits.take(60).any {
                            it.cost < auto.cost - 0.3 && (it.verified || it.count >= REAL_WORD_MIN_COUNT)
                        }
                    ) {
                        return null
                    }
                }
            }

            val ordered = ArrayList<Hit>()
            ordered.add(auto)
            for (h in hits) {
                if (ordered.size >= MAX_CANDIDATES) break
                if (h !== auto && (h.verified || h.count >= REAL_WORD_MIN_COUNT)) ordered.add(h)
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

        private fun applyCase(word: String, capitalize: Boolean): String {
            return if (capitalize) word.replaceFirstChar { it.uppercaseChar() } else word
        }

        private class Hit(
            val word: String,
            val norm: String,
            val cost: Double,
            val count: Int,
            val verified: Boolean,
            val score: Double,
        )

        private fun letterIdx(c: Char): Int = if (c.code < letterIndex.size) letterIndex[c.code] else -1

        /**
         * For every typed letter: the cost of replacing it by each letter of the layout, based on where exactly the
         * key was hit. A hit near the edge of a key makes the neighbour key a cheap replacement.
         */
        private fun buildTouchRows(idxA: IntArray, offsets: FloatArray?): Array<DoubleArray?>? {
            if (offsets == null || offsets.size != idxA.size * 2) return null
            val n = keyXs.size
            return Array(idxA.size) { i ->
                val ia = idxA[i]
                if (ia < 0) {
                    null
                } else {
                    val tx = keyXs[ia] + offsets[2 * i]
                    val ty = keyYs[ia] + offsets[2 * i + 1] * ROW_HEIGHT
                    DoubleArray(n) { j ->
                        if (j == ia) {
                            0.0
                        } else {
                            val d = hypot(tx - keyXs[j], ty - keyYs[j])
                            min(min(1.0, SUB_BASE + SUB_SLOPE * d), phoneticTable[ia][j])
                        }
                    }
                }
            }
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
            idxA: IntArray,
            touchRows: Array<DoubleArray?>?,
            gapsA: DoubleArray,
            cutoff: Double,
            buf0: DoubleArray,
            buf1: DoubleArray,
            buf2: DoubleArray,
        ): Double {
            val n = a.length
            val m = b.length
            if (abs(n - m) * 0.5 > cutoff) return cutoff + 1.0
            var p2 = buf0
            var p1 = buf1
            var c = buf2
            val gapsB = DoubleArray(m) { gapIn(b, it) }
            p1[0] = 0.0
            for (j in 1..m) p1[j] = p1[j - 1] + gapsB[j - 1]
            var col0 = 0.0
            for (i in 1..n) {
                val ca = a[i - 1]
                val ia = idxA[i - 1]
                col0 += gapsA[i - 1]
                c[0] = col0
                var rowMin = c[0]
                for (j in 1..m) {
                    val cb = b[j - 1]
                    val sub = if (ca == cb) {
                        0.0
                    } else {
                        val ib = letterIdx(cb)
                        if (ia >= 0 && ib >= 0) {
                            val row = touchRows?.get(i - 1)
                            if (row != null) row[ib] else subTable[ia][ib]
                        } else {
                            1.0
                        }
                    }
                    var v = p1[j - 1] + sub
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

        private companion object {
            /** A key row is taller than a key is wide. */
            const val ROW_HEIGHT = 1.3

            /** Substitution cost = SUB_BASE + SUB_SLOPE * (distance between the keys in key widths), at most 1. */
            const val SUB_BASE = 0.25
            const val SUB_SLOPE = 0.30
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
