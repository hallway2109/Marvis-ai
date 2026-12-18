package com.marvis.ai.ai

/** Things Marvis answers itself from free, key-less sources, without any AI call. */
sealed interface LiveIntent {
    data class Weather(val city: String) : LiveIntent                       // "" = your saved home city
    data class News(val query: String) : LiveIntent
    data class Convert(val amount: Double, val from: String, val to: String) : LiveIntent
    data class Crypto(val coinId: String, val label: String) : LiveIntent
    data class GitHub(val query: String) : LiveIntent
    data class AirQuality(val city: String) : LiveIntent                    // "" = where you are (GPS)
    data class Define(val word: String) : LiveIntent
    data class Navigate(val destination: String) : LiveIntent
    data class WebSearch(val query: String) : LiveIntent
    data object WhereAmI : LiveIntent
    data class Diagnose(val kind: DiagKind) : LiveIntent
    data class Troubleshoot(val topic: TroubleTopic, val app: String) : LiveIntent
}

enum class DiagKind { NETWORK, STORAGE, MEMORY, BATTERY, ALL }
enum class TroubleTopic { FACEBOOK_RECOVERY, APP_CRASH, NETWORK, STORAGE, SLOW_PHONE }

/** Password vault voice commands. Parsed locally from the user's own words: the AI model can never trigger them. */
sealed interface VaultCmd {
    data class Save(val label: String) : VaultCmd
    data class Fill(val label: String) : VaultCmd
    data class Delete(val label: String) : VaultCmd
    data object ListAll : VaultCmd
}

data class CodingTask(val useScreen: Boolean)

/** Pure text parsing for the voice intents (no Android, no network). */
object Intents {
    private val I = RegexOption.IGNORE_CASE

    fun norm(text: String): String =
        text.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    // ------------------------------------------------------------ live data
    private val CURRENCIES = mapOf(
        "dollar" to "USD", "dollars" to "USD", "usd" to "USD", "rupee" to "INR", "rupees" to "INR", "inr" to "INR",
        "euro" to "EUR", "euros" to "EUR", "eur" to "EUR", "pound" to "GBP", "pounds" to "GBP", "gbp" to "GBP",
        "yen" to "JPY", "jpy" to "JPY", "dirham" to "AED", "dirhams" to "AED", "aed" to "AED", "yuan" to "CNY", "cny" to "CNY",
    )
    private val CUR_ALT = CURRENCIES.keys.sortedByDescending { it.length }.joinToString("|")
    private val CONVERT = Regex("^(?:what is |whats |what s |convert |how much is |tell me )?(?:the )?(?:(\\d+(?:\\.\\d+)?) )?($CUR_ALT) (?:to|in|into|vs) ($CUR_ALT)(?: rate| today| now| price)?$", I)
    private val RATE_ONLY = Regex("^(?:what is |whats |what s )?(?:the )?(dollar|usd|euro|pound|dirham) (?:rate|price)(?: today| now)?$", I)
    private val COINS = mapOf(
        "bitcoin" to ("bitcoin" to "Bitcoin"), "btc" to ("bitcoin" to "Bitcoin"), "ethereum" to ("ethereum" to "Ethereum"),
        "eth" to ("ethereum" to "Ethereum"), "dogecoin" to ("dogecoin" to "Dogecoin"), "doge" to ("dogecoin" to "Dogecoin"),
        "solana" to ("solana" to "Solana"), "sol" to ("solana" to "Solana"), "bnb" to ("binancecoin" to "BNB"),
        "xrp" to ("ripple" to "XRP"), "ripple" to ("ripple" to "XRP"), "cardano" to ("cardano" to "Cardano"),
        "ada" to ("cardano" to "Cardano"), "litecoin" to ("litecoin" to "Litecoin"), "ltc" to ("litecoin" to "Litecoin"),
    )
    private val COIN_RE = Regex("\\b(" + COINS.keys.sortedByDescending { it.length }.joinToString("|") + ")\\b", I)
    private val PRICE_WORD = Regex("\\b(price|rate|value|kitna|bhav)\\b", I)

    private val WEATHER_WORD = Regex("\\b(weather|mausam|forecast|temperature|will it rain|is it raining|how hot|how cold)\\b", I)
    private val CITY_AFTER = Regex("\\b(?:in|at|for|of|near)\\s+([a-z][a-z ]{1,38}?)(?:\\s+(?:today|now|tomorrow|tonight|right now|please|currently))?$", I)
    private val CITY_HINDI = Regex("^(?:aaj )?([a-z][a-z ]{1,30}?) ka (?:mausam|weather)", I)
    private val NEWS_WORD = Regex("\\b(news|headlines|khabar|khabrein|samachar)\\b", I)
    private val NEWS_TOPIC = Regex("\\b(?:about|on|regarding|of|for|in)\\s+(.+)$", I)
    private val GITHUB = listOf(
        Regex("^(?:please )?(?:search |find |look up )?(?:on )?github (?:for )?(.+)$", I),
        Regex("^(?:please )?(?:search|find|look up) (.+?) (?:on|in) github$", I),
        Regex("^(?:top|best|popular|trending) (.+?) (?:repos|repositories|projects|libraries)(?: on github)?$", I),
    )

    fun live(text: String): LiveIntent? {
        val t = norm(text)
        if (t.isEmpty() || t.split(' ').size > 14) return null
        if (Regex("\\b(youtube|video|videos)\\b").containsMatchIn(t)) return null
        // Reminders, notes and messages that merely MENTION news or weather belong to the AI / action path.
        if (Regex("\\b(remind|reminder|remember|note|alarm|schedule|timer|send|message|whatsapp|email|text)\\b").containsMatchIn(t)) return null

        troubleshoot(t)?.let { return it }
        diagnose(t)?.let { return it }

        if (Regex("^(?:where am i|what s my (?:current )?location|which city am i in|what is my location)$").matches(t)) return LiveIntent.WhereAmI
        if (Regex("\\b(air quality|aqi|pollution)\\b").containsMatchIn(t)) {
            val city = CITY_AFTER.find(t)?.groupValues?.get(1)?.trim().orEmpty()
            return LiveIntent.AirQuality(city.removePrefix("the ").trim())
        }
        Regex("^(?:please )?(?:define|definition of|dictionary|meaning of|what is the meaning of) ([a-z]{2,25})$|^what does ([a-z]{2,25}) mean$").matchEntire(t)?.let { m ->
            return LiveIntent.Define(m.groupValues.drop(1).first { it.isNotBlank() })
        }
        Regex("^(?:please )?(?:navigate|take me|drive me|route me|directions|show me the way) (?:me )?(?:to|towards) (.+)$|^(?:please )?directions to (.+)$|^(?:how do i|how can i|how to) get to (.+)$").matchEntire(t)?.let { m ->
            val d = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (d.isNotEmpty()) return LiveIntent.Navigate(d)
        }
        Regex("^(?:please )?(?:search (?:the )?(?:web|internet|online) for|web search|google|search online for|look up online|search the web) (.+)$|^(?:please )?look up (.+?) online$").matchEntire(t)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (q.isNotEmpty()) return LiveIntent.WebSearch(q)
        }

        CONVERT.matchEntire(t)?.let { m ->
            val amount = m.groupValues[1].toDoubleOrNull() ?: 1.0
            val from = CURRENCIES[m.groupValues[2]] ?: return null
            val to = CURRENCIES[m.groupValues[3]] ?: return null
            if (from != to) return LiveIntent.Convert(amount, from, to)
        }
        RATE_ONLY.matchEntire(t)?.let { m ->
            val from = CURRENCIES[m.groupValues[1]] ?: return null
            return LiveIntent.Convert(1.0, from, if (from == "INR") "USD" else "INR")
        }
        if (PRICE_WORD.containsMatchIn(t)) COIN_RE.find(t)?.let { m ->
            val (id, label) = COINS[m.groupValues[1].lowercase()] ?: return null
            return LiveIntent.Crypto(id, label)
        }
        for (re in GITHUB) re.matchEntire(t)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (q.isNotEmpty()) return LiveIntent.GitHub(q)
        }
        if (WEATHER_WORD.containsMatchIn(t)) {
            val city = CITY_HINDI.find(t)?.groupValues?.get(1)?.trim()
                ?: CITY_AFTER.find(t)?.groupValues?.get(1)?.trim().orEmpty()
            return LiveIntent.Weather(city.removePrefix("the ").trim())
        }
        if (NEWS_WORD.containsMatchIn(t)) {
            val q = NEWS_TOPIC.find(t)?.groupValues?.get(1)?.trim().orEmpty()
                .replace(Regex("\\b(latest|top|today|todays|current)\\b"), " ").replace(Regex("\\s+"), " ").trim()
            return LiveIntent.News(q)
        }
        return null
    }

    // ------------------------------------------------------------ diagnostics & troubleshooting
    private val NOT_APPS = setOf("my phone", "phone", "internet", "wifi", "wi fi", "network", "the internet", "it", "this", "data",
        "mobile data", "my internet", "my wifi", "my phone s internet", "something", "everything")

    private fun troubleshoot(t: String): LiveIntent.Troubleshoot? {
        if (Regex("\\b(facebook|fb)\\b").containsMatchIn(t) &&
            Regex("\\b(recover|recovery|hacked|hack|locked|disabled|forgot|forget|reset|cant login|cannot login|can t login|cant log in|not opening|lost|stolen|blocked)\\b").containsMatchIn(t)) {
            return LiveIntent.Troubleshoot(TroubleTopic.FACEBOOK_RECOVERY, "Facebook")
        }
        if (Regex("^(?:my )?(?:internet|wifi|wi fi|network|mobile data|data) (?:is |not |isn t )?(?:not working|slow|down|problem|issue|issues|disconnecting|disconnected)$").matches(t) ||
            Regex("^(?:fix|troubleshoot) (?:my )?(?:internet|wifi|wi fi|network)$").matches(t)) {
            return LiveIntent.Troubleshoot(TroubleTopic.NETWORK, "")
        }
        if (Regex("^(?:my )?(?:phone|storage|memory) (?:is |storage is )?(?:full|almost full)$|^(?:storage|space) (?:problem|issue|full)$|^no (?:storage|space)(?: left)?$").matches(t)) {
            return LiveIntent.Troubleshoot(TroubleTopic.STORAGE, "")
        }
        if (Regex("^(?:my )?phone (?:is |has become )?(?:slow|lagging|laggy|hanging|heating|hot|heating up)$|^(?:phone|mobile) (?:slow|hang|hanging|lag)$").matches(t)) {
            return LiveIntent.Troubleshoot(TroubleTopic.SLOW_PHONE, "")
        }
        val crash = Regex("^(?:why (?:is |does |do )?)?(.+?) (?:keeps? )?(?:crash|crashing|crashes|force closing|force closes|not opening|not working|not responding|stopped working|keeps stopping)$").find(t)
        if (crash != null) {
            val app = crash.groupValues[1].replace(Regex("\\b(my|the|this|app|application)\\b"), " ").replace(Regex("\\s+"), " ").trim()
            if (app.isNotEmpty() && app !in NOT_APPS && app.split(' ').size <= 4) return LiveIntent.Troubleshoot(TroubleTopic.APP_CRASH, app)
        }
        return null
    }

    private fun diagnose(t: String): LiveIntent.Diagnose? = when {
        Regex("^(?:please )?(?:check|test|diagnose|run) (?:my |the )?(?:internet|network|wifi|wi fi|connection)(?: speed| status| quality)?$").matches(t) ||
            Regex("^(?:is my |how is my )?(?:internet|wifi|wi fi|network) (?:working|ok|okay|connected|speed|status)$").matches(t) -> LiveIntent.Diagnose(DiagKind.NETWORK)
        Regex("^(?:please )?(?:check|show) (?:my |the )?(?:storage|space)(?: status| left)?$|^how much (?:storage|space)(?: is)?(?: left| free| remaining)?$|^storage (?:status|left|check)$").matches(t) -> LiveIntent.Diagnose(DiagKind.STORAGE)
        Regex("^(?:please )?(?:check|show) (?:my |the )?(?:ram|memory usage)$|^how much ram(?: is)?(?: free| left| used)?$").matches(t) -> LiveIntent.Diagnose(DiagKind.MEMORY)
        Regex("^(?:please )?(?:check|show) (?:my |the )?battery(?: status| health| level)?$|^how much battery(?: is)?(?: left)?$|^battery (?:status|level|health)$").matches(t) -> LiveIntent.Diagnose(DiagKind.BATTERY)
        Regex("^(?:please )?(?:run |do )?(?:a )?(?:phone |full |system )?(?:diagnostics?|health check|checkup|check up)(?: of my phone)?$|^check (?:my )?phone$").matches(t) -> LiveIntent.Diagnose(DiagKind.ALL)
        else -> null
    }

    // ------------------------------------------------------------ vault
    private val LABEL_NOISE = Regex("\\b(password|passwords|login|logins|log in|account|accounts|id|credentials?|details|the|my|of|for|and|email|username|user name|saved)\\b")

    fun cleanLabel(raw: String): String {
        val cleaned = raw.replace(LABEL_NOISE, " ").replace(Regex("\\s+"), " ").trim()
        return cleaned.ifBlank { raw.trim() }.take(40)
    }

    fun vault(text: String): VaultCmd? {
        val t = norm(text)
        if (t.isEmpty() || t.split(' ').size > 14) return null

        Regex("^(?:please )?(?:save|store|remember|keep) (?:this |the |my |these )?(?:password|login|credentials?|id and password|email and password|login details) (?:as|for|in|under) (.+)$").matchEntire(t)?.let {
            return VaultCmd.Save(cleanLabel(it.groupValues[1]))
        }
        Regex("^(?:ye |yeh |is )?(?:password|login) (.+?) (?:ke naam se |naam se )?save karo$").matchEntire(t)?.let {
            return VaultCmd.Save(cleanLabel(it.groupValues[1]))
        }
        Regex("^(?:please )?(?:delete|remove|forget|erase) (?:the )?(?:saved )?(?:password|passwords|login|logins|credentials?) (?:of|for|from) (.+)$").matchEntire(t)?.let {
            return VaultCmd.Delete(cleanLabel(it.groupValues[1]))
        }
        if (Regex("^(?:please )?(?:which|what|list|show)(?: all)?(?: of)?(?: my)?(?: saved)? (?:passwords?|logins?|accounts)(?: do i have| are saved)?$|^what (?:passwords|logins) (?:do i have|have i saved)$").matches(t)) {
            return VaultCmd.ListAll
        }
        Regex("^(?:please )?(?:enter|fill|type|put|insert|use|autofill|auto fill) (?:in )?(?:the |my )?(?:(?:email|e mail|username|user name|id|login)(?: and | & )?)?(?:password|credentials?|login details|details)? ?(?:of|for|from|on) (.+)$").matchEntire(t)?.let {
            if (Regex("\\b(email|e mail|username|user name|password|credentials?|login|id)\\b").containsMatchIn(t.substringBefore(" of ").substringBefore(" for ").substringBefore(" from "))) {
                return VaultCmd.Fill(cleanLabel(it.groupValues[1]))
            }
        }
        Regex("^(?:please )?(?:log ?in|login|sign in) (?:to|into|on) (.+)$").matchEntire(t)?.let {
            return VaultCmd.Fill(cleanLabel(it.groupValues[1]))
        }
        return null
    }

    // ------------------------------------------------------------ coding
    private val CODE_VERB = Regex("\\b(write|create|generate|make|build|code|implement|program)\\b", I)
    private val CODE_NOUN = Regex("\\b(code|function|script|program|class|algorithm|regex|sql query|query|api|endpoint|snippet|unit test|test cases?|app|website|bot|html|css|json|dockerfile|bash script|shell script)\\b", I)
    private val LANGS = Regex("\\b(python|kotlin|java|javascript|typescript|c\\+\\+|c#|rust|golang|go lang|swift|php|ruby|sql|html|css|bash|powershell|flutter|dart|react|node|android)\\b", I)
    private val FIX_VERB = Regex("\\b(debug|fix|review|refactor|optimi[sz]e|explain|improve|check|find the bug in)\\b", I)
    private val FIX_NOUN = Regex("\\b(code|bug|bugs|error|errors|exception|stack ?trace|traceback|crash|function|script|program|query|compile error|syntax error|null pointer)\\b", I)
    private val SCREEN_REF = Regex("\\b(on (?:my |the )?screen|this code|this error|this bug|this function|what i m seeing|what s on|currently open|on screen)\\b", I)

    fun coding(text: String): CodingTask? {
        val t = norm(text)
        if (t.isEmpty()) return null
        val writes = CODE_VERB.containsMatchIn(t) && (CODE_NOUN.containsMatchIn(t) || LANGS.containsMatchIn(t)) &&
            !Regex("\\b(open|launch|call|message|send)\\b").containsMatchIn(t)
        val fixes = FIX_VERB.containsMatchIn(t) && FIX_NOUN.containsMatchIn(t)
        val misc = Regex("\\b(code review|pull request|compile error|syntax error|stack ?trace|traceback|null pointer|segmentation fault|git (?:merge|rebase|conflict))\\b").containsMatchIn(t)
        if (!writes && !fixes && !misc) return null
        return CodingTask(useScreen = SCREEN_REF.containsMatchIn(t))
    }
}
