package app.ocmobile.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * English, Russian and Brazilian Portuguese. The app is written in English; in another language every text
 * shown through [t] is looked up in i18n/<code>.tsv (English, tab, translation), and phrases with numbers
 * or names in them go through patterns (Russian ones below, the others in i18n/<code>.patterns.tsv:
 * regex, tab, replacement). A text without a translation stays English. The computer has the same.
 */
object I18n {
    /** "system", "en", "ru" or "pt". Changing it repaints every text at once. */
    var lang by mutableStateOf("system")

    /** The languages the app speaks besides English. */
    val supported = listOf("ru", "pt")

    /** The language in use: the chosen one, or the phone's own when it is one of [supported]; else "en". */
    val code: String get() = (if (lang == "system") java.util.Locale.getDefault().language else lang).takeIf { it in supported } ?: "en"

    val ru: Boolean get() = code == "ru"

    private val dicts = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()
    private fun dict(c: String): Map<String, String> = dicts.getOrPut(c) { lines("$c.tsv").mapNotNull { l -> split(l) }.toMap() }

    private fun split(l: String): Pair<String, String>? { val i = l.indexOf('\t'); return if (i <= 0) null else l.substring(0, i) to l.substring(i + 1) }

    private fun lines(name: String): List<String> = runCatching { open(name).bufferedReader().readLines() }.getOrDefault(emptyList())

    private fun open(name: String): java.io.InputStream = app.ocmobile.Graph.app.assets.open("i18n/$name")

    private val ruPatterns = listOf(
        "Read (.+)" to "Прочитал $1", "Edited (.+)" to "Изменил $1", "Wrote (.+)" to "Записал $1",
        "Searched for (.+)" to "Искал $1", "Opened (.+)" to "Открыл $1", "Frees up in (.+)" to "Освободится через $1", "(\\d+) chats deleted" to "Удалено чатов: $1", "Plan (\\d+)/(\\d+)" to "План $1/$2", "Show hidden providers \\((\\d+)\\)" to "Показать скрытых провайдеров ($1)", "Next attempt in (\\d+) h (\\d+) min" to "Следующая попытка через $1 ч $2 мин", "Next attempt in (\\d+) min" to "Следующая попытка через $1 мин", "Next attempt in (\\d+) s" to "Следующая попытка через $1 с",
        "You have v(\\S+)\\. GitHub didn't answer, so it's not known yet if there is a newer one\\." to "У тебя v$1. GitHub не ответил, так что пока неизвестно, есть ли версия новее.",
        "(\\d+(?:[.,]\\d)?) (MB|GB), (\\d+(?:[.,]\\d)?) (MB|GB) can be freed" to "$1 $2, можно освободить $3 $4", "Free (\\d+(?:[.,]\\d)?) (MB|GB)" to "Освободить $1 $2",
        "Today ≈ (.+)" to "Сегодня ≈ $1", "14 days ≈ (.+)" to "14 дней ≈ $1", "≈ (\\S+) of (\\S+)" to "≈ $1 из $2",
        "Limits from opencode\\.ai, updated just now\\. Costs below are list prices of (\\d+) repl(?:y|ies) seen here, about (\\S+) in 30 days\\." to
            "Лимиты с opencode.ai, обновлены только что. Расходы ниже посчитаны по прайсу из ответов здесь ($1), за 30 дней около $2.",
        "Limits from opencode\\.ai, updated (\\d+) min ago\\. Costs below are list prices of (\\d+) repl(?:y|ies) seen here, about (\\S+) in 30 days\\." to
            "Лимиты с opencode.ai, обновлены $1 мин назад. Расходы ниже посчитаны по прайсу из ответов здесь ($2), за 30 дней около $3.",
        "Limits estimated on this device\\. Costs below are list prices of (\\d+) repl(?:y|ies) seen here, about (\\S+) in 30 days\\." to
            "Лимиты посчитаны на этом устройстве. Расходы ниже посчитаны по прайсу из ответов здесь ($1), за 30 дней около $2.",
        "Imported (\\d+) notes into memory" to "В память добавлено заметок: $1", "Saved to (.+)" to "Сохранено в $1",
        "Couldn't import: (.+)" to "Не получилось импортировать: $1", "Couldn't save: (.+)" to "Не получилось сохранить: $1",
        "Updated to v(.+)" to "Обновлено до v$1", "(v\\S+) is out" to "Вышла $1",
        "(\\d+) helpers?" to "Помощников: $1", "(\\d+) on" to "$1 вкл.", "(\\d+) facts on (\\d+) shelves" to "$1 фактов на $2 полках",
        "(.+), too much for every chat: chats get a map of it, and OpenCode opens the shelves it needs" to "$1, слишком много для каждого чата: в чат уходит её карта, а нужные полки OpenCode открывает сам",
        "(.+), loaded into every chat, so OpenCode answers without opening files" to "$1, загружается в каждый чат, так что OpenCode отвечает, не открывая файлы",
        "level (\\d+)  ·  best (\\d+)" to "уровень $1  ·  рекорд $2", "best (\\d+)(.*)" to "рекорд $1$2", "rally (\\d+)" to "розыгрыш $1",
        "Working on (\\d+) chats?" to "В работе чатов: $1", "Yes! (\\d+) in a row" to "Да! $1 подряд",
        "Oops\\. That was (\\d+)\\. Tap to try again\\." to "Ой. Было $1. Нажми, чтобы ещё раз.",
        "(\\d+) min" to "$1 мин", "(\\d+) hr (\\d+) min" to "$1 ч $2 мин", "(\\d+) d (\\d+) hr" to "$1 д $2 ч",
        "Go on with (.+)" to "Продолжить на $1",
        "(\\d+) lines" to "строк: $1", "(\\d+) pages" to "страниц: $1", "(.+) connected" to "$1 подключён", "(.+) asks" to "$1 спрашивает",
        "Version (.+)" to "Версия $1", "OpenCode (\\S+) is kept" to "Сохранена OpenCode $1", "OpenCode updated to (.+)" to "OpenCode обновлён до $1",
        "Downloading OpenCode (\\S+)…" to "Скачиваю OpenCode $1…", "OpenCode (\\S+) is waiting for the chats to finish" to "OpenCode $1 ждёт, пока чаты закончат работу",
        "Testing OpenCode (\\S+)…" to "Проверяю OpenCode $1…", "Switching to OpenCode (\\S+)…" to "Переключаюсь на OpenCode $1…", "Going back to OpenCode (\\S+)…" to "Возвращаю OpenCode $1…",
        "OpenCode (\\S+) stays off: (.+)" to "OpenCode $1 не включена: $2", "OpenCode (\\S+) did not start, back on the previous one: (.+)" to "OpenCode $1 не запустилась, вернул прошлую: $2",
        "Could not update OpenCode: (.+)" to "Не получилось обновить OpenCode: $1", "Could not go back: (.+)" to "Не получилось вернуть: $1",
        "it reports version (.+)" to "она называет себя версией $1", "its API changed \\(the app speaks OpenCode (.+)\\)" to "у неё другой API (приложение работает с OpenCode $1)",
        "the server did not answer(.*)" to "сервер не ответил$1",
        "(\\d+)% of the 5-hour limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% пятичасового лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "(\\d+)% of the weekly limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% недельного лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "(\\d+)% of the monthly limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% месячного лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "Today (.+)" to "Сегодня $1", "14 days (.+)" to "За 14 дней $1", "Last 14 days (.+)" to "За 14 дней $1",
    ).map { (a, b) -> Regex("^$a$") to b }

    private val otherPatterns = java.util.concurrent.ConcurrentHashMap<String, List<Pair<Regex, String>>>()
    private fun patterns(c: String): List<Pair<Regex, String>> = if (c == "ru") ruPatterns
        else otherPatterns.getOrPut(c) { lines("$c.patterns.tsv").mapNotNull { l -> split(l)?.let { (a, b) -> runCatching { Regex("^$a$") to b }.getOrNull() } } }

    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 3000
    }

    /** [s] in the chosen language. */
    fun t(s: String): String {
        val c = code
        if (c == "en" || s.length < 2) return s
        dict(c)[s]?.let { return it }
        val key = c + "\u0000" + s
        synchronized(cache) { cache[key]?.let { return it } }
        val out = patterns(c).firstNotNullOfOrNull { (re, to) -> re.find(s)?.let { m -> re.replace(s, to).takeIf { m.value.isNotEmpty() } } } ?: s
        synchronized(cache) { cache[key] = out }
        return out
    }
}
