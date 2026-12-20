package com.counterdisplay.launcher

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Kitchen timers. They live on the tablet, because Home Assistant only runs voice timers on
 * satellites that register for them, and a websocket pipeline client (see [VoiceSatellite]) cannot:
 * asked for a timer, Home Assistant answers "timers are not supported on this device".
 *
 * So the words come here instead. Home Assistant passes any sentence with "timer" in it to
 * POST /timer/voice (a sentence-trigger automation, created by setup_voice.py), [TimerWords] works
 * out what was asked, and the reply ("Pasta timer set for 10 minutes.") goes back to be spoken.
 * A conversation agent such as Claude uses the plain endpoints through script.counter_timer:
 *
 *   POST /timer/start?seconds=600&name=pasta      (or minutes= / hours=)
 *   POST /timer/add?seconds=60[&name=pasta]       (negative takes time off)
 *   POST /timer/pause | /timer/resume | /timer/cancel[?name=pasta] | /timer/cancel?all=1
 *   POST /timer/stop                              silences a timer that is ringing
 *   GET  /timers, POST /timer/status
 *
 * Every answer carries "say", a sentence for whoever asked, and "timers", the list as it is now.
 *
 * Running timers show as pills at the top of the screen, over the dashboard, the conversation page
 * and the sleep screen (see [TimerLayer]). When one ends the screen comes on, the launcher comes
 * forward and it rings until someone taps Stop, says "stop the timer", or [RING_MS] pass.
 *
 * Timers are kept across a restart of the app. Any thread may call in; the lock is this object.
 */
object Timers {
    private const val TAG = "CounterHome"
    private const val MAX = 6
    private const val MAX_SECONDS = 24 * 3600L
    private const val RING_MS = 3 * 60_000L
    private const val PREFS = "timers"

    class Reply(val ok: Boolean, val say: String)

    /** One timer as the screen and the API see it. */
    class Shown(val id: Int, val name: String, val totalMs: Long, val leftMs: Long, val paused: Boolean,
                val ringing: Boolean, /** How long it has been ringing. */ val overMs: Long)

    private class Item(val id: Int, var name: String, var totalMs: Long) {
        var endsAt = 0L            // elapsedRealtime, while it runs
        var pausedLeft = -1L       // what was left when it was paused, else -1
        var rangAt = -1L           // elapsedRealtime when it started ringing, else -1
        val paused get() = pausedLeft >= 0
        val ringing get() = rangAt >= 0
        fun left(now: Long) = when { ringing -> 0L; paused -> pausedLeft; else -> (endsAt - now).coerceAtLeast(0) }
    }

    private val items = ArrayList<Item>()
    private var nextId = 1
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val due = Runnable { onDue() }

    private fun now() = SystemClock.elapsedRealtime()

    /** Called once the service or the launcher is up: remembers the context and brings back saved timers. */
    @Synchronized
    fun attach(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        restore()
        changed(save = false)
    }

    val ringing: Boolean @Synchronized get() = items.any { it.ringing }

    @Synchronized
    fun list(): List<Shown> {
        val t = now()
        return items.map { Shown(it.id, it.name, it.totalMs, it.left(t), it.paused, it.ringing, if (it.ringing) t - it.rangAt else 0) }
    }

    fun json(): JSONArray = JSONArray().apply {
        for (s in list()) put(JSONObject()
            .put("id", s.id).put("name", s.name)
            .put("seconds", s.totalMs / 1000)
            .put("remaining", (s.leftMs + 999) / 1000)
            .put("state", if (s.ringing) "ringing" else if (s.paused) "paused" else "running"))
    }

    // ---------------------------------------------------------------- what can be asked

    @Synchronized
    fun start(seconds: Long, name: String): Reply {
        if (seconds <= 0) return Reply(false, "How long should the timer be? For example: set a timer for ten minutes.")
        if (seconds > MAX_SECONDS) return Reply(false, "Timers go up to 24 hours.")
        if (items.count { !it.ringing } >= MAX) return Reply(false, "$MAX timers are running already. Cancel one first.")
        val item = Item(nextId++, tidy(name), seconds * 1000).apply { endsAt = now() + totalMs }
        items += item
        changed()
        return Reply(true, "${label(item, cap = true)} set for ${TimerWords.say(seconds)}.")
    }

    @Synchronized
    fun cancel(name: String = "", ofSeconds: Long = 0): Reply {
        // While one rings, "stop" means the ringing, unless another timer is named.
        val picked = pick(name, ofSeconds)
        if (items.any { it.ringing } && (picked == null || picked.ringing)) return dismiss()
        val item = picked ?: return which(name, "cancel")
        val what = label(item, cap = true)
        items -= item
        changed()
        return Reply(true, "$what cancelled.")
    }

    @Synchronized
    fun cancelAll(): Reply {
        val n = items.size
        if (n == 0) return Reply(true, "There are no timers.")
        items.clear()
        changed()
        return Reply(true, if (n == 1) "Timer cancelled." else "All $n timers cancelled.")
    }

    /** The ✕ on a pill. */
    @Synchronized
    fun cancelId(id: Int) {
        if (items.removeAll { it.id == id }) changed()
    }

    /** Adds [seconds] to a timer (negative takes time off). A timer that is ringing starts again with that much. */
    @Synchronized
    fun add(seconds: Long, name: String = "", ofSeconds: Long = 0): Reply {
        if (seconds == 0L) return Reply(false, "How much time? For example: add two minutes to the timer.")
        val rung = items.filter { it.ringing }
        if (seconds > 0 && rung.isNotEmpty() && name.isBlank() && ofSeconds == 0L) return snooze(seconds)
        val item = pick(name, ofSeconds) ?: return which(name, "change")
        val t = now()
        val left = (item.left(t) + seconds * 1000).coerceIn(1000, MAX_SECONDS * 1000)
        if (item.ringing) { item.rangAt = -1; item.endsAt = t + left }
        else if (item.paused) item.pausedLeft = left
        else item.endsAt = t + left
        item.totalMs = (item.totalMs + seconds * 1000).coerceAtLeast(left)
        changed()
        val how = if (seconds > 0) "Added ${TimerWords.say(seconds)}" else "Took ${TimerWords.say(-seconds)} off"
        return Reply(true, "$how. ${label(item, cap = true)} has ${TimerWords.sayLeft(left)} left.")
    }

    @Synchronized
    fun pause(name: String = "", ofSeconds: Long = 0): Reply {
        val item = pick(name, ofSeconds, items.filter { !it.paused && !it.ringing }) ?: return which(name, "pause")
        item.pausedLeft = item.left(now())
        changed()
        return Reply(true, "${label(item, cap = true)} paused with ${TimerWords.sayLeft(item.pausedLeft)} left.")
    }

    @Synchronized
    fun resume(name: String = "", ofSeconds: Long = 0): Reply {
        val item = pick(name, ofSeconds, items.filter { it.paused }) ?: return which(name, "resume")
        item.endsAt = now() + item.pausedLeft
        val left = item.pausedLeft
        item.pausedLeft = -1
        changed()
        return Reply(true, "${label(item, cap = true)} resumed, ${TimerWords.sayLeft(left)} left.")
    }

    @Synchronized
    fun status(name: String = "", ofSeconds: Long = 0): Reply {
        if (items.isEmpty()) return Reply(true, "No timers are running.")
        val t = now()
        val asked = if (name.isBlank() && ofSeconds == 0L) null else pick(name, ofSeconds)
        val about = if (asked != null) listOf(asked) else items.toList()
        val lines = about.map {
            when {
                it.ringing -> "${label(it, cap = true)} is done."
                it.paused -> "${label(it, cap = true)} is paused with ${TimerWords.sayLeft(it.left(t))} left."
                about.size == 1 && it.name.isEmpty() -> "${TimerWords.sayLeft(it.left(t)).replaceFirstChar(Char::uppercase)} left."
                else -> "${label(it, cap = true)} has ${TimerWords.sayLeft(it.left(t))} left."
            }
        }
        return Reply(true, (if (about.size > 1) "There are ${about.size} timers. " else "") + lines.joinToString(" "))
    }

    /** Silences and removes whatever is ringing: the Stop button, "stop the timer", POST /timer/stop. */
    @Synchronized
    fun dismiss(): Reply {
        val n = items.count { it.ringing }
        if (n == 0) return Reply(true, "Nothing is ringing.")
        items.removeAll { it.ringing }
        changed()
        return Reply(true, "Timer stopped.")
    }

    /** The ring screen's "+1 minute": everything that is ringing runs again for [seconds]. */
    @Synchronized
    fun snooze(seconds: Long): Reply {
        val rung = items.filter { it.ringing }
        if (rung.isEmpty()) return Reply(false, "Nothing is ringing.")
        val t = now()
        for (it in rung) { it.rangAt = -1; it.endsAt = t + seconds * 1000 }
        changed()
        return Reply(true, "${TimerWords.say(seconds).replaceFirstChar(Char::uppercase)} more.")
    }

    /** A spoken request, as speech-to-text wrote it down. */
    fun hear(text: String): Reply {
        val ask = TimerWords.parse(text)
        return when (ask.verb) {
            TimerWords.Verb.START -> start(ask.seconds, ask.name)
            TimerWords.Verb.CANCEL -> cancel(ask.name, ask.ofSeconds)
            TimerWords.Verb.CANCEL_ALL -> cancelAll()
            TimerWords.Verb.PAUSE -> pause(ask.name, ask.ofSeconds)
            TimerWords.Verb.RESUME -> resume(ask.name, ask.ofSeconds)
            TimerWords.Verb.ADD -> add(ask.seconds, ask.name, ask.ofSeconds)
            TimerWords.Verb.STATUS -> status(ask.name, ask.ofSeconds)
            TimerWords.Verb.UNKNOWN -> Reply(false,
                "I can set, pause, add time to, check and cancel timers. For example: set a pasta timer for ten minutes.")
        }
    }

    /** The wake word was heard: the alarm holds its breath so the request can be understood. */
    fun hush() = main.post { TimerAlarm.hush(20_000) }

    // ---------------------------------------------------------------- internals

    /** The timer meant by [name] or by its length, or the only one there is; null when that is not clear. */
    private fun pick(name: String, ofSeconds: Long, among: List<Item> = items): Item? {
        if (among.isEmpty()) return null
        val n = name.trim().lowercase()
        if (n.isNotEmpty()) {
            val exact = among.filter { it.name.lowercase() == n }
            val near = exact.ifEmpty { among.filter { it.name.isNotEmpty() && (it.name.lowercase().contains(n) || n.contains(it.name.lowercase())) } }
            if (near.size == 1) return near[0]
            if (near.size > 1) return null
            // A name that fits none of them: only a timer without a name can be the one meant.
            if (ofSeconds == 0L) return among.singleOrNull()?.takeIf { it.name.isEmpty() }
        }
        if (ofSeconds > 0) among.filter { it.totalMs == ofSeconds * 1000 }.singleOrNull()?.let { return it }
        return among.singleOrNull()
    }

    /** The answer when [pick] found nothing to [verb]. */
    private fun which(name: String, verb: String): Reply {
        if (items.isEmpty()) return Reply(false, "There are no timers.")
        val t = now()
        val each = items.map { "${label(it)} with ${TimerWords.sayLeft(it.left(t))} left" }
        val all = if (each.size < 3) each.joinToString(" and ") else each.dropLast(1).joinToString(", ") + " and " + each.last()
        val n = name.trim()
        return Reply(false, (if (n.isNotEmpty()) "There is no $n timer. " else "Which one should I $verb? ") + "There is $all.")
    }

    /** "the pasta timer", "the 5 minute timer"; [cap] for the start of a sentence ("Pasta timer"). */
    private fun label(item: Item, cap: Boolean = false): String {
        val several = items.size > 1
        return when {
            item.name.isNotEmpty() -> if (cap) "${item.name} timer" else "the ${item.name.lowercase()} timer"
            several -> (if (cap) "The " else "the ") + TimerWords.say(item.totalMs / 1000, singular = true) + " timer"
            else -> if (cap) "Timer" else "the timer"
        }
    }

    private fun tidy(name: String) = name.trim().take(24).replaceFirstChar(Char::uppercase)

    /** Something changed: save it, set the next wake-up, match the alarm to it and tell the screen. */
    private fun changed(save: Boolean = true, rang: Boolean = false) {
        if (save) save()
        val t = now()
        val next = items.filter { !it.paused }.minOfOrNull { if (it.ringing) it.rangAt + RING_MS else it.endsAt }
        main.removeCallbacks(due)
        if (next != null) main.postDelayed(due, (next - t).coerceAtLeast(0) + 20)
        val ring = items.any { it.ringing }
        main.post { app?.let { if (ring) TimerAlarm.start(it) else TimerAlarm.stop(it) } }
        Bus.post(Command.Timers(rang))
    }

    @Synchronized
    private fun onDue() {
        val t = now()
        var rang = false
        for (it in items) if (!it.paused && !it.ringing && it.endsAt <= t) { it.rangAt = t; rang = true }
        val gaveUp = items.removeAll { it.ringing && t - it.rangAt >= RING_MS }
        if (rang) app?.let { Kiosk.screenOn(it) }
        if (rang || gaveUp) changed(rang = rang) else changed(save = false)
    }

    // Saved with wall-clock times, so a timer set before the app restarted still ends when it should.

    private fun save() {
        val ctx = app ?: return
        val t = now(); val wall = System.currentTimeMillis()
        val arr = JSONArray()
        for (it in items) if (!it.ringing) arr.put(JSONObject()
            .put("id", it.id).put("name", it.name).put("total", it.totalMs)
            .put("end", if (it.paused) 0L else wall + (it.endsAt - t))
            .put("left", it.pausedLeft))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("list", arr.toString()).apply()
    }

    private fun restore() {
        val ctx = app ?: return
        try {
            val arr = JSONArray(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("list", "[]"))
            val t = now(); val wall = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val item = Item(o.getInt("id"), o.optString("name"), o.getLong("total"))
                val left = o.optLong("left", -1)
                if (left >= 0) item.pausedLeft = left
                else {
                    val remaining = o.getLong("end") - wall
                    if (remaining < -RING_MS || remaining > MAX_SECONDS * 1000) continue   // long over, or the clock jumped
                    item.endsAt = t + remaining                                            // a past time rings at once
                }
                items += item
                nextId = maxOf(nextId, item.id + 1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "saved timers unreadable: ${e.message}")
        }
    }
}

/**
 * What a spoken timer request asks for. Plain text in, plain values out; nothing of Android in here.
 *
 * It reads the way people talk to a kitchen timer: "set a timer for ten minutes", "five minute egg
 * timer", "an hour and a half", "add two more minutes", "how long is left on the pasta", "cancel all
 * timers". Numbers may be digits or words.
 */
object TimerWords {
    enum class Verb { START, CANCEL, CANCEL_ALL, PAUSE, RESUME, ADD, STATUS, UNKNOWN }

    /**
     * [seconds] is the length (START) or the change (ADD; negative takes time off). [name] and
     * [ofSeconds] say which timer is meant: "the pasta timer", "the 5 minute timer".
     */
    class Ask(val verb: Verb, val seconds: Long = 0, val name: String = "", val ofSeconds: Long = 0)

    private class Span(val seconds: Double, val from: Int, val to: Int)

    private val ONES = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val TENS = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val MORE = setOf("more", "extra", "additional")
    private val TIMER = setOf("timer", "timers", "countdown")

    /** Words that are part of asking, not part of a timer's name. */
    private val FILLER = TIMER + setOf(
        "a", "an", "the", "my", "our", "me", "i", "id", "we", "you", "it", "its", "that", "this", "one", "us",
        "please", "can", "could", "would", "will", "like", "need", "want", "lets", "let", "have", "has", "do", "does", "did",
        "to", "for", "of", "on", "in", "at", "by", "from", "off", "with", "and", "up", "is", "are", "be", "there", "im",
        "set", "start", "create", "make", "begin", "new", "add", "another", "plus", "give", "put", "run",
        "called", "named", "name", "labeled", "labelled",
        "cancel", "stop", "delete", "remove", "clear", "kill", "end", "dismiss", "silence", "quiet", "nevermind", "forget", "scrap",
        "pause", "hold", "freeze", "resume", "continue", "unpause",
        "increase", "extend", "lengthen", "prolong", "decrease", "reduce", "shorten", "subtract", "take", "cut", "shave",
        "how", "much", "many", "long", "time", "left", "remaining", "remain", "remains", "status", "check", "list",
        "show", "tell", "what", "whats", "when", "which", "any", "all", "every", "everything", "both", "running", "active", "going",
        "hour", "hours", "hr", "hrs", "minute", "minutes", "min", "mins", "second", "seconds", "sec", "secs",
        "hey", "ok", "okay", "now", "just", "about", "jarvis",
        "alarm", "beeping", "ringing", "buzzer", "beeper", "noise", "sound", "then", "also", "again", "still", "right", "kitchen", "counter", "display")

    fun parse(text: String): Ask {
        val all = tokens(text)
        val more = all.any { it in MORE }
        val t = all.filter { it !in MORE }
        val spans = durations(t)
        fun has(vararg w: String) = w.any { it in t }
        fun secs(s: Span?) = s?.seconds?.roundToLong() ?: 0L
        val first = spans.firstOrNull()
        val startVerb = has("set", "start", "create", "make", "begin", "new")
        fun asTimer(s: Span) = t.getOrNull(s.to) in TIMER                       // "<five minute> timer"
        val covered = BooleanArray(t.size).also { c -> spans.forEach { s -> for (i in s.from until s.to) c[i] = true } }
        val name = t.filterIndexed { i, w -> !covered[i] && w !in FILLER }.take(4).joinToString(" ")

        // More or less time on a timer that exists. The amount follows "by" when there is one
        // ("increase the 10 minute timer by 5 minutes"); the other length says which timer.
        val amount = t.indexOf("by").let { by -> spans.firstOrNull { by >= 0 && it.from > by } } ?: first
        val other = secs(spans.firstOrNull { it !== amount })
        if (amount != null) {
            val grow = has("increase", "extend", "lengthen", "prolong")
            val shrink = has("decrease", "reduce", "shorten", "subtract", "take") ||
                (has("remove", "cut", "shave") && has("from", "off"))
            // "add 5 minutes [to the pasta timer]", "another 2 minutes": the length comes straight after
            // the word. "add a 5 minute timer" and "add a timer for 5 minutes" start one.
            val lead = t.indexOfFirst { it == "add" || it == "another" || it == "plus" }
            val straight = lead >= 0 && amount.from >= lead && !asTimer(amount) &&
                (lead + 1 until amount.from).all { t[it] in setOf("a", "an", "another", "the", "me", "it") }
            if (shrink && !grow) return Ask(Verb.ADD, -secs(amount), name, other)
            if (grow || straight || (more && !startVerb && !asTimer(amount))) return Ask(Verb.ADD, secs(amount), name, other)
        }
        if (has("pause", "hold", "freeze")) return Ask(Verb.PAUSE, 0, name, secs(first))
        if (has("resume", "continue", "unpause")) return Ask(Verb.RESUME, 0, name, secs(first))
        if (has("cancel", "stop", "delete", "remove", "clear", "kill", "end", "dismiss", "silence", "quiet", "nevermind", "forget", "scrap")) {
            val everything = has("all", "every", "everything", "both") || ("timers" in t && name.isEmpty() && first == null)
            return if (everything) Ask(Verb.CANCEL_ALL) else Ask(Verb.CANCEL, 0, name, secs(first))
        }
        val asking = has("status", "left", "remaining", "remain", "remains", "check", "list", "running", "active") ||
            (has("how", "what", "whats", "when", "which", "any", "is", "are", "do", "does", "tell", "show") &&
                (first == null || has("long", "much", "many")) && !startVerb)
        if (asking) return Ask(Verb.STATUS, 0, name, secs(first))
        if (first != null) return Ask(Verb.START, secs(first), name)
        if (startVerb || t.any { it in TIMER }) return Ask(Verb.START, 0, name)      // no length: start() asks for one
        return Ask(Verb.UNKNOWN)
    }

    /** "1 hour and 30 minutes", "45 seconds"; with [singular], the way a timer is named: "5 minute". */
    fun say(seconds: Long, singular: Boolean = false): String {
        val s = abs(seconds)
        val parts = ArrayList<String>()
        fun unit(n: Long, word: String) { if (n > 0) parts += "$n $word" + if (n == 1L || singular) "" else "s" }
        unit(s / 3600, "hour"); unit(s % 3600 / 60, "minute"); unit(s % 60, "second")
        return when (parts.size) {
            0 -> if (singular) "0 second" else "0 seconds"
            1 -> parts[0]
            else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        }
    }

    /** Time left, as you would say it: to the second under ten minutes, to the minute above. */
    fun sayLeft(ms: Long): String {
        val s = (ms + 999) / 1000
        return say(if (s >= 600) (s + 30) / 60 * 60 else s)
    }

    /** "4:32", "1:05:00"; rounds up, so a timer shows 0:01 until it is over. */
    fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) + 999) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    // ---------------------------------------------------------------- reading the words

    /** Lower-case words, with numbers as digits: "Twenty-five minutes, please." -> [25, minutes, please]. */
    private fun tokens(text: String): List<String> {
        val words = text.lowercase()
            .replace("\u00BD", " and a half ").replace("'", "").replace("\u2019", "")
            .replace(Regex("""[^a-z0-9.]+"""), " ")
            .replace(Regex("""(?<![0-9])\.|\.(?![0-9])"""), " ")
            .replace(Regex("""\ba couple( of)?\b"""), "2").replace(Regex("""\ba few\b"""), "3")
            .replace("never mind", "nevermind").replace("un pause", "unpause")
            .replace(Regex("""\b(turn|shut|switch) off\b"""), "cancel").replace("get rid of", "cancel")
            .trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        var acc = -1
        fun flush() { if (acc >= 0) out += acc.toString(); acc = -1 }
        for ((i, w) in words.withIndex()) {
            // "one hundred and twenty"
            if (w == "and" && acc >= 100 && acc % 100 == 0 && words.getOrNull(i + 1).let { it in ONES || it in TENS }) continue
            val one = ONES.indexOf(w)
            val ten = TENS.indexOf(w)
            when {
                ten >= 0 -> { if (acc >= 0 && !(acc >= 100 && acc % 100 == 0)) flush(); acc = acc.coerceAtLeast(0) + (ten + 2) * 10 }
                one >= 0 -> {
                    val joins = acc >= 0 && one in 1..9 && (acc % 100 >= 20 && acc % 10 == 0) || (acc >= 100 && acc % 100 == 0)
                    if (!joins) flush()
                    acc = acc.coerceAtLeast(0) + one
                }
                w == "hundred" && acc in 1..9 -> acc *= 100
                w == "hundred" && acc < 0 && out.lastOrNull() == "a" -> { out.removeAt(out.size - 1); acc = 100 }
                else -> { flush(); out += w }
            }
        }
        flush()
        return out
    }

    private fun unit(w: String?): Int = when (w) {
        "hour", "hours", "hr", "hrs" -> 3600
        "minute", "minutes", "min", "mins" -> 60
        "second", "seconds", "sec", "secs" -> 1
        else -> 0
    }

    /** Every length of time in [t], with where it sits. "1 hour and 30 minutes" is one length. */
    private fun durations(t: List<String>): List<Span> {
        val out = ArrayList<Span>()
        var i = 0
        while (i < t.size) {
            var span: Span = part(t, i) ?: run { i++; null } ?: continue
            while (true) {                                                       // "... and 30 minutes", "... 10 seconds"
                val next = part(t, span.to) ?: (if (t.getOrNull(span.to) == "and") part(t, span.to + 1) else null) ?: break
                span = Span(span.seconds + next.seconds, span.from, next.to)
            }
            out += span
            i = span.to
        }
        return out
    }

    /** One number with its unit starting at [i]: "5 minutes", "an hour and a half", "2 and a half hours", "half an hour". */
    private fun part(t: List<String>, i: Int): Span? {
        fun at(k: Int) = t.getOrNull(k)
        /** Skips "of" and "a"/"an" between a fraction and its unit: "half an hour", "a quarter of an hour". */
        fun unitAfter(k: Int): Pair<Int, Int>? {
            var j = k
            if (at(j) == "of") j++
            if (at(j) == "a" || at(j) == "an") j++
            val u = unit(at(j))
            return if (u > 0) u to j + 1 else null
        }
        val word = at(i) ?: return null
        val n = word.toDoubleOrNull() ?: if (word == "a" || word == "an" || word == "another") 1.0 else null
        val k = if (n != null) i + 1 else i
        val count = n ?: 1.0
        if (n != null && unit(at(k)) > 0) {                                     // "5 minutes", "an hour"
            val u = unit(at(k))
            var to = k + 1
            var seconds = count * u
            val half = if (at(to) == "and" && at(to + 1) == "a" && at(to + 2) == "half") to + 3
                       else if (at(to) == "and" && at(to + 1) == "half") to + 2 else -1
            if (half > 0 && unitAfter(half) == null) { seconds += 0.5 * u; to = half }     // "an hour and a half"
            return Span(seconds, i, to)
        }
        if (word.toDoubleOrNull() != null && at(k) == "and") {       // "2 and a half hours"
            val h = if (at(k + 1) == "a" && at(k + 2) == "half") k + 3 else if (at(k + 1) == "half") k + 2 else -1
            if (h > 0) unit(at(h)).takeIf { it > 0 }?.let { return Span((count + 0.5) * it, i, h + 1) }
        }
        if (at(k) == "half") unitAfter(k + 1)?.let { (u, to) -> return Span(count * 0.5 * u, i, to) }
        if (at(k) == "quarter" || at(k) == "quarters") unitAfter(k + 1)?.let { (u, to) -> return Span(count * 0.25 * u, i, to) }
        return null
    }
}

/**
 * The sound of a timer that is done: three short beeps and a pause, over and over. It plays on the
 * media stream, the one the speaker cap applies to (see [Volume]), ducks whatever else is playing,
 * and raises the volume to [Config.timerVolume] percent while it rings if it was lower.
 * Silent during a video call. Main thread only.
 */
private object TimerAlarm {
    private const val TAG = "CounterHome"
    private const val RATE = 44100
    private var track: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var restoreVolume: Int? = null
    private val handler = Handler(Looper.getMainLooper())
    private val unhush = Runnable { try { track?.play() } catch (_: Exception) { } }

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun start(ctx: Context) {
        if (track != null || Calls.inCall(ctx)) return
        try {
            val cfg = Config(ctx)
            val pcm = pattern()
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            t.write(pcm, 0, pcm.size)
            t.setLoopPoints(0, pcm.size, -1)
            val am = ctx.getSystemService(AudioManager::class.java)
            focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
                .also { am.requestAudioFocus(it) }
            val floor = cfg.timerVolume
            val now = Volume.percent(ctx)
            if (floor > 0 && now < floor) { restoreVolume = now; Volume.set(ctx, cfg, floor) }
            t.play()
            track = t
        } catch (e: Exception) {
            Log.w(TAG, "timer alarm: ${e.message}")
            stop(ctx)
        }
    }

    fun stop(ctx: Context) {
        handler.removeCallbacks(unhush)
        try { track?.let { it.pause(); it.release() } } catch (_: Exception) { }
        track = null
        try {
            focus?.let { ctx.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
            restoreVolume?.let { Volume.set(ctx, Config(ctx), it) }
        } catch (_: Exception) { }
        focus = null
        restoreVolume = null
    }

    /** Quiet for [ms], then on again if it is still ringing. */
    fun hush(ms: Long) {
        val t = track ?: return
        try { t.pause() } catch (_: Exception) { }
        handler.removeCallbacks(unhush)
        handler.postDelayed(unhush, ms)
    }

    /** 1.5 seconds: beep, beep, beep, rest. A high A with a soft edge, so it carries without being harsh. */
    private fun pattern(): ShortArray {
        val out = ShortArray(RATE * 3 / 2)
        val beep = RATE * 120 / 1000
        val gap = RATE * 110 / 1000
        val fade = RATE * 8 / 1000
        for (b in 0 until 3) {
            val at = b * (beep + gap)
            for (i in 0 until beep) {
                val env = min(1.0, min(i, beep - i).toDouble() / fade)
                val x = 2 * PI * i / RATE
                out[at + i] = ((sin(x * 1760) * 0.75 + sin(x * 3520) * 0.15) * env * 0.8 * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return out
    }
}

/**
 * Timers on the screen: a pill for each one at the top, over the dashboard, the conversation page
 * and the sleep screen; and when one is done, a white page that says so until someone taps Stop.
 * Touches that land on neither go through to what is underneath.
 */
class TimerLayer(ctx: Context) : FrameLayout(ctx) {

    private val handler = Handler(Looper.getMainLooper())
    private val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
    private val pills = HashMap<Int, Pill>()
    private val ringTitle = text(34f, MUTED)
    private val ringBig = text(112f, INK).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val ringSince = text(24f, MUTED).apply { fontFeatureSettings = "tnum" }
    private val ring = LinearLayout(ctx)
    private var pulse: ObjectAnimator? = null
    private val tick = object : Runnable {
        override fun run() { sync() }
    }

    private class Pill(val view: View, val name: TextView, val time: TextView)

    init {
        addView(bar, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(22) })

        ring.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            isClickable = true                          // nothing underneath is touched while it rings
            visibility = View.GONE
            ringBig.text = "Time\u2019s up"
            addView(ringTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(ringBig, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(6) })
            addView(ringSince, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            val buttons = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(button("+1 minute", filled = false) { Timers.snooze(60) },
                    LinearLayout.LayoutParams(dp(250), dp(92)).apply { rightMargin = dp(24) })
                addView(button("Stop", filled = true) { Timers.dismiss() }, LinearLayout.LayoutParams(dp(330), dp(92)))
            }
            addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(56) })
        }
        addView(ring, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    /** Draws the timers as they are now, and keeps the clocks moving while there are any. */
    fun sync() {
        handler.removeCallbacks(tick)
        val list = Timers.list()
        val running = list.filter { !it.ringing }
        val rung = list.filter { it.ringing }

        (pills.keys - running.map { it.id }.toSet()).forEach { id -> pills.remove(id)?.let { bar.removeView(it.view) } }
        for (s in running) {
            val p = pills.getOrPut(s.id) { pill(s.id).also { bar.addView(it.view, LinearLayout.LayoutParams(WRAP_CONTENT, dp(58)).apply { leftMargin = dp(7); rightMargin = dp(7) }) } }
            p.name.text = s.name
            p.name.visibility = if (s.name.isEmpty()) View.GONE else View.VISIBLE
            p.time.text = TimerWords.clock(s.leftMs) + if (s.paused) "  paused" else ""
            p.time.setTextColor(if (s.paused) DIM else Color.WHITE)
        }

        if (rung.isNotEmpty()) {
            if (ring.visibility != View.VISIBLE) {
                ring.visibility = View.VISIBLE
                pulse = ObjectAnimator.ofFloat(ringBig, "alpha", 1f, 0.3f).apply {
                    duration = 700; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
                }
            }
            val names = rung.map { it.name }.filter { it.isNotEmpty() }
            ringTitle.text = when {
                names.isEmpty() -> if (rung.size > 1) "${rung.size} timers" else TimerWords.say(rung[0].totalMs / 1000, singular = true) + " timer"
                else -> names.joinToString(" and ")
            }
            ringSince.text = "ended " + TimerWords.clock(rung.maxOf { it.overMs } - 999) + " ago"
        } else if (ring.visibility == View.VISIBLE) {
            ring.visibility = View.GONE
            pulse?.cancel(); pulse = null
            ringBig.alpha = 1f
        }
        if (list.isNotEmpty() && isAttachedToWindow) handler.postDelayed(tick, 250)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); sync() }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        pulse?.cancel()
        super.onDetachedFromWindow()
    }

    private fun pill(id: Int): Pill {
        val name = text(20f, DIM)
        val time = text(26f, Color.WHITE).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"                 // digits of one width, so the pill doesn't twitch
        }
        val x = text(20f, DIM).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            contentDescription = "Cancel this timer"
            setOnClickListener { Timers.cancelId(id) }
        }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true                           // a touch on the pill is not a touch on the dashboard
            setPadding(dp(24), 0, dp(4), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(29).toFloat()
                setColor(Color.parseColor("#F01A222C"))
                setStroke(dp(1), Color.parseColor("#8016A3C9"))
            }
            elevation = dp(6).toFloat()
            addView(name, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(12) })
            addView(time, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(x, LinearLayout.LayoutParams(dp(54), MATCH_PARENT))
        }
        return Pill(view, name, time)
    }

    private fun button(label: String, filled: Boolean, action: () -> Unit) = text(30f, if (filled) Color.WHITE else INK).apply {
        text = label
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = GradientDrawable().apply {
            cornerRadius = dp(46).toFloat()
            if (filled) setColor(ACCENT) else { setColor(Color.WHITE); setStroke(dp(2), HAIRLINE) }
        }
        setOnClickListener { action() }
    }

    private fun text(size: Float, color: Int) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
        maxLines = 1
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        val INK = Color.parseColor("#1C1C1E")
        val MUTED = Color.parseColor("#8E8E93")
        val HAIRLINE = Color.parseColor("#D1D1D6")
        val ACCENT = Color.parseColor("#0A84A8")
        val DIM = Color.parseColor("#9AA4AE")
    }
}
