package org.myrec.app

import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.WindowManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import kotlin.math.roundToInt

// The recorder owns the scrolling clock and the script preferences.
@android.annotation.SuppressLint("ViewConstructor")
internal class Teleprompter(
    private val activity: MainActivity,
    private val prefs: SharedPreferences,
    private val running: () -> Boolean,
) : LinearLayout(activity) {
    private val shades = listOf("Light shade", "Medium shade", "Dark shade", "Outline only")
    private val shadeAlpha = intArrayOf(56, 122, 204, 0)
    private var seconds = 60
    private var timed = false
    private var previous = 0L
    private var offset = 0.0
    private var fingerDown = false
    private var savedProgress = 0.0
    private var adjusting = false
    private var maximumHeight = 0
    private var preferredHeight = prefs.getInt("promptHeight", 186)
    private var dragY = 0f
    private var dragHeight = 0
    private var popup: PopupWindow? = null
    private val density get() = resources.displayMetrics.density
    private fun dp(n: Int) = (n * density).roundToInt()

    private inner class PromptText : TextView(activity) {
        private var outlined = false

        init {
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }

        fun appearance(shade: Int, size: Int) {
            textSize = size.toFloat()
            outlined = shade == 3
            if (outlined) setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            else setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (outlined) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f * density
                paint.strokeJoin = Paint.Join.ROUND
                layout?.paint?.color = Color.BLACK
                // TextView restores its text color before drawing. Draw the outline
                // with the same layout and padding, then let it draw the white face.
                layout?.let {
                    canvas.save()
                    canvas.translate(compoundPaddingLeft.toFloat(), totalPaddingTop.toFloat())
                    it.draw(canvas)
                    canvas.restore()
                }
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
            }
            super.onDraw(canvas)
        }
    }

    private val script = PromptText()

    private val reader: ScrollView = object : ScrollView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) { fingerDown = true; previous = 0 }
            val handled = super.dispatchTouchEvent(event)
            if (event.actionMasked in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                fingerDown = false
                tick()
            }
            return handled
        }

        override fun fling(velocityY: Int) { if (!timed || !running()) super.fling(velocityY) }

        override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
            super.onScrollChanged(x, y, oldX, oldY)
            if (!adjusting && travel > 0) {
                savedProgress = y.toDouble() / travel
                if (!automatic) offset = y.toDouble()
            }
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(script, LayoutParams(-1, -2))
    }

    private val travel: Int get() = (script.height - reader.height).coerceAtLeast(0)
    private var automatic = false
    private val step = Runnable { tick() }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipToOutline = true
        addView(reader, LayoutParams(-1, 0, 1f))
        val grip = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE
                setShadowLayer(dp(1).toFloat(), 0f, 0f, Color.BLACK) }
            override fun onDraw(canvas: Canvas) {
                val x = width / 2f
                val y = height / 2f
                canvas.drawRoundRect(x-dp(20), y-dp(2), x+dp(20), y+dp(2), dp(2).toFloat(), dp(2).toFloat(), paint)
            }

            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }

            override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean {
                val change = when (action) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 32
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -32
                    else -> return super.performAccessibilityAction(action, args)
                }
                resize((heightSetting() + change).coerceAtLeast(116), save = true)
                return true
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                val delta = ((event.rawY - dragY) / density).roundToInt()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dragY = event.rawY; dragHeight = heightSetting() }
                    MotionEvent.ACTION_MOVE -> resize(dragHeight + delta, false)
                    MotionEvent.ACTION_UP -> {
                        resize(dragHeight + delta, true)
                        if (delta == 0) performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> resize(dragHeight, false)
                }
                return true
            }

            override fun performClick() = super.performClick()
        }.apply {
            contentDescription = "Teleprompter height"
            isFocusable = true
        }
        addView(grip, LayoutParams(dp(84), dp(44)))
        refresh()
    }

    private fun heightSetting() = (layoutParams?.height ?: dp(preferredHeight)).div(density).roundToInt()
    private fun resize(value: Int, save: Boolean) {
        preferredHeight = value.coerceIn(116, maximumHeight.coerceAtLeast(116))
        if (save) prefs.edit().putInt("promptHeight", preferredHeight).apply()
        requestLayout()
    }

    fun place(width: Int, top: Int, bottom: Int) {
        maximumHeight = ((bottom - top) / density).toInt().coerceAtLeast(0)
        (layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            this.width = minOf(width, dp(520))
            height = dp(preferredHeight.coerceIn(0, maximumHeight))
            topMargin = top
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val fraction = savedProgress
        adjusting = true
        super.onLayout(changed, left, top, right, bottom)
        reader.scrollTo(0, (fraction * travel).roundToInt())
        offset = fraction * travel
        adjusting = false
    }

    fun rewind() {
        savedProgress = 0.0
        offset = 0.0
        reader.scrollTo(0, 0)
        previous = 0
        tick()
    }

    fun tick() {
        removeCallbacks(step)
        if (!timed || visibility != VISIBLE || !running() || popup?.isShowing == true ||
            fingerDown || travel <= 0 || offset >= travel) {
            previous = 0
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (previous != 0L) {
            offset = (offset + (now - previous).coerceAtMost(100) * travel / (1000.0 * seconds)).coerceAtMost(travel.toDouble())
            automatic = true
            reader.scrollTo(0, offset.roundToInt())
            automatic = false
        }
        previous = now
        postOnAnimationDelayed(step, 16L)
    }

    fun dismissSettings() { popup?.dismiss() }

    fun relayoutSettings() { if (popup?.isShowing == true) settings() }

    val enabled get() = prefs.getBoolean("promptEnabled", false)

    private fun shade() = prefs.getInt("promptShade", 0).coerceIn(shades.indices)
    private fun size() = prefs.getInt("promptTextSize", 24).coerceIn(16, 48)


    private fun refresh() {
        val value = prefs.getString("promptScript", "").orEmpty()
        val changed = script.text.toString() != value
        if (changed) script.text = value
        seconds = prefs.getInt("promptSeconds", 60).coerceIn(1, 5999)
        timed = prefs.getBoolean("promptTimed", false)
        script.appearance(shade(), size())
        background = readerBackground(shade(), dp(14).toFloat())
        visibility = if (enabled && value.isNotBlank()) VISIBLE else GONE
        if (changed) rewind()
        requestLayout()
    }

    private fun readerBackground(shade: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(Color.argb(shadeAlpha[shade], 0, 0, 0))
    }

    fun settings() {
        dismissSettings()
        val landscape = activity.root.width > activity.root.height
        val scale = minOf(activity.root.width / (if (landscape) 640f else 294f),
            activity.root.height / (if (landscape) 294f else 640f))
        val u = InspectorUi(activity, scale)
        val cyan = Color.rgb(77, 211, 239)
        val panel = u.column().apply {
            background = u.shape(Color.rgb(29, 29, 31), 16f, Color.rgb(65, 65, 68))
            setPadding(u.px(14f), u.px(8f), u.px(14f), u.px(8f))
            isFocusableInTouchMode = true
            accessibilityPaneTitle = "Teleprompter"
        }
        val window = PopupWindow(panel, u.px(if (landscape) 300f else 282f), -2, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            elevation = u.px(12f).toFloat()
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        popup = window
        window.setOnDismissListener { if (popup === window) popup = null }
        val header = u.row()
        header.addView(u.text("Teleprompter", 12f, bold = true), LayoutParams(0, u.px(34f), 1f))
        header.addView(u.text("Done", 11f, cyan).apply {
            gravity = Gravity.CENTER
            setOnClickListener { window.dismiss() }
        }, LayoutParams(u.px(44f), u.px(34f)))
        u.add(panel, header)
        val content = u.column()
        val scroll = object : ScrollView(activity) {
            private val visible = Rect()
            override fun onMeasure(width: Int, height: Int) {
                activity.root.getWindowVisibleDisplayFrame(visible)
                val maxHeight = minOf(u.px(if (landscape) 216f else 498f),
                    visible.height() - u.px(62f)).coerceAtLeast(u.px(70f))
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
            }
        }.apply { addView(content) }
        u.add(panel, scroll)

        fun note(text: String) = u.text(text, 9f, Color.LTGRAY).apply {
            setPadding(0, u.px(4f), 0, u.px(4f))
        }
        u.toggle(content, "Enable teleprompter", enabled) {
            prefs.edit().putBoolean("promptEnabled", it).apply()
            refresh()
        }
        (content.getChildAt(0) as Switch).thumbTintList = android.content.res.ColorStateList.valueOf(cyan)
        u.add(content, note("Your script appears on the camera preview and stays out of the video."))
        u.divider(content)
        u.add(content, u.text("Scrolling", 10f, Color.LTGRAY, true), 22f)
        val scrolling = u.column()
        u.add(content, scrolling)
        var expanded = false
        fun renderScrolling() {
            scrolling.removeAllViews()
            u.segments(scrolling, listOf("Scroll", "Duration"), if (timed) "Duration" else "Scroll") {
                prefs.edit().putBoolean("promptTimed", it == "Duration").apply()
                refresh()
                renderScrolling()
            }
            if (timed) {
                val readout = u.text(timeLabel(seconds.toDouble(), false), 11f, Color.LTGRAY)
                val reading = u.disclosure("Reading time", expanded) { expanded = !expanded; renderScrolling() }
                reading.addView(readout, 1, LayoutParams(-2, -1).apply { rightMargin = u.px(8f) })
                u.add(scrolling, reading, 34f)
                if (expanded) {
                    val wheels = u.row()
                    fun wheel(label: String, suffix: String, max: Int, initial: Int) =
                        NumberPicker(activity).apply {
                            minValue = 0; maxValue = max; value = initial
                            displayedValues = Array(max + 1) { "$it $suffix" }
                            contentDescription = label
                            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
                            wheels.addView(this, LayoutParams(0, u.px(96f), 1f))
                        }
                    val minutes = wheel("Minutes", "min", 99, seconds / 60)
                    val remainder = wheel("Seconds", "sec", 59, seconds % 60)
                    val change = NumberPicker.OnValueChangeListener { _, _, _ ->
                        seconds = (minutes.value * 60 + remainder.value).coerceAtLeast(1)
                        remainder.value = seconds % 60
                        readout.text = timeLabel(seconds.toDouble(), false)
                        prefs.edit().putInt("promptSeconds", seconds).apply()
                    }
                    minutes.setOnValueChangedListener(change)
                    remainder.setOnValueChangedListener(change)
                    u.add(scrolling, wheels)
                }
            }
            u.add(scrolling, note(if (timed) "Scrolling starts with recording and pauses with it. Swipe to another line to continue at the same speed."
                else "Swipe the script as you read."))
        }
        renderScrolling()

        u.divider(content)
        u.add(content, u.text("Script", 10f, Color.LTGRAY, true), 22f)
        val input = EditText(activity).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            textSize = 15f
            hint = "Write or paste your script…"
            contentDescription = "Script"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(script.text)
            gravity = Gravity.TOP
            background = u.shape(Color.rgb(40, 40, 43))
            setPadding(u.px(8f), u.px(7f), u.px(8f), u.px(7f))
        }
        u.add(content, input, 150f)

        u.divider(content)
        u.add(content, u.text("Appearance", 10f, Color.LTGRAY, true), 22f)
        val shadeValue = u.text(shades[shade()], 11f, Color.LTGRAY)
        val sample = PromptText().apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun sampleStyle() {
            sample.text = input.text.take(120).toString().lineSequence().firstOrNull { it.isNotBlank() }
                ?: "Read at your own pace."
            sample.appearance(shade(), size())
            sample.background = readerBackground(shade(), u.px(10f).toFloat())
        }
        val backgroundRow = u.disclosure("Background", false) {
            activity.choose("Background", shades, shade(), shadeValue) { index ->
                prefs.edit().putInt("promptShade", index).apply()
                shadeValue.text = shades[index]
                refresh()
                sampleStyle()
            }
        }
        backgroundRow.addView(shadeValue, 1, LayoutParams(-2, -1).apply { rightMargin = u.px(8f) })
        u.add(content, backgroundRow, 38f)
        u.slider(content, "Text size", size().toFloat(), 16f, 48f, format = { "${(it / 2).roundToInt() * 2} pt" }) {
            prefs.edit().putInt("promptTextSize", (it / 2).roundToInt() * 2).apply()
            refresh()
            sampleStyle()
        }
        u.add(content, u.column().apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.rgb(66, 66, 66), Color.rgb(235, 235, 235)))
            setPadding(u.px(8f), u.px(8f), u.px(8f), u.px(8f))
            u.add(this, sample, 80f)
        })
        sampleStyle()
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(text: android.text.Editable?) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                prefs.edit().putString("promptScript", text.toString()).apply()
                refresh()
                sampleStyle()
            }
        })
        window.showAtLocation(activity.root, if (landscape) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            if (landscape) u.px(6f) else 0, u.px(6f))
        panel.requestFocus()
    }
}
