package com.counterdisplay.launcher

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** One button on the dock. Either opens an app by package, or runs a built-in action. */
data class Tile(
    val label: String,
    val pkg: String? = null,       // e.g. com.spotify.music
    val action: String? = null,    // "assist", "reload", "home"
    val color: String = "#2A3038", // tints the glyph; greys leave it white
    val icon: String? = null,      // glyph name, see Dock.kt; guessed from the tile when absent
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        pkg?.let { put("package", it) }
        action?.let { put("action", it) }
        put("color", color)
        icon?.let { put("icon", it) }
    }

    companion object {
        fun fromJson(o: JSONObject) = Tile(
            label = o.optString("label", "App"),
            pkg = o.optString("package").takeIf { it.isNotBlank() },
            action = o.optString("action").takeIf { it.isNotBlank() },
            color = o.optString("color", "#2A3038"),
            icon = o.optString("icon").takeIf { it.isNotBlank() },
        )
    }
}

/** All settings live in one SharedPreferences file and can also be pushed as JSON over the API. */
class Config(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("counter_home", Context.MODE_PRIVATE)

    init {
        if (!prefs.contains(KEY_TOKEN)) prefs.edit().putString(KEY_TOKEN, newToken()).apply()
    }

    var haUrl: String
        get() = prefs.getString(KEY_URL, DEFAULT_URL)!!
        set(v) = prefs.edit().putString(KEY_URL, v.trim()).apply()

    /**
     * Name on Home Assistant's TLS certificate, for loading an HTTPS dashboard by LAN IP.
     * Empty means certificate names are checked normally. See [Tls].
     */
    var haCertName: String
        get() = prefs.getString(KEY_CERT_NAME, "")!!
        set(v) = prefs.edit().putString(KEY_CERT_NAME, v.trim().lowercase()).apply()

    var port: Int
        get() = prefs.getInt(KEY_PORT, 2323)
        set(v) = prefs.edit().putInt(KEY_PORT, v).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "")!!
        set(v) = prefs.edit().putString(KEY_TOKEN, v.trim()).apply()

    var pin: String
        get() = prefs.getString(KEY_PIN, "2580")!!
        set(v) = prefs.edit().putString(KEY_PIN, v.trim()).apply()

    /** True once a token has been pushed by setup.sh; after that the intent route is ignored. */
    var provisioned: Boolean
        get() = prefs.getBoolean(KEY_PROVISIONED, false)
        set(v) = prefs.edit().putBoolean(KEY_PROVISIONED, v).apply()

    /** Pin the launcher with lock task mode when it is the device owner. */
    var kioskLock: Boolean
        get() = prefs.getBoolean(KEY_LOCK, true)
        set(v) = prefs.edit().putBoolean(KEY_LOCK, v).apply()

    /** Media volume cap in percent of the stream maximum (1-100). 100 means no cap. */
    var maxVolume: Int
        get() = prefs.getInt(KEY_MAX_VOLUME, DEFAULT_MAX_VOLUME)
        set(v) = prefs.edit().putInt(KEY_MAX_VOLUME, v.coerceIn(1, 100)).apply()

    /**
     * Master switch for the camera. Only the on-device settings screen (behind the PIN) can change it;
     * the API cannot, so a leaked token alone can't turn a camera on that the owner switched off.
     */
    var cameraAllowed: Boolean
        get() = prefs.getBoolean(KEY_CAM_ALLOWED, false)
        set(v) = prefs.edit().putBoolean(KEY_CAM_ALLOWED, v).apply()

    /** "front" (looks out through the bezel) or "back" (behind the tray, normally covered). */
    var cameraFacing: String
        get() = prefs.getString(KEY_CAM_FACING, "front")!!
        set(v) = prefs.edit().putString(KEY_CAM_FACING, if (v == "back") "back" else "front").apply()

    var cameraWidth: Int
        get() = prefs.getInt(KEY_CAM_WIDTH, 1280)
        set(v) = prefs.edit().putInt(KEY_CAM_WIDTH, v.coerceIn(320, 1920)).apply()

    var cameraFps: Int
        get() = prefs.getInt(KEY_CAM_FPS, 5)
        set(v) = prefs.edit().putInt(KEY_CAM_FPS, v.coerceIn(1, 15)).apply()

    var cameraQuality: Int
        get() = prefs.getInt(KEY_CAM_QUALITY, 70)
        set(v) = prefs.edit().putInt(KEY_CAM_QUALITY, v.coerceIn(30, 95)).apply()

    /** Degrees to rotate the picture, or -1 to follow the screen orientation. */
    var cameraRotation: Int
        get() = prefs.getInt(KEY_CAM_ROTATION, -1)
        set(v) = prefs.edit().putInt(KEY_CAM_ROTATION, if (v in setOf(0, 90, 180, 270)) v else -1).apply()

    /** Swipe in from the right edge, over any app, for a volume slider. See [VolumeOverlay]. */
    var edgeVolume: Boolean
        get() = prefs.getBoolean(KEY_EDGE_VOLUME, true)
        set(v) = prefs.edit().putBoolean(KEY_EDGE_VOLUME, v).apply()

    /**
     * Going back to the dashboard (Home tile, POST /home, coming back from an app) pauses whatever
     * plays, except [keepPlayingApps]. The sleep screen and waking the panel never do. See
     * [Media.pauseForHome].
     */
    var pauseMediaOnHome: Boolean
        get() = prefs.getBoolean(KEY_PAUSE_ON_HOME, true)
        set(v) = prefs.edit().putBoolean(KEY_PAUSE_ON_HOME, v).apply()

    /**
     * Music apps that play on when the dashboard comes back, so a sensor can be checked without
     * stopping the song. Video apps are left off the list and still pause.
     */
    var keepPlayingApps: List<String>
        get() = prefs.getString(KEY_KEEP_PLAYING, DEFAULT_KEEP_PLAYING)!!.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString(KEY_KEEP_PLAYING, v.joinToString(",")).apply()

    /**
     * Background players kept out of Android's cached-app freezer, so they can start playing while
     * the dashboard is in front (MassDroid answering a Spotify Connect cast). See [KeepAlive].
     */
    var keepAliveApps: List<String>
        get() = prefs.getString(KEY_KEEP_ALIVE, DEFAULT_KEEP_ALIVE)!!.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString(KEY_KEEP_ALIVE, v.joinToString(",")).apply()

    /** "right", "left" or "bottom". */
    var dockSide: String
        get() = prefs.getString(KEY_DOCK, "right")!!
        set(v) = prefs.edit().putString(KEY_DOCK, v).apply()

    /**
     * Hands-free voice: while the screen is on, the microphone streams to Home Assistant's Assist
     * pipeline, which listens for the wake word, understands the request and answers. Off until
     * someone turns it on, because it needs [haToken].
     */
    var voiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE, false)
        set(v) = prefs.edit().putBoolean(KEY_VOICE, v).apply()

    /**
     * When the voice answer is a question, listen for the reply straight away, without the wake word.
     * See [VoiceSatellite].
     */
    var voiceFollowUp: Boolean
        get() = prefs.getBoolean(KEY_VOICE_FOLLOW_UP, true)
        set(v) = prefs.edit().putBoolean(KEY_VOICE_FOLLOW_UP, v).apply()

    /**
     * Check a wake word with speech-to-text before listening, so a television or a chat that sounds
     * like it doesn't start the hub. See [VoiceSatellite].
     */
    var voiceWakeCheck: Boolean
        get() = prefs.getBoolean(KEY_VOICE_WAKE_CHECK, true)
        set(v) = prefs.edit().putBoolean(KEY_VOICE_WAKE_CHECK, v).apply()

    /**
     * Voice requests open the conversation page over the dashboard. Off, they show as a caption at
     * the bottom of the screen. See [ConversationView].
     */
    var conversationScreen: Boolean
        get() = prefs.getBoolean(KEY_CONVERSATION, true)
        set(v) = prefs.edit().putBoolean(KEY_CONVERSATION, v).apply()

    /**
     * While a kitchen timer rings, the media volume is raised to at least this percent (never above
     * the cap) and put back after. 0 leaves the volume alone. See [Timers].
     */
    var timerVolume: Int
        get() = prefs.getInt(KEY_TIMER_VOLUME, 50)
        set(v) = prefs.edit().putInt(KEY_TIMER_VOLUME, v.coerceIn(0, 100)).apply()

    /** Long-lived Home Assistant access token, used for the voice websocket and wallpaper downloads. */
    var haToken: String
        get() = prefs.getString(KEY_HA_TOKEN, "")!!
        set(v) = prefs.edit().putString(KEY_HA_TOKEN, v.trim()).apply()

    /** Assist pipeline id to use for voice; empty means Home Assistant's preferred pipeline. */
    var voicePipeline: String
        get() = prefs.getString(KEY_VOICE_PIPELINE, "")!!
        set(v) = prefs.edit().putString(KEY_VOICE_PIPELINE, v.trim()).apply()

    /** Minutes between wallpaper changes on the clock screen. */
    var ambientIntervalMin: Int
        get() = prefs.getInt(KEY_AMBIENT_MIN, 10)
        set(v) = prefs.edit().putInt(KEY_AMBIENT_MIN, v.coerceIn(1, 24 * 60)).apply()

    /**
     * Extra wallpapers for the clock screen, as image URLs (for example pictures in Home Assistant's
     * www folder, https://ha/local/wallpapers/a.jpg). Pictures pushed to the tablet with
     * PUT /wallpapers/<name> and the built-in gradients are used as well.
     */
    var wallpaperUrls: List<String>
        get() = prefs.getString(KEY_WALLPAPER_URLS, "")!!.lines().map { it.trim() }.filter { it.startsWith("http") }
        set(v) = prefs.edit().putString(KEY_WALLPAPER_URLS, v.joinToString("\n")).apply()

    /** scheme://host[:port] of the dashboard URL, for the websocket and API calls to Home Assistant. */
    fun haBase(): String {
        val u = android.net.Uri.parse(haUrl)
        val port = if (u.port > 0) ":${u.port}" else ""
        return "${u.scheme}://${u.host}$port"
    }

    var tiles: List<Tile>
        get() = parseTiles(prefs.getString(KEY_TILES, null) ?: DEFAULT_TILES)
        set(v) = prefs.edit().putString(KEY_TILES, JSONArray(v.map { it.toJson() }).toString(2)).apply()

    var tilesJson: String
        get() = prefs.getString(KEY_TILES, null) ?: DEFAULT_TILES
        set(v) {
            parseTiles(v) // throws if malformed, so bad JSON never gets saved
            prefs.edit().putString(KEY_TILES, v).apply()
        }

    fun toJson(includeSecrets: Boolean = false): JSONObject = JSONObject().apply {
        put("haUrl", haUrl)
        put("haCertName", haCertName)
        put("port", port)
        put("kioskLock", kioskLock)
        put("dockSide", dockSide)
        put("maxVolume", maxVolume)
        put("edgeVolume", edgeVolume)
        put("pauseMediaOnHome", pauseMediaOnHome)
        put("keepPlayingApps", JSONArray(keepPlayingApps))
        put("keepAliveApps", JSONArray(keepAliveApps))
        put("cameraAllowed", cameraAllowed)
        put("cameraFacing", cameraFacing)
        put("cameraWidth", cameraWidth)
        put("cameraFps", cameraFps)
        put("cameraQuality", cameraQuality)
        put("cameraRotation", cameraRotation)
        put("tiles", JSONArray(tilesJson))
        put("voiceEnabled", voiceEnabled)
        put("voiceFollowUp", voiceFollowUp)
        put("voiceWakeCheck", voiceWakeCheck)
        put("conversationScreen", conversationScreen)
        put("timerVolume", timerVolume)
        put("voicePipeline", voicePipeline)
        put("haTokenSet", haToken.isNotEmpty())
        put("ambientIntervalMin", ambientIntervalMin)
        put("wallpaperUrls", JSONArray(wallpaperUrls))
        if (includeSecrets) { put("token", token); put("pin", pin); put("haToken", haToken) }
    }

    /** Applies any keys present in [o]; unknown keys are ignored. */
    fun apply(o: JSONObject) {
        if (o.has("haUrl")) haUrl = o.getString("haUrl")
        if (o.has("haCertName")) haCertName = o.getString("haCertName")
        if (o.has("port")) port = o.getInt("port")
        if (o.has("kioskLock")) kioskLock = o.getBoolean("kioskLock")
        if (o.has("dockSide")) dockSide = o.getString("dockSide")
        if (o.has("maxVolume")) maxVolume = o.getInt("maxVolume")
        if (o.has("edgeVolume")) edgeVolume = o.getBoolean("edgeVolume")
        if (o.has("pauseMediaOnHome")) pauseMediaOnHome = o.getBoolean("pauseMediaOnHome")
        if (o.has("keepPlayingApps")) {
            val a = o.getJSONArray("keepPlayingApps")
            keepPlayingApps = (0 until a.length()).map { a.getString(it) }
        }
        if (o.has("keepAliveApps")) {
            val a = o.getJSONArray("keepAliveApps")
            keepAliveApps = (0 until a.length()).map { a.getString(it) }
        }
        // cameraAllowed is deliberately not settable here; see its comment.
        if (o.has("cameraFacing")) cameraFacing = o.getString("cameraFacing")
        if (o.has("cameraWidth")) cameraWidth = o.getInt("cameraWidth")
        if (o.has("cameraFps")) cameraFps = o.getInt("cameraFps")
        if (o.has("cameraQuality")) cameraQuality = o.getInt("cameraQuality")
        if (o.has("cameraRotation")) cameraRotation = o.getInt("cameraRotation")
        if (o.has("tiles")) tilesJson = o.getJSONArray("tiles").toString(2)
        if (o.has("pin")) pin = o.getString("pin")
        if (o.has("voiceEnabled")) voiceEnabled = o.getBoolean("voiceEnabled")
        if (o.has("voiceFollowUp")) voiceFollowUp = o.getBoolean("voiceFollowUp")
        if (o.has("voiceWakeCheck")) voiceWakeCheck = o.getBoolean("voiceWakeCheck")
        if (o.has("conversationScreen")) conversationScreen = o.getBoolean("conversationScreen")
        if (o.has("timerVolume")) timerVolume = o.getInt("timerVolume")
        if (o.has("voicePipeline")) voicePipeline = o.getString("voicePipeline")
        if (o.has("haToken")) haToken = o.getString("haToken")
        if (o.has("ambientIntervalMin")) ambientIntervalMin = o.getInt("ambientIntervalMin")
        if (o.has("wallpaperUrls")) {
            val a = o.getJSONArray("wallpaperUrls")
            wallpaperUrls = (0 until a.length()).map { a.getString(it) }
        }
    }

    /**
     * Packages the launcher may open while lock task mode is on: the dock tiles, plus the kept-alive
     * background players. Those have no tile, but Home Assistant reopens one through /launch when it
     * has dropped off its server (MassDroid after a long Music Assistant outage).
     */
    fun allowedPackages(self: String): Array<String> =
        (listOf(self, HA_COMPANION) + tiles.mapNotNull { it.pkg } + keepAliveApps)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().toTypedArray()

    companion object {
        const val HA_COMPANION = "io.homeassistant.companion.android"
        private const val KEY_URL = "ha_url"
        private const val KEY_CERT_NAME = "ha_cert_name"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"
        private const val KEY_PIN = "pin"
        private const val KEY_LOCK = "kiosk_lock"
        private const val KEY_DOCK = "dock_side"
        private const val KEY_TILES = "tiles"
        private const val KEY_PROVISIONED = "provisioned"
        private const val KEY_MAX_VOLUME = "max_volume"
        private const val KEY_EDGE_VOLUME = "edge_volume"
        private const val KEY_PAUSE_ON_HOME = "pause_media_on_home"
        private const val KEY_KEEP_PLAYING = "keep_playing_apps"
        /** Spotify, MassDroid (Spotify Connect and AirPlay casts) and the Radio tile (Audacy). */
        const val DEFAULT_KEEP_PLAYING = "com.spotify.music,net.asksakis.massdroidv2,com.radiocom"
        private const val KEY_KEEP_ALIVE = "keep_alive_apps"
        const val DEFAULT_KEEP_ALIVE = "net.asksakis.massdroidv2"
        private const val KEY_CAM_ALLOWED = "camera_allowed"
        private const val KEY_CAM_FACING = "camera_facing"
        private const val KEY_CAM_WIDTH = "camera_width"
        private const val KEY_CAM_FPS = "camera_fps"
        private const val KEY_CAM_QUALITY = "camera_quality"
        private const val KEY_CAM_ROTATION = "camera_rotation"
        private const val KEY_VOICE = "voice_enabled"
        private const val KEY_VOICE_FOLLOW_UP = "voice_follow_up"
        private const val KEY_VOICE_WAKE_CHECK = "voice_wake_check"
        private const val KEY_CONVERSATION = "conversation_screen"
        private const val KEY_TIMER_VOLUME = "timer_volume"
        private const val KEY_HA_TOKEN = "ha_token"
        private const val KEY_VOICE_PIPELINE = "voice_pipeline"
        private const val KEY_AMBIENT_MIN = "ambient_interval_min"
        private const val KEY_WALLPAPER_URLS = "wallpaper_urls"
        /** Roughly 6 to 8 dB below full scale on Android's volume curve. Tune it by ear. */
        const val DEFAULT_MAX_VOLUME = 80
        const val DEFAULT_URL = "http://homeassistant.local:8123/dashboard-counter/0?kiosk"

        val DEFAULT_TILES = """
            [
              {"label": "Music",   "package": "com.spotify.music",                         "color": "#1F8F4E"},
              {"label": "Live TV", "package": "com.google.android.apps.youtube.unplugged", "color": "#C43B33"},
              {"label": "YouTube", "package": "com.google.android.youtube",                "color": "#E62117"},
              {"label": "IPTV",    "package": "com.nst.iptvsmarterstvbox",                 "color": "#3A62B8"},
              {"label": "Radio",   "package": "com.radiocom",                              "color": "#E8702A"},
              {"label": "Call",    "package": "com.google.android.apps.tachyon",           "color": "#2FA866", "icon": "video"},
              {"label": "Volume",  "action": "volume",                                     "color": "#4A5361"},
              {"label": "Assist",  "action": "assist",                                     "color": "#16A3C9"}
            ]
        """.trimIndent()

        fun parseTiles(s: String): List<Tile> {
            val a = JSONArray(s)
            return (0 until a.length()).map { Tile.fromJson(a.getJSONObject(it)) }
        }

        private fun newToken(): String {
            val bytes = ByteArray(18)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
