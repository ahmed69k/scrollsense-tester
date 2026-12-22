package com.example.scrollsensetester

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** What the participant answered for one video. */
data class UserAnswer(
    /** Category keys in the order they were tapped; the first is the main category. */
    val categories: List<String>,
    val note: String,
    /** Time from the popup appearing to the answer. */
    val answerMs: Long,
    val skipped: Boolean = false,
    /** Why there is no rating: "skipped" (user), "not_asked", "too_short", "session_ended", "no_overlay". */
    val skipReason: String? = null,
    /** Step 1, SAM pleasure: 1 = very positive … 9 = very negative (as shown). null = not asked. */
    val valence: Int? = null,
    /** Step 1, SAM arousal: 1 = very excited/activated … 9 = very calm/relaxed (as shown). null = not asked. */
    val arousal: Int? = null,
) {
    val ageRestricted: Boolean get() = categories.any { it in Labels.HARMFUL }

    companion object {
        fun notRated(reason: String) = UserAnswer(emptyList(), "", 0, skipped = true, skipReason = reason)
    }
}

/**
 * Full-screen popup shown over the feed after a swipe, in two steps:
 *   1. "How do you feel at the moment?"  two SAM scales (pleasure, arousal), 1–9 each
 *   2. "What was that video?"            category chips (best fit first) + optional note
 * Built with plain Views (an overlay window has no Activity for Compose). It blocks touches to the app
 * below, so the participant can't keep scrolling with the popup open. FLAG_SECURE keeps it out of the
 * screen capture.
 */
class RatingOverlay(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: View? = null

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    val isShowing get() = root != null

    /** Main thread only. */
    fun show(
        watchedMs: Long,
        appName: String,
        onAnswer: (UserAnswer) -> Unit,
        onNotNewVideo: () -> Unit,
    ) {
        if (root != null) return
        val shownAt = SystemClock.elapsedRealtime()
        fun answerMs() = SystemClock.elapsedRealtime() - shownAt
        val secs = (watchedMs / 1000).coerceAtLeast(1)
        val info = buildString {
            if (appName.isNotBlank()) append("$appName · ")
            append("watched ${secs}s")
        }

        // ---------------------------------------------------------------- step 1: SAM (pleasure + arousal)
        val step1 = LinearLayout(this.context).apply { orientation = LinearLayout.VERTICAL }
        step1.addView(title("How do you feel at the moment?"))
        step1.addView(subtitle("$info\nTap a number on each scale."))

        val nextButton = pillButton("Next", filled = true)
        lateinit var valenceScale: SamScaleView
        lateinit var arousalScale: SamScaleView
        fun refreshNext() {
            val ok = valenceScale.value > 0 && arousalScale.value > 0
            nextButton.isEnabled = ok
            nextButton.alpha = if (ok) 1f else 0.4f
        }
        valenceScale = SamScaleView(this.context, SamScaleView.Kind.VALENCE) { refreshNext() }
        arousalScale = SamScaleView(this.context, SamScaleView.Kind.AROUSAL) { refreshNext() }
        val fullWidth = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        step1.addView(valenceScale, fullWidth())
        step1.addView(scaleLabels("Very positive", "Very negative"), fullWidth().apply { topMargin = dp(2) })
        step1.addView(arousalScale, fullWidth().apply { topMargin = dp(18) })
        step1.addView(scaleLabels("Very excited/\nactivated", "Very calm/\nrelaxed"), fullWidth().apply { topMargin = dp(2) })
        refreshNext()
        step1.addView(nextButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46))
            .apply { topMargin = dp(14) })
        step1.addView(linkText("I didn't change video") {
            dismiss()
            onNotNewVideo()
        })

        // ---------------------------------------------------------------- step 2: categories
        val step2 = LinearLayout(this.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        step2.addView(title("What was that video?"))
        step2.addView(subtitle("$info\nTap every category that fits, the best fit first."))

        val selected = mutableListOf<String>()
        val saveButton = pillButton("Save", filled = true)
        val grid = GridLayout(this.context).apply { columnCount = 2 }
        val chips = mutableMapOf<String, TextView>()
        fun refreshChips() {
            chips.forEach { (key, chip) ->
                val pos = selected.indexOf(key)
                val label = Labels.ALL.first { it.first == key }.second
                chip.text = if (pos >= 0) "${pos + 1}  $label" else label
                val accent = if (key in Labels.HARMFUL) "#FB7185" else "#60A5FA"
                (chip.background as GradientDrawable).apply {
                    setColor(Color.parseColor(if (pos >= 0) accent else "#202940"))
                    setStroke(dp(1), Color.parseColor(accent))
                }
                chip.setTextColor(if (pos >= 0) Color.parseColor("#11151F") else Color.WHITE)
            }
            saveButton.isEnabled = selected.isNotEmpty()
            saveButton.alpha = if (selected.isNotEmpty()) 1f else 0.4f
        }
        Labels.ALL.forEach { (key, label) ->
            val chip = TextView(this.context).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(9), dp(6), dp(9))
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat() }
                setOnClickListener {
                    if (key in selected) selected.remove(key) else selected.add(key)
                    refreshChips()
                }
            }
            chips[key] = chip
            grid.addView(chip, GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
        }
        refreshChips()
        step2.addView(grid)

        val note = textField("Note (optional)", lines = 2)
        step2.addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(10) })

        // Step 1 must be complete to reach step 2, so both values are set here.
        fun valence() = valenceScale.value.takeIf { it > 0 }
        fun arousal() = arousalScale.value.takeIf { it > 0 }
        saveButton.setOnClickListener {
            if (selected.isEmpty()) return@setOnClickListener
            dismiss()
            onAnswer(UserAnswer(selected.toList(), note.text.toString().trim().take(500), answerMs(),
                valence = valence(), arousal = arousal()))
        }
        val skipButton = pillButton("Skip", filled = false).apply {
            setOnClickListener {
                dismiss()
                onAnswer(UserAnswer(emptyList(), note.text.toString().trim().take(500), answerMs(),
                    skipped = true, skipReason = "skipped", valence = valence(), arousal = arousal()))
            }
        }
        val buttons = LinearLayout(this.context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(skipButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
            addView(saveButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(6) })
        }
        step2.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(14) })
        step2.addView(linkText("Back") {
            step2.visibility = View.GONE
            step1.visibility = View.VISIBLE
        })

        // ---------------------------------------------------------------- card + window
        val card = LinearLayout(this.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F511151F"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(2), Color.parseColor("#663B82F6"))
            }
            elevation = dp(16).toFloat()
            addView(step1)
            addView(step2)
        }
        val scroll = ScrollView(this.context).apply { addView(card) }
        nextButton.setOnClickListener {
            step1.visibility = View.GONE
            step2.visibility = View.VISIBLE
            scroll.scrollTo(0, 0)
        }

        val scrim = FrameLayout(this.context).apply {
            setBackgroundColor(Color.parseColor("#B3000000"))
            isClickable = true      // swallow touches: no scrolling the feed while the popup is open
            addView(scroll, FrameLayout.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            windowAnimations = android.R.style.Animation_Dialog
        }
        root = scrim
        try {
            wm.addView(scrim, params)
        } catch (e: Exception) {
            root = null
            // No overlay permission: record the video as unrated rather than losing it.
            onAnswer(UserAnswer.notRated("no_overlay"))
        }
    }

    fun dismiss() {
        root?.let { runCatching { wm.removeView(it) } }
        root = null
    }

    // ---------------------------------------------------------------- small view helpers

    private fun title(text: String) = TextView(context).apply {
        this.text = text
        textSize = 19f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun subtitle(text: String) = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#9EA8C2"))
        setPadding(0, dp(4), 0, dp(12))
    }

    /** The two end labels under a SAM scale: [left] under 1, [right] under 9. */
    private fun scaleLabels(left: String, right: String) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(scaleLabel(left, Gravity.START), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(scaleLabel(right, Gravity.END), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    /** End label under a SAM scale (under 1 or under 9). */
    private fun scaleLabel(text: String, gravity: Int) = TextView(context).apply {
        this.text = text
        this.gravity = gravity
        textSize = 12f
        setTextColor(Color.parseColor("#9EA8C2"))
    }

    private fun textField(hint: String, lines: Int) = EditText(context).apply {
        this.hint = hint
        textSize = 14f
        setTextColor(Color.WHITE)
        setHintTextColor(Color.parseColor("#737D96"))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 1
        maxLines = lines
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#181E30"))
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun linkText(text: String, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#9EA8C2"))
        setPadding(0, dp(12), 0, dp(2))
        setOnClickListener { onClick() }
    }

    private fun pillButton(label: String, filled: Boolean) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) Color.parseColor("#11151F") else Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.parseColor(if (filled) "#60A5FA" else "#202940"))
            cornerRadius = dp(14).toFloat()
        }
    }
}
