package org.myrec.app

import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.text.TextUtils
import android.view.*
import android.widget.*
import java.util.concurrent.Executors

internal class UnusedTakePicker(
    private val ui: InspectorUi,
    private val list: LinearLayout,
    private val takes: List<Clip>,
    private val selected: MutableList<Clip>,
    private val insert: TextView,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val images = mutableMapOf<String, ImageView>()

    init { render() }

    fun close() { worker.shutdownNow() }

    private fun thumbnail(take: Clip) = images.getOrPut(take.path) {
        ImageView(ui.a).apply {
            background = ui.shape(Color.BLACK,4f)
            clipToOutline = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            worker.execute {
                val frame = runCatching {
                    if (take.photo) PhotoSource.frame(take.path,144,108) else {
                        val reader = MediaMetadataRetriever()
                        try {
                            reader.setDataSource(take.path)
                            SourceMirror.frame(take.path,reader.getScaledFrameAtTime((take.sourceIn*1000000).toLong(),
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,144,108))
                        } finally { reader.release() }
                    }
                }.getOrNull()
                ui.a.runOnUiThread { if (worker.isShutdown) frame?.recycle() else setImageBitmap(frame) }
            }
        }
    }

    private fun render(): Unit = with(ui) {
        list.removeAllViews()
        insert.isEnabled = selected.isNotEmpty()
        insert.alpha = if (insert.isEnabled) 1f else .4f
        insert.text = if (selected.isEmpty()) "Insert" else "Insert ${selected.size}"
        fun section(name: String) {
            add(list,text(name,10f,Color.LTGRAY,true),30f)
        }
        fun item(take: Clip, index: Int = -1) {
            val ordered = index >= 0
            val row = row().apply {
                background = shape()
                isFocusable = true
                contentDescription = if (ordered) "Remove item ${index+1} from selection" else "Add take ${take.displayName}"
                setOnClickListener {
                    if (ordered) selected.removeAt(index) else selected.add(take)
                    render()
                }
            }
            row.addView(text(if (ordered) "${index+1}" else "⊕",if (ordered) 12f else 17f,Panels.RED,true)
                .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(px(25f),-1))
            val image = thumbnail(take)
            (image.parent as? ViewGroup)?.removeView(image)
            row.addView(image,LinearLayout.LayoutParams(px(41f),px(31f)))
            val labels = column()
            add(labels,text(take.displayName,10.5f).apply { maxLines=2;ellipsize=TextUtils.TruncateAt.MIDDLE })
            add(labels,text(timeLabel(take.duration),9f,Color.LTGRAY))
            row.addView(labels,LinearLayout.LayoutParams(0,-2,1f).apply { leftMargin=px(7f) })
            if (ordered) {
                row.addView(text("⊗",15f,Color.LTGRAY))
                val grip = object : TextView(a) {
                    override fun onTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_DOWN)
                            row.startDragAndDrop(null, View.DragShadowBuilder(row), take, 0)
                        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                        return true
                    }

                    override fun performClick(): Boolean {
                        super.performClick()
                        a.choose("Move item", selected.map { it.displayName }, index, this) { target ->
                            if (index != target) {
                                selected.add(target, selected.removeAt(index))
                                render()
                            }
                        }
                        return true
                    }
                }.apply {
                    text = "≡"
                    setTextColor(Color.LTGRAY)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 17f * scale)
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isClickable = true
                    contentDescription = "Drag item ${index+1} to reorder"
                }
                row.addView(grip,LinearLayout.LayoutParams(px(32f),-1))
                row.setOnDragListener { view,event ->
                    val moving = event.localState as? Clip ?: return@setOnDragListener false
                    when (event.action) {
                        DragEvent.ACTION_DRAG_ENTERED -> view.background=shape(Color.rgb(78,48,53))
                        DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> view.background=shape()
                        DragEvent.ACTION_DROP -> if (selected.remove(moving)) {
                            selected.add(index,moving)
                            render()
                        }
                    }
                    true
                }
            }
            add(list,row,48f)
            gap(list,2f)
        }
        if (selected.isNotEmpty()) section("Playback order")
        selected.forEachIndexed { index,take -> item(take,index) }
        val used = selected.mapTo(hashSetOf()) { it.path }
        if (used.size < takes.size) {
            section("Available takes")
            for (take in takes) if (take.path !in used) item(take)
            gap(list)
            add(list,text("Tap takes in playback order. Drag the selected rows to rearrange them.",9f,Color.LTGRAY))
        }
    }
}
