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
    /** Why there is no rating: "skipped" (user), "too_short", "session_ended". */
    val skipReason: String? = null,
) {
    val ageRestricted: Boolean get() = categories.any { it in Labels.HARMFUL }

    companion object {
        fun notRated(reason: String) = UserAnswer(emptyList(), "", 0, skipped = true, skipReason = reason)
    }
}

/**
 * Full-screen popup shown over the feed after a swipe: "What was the video you just watched?".
 * Built with plain Views (an overlay window has no Activity for Compose). It blocks touches to the
 * app below, so the participant can't keep scrolling with the popup open. FLAG_SECURE keeps it out
 * of the screen capture.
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
        val selected = mutableListOf<String>()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F511151F"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(2), Color.parseColor("#663B82F6"))
            }
            elevation = dp(16).toFloat()
        }

        card.addView(TextView(context).apply {
            text = "What was that video?"
            textSize = 19f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        val secs = (watchedMs / 1000).coerceAtLeast(1)
        card.addView(TextView(context).apply {
            text = buildString {
                if (appName.isNotBlank()) append("$appName · ")
                append("watched ${secs}s\nTap every category that fits, the best fit first.")
            }
            textSize = 13f
            setTextColor(Color.parseColor("#9EA8C2"))
            setPadding(0, dp(4), 0, dp(14))
        })

        val saveButton = pillButton("Save", filled = true)
        saveButton.isEnabled = false
        saveButton.alpha = 0.4f

        val grid = GridLayout(context).apply { columnCount = 2 }
        val chips = mutableMapOf<String, TextView>()
        fun refreshChips() {
            chips.forEach { (key, chip) ->
                val pos = selected.indexOf(key)
                val label = Labels.ALL.first { it.first == key }.second
                chip.text = if (pos >= 0) "${pos + 1}  $label" else label
                val harmful = key in Labels.HARMFUL
                val accent = if (harmful) "#FB7185" else "#60A5FA"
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
            val chip = TextView(context).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(11), dp(8), dp(11))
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
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        }
        refreshChips()
        card.addView(grid)

        val note = EditText(context).apply {
            hint = "Note (optional)"
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#737D96"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 3
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181E30"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(10) })

        fun answerMs() = SystemClock.elapsedRealtime() - shownAt
        saveButton.setOnClickListener {
            if (selected.isEmpty()) return@setOnClickListener
            dismiss()
            onAnswer(UserAnswer(selected.toList(), note.text.toString().trim().take(500), answerMs()))
        }
        val skipButton = pillButton("Skip", filled = false).apply {
            setOnClickListener {
                dismiss()
                onAnswer(UserAnswer(emptyList(), note.text.toString().trim().take(500), answerMs(),
                    skipped = true, skipReason = "skipped"))
            }
        }
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(skipButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
            addView(saveButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(6) })
        }
        card.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(14) })

        card.addView(TextView(context).apply {
            text = "I didn't change video"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#9EA8C2"))
            setPadding(0, dp(12), 0, dp(2))
            setOnClickListener {
                dismiss()
                onNotNewVideo()
            }
        })

        val scroll = ScrollView(context).apply {
            isFillViewport = false
            addView(card)
        }
        val scrim = FrameLayout(context).apply {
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
