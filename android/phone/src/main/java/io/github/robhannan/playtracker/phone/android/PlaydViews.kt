package io.github.robhannan.playtracker.phone.android

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.robhannan.playtracker.phone.R

private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

internal fun Context.heading(label: String, size: Float = 20f) = TextView(this).apply {
    text = label
    textSize = size
    setTextColor(context.getColor(R.color.ink))
    setTypeface(typeface, Typeface.BOLD)
    isAccessibilityHeading = true
}

internal fun Context.brand() = heading("Playd", 22f).apply {
    val mark = context.getDrawable(R.drawable.controller)!!
    mark.setBounds(0, 0, dp(28), dp(28))
    setCompoundDrawablesRelative(mark, null, null, null)
    compoundDrawablePadding = dp(6)
    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL }
}

internal fun Context.card(vararg views: View) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    val pad = dp(18)
    setPadding(pad, pad, pad, pad)
    background = GradientDrawable().apply {
        setColor(context.getColor(R.color.surface))
        cornerRadius = dp(20).toFloat()
    }
    views.forEachIndexed { index, view ->
        addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (index > 0) topMargin = dp(12)
        })
    }
}

/** The same scrolling status panel covers pairing, report connection and EA sign-in. */
internal class StatusPanel(context: Context) : ScrollView(context) {
    private val heading = context.heading("", 25f)
    private val note = TextView(context).apply {
        textSize = 16f
        setTextColor(context.getColor(R.color.muted))
        setLineSpacing(0f, 1.16f)
    }
    private val action = Button(context)

    init {
        isFillViewport = true
        setBackgroundColor(context.getColor(R.color.page))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = context.dp(20)
            setPadding(pad, pad, pad, pad)
            addView(context.brand())
            addView(context.card(heading, note, action), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = pad
            })
        })
    }

    fun show(title: String, text: String, button: String?, onClick: (() -> Unit)?) {
        heading.text = title
        note.text = text
        action.text = button
        action.visibility = if (button == null) GONE else VISIBLE
        action.setOnClickListener { onClick?.invoke() }
        visibility = VISIBLE
    }
}
