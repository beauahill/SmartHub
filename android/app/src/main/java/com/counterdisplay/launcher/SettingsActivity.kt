package com.counterdisplay.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Plain form for the settings. Reached by holding the dock clock for 3 s and entering the PIN. */
class SettingsActivity : Activity() {

    private lateinit var cfg: Config

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Config(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(20), dp(28), dp(40))
            setBackgroundColor(Color.parseColor("#14171B"))
        }

        val ip = ControlService.ipAddress(this) ?: "no network"
        val owner = Kiosk.isOwner(this)
        col.addView(label("Counter Home ${BuildConfigShim.VERSION}", 24f, true))
        col.addView(label(
            "IP $ip  |  API port ${cfg.port}  |  device owner: ${if (owner) "yes" else "no (run setup.sh)"}",
            14f, false, "#9AA4AE"))

        val url = field(col, "Home Assistant dashboard URL", cfg.haUrl)
        val certName = field(col, "Certificate name, only for an HTTPS URL by IP (e.g. myhome.duckdns.org)", cfg.haCertName)
        val tiles = field(col, "Dock tiles (JSON)", cfg.tilesJson, multiline = true, mono = true)
        val dock = field(col, "Dock side: right, left or bottom", cfg.dockSide)
        val port = field(col, "API port", cfg.port.toString(), number = true)
        val token = field(col, "API token (Home Assistant needs this)", cfg.token, mono = true)
        val pin = field(col, "Settings PIN", cfg.pin, number = true)
        val maxVol = field(col, "Max media volume, % (protects the speakers; 100 = no cap)", cfg.maxVolume.toString(), number = true)
        val edgeVol = CheckBox(this).apply {
            text = "Swipe in from the right edge for a volume slider, over any app" +
                if (VolumeOverlay.allowed(this@SettingsActivity)) "" else " (needs the overlay permission: run setup.sh)"
            isChecked = cfg.edgeVolume
            setTextColor(Color.WHITE)
        }
        col.addView(edgeVol)
        val pauseHome = CheckBox(this).apply {
            text = "Pause what plays when going back to the dashboard, except the apps below (not for the sleep screen)"
            isChecked = cfg.pauseMediaOnHome
            setTextColor(Color.WHITE)
        }
        col.addView(pauseHome)
        val keepPlaying = field(col, "Apps that keep playing at the dashboard (package names, comma separated)",
            cfg.keepPlayingApps.joinToString(", "), mono = true)
        val camAllowed = CheckBox(this).apply {
            text = "Allow the camera (Home Assistant can turn it on; a red CAM dot shows while it runs)"
            isChecked = cfg.cameraAllowed
            setTextColor(Color.WHITE)
        }
        col.addView(camAllowed)
        val camFacing = field(col, "Camera: front or back", cfg.cameraFacing)
        val voice = CheckBox(this).apply {
            text = "Hands-free voice: stream the microphone to Home Assistant's Assist pipeline while the screen is on (a green MIC dot shows)"
            isChecked = cfg.voiceEnabled
            setTextColor(Color.WHITE)
        }
        col.addView(voice)
        val wakeCheck = CheckBox(this).apply {
            text = "Check the wake word before listening, so the TV or a chat doesn't set it off (the chime comes a moment later)"
            isChecked = cfg.voiceWakeCheck
            setTextColor(Color.WHITE)
        }
        col.addView(wakeCheck)
        val followUp = CheckBox(this).apply {
            text = "When the voice answer is a question, listen for the reply without the wake word"
            isChecked = cfg.voiceFollowUp
            setTextColor(Color.WHITE)
        }
        col.addView(followUp)
        val conversation = CheckBox(this).apply {
            text = "Show voice requests on a conversation page over the dashboard (off: a caption at the bottom)"
            isChecked = cfg.conversationScreen
            setTextColor(Color.WHITE)
        }
        col.addView(conversation)
        val timerVol = field(col, "Kitchen timers: volume while one rings, in percent, if it was lower (0 = leave the volume alone)",
            cfg.timerVolume.toString(), number = true)
        val haToken = field(col, "Home Assistant long-lived access token (for voice; a non-admin user's token is enough)", cfg.haToken, mono = true)
        val pipeline = field(col, "Assist pipeline id (blank = Home Assistant's preferred pipeline)", cfg.voicePipeline, mono = true)
        val ambientMin = field(col, "Sleep screen: minutes between wallpaper changes", cfg.ambientIntervalMin.toString(), number = true)
        val wallpapers = field(col, "Sleep screen: extra wallpaper image URLs, one per line (pictures pushed with PUT /wallpapers are used too)",
            cfg.wallpaperUrls.joinToString("\n"), multiline = true, mono = true)
        val lock = CheckBox(this).apply {
            text = "Kiosk lock (pin the launcher; needs device owner)"
            isChecked = cfg.kioskLock
            setTextColor(Color.WHITE)
        }
        col.addView(lock)

        col.addView(button("Save") {
            try {
                val oldPort = cfg.port
                cfg.tilesJson = tiles.text.toString()
                cfg.haUrl = url.text.toString()
                cfg.haCertName = certName.text.toString()
                cfg.dockSide = dock.text.toString().trim().lowercase().takeIf { it in setOf("left", "right", "bottom") } ?: "right"
                cfg.port = port.text.toString().toIntOrNull() ?: 2323
                cfg.token = token.text.toString()
                cfg.pin = pin.text.toString().ifBlank { "2580" }
                cfg.kioskLock = lock.isChecked
                cfg.maxVolume = maxVol.text.toString().toIntOrNull() ?: Config.DEFAULT_MAX_VOLUME
                cfg.edgeVolume = edgeVol.isChecked
                cfg.pauseMediaOnHome = pauseHome.isChecked
                cfg.keepPlayingApps = keepPlaying.text.toString().split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
                VolumeOverlay.sync(this)
                cfg.cameraAllowed = camAllowed.isChecked
                cfg.cameraFacing = camFacing.text.toString().trim().lowercase()
                if (!cfg.cameraAllowed || (CameraStreamer.running && CameraStreamer.facing != cfg.cameraFacing)) {
                    CameraStreamer.stop()             // Home Assistant turns it back on with the new camera
                }
                cfg.voiceEnabled = voice.isChecked
                cfg.voiceWakeCheck = wakeCheck.isChecked
                cfg.voiceFollowUp = followUp.isChecked
                cfg.conversationScreen = conversation.isChecked
                cfg.timerVolume = timerVol.text.toString().toIntOrNull() ?: 50
                cfg.haToken = haToken.text.toString()
                cfg.voicePipeline = pipeline.text.toString()
                cfg.ambientIntervalMin = ambientMin.text.toString().toIntOrNull() ?: 10
                cfg.wallpaperUrls = wallpapers.text.toString().lines()
                Volume.enforce(this, cfg)
                if (cfg.port != oldPort) ControlService.restartServer(this)
                ControlService.syncVoice(this)
                Bus.post(Command.ConfigChanged)
                toast("Saved")
                finish()
            } catch (e: Exception) {
                toast("Tiles JSON is invalid: ${e.message}")
            }
        })

        col.addView(button(if (State.kioskPaused) "Resume kiosk lock" else "Pause kiosk lock and open Android settings") {
            if (State.kioskPaused) {
                State.kioskPaused = false
                Kiosk.applyPolicies(this, cfg) // restore the allowlist; MainActivity re-locks on resume
                finish()
            } else {
                State.kioskPaused = true
                Kiosk.exitLock(this)
                Kiosk.applyPolicies(this, cfg) // empty allowlist, status bar back
                startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        })

        col.addView(button("Release device owner (turns this back into a normal tablet)") {
            AlertDialog.Builder(this)
                .setMessage("Remove kiosk control? You'll need setup.sh and a factory reset to make it device owner again.")
                .setPositiveButton("Release") { _, _ ->
                    State.kioskPaused = true
                    Kiosk.release(this)
                    toast("Released. Pick a different home app in Android settings if you want one.")
                    finish()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }.apply { setTextColor(Color.parseColor("#FF8A80")) })

        col.addView(button("Close") { finish() })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun field(
        parent: LinearLayout, title: String, value: String,
        multiline: Boolean = false, mono: Boolean = false, number: Boolean = false,
    ): EditText {
        parent.addView(label(title, 14f, true, "#C8CDD2").apply { setPadding(0, dp(18), 0, dp(4)) })
        val e = EditText(this).apply {
            setText(value)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#22272E"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (mono) typeface = Typeface.MONOSPACE
            inputType = when {
                number -> InputType.TYPE_CLASS_NUMBER
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_URI
            }
            if (multiline) { minLines = 6; textSize = 13f }
        }
        parent.addView(e, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return e
    }

    private fun label(text: String, size: Float, bold: Boolean, color: String = "#FFFFFF") = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

}
