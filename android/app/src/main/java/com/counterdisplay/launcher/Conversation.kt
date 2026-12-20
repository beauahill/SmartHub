package com.counterdisplay.launcher

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max

/**
 * The conversation page: a white sheet over the dashboard with what was said and what the assistant
 * answered, in type that reads from across the kitchen. The dock stays where it is.
 *
 * It opens when the wake word is heard and follows the request: "Listening…", the words that were
 * understood, "Thinking…", the answer. Home Assistant can also put text on it with
 * POST /conversation/show (a recipe, a list of steps), which is how the assistant shows what is too
 * long to say aloud.
 *
 * How long it stays depends on what is on it. A short exchange ("Is the garage closed?" "Yes.")
 * goes away by itself a few seconds after the answer. A long answer or anything sent with
 * /conversation/show stays for half an hour, or until it is closed: the ✕, the Home button or Back.
 * The page is cleared when it closes.
 *
 * Main thread only.
 */
class ConversationView(ctx: Context) : FrameLayout(ctx) {

    /** Called when the page opens (true) or closes (false). */
    var onOpenChanged: ((Boolean) -> Unit)? = null

    val isOpen: Boolean get() = visibility == View.VISIBLE

    private val handler = Handler(Looper.getMainLooper())
    private val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
    private val hero = line(40f, MUTED)            // the one large line on an empty page
    private val status = line(20f, MUTED)          // the pill at the bottom once there is something to read
    private var statusText: String? = null
    private var pulse: ObjectAnimator? = null
    private var keep = false                       // something long is on the page: it stays
    private var turn: View? = null                 // where the request being answered starts on the page
    private val closer = Runnable { close() }

    init {
        setBackgroundColor(Color.WHITE)
        visibility = View.GONE
        isClickable = true                         // touches stop here, not on the dashboard underneath

        scroll.addView(list, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scroll, LayoutParams(MATCH_PARENT, MATCH_PARENT))

        hero.gravity = Gravity.CENTER
        addView(hero, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        status.setPadding(dp(22), dp(10), dp(22), dp(10))
        status.background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.WHITE)
            setStroke(dp(1), HAIRLINE)
        }
        addView(status, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(36)
        })

        val x = line(22f, INK).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(BUBBLE) }
            contentDescription = "Close the conversation"
            setOnClickListener { close() }
        }
        addView(x, LayoutParams(dp(56), dp(56), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(24); rightMargin = dp(28)
        })
        showStatus(null)
    }

    // ---------------------------------------------------------------- what happens on it

    /** Puts the page up. It closes again by itself unless something follows. */
    fun open() {
        if (!isOpen) {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
            onOpenChanged?.invoke(true)
        }
        closeIn(if (keep) KEEP_MS else WAITING_MS)
    }

    /** Takes the page down and clears it. */
    fun close() {
        handler.removeCallbacks(closer)
        val was = isOpen
        visibility = View.GONE
        list.removeAllViews()
        keep = false
        turn = null
        showStatus(null)
        if (was) onOpenChanged?.invoke(false)
    }

    /** The wake word was heard, or the assistant asked something: the microphone is waiting for words. */
    fun listening() {
        showStatus("Listening\u2026", ACCENT)
        closeIn(if (keep) KEEP_MS else WAITING_MS)
    }

    /** What speech-to-text understood. */
    fun heard(text: String) {
        turn = null
        if (text.isNotBlank()) add(line(22f, INK).apply {
            this.text = text.trim()
            maxWidth = dp(620)
            setPadding(dp(22), dp(13), dp(22), dp(13))
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(BUBBLE) }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.END; topMargin = dp(30) })
        showStatus("Thinking\u2026", MUTED)
        closeIn(if (keep) KEEP_MS else WAITING_MS)
    }

    /** The assistant's answer, as it is being spoken. */
    fun answer(text: String) {
        val long = isLong(text)
        add(line(if (long) 24f else 30f, INK).apply {
            this.text = Markup.render(text, dp(34))
            setLineSpacing(0f, 1.25f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(20) })
        keep = keep || long
        turn = null
        showStatus(null)
        closeIn(if (keep) KEEP_MS else lingerMs(text))
    }

    /** Nobody said anything after the wake word or after a question. */
    fun quiet() {
        showStatus(null)
        if (list.childCount == 0) close() else closeIn(if (keep) KEEP_MS else 8_000L)
    }

    /** A small grey line, for something that went wrong. */
    fun note(text: String) {
        add(line(18f, MUTED).apply { this.text = text },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18) })
        turn = null
        showStatus(null)
        closeIn(if (keep) KEEP_MS else 12_000L)
    }

    /** Text sent to the page to be read rather than heard: a recipe, steps, a list. It stays. */
    fun show(title: String, body: String) {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(30), dp(36), dp(34))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), HAIRLINE)
            }
        }
        if (title.isNotBlank()) card.addView(line(32f, INK).apply {
            this.text = title.trim()
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })
        card.addView(line(24f, INK).apply {
            this.text = Markup.render(body, dp(34))
            setLineSpacing(0f, 1.3f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        add(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(26) })
        keep = true
        closeIn(KEEP_MS)
    }

    // ---------------------------------------------------------------- internals

    private fun add(v: View, lp: LinearLayout.LayoutParams) {
        list.addView(v, lp)
        while (list.childCount > MAX_ITEMS) list.removeViewAt(0)
        showStatus(statusText)
        // The request being answered starts at the top of what you can see, so a long answer is read
        // from its first line and a recipe keeps its title when "it's on the screen" is added below it.
        val from = turn ?: v
        if (turn == null) turn = v
        scroll.post { scroll.smoothScrollTo(0, max(0, from.top - dp(28))) }
    }

    /** The large line in the middle of an empty page, or the pill at the bottom of a filled one. */
    private fun showStatus(text: String?, color: Int = MUTED) {
        statusText = text
        val empty = list.childCount == 0
        hero.text = text ?: ""
        hero.setTextColor(color)
        hero.visibility = if (empty && text != null) View.VISIBLE else View.GONE
        status.text = text ?: ""
        status.setTextColor(color)
        status.visibility = if (!empty && text != null) View.VISIBLE else View.GONE
        pulse?.cancel()
        hero.alpha = 1f; status.alpha = 1f
        if (text != null) pulse = ObjectAnimator.ofFloat(if (empty) hero else status, "alpha", 1f, 0.35f).apply {
            duration = 800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun closeIn(ms: Long) {
        handler.removeCallbacks(closer)
        handler.postDelayed(closer, ms)
    }

    /** Touching the page (scrolling a recipe) keeps it up. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && isOpen) closeIn(if (keep) KEEP_MS else TOUCHED_MS)
        return super.dispatchTouchEvent(ev)
    }

    /** Text runs in a column down the middle, never wider than is comfortable to read. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = max(dp(40), (MeasureSpec.getSize(widthMeasureSpec) - dp(COLUMN_DP)) / 2)
        if (list.paddingLeft != side) list.setPadding(side, dp(96), side, dp(150))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(closer)
        pulse?.cancel()
        super.onDetachedFromWindow()
    }

    private fun line(size: Float, color: Int) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val COLUMN_DP = 880
        private const val MAX_ITEMS = 40
        private const val WAITING_MS = 90_000L          // a request is under way; something normally follows sooner
        private const val TOUCHED_MS = 60_000L
        private const val KEEP_MS = 30 * 60_000L
        private val INK = Color.parseColor("#1C1C1E")
        private val MUTED = Color.parseColor("#8E8E93")
        private val BUBBLE = Color.parseColor("#F2F2F7")
        private val HAIRLINE = Color.parseColor("#E5E5EA")
        private val ACCENT = Color.parseColor("#0A84A8")

        /** Worth keeping on screen: several lines, or more than fits in a glance. */
        fun isLong(text: String) = text.length >= 280 || text.trim().lines().count { it.isNotBlank() } >= 4

        /** A short answer stays long enough to be spoken and read: 12 s, and more for more words. */
        fun lingerMs(text: String) = (12_000L + 60L * text.length).coerceAtMost(45_000L)
    }
}

/**
 * Just enough Markdown for an answer or a recipe: headings, bullet and numbered lists with hanging
 * indents, **bold**. Everything else is shown as written, without the asterisks and backticks.
 */
object Markup {
    private val HEADING = Regex("""^#{1,6}\s+(.*)$""")
    private val BULLET = Regex("""^\s*[-*\u2022]\s+(.*)$""")
    private val NUMBER = Regex("""^\s*(\d{1,3})[.)]\s+(.*)$""")
    private val BOLD = Regex("""\*\*(.+?)\*\*|__(.+?)__""")
    /** A lone * or _ around a word (emphasis), but not the ones in "2 * 3" or snake_case. */
    private val EMPHASIS = Regex("""(?<![\w*])[*_](?=\S)|(?<=\S)[*_](?![\w*])""")

    /** [indent] is how far, in pixels, the text of a list item sits in from its bullet or number. */
    fun render(text: String, indent: Int): CharSequence {
        val out = SpannableStringBuilder()
        var blank = true                                 // swallows blank lines at the top and runs of them
        for (raw in text.trim().lines()) {
            val line = raw.trimEnd()
            if (line.isBlank()) {
                if (!blank) out.append("\n")
                blank = true
                continue
            }
            if (out.isNotEmpty()) out.append("\n")
            blank = false
            val start = out.length
            val heading = HEADING.matchEntire(line)
            val bullet = BULLET.matchEntire(line)
            val number = NUMBER.matchEntire(line)
            when {
                heading != null -> {
                    inline(out, heading.groupValues[1])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.12f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                bullet != null -> {
                    out.append("\u2022  ")
                    inline(out, bullet.groupValues[1])
                    out.setSpan(LeadingMarginSpan.Standard(0, indent), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                number != null -> {
                    out.append(number.groupValues[1]).append(".  ")
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    inline(out, number.groupValues[2])
                    out.setSpan(LeadingMarginSpan.Standard(0, indent), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> inline(out, line.removePrefix("> "))
            }
        }
        return out
    }

    private fun inline(out: SpannableStringBuilder, raw: String) {
        val text = raw.replace("`", "")
        var at = 0
        for (m in BOLD.findAll(text)) {
            out.append(plain(text.substring(at, m.range.first)))
            val start = out.length
            out.append(plain(m.groupValues[1].ifEmpty { m.groupValues[2] }))
            out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            at = m.range.last + 1
        }
        out.append(plain(text.substring(at)))
    }

    private fun plain(s: String) = EMPHASIS.replace(s, "")
}
