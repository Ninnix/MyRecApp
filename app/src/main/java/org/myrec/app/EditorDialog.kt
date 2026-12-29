package org.myrec.app

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import kotlin.math.min

internal class EditorDialog(
    private val a: MainActivity,
    title: String,
    action: String,
    content: View? = null,
    message: String? = null,
    cancelLabel: String? = "Cancel",
    remove: (() -> Unit)? = null,
    requireText: Boolean = false,
    input: EditText? = content as? EditText,
    submit: (EditorDialog) -> Unit = {},
) : Dialog(a, R.style.EditorDialog) {
    private val u = InspectorUi(a, a.resources.displayMetrics.density)
    private val accent = Color.rgb(255, 88, 103)
    private val feedback = TextView(a).apply {
        setTextColor(accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private fun button(label: String, primary: Boolean, click: () -> Unit) =
        Button(a, null, 0, R.style.DialogAction).apply {
            text = label
            minimumWidth = u.px(72f)
            minWidth = minimumWidth
            setTextColor(if (primary) accent else Color.rgb(229, 229, 234))
            background = u.shape(if (primary) Color.rgb(71, 37, 45) else Color.rgb(49, 49, 52), 13f)
            foreground = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x22ffffff), null, u.shape(radius = 13f))
            setPadding(u.px(10f), 0, u.px(10f), 0)
            setOnClickListener { click() }
        }

    val confirm = button(action, true) {
        feedback.visibility = View.GONE
        submit(this)
        if (feedback.visibility == View.GONE) dismiss()
    }
    val cancelButton = button(cancelLabel.orEmpty(), false) { cancel() }

    init {
        setTitle(title)
        val pad = u.px(16f)
        val panel = u.column().apply { setPadding(pad, pad, pad, pad) }
        val heading = TextView(a).apply {
            text = title
            gravity = Gravity.CENTER
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        val compact = content is EditText && cancelLabel != null && title.length <= 18 &&
            a.resources.configuration.fontScale <= 1.15f && a.resources.configuration.screenWidthDp >= 360
        if (compact) {
            val header = u.row()
            header.addView(cancelButton)
            heading.setPadding(u.px(5f), 0, u.px(5f), 0)
            header.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(confirm)
            u.add(panel, header)
        } else u.add(panel, heading)
        u.gap(panel, 14f)
        val body = content ?: TextView(a).apply {
            text = message
            textSize = 15f
            setLineSpacing(0f, 1.15f)
            setTextColor(Color.rgb(220, 220, 225))
        }
        val scroll = if (body is ScrollView || body is ListView) body else ScrollView(a).apply { addView(body) }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        u.add(panel, feedback)
        if (remove != null) {
            u.gap(panel)
            u.add(panel, button("Remove", false) { remove(); dismiss() }.apply { setTextColor(accent) })
        }
        if (!compact) {
            u.gap(panel, 14f)
            val row = u.row()
            if (cancelLabel != null) {
                row.addView(cancelButton)
                row.addView(View(a), LinearLayout.LayoutParams(u.px(8f), 1))
            }
            row.addView(confirm, LinearLayout.LayoutParams(0, -2, 1f))
            u.add(panel, row)
        }
        setContentView(panel)
        input?.apply {
            background = u.shape(Color.rgb(49, 49, 52), 12f)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(166, 166, 173))
            val inset = if (this === content) u.px(10f) else 0
            setPadding(pad, inset, pad, inset)
            if (this === content) {
                if (requireText) setSingleLine()
                minHeight = u.px(50f)
                requestFocus()
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            if (maxLines == 1) {
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, id, _ ->
                    if (id != EditorInfo.IME_ACTION_DONE) false
                    else { if (confirm.isEnabled) confirm.performClick(); true }
                }
            }
            fun update() {
                feedback.visibility = View.GONE
                confirm.isEnabled = !requireText || text.isNotBlank()
                confirm.alpha = if (confirm.isEnabled) 1f else .4f
            }
            update()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = update()
            })
        }
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(min(a.root.width, u.px(444f)), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    fun invalid(message: String) {
        feedback.text = message
        feedback.visibility = View.VISIBLE
    }
}
