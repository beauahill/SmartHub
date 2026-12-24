package com.counterdisplay.launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hands-free voice: the tablet as an Assist satellite.
 *
 * While running, the microphone is streamed over Home Assistant's websocket into an Assist pipeline
 * that starts at the wake-word stage. Home Assistant does everything else: it listens for the wake
 * word ("Hey Jarvis", with the openWakeWord add-on), turns the speech into text, runs the request
 * and answers with speech, which this plays through the tablet speaker. One pipeline run handles
 * one request, so the loop simply starts another run when one ends.
 *
 * The wake word model fires on a television or a chat now and then. So a detection is checked before
 * anyone notices it: the last few seconds of sound go through speech-to-text, and unless the words
 * include the wake word ([WakeCheck]) the run is dropped without a chime or a page. The request is
 * already being recorded meanwhile, so nothing said right after the wake word is lost.
 *
 * Runs are tied into conversations. When the answer is a question ("Which lights?"), the next run
 * skips the wake word and listens straight away, so the reply needs no second "Hey Jarvis". And a
 * request made within a few minutes of the last one continues the same conversation, so the agent
 * remembers what was just said ("and the porch light too").
 *
 * Audio only leaves the tablet while [running]; the dock shows a MIC dot the whole time.
 */
object VoiceSatellite {
    private const val TAG = "CounterHome"
    private const val SAMPLE_RATE = 16_000
    private const val CHUNK_SAMPLES = 1024                       // 64 ms per frame
    private const val WAKE_TIMEOUT_S = 3600                      // one pipeline run listens this long
    private const val CHECK_SECONDS = 3                          // sound before the detection that is checked for the wake word
    private const val CHECK_TIMEOUT_MS = 3_000L                  // no verdict by then: take the wake word as real
    private const val MAX_FOLLOW_UPS = 3                         // questions in a row answered without the wake word

    sealed class Event {
        object Started : Event()
        object Stopped : Event()
        object WakeWord : Event()                                // heard the wake word (or asked a question), now listening
        object Quiet : Event()                                   // listened and nobody spoke
        data class Heard(val text: String) : Event()             // what speech-to-text understood
        data class Reply(val text: String) : Event()             // what Assist answered
        data class Error(val message: String) : Event()
    }

    @Volatile var running = false; private set
    @Volatile var phase = "off"; private set                     // off, connecting, idle, checking, listening, thinking, speaking
    @Volatile var lastError: String? = null; private set
    @Volatile var lastHeard: String? = null; private set
    @Volatile var lastReply: String? = null; private set
    @Volatile var wakes = 0; private set                         // wake words acted on since the app started
    @Volatile var falseWakes = 0; private set                    // and the ones the check threw out
    @Volatile var lastFalseWake: String? = null; private set     // what was really said the last time
    @Volatile var onEvent: ((Event) -> Unit)? = null

    private var thread: Thread? = null
    private val stop = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null

    fun hasPermission(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Starts the listening loop. Returns an error message, or null when it started (or was already running). */
    @Synchronized
    fun start(ctx: Context, cfg: Config): String? {
        if (running) return null
        if (!cfg.voiceEnabled) return "voice is turned off in Counter Home settings"
        if (cfg.haToken.isEmpty()) return "no Home Assistant token in Counter Home settings"
        if (!hasPermission(ctx)) return "microphone permission not granted"
        stop.set(false)
        running = true
        lastError = null
        val app = ctx.applicationContext
        thread = Thread({ loop(app, cfg) }, "counter-voice").apply { start() }
        onEvent?.invoke(Event.Started)
        return null
    }

    @Synchronized
    fun stop() {
        if (!running) return
        stop.set(true)
        try { socket?.close() } catch (_: Exception) { }
        thread?.interrupt()
        thread = null
        running = false
        phase = "off"
        onEvent?.invoke(Event.Stopped)
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("running", running)
        .put("phase", phase)
        .put("level", if (running) level else 0)
        .put("lastHeard", lastHeard ?: "")
        .put("lastReply", lastReply ?: "")
        .put("wakes", wakes)
        .put("falseWakes", falseWakes)
        .put("lastFalseWake", lastFalseWake ?: "")
        .put("error", lastError ?: "")

    // ---------------------------------------------------------------- the loop

    private fun loop(ctx: Context, cfg: Config) {
        var backoffMs = 2_000L
        while (!stop.get()) {
            val startedAt = SystemClock.uptimeMillis()
            try {
                phase = "connecting"
                runOnce(ctx, cfg)
                backoffMs = 2_000L
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (stop.get()) break
                lastError = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "voice: $lastError")
                onEvent?.invoke(Event.Error(lastError!!))
                phase = "connecting"
                // It had been working for a while: a one-off, not an outage, so don't wait longer each time.
                if (SystemClock.uptimeMillis() - startedAt > 60_000L) backoffMs = 2_000L
                try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        }
        running = false
        phase = "off"
    }

    /** One websocket session: authenticate, then pipeline runs back to back until stopped. */
    private fun runOnce(ctx: Context, cfg: Config) {
        val ws = Ws.connect(cfg, cfg.haBase().replaceFirst("http", "ws") + "/api/websocket")
        socket = ws.socket
        try {
            // auth
            val hello = JSONObject(ws.readText())
            if (hello.optString("type") != "auth_required") throw IOException("unexpected hello ${hello.optString("type")}")
            ws.sendText(JSONObject().put("type", "auth").put("access_token", cfg.haToken).toString())
            val auth = JSONObject(ws.readText())
            if (auth.optString("type") != "auth_ok") throw IOException("Home Assistant rejected the token")

            var carry: Carry? = null
            while (!stop.get()) {
                carry = runPipeline(ctx, cfg, ws, carry)
            }
        } finally {
            socket = null
            ws.close()
        }
    }

    /**
     * What one run hands to the next: the conversation to continue, whether to listen for the reply
     * right away (the answer was a question) and how many such questions came in a row.
     */
    private class Carry(val conversationId: String, val listenNow: Boolean, val followUps: Int)

    /**
     * One pipeline run: one request and its answer. With [carry] the run continues that conversation,
     * and when it says to listen now, the run starts at speech-to-text instead of the wake word.
     * Returns what the next run should carry on with, or null to start afresh.
     */
    private fun runPipeline(ctx: Context, cfg: Config, ws: Ws, carry: Carry?): Carry? {
        val followUp = carry?.listenNow == true
        val input = JSONObject().put("sample_rate", SAMPLE_RATE)
        // Without "timeout" Home Assistant gives up on the wake word after 3 seconds of silence. The
        // run as a whole still ends after Home Assistant's 5 minutes, and the loop starts the next one;
        // that is also how long a conversation is carried into the next request.
        if (!followUp) input.put("timeout", WAKE_TIMEOUT_S)
        val req = JSONObject()
            .put("type", "assist_pipeline/run")
            .put("start_stage", if (followUp) "stt" else "wake_word").put("end_stage", "tts")
            .put("input", input)
        if (cfg.voicePipeline.isNotEmpty()) req.put("pipeline", cfg.voicePipeline)
        if (carry != null) req.put("conversation_id", carry.conversationId)
        val id = ws.command(req)

        var handlerId = -1
        var recorder: AudioRecord? = null
        var audioThread: Thread? = null
        val streaming = AtomicBoolean(false)
        var ttsUrl: String? = null
        var detected = false
        var conversationId: String? = null
        var asked = false                                        // the answer is a question: listen for the reply
        var quiet = false                                        // nobody spoke
        var ended = false                                        // Home Assistant is done with this run
        val startedAt = SystemClock.uptimeMillis()

        // While a wake word is being checked, what the run reports is held back: it is shown when
        // the wake word turns out real and forgotten when it doesn't.
        val recent = if (!followUp && cfg.voiceWakeCheck) Recent(CHECK_SECONDS * SAMPLE_RATE * 2) else null
        var check: WakeCheck? = null
        val held = ArrayList<() -> Unit>()
        fun tell(report: () -> Unit) { if (check != null) held.add(report) else report() }
        fun awake() {
            detected = true
            wakes++
            if (phase != "thinking") { phase = "listening"; chime(ctx) }     // else the request is already in
            onEvent?.invoke(Event.WakeWord)
        }
        try {
            while (!stop.get()) {
                if (ended && check == null) {
                    if (quiet) {
                        // Nobody spoke after the wake word or after a question. The conversation
                        // stays open for the next request; the wake word is needed again.
                        Log.i(TAG, "voice: nothing heard")
                        onEvent?.invoke(Event.Quiet)
                        return carry?.let { Carry(it.conversationId, false, 0) }
                    }
                    if (detected) {
                        ttsUrl?.takeIf { it.isNotEmpty() }?.let { speak(ctx, cfg, it) }
                        val cid = conversationId ?: return null
                        // A few questions in a row at most, so a television in the room
                        // can't keep a conversation going by itself.
                        val followUps = if (followUp) carry!!.followUps + 1 else 0
                        val listen = asked && cfg.voiceFollowUp && followUps < MAX_FOLLOW_UPS
                        return Carry(cid, listen, followUps)
                    }
                    // A run that dies within seconds means the wake-word service is down;
                    // don't hammer Home Assistant with new runs.
                    if (SystemClock.uptimeMillis() - startedAt < 5_000) Thread.sleep(3_000)
                    return null
                }
                val msg = JSONObject(ws.readText())
                check?.let { c ->
                    val real = c.verdict(msg) ?: return@let
                    c.close()
                    check = null
                    if (!real) {
                        falseWakes++
                        lastFalseWake = c.heard
                        Log.i(TAG, "voice: not the wake word, heard \"${c.heard}\"")
                        streaming.set(false)
                        if (!ended) ws.command(JSONObject().put("type", "unsubscribe_events").put("subscription", id))
                        return carry?.let { Carry(it.conversationId, false, 0) }
                    }
                    awake()
                    held.forEach { it() }
                    held.clear()
                }
                if (msg.optInt("id", -1) != id) continue
                when (msg.optString("type")) {
                    "result" -> if (!msg.optBoolean("success")) {
                        throw IOException("pipeline refused: " + msg.optJSONObject("error")?.optString("message"))
                    }
                    "event" -> {
                        val ev = msg.getJSONObject("event")
                        val data = ev.optJSONObject("data") ?: JSONObject()
                        when (ev.optString("type")) {
                            "run-start" -> {
                                handlerId = data.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                                if (handlerId < 0) throw IOException("pipeline gave no audio handler")
                                phase = "idle"
                                recorder = openRecorder()
                                streaming.set(true)
                                val rec = recorder!!; val hid = handlerId
                                audioThread = Thread({ pump(rec, ws, hid, streaming, recent) }, "counter-mic").apply { start() }
                                if (followUp) {                      // no wake word in this run: it listens from the start
                                    detected = true
                                    phase = "listening"
                                    chime(ctx)
                                    onEvent?.invoke(Event.WakeWord)
                                }
                            }
                            "wake_word-end" -> {
                                // An empty output means the wake-word stream ended without a detection
                                // (the add-on restarted, say); the run ends and the loop starts another.
                                val out = data.optJSONObject("wake_word_output")
                                if (out != null && out.has("wake_word_id")) {
                                    val word = out.optString("wake_word_id")
                                    Log.i(TAG, "voice: wake word $word")
                                    // Not over a ringing timer: speech-to-text may only hear the
                                    // alarm, and the wake word is what quiets it.
                                    if (recent != null && WakeCheck.knows(word) && !Timers.ringing) {
                                        phase = "checking"
                                        check = WakeCheck(ws, cfg, word, recent.snapshot())
                                    } else awake()
                                }
                            }
                            "stt-end" -> {
                                streaming.set(false)                 // Home Assistant has what it needs
                                phase = "thinking"
                                val text = data.optJSONObject("stt_output")?.optString("text") ?: ""
                                tell {
                                    lastHeard = text
                                    Log.i(TAG, "voice: heard \"$text\"")
                                    onEvent?.invoke(Event.Heard(text))
                                }
                            }
                            "intent-end" -> {
                                val out = data.optJSONObject("intent_output")
                                conversationId = out?.optString("conversation_id")?.takeIf { it.isNotEmpty() && it != "null" }
                                asked = out?.optBoolean("continue_conversation", false) ?: false
                                val speech = out?.optJSONObject("response")
                                    ?.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech") ?: ""
                                tell {
                                    lastReply = speech
                                    Log.i(TAG, "voice: reply \"$speech\"")
                                    onEvent?.invoke(Event.Reply(speech))
                                }
                            }
                            "tts-end" -> ttsUrl = data.optJSONObject("tts_output")?.optString("url")
                            "error" -> {
                                val code = data.optString("code")
                                // The wake-word stage times out after a few minutes of silence by design.
                                if (code == "wake-word-timeout") return null
                                if (code == "stt-no-text-recognized") {
                                    streaming.set(false)
                                    quiet = true
                                    ended = true
                                    continue
                                }
                                throw IOException("$code: ${data.optString("message")}")
                            }
                            "run-end" -> {
                                streaming.set(false)
                                ended = true
                            }
                        }
                    }
                }
            }
            return null
        } finally {
            check?.close()
            streaming.set(false)
            audioThread?.join(1500)
            try { recorder?.stop() } catch (_: Exception) { }
            recorder?.release()
            if (!stop.get()) phase = "idle"
        }
    }

    // ---------------------------------------------------------------- audio

    private fun openRecorder(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, (min * 4).coerceAtLeast(CHUNK_SAMPLES * 2 * 4))
        } catch (e: SecurityException) { throw IOException("microphone permission not granted") }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IOException("microphone unavailable") }
        rec.startRecording()
        return rec
    }

    /** The last [size] bytes of microphone sound, for [WakeCheck]. */
    private class Recent(private val size: Int) {
        private val ring = ByteArray(size)
        private var end = 0
        private var filled = 0

        @Synchronized fun add(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) { ring[end] = b[i]; end = (end + 1) % size }
            filled = (filled + len).coerceAtMost(size)
        }

        @Synchronized fun snapshot(): ByteArray {
            val out = ByteArray(filled)
            val start = (end - filled + size) % size
            for (i in out.indices) out[i] = ring[(start + i) % size]
            return out
        }
    }

    /**
     * Second opinion on a wake word: a short speech-to-text run over the sound that set it off, next
     * to the request's own run on the same websocket. When it can't tell (Home Assistant refuses,
     * speech-to-text fails or takes too long) the wake word counts as real, so trouble here never
     * makes the hub deaf.
     */
    private class WakeCheck(private val ws: Ws, cfg: Config, private val word: String, private val sound: ByteArray) {
        var heard = ""; private set
        @Volatile private var expired = false
        private val id: Int
        private val timer: Thread

        init {
            val req = JSONObject().put("type", "assist_pipeline/run").put("start_stage", "stt").put("end_stage", "stt")
                .put("input", JSONObject().put("sample_rate", SAMPLE_RATE).put("no_vad", true))      // the clip ends by itself
            if (cfg.voicePipeline.isNotEmpty()) req.put("pipeline", cfg.voicePipeline)
            id = ws.command(req)
            // The loop sits in readText(); cancelling the run makes Home Assistant answer, which wakes it.
            timer = Thread({
                try {
                    Thread.sleep(CHECK_TIMEOUT_MS)
                    expired = true
                    ws.command(JSONObject().put("type", "unsubscribe_events").put("subscription", id))
                } catch (_: Exception) { }
            }, "counter-wake-check").apply { isDaemon = true; start() }
        }

        /** Looks at one message from Home Assistant: true or false once it is known, null until then. */
        fun verdict(msg: JSONObject): Boolean? {
            if (expired) { Log.w(TAG, "voice: wake word check took too long"); return true }
            if (msg.optInt("id", -1) != id) return null
            if (msg.optString("type") == "result") return if (msg.optBoolean("success")) null else true
            val ev = msg.optJSONObject("event") ?: return null
            val data = ev.optJSONObject("data") ?: JSONObject()
            return when (ev.optString("type")) {
                "run-start" -> {
                    val hid = data.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                    if (hid < 0) true else { send(hid); null }
                }
                "stt-end" -> {
                    heard = data.optJSONObject("stt_output")?.optString("text") ?: ""
                    saidIn(heard, word)
                }
                "error" -> data.optString("code") != "stt-no-text-recognized"    // no words at all: a noise
                "run-end" -> true
                else -> null
            }
        }

        fun close() = timer.interrupt()

        /** The clip, a little silence so the last word is not cut off, and the empty frame that ends it. */
        private fun send(handlerId: Int) {
            val all = sound + ByteArray(SAMPLE_RATE * 2 * 3 / 10)
            val buf = ByteArray(1 + CHUNK_SAMPLES * 2)
            buf[0] = handlerId.toByte()
            var at = 0
            while (at < all.size) {
                val n = minOf(CHUNK_SAMPLES * 2, all.size - at)
                System.arraycopy(all, at, buf, 1, n)
                ws.sendBinary(buf, 1 + n)
                at += n
            }
            ws.sendBinary(buf, 1)
        }

        companion object {
            /** Names speech-to-text knows how to spell. Others ("nabu", one of your own) can't be checked this way. */
            private val NAMES = listOf("jarvis", "alexa")

            private fun nameIn(word: String) = NAMES.firstOrNull { word.lowercase().contains(it) }

            fun knows(word: String) = nameIn(word) != null

            /** Whether [text] has the name in [word], allowing for near misses: "Jervis", "Charvis", "jar vis". */
            fun saidIn(text: String, word: String): Boolean {
                val name = nameIn(word) ?: return true
                val words = text.lowercase().replace("'", "").replace("\u2019", "")
                    .split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
                // Two words run together have to come closer: "car is" is no Jarvis.
                return words.any {
                    it.contains(name) || (it.length >= name.length - 1 && distance(it, name) <= 2) ||
                        (name == "jarvis" && it == "travis")
                } || words.zipWithNext { a, b -> a + b }.any { distance(it, name) <= 1 }
            }

            /** Edits (a letter added, dropped or changed) between two words. */
            private fun distance(a: String, b: String): Int {
                var row = IntArray(b.length + 1) { it }
                for (i in 1..a.length) {
                    val next = IntArray(b.length + 1)
                    next[0] = i
                    for (j in 1..b.length) {
                        next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                    }
                    row = next
                }
                return row[b.length]
            }
        }
    }

    /** For tests: whether the check would take [text] for the wake word. */
    internal fun isWakeWord(text: String, word: String) = WakeCheck.saidIn(text, word)

    /** Reads PCM from the microphone and sends it as binary frames: one handler-id byte, then samples. */
    private fun pump(rec: AudioRecord, ws: Ws, handlerId: Int, streaming: AtomicBoolean, recent: Recent?) {
        val buf = ByteArray(1 + CHUNK_SAMPLES * 2)
        buf[0] = handlerId.toByte()
        try {
            while (streaming.get() && !stop.get()) {
                val n = rec.read(buf, 1, CHUNK_SAMPLES * 2)
                if (n <= 0) { Thread.sleep(20); continue }
                measure(buf, 1, n)
                recent?.add(buf, 1, n)
                ws.sendBinary(buf, 1 + n)
            }
        } catch (e: Exception) {
            if (streaming.get() && !stop.get()) Log.w(TAG, "mic stream ended: ${e.message}")
        }
    }

    /** Microphone level for /status: the loudest 64 ms chunk of the last second, 0-100 (RMS, dB scale). */
    @Volatile var level = 0; private set
    private var peak = 0.0
    private var peakAt = 0L

    private fun measure(buf: ByteArray, off: Int, len: Int) {
        var sum = 0.0
        var i = off
        while (i + 1 < off + len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toDouble()
            sum += s * s; i += 2
        }
        val rms = Math.sqrt(sum / (len / 2).coerceAtLeast(1))
        val db = if (rms < 1) -96.0 else 20 * Math.log10(rms / 32768.0)      // -96..0 dBFS
        val now = SystemClock.uptimeMillis()
        if (db > peak || now - peakAt > 1000) { peak = db; peakAt = now }
        level = ((peak + 96) / 96 * 100).toInt().coerceIn(0, 100)
    }

    private fun chime(ctx: Context) {
        try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 70).apply {
                startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                android.os.Handler(ctx.mainLooper).postDelayed({ release() }, 400)
            }
        } catch (_: Exception) { }
    }

    /** Downloads the answer (so the certificate rule applies) and plays it, ducking other audio. */
    private fun speak(ctx: Context, cfg: Config, url: String) {
        phase = "speaking"
        val am = ctx.getSystemService(AudioManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs).build()
        var file: File? = null
        try {
            val full = if (url.startsWith("http")) url else cfg.haBase() + url
            val bytes = Net.fetch(cfg, full, maxBytes = 8 shl 20)
            file = File.createTempFile("tts", ".audio", ctx.cacheDir).apply { writeBytes(bytes) }
            am.requestAudioFocus(focus)
            val done = CountDownLatch(1)
            val mp = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(file.absolutePath)
                setOnCompletionListener { done.countDown() }
                setOnErrorListener { _, _, _ -> done.countDown(); true }
                prepare()
                start()
            }
            done.await(30, TimeUnit.SECONDS)
            mp.release()
        } catch (e: Exception) {
            Log.w(TAG, "tts playback: ${e.message}")
        } finally {
            am.abandonAudioFocusRequest(focus)
            file?.delete()
            if (!stop.get()) phase = "idle"
        }
    }

    // ---------------------------------------------------------------- websocket

    /** Just enough of RFC 6455 for Home Assistant: text and binary frames, ping/pong, close. */
    class Ws private constructor(val socket: Socket, private val input: DataInputStream, private val output: OutputStream) {
        private val rnd = SecureRandom()
        private var lastId = 0

        /** Sends a command under the next id, which Home Assistant wants ever higher, and returns that id. */
        @Synchronized
        fun command(o: JSONObject): Int {
            val id = ++lastId
            sendText(o.put("id", id).toString())
            return id
        }

        fun sendText(s: String) = send(0x1, s.toByteArray(Charsets.UTF_8), s.length.let { s.toByteArray(Charsets.UTF_8).size })
        fun sendBinary(b: ByteArray, len: Int) = send(0x2, b, len)

        @Synchronized
        private fun send(opcode: Int, payload: ByteArray, len: Int) {
            val head = java.io.ByteArrayOutputStream()
            head.write(0x80 or opcode)
            when {
                len < 126 -> head.write(0x80 or len)
                len < 65536 -> { head.write(0x80 or 126); head.write(len shr 8); head.write(len and 0xFF) }
                else -> { head.write(0x80 or 127); for (i in 7 downTo 0) head.write(((len.toLong() shr (8 * i)) and 0xFF).toInt()) }
            }
            val mask = ByteArray(4).also { rnd.nextBytes(it) }
            head.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            output.write(head.toByteArray()); output.write(masked); output.flush()
        }

        /** Next text message (pings are answered, binary frames skipped). Throws when the socket closes. */
        fun readText(): String {
            val acc = java.io.ByteArrayOutputStream()
            while (true) {
                val b0 = input.readUnsignedByte(); val b1 = input.readUnsignedByte()
                val fin = b0 and 0x80 != 0; val op = b0 and 0x0F
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong()
                else if (len == 127L) len = input.readLong()
                if (len > 64L shl 20) throw IOException("frame too large")
                val mask = if (b1 and 0x80 != 0) ByteArray(4).also { input.readFully(it) } else null
                val data = ByteArray(len.toInt()).also { input.readFully(it) }
                mask?.let { for (i in data.indices) data[i] = (data[i].toInt() xor it[i and 3].toInt()).toByte() }
                when (op) {
                    0x8 -> throw IOException("websocket closed by Home Assistant")
                    0x9 -> send(0xA, data, data.size)
                    0xA, 0x2 -> Unit
                    0x1, 0x0 -> { acc.write(data); if (fin) return acc.toString("UTF-8") }
                }
            }
        }

        fun close() { try { send(0x8, ByteArray(0), 0) } catch (_: Exception) { }; try { socket.close() } catch (_: Exception) { } }

        companion object {
            fun connect(cfg: Config, url: String): Ws {
                val u = Uri.parse(url)
                val tls = u.scheme == "wss"
                val host = u.host ?: throw IOException("bad websocket url")
                val port = if (u.port > 0) u.port else if (tls) 443 else 80
                val sock = Net.socket(cfg, host, port, tls)
                sock.soTimeout = 0
                val out = sock.getOutputStream()
                val key = Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)
                out.write(("GET ${u.encodedPath} HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\n" +
                    "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray())
                out.flush()
                val input = DataInputStream(java.io.BufferedInputStream(sock.getInputStream()))
                val status = readLine(input)
                if (!status.contains(" 101 ")) throw IOException("websocket handshake failed: $status")
                while (readLine(input).isNotEmpty()) { /* headers */ }
                return Ws(sock, input, out)
            }

            private fun readLine(s: InputStream): String {
                val sb = StringBuilder()
                while (true) {
                    val c = s.read()
                    if (c < 0) throw IOException("connection closed during handshake")
                    if (c == '\n'.code) return sb.toString().trimEnd('\r')
                    sb.append(c.toChar())
                    if (sb.length > 8192) throw IOException("header too long")
                }
            }
        }
    }
}
