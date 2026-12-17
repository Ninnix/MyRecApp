package org.myrec.app

import kotlin.math.*

// Move the contiguous run under the finger. A copied or disjoint run with
// a different source clock must not be pulled into the intervening gap.
internal class EffectRange(private val project: Project, private val owner: Clip, val effect: Effect) {
    private val sound = !owner.video || owner.audio && effect.kind in Effects.audio
    private fun accepts(c: Clip) = c===owner || c.track==owner.track && (if (sound) c.audio else c.video)
    private val matching = project.clips.filter(::accepts).flatMap { clip ->
        clip.effects.filter { it.id==effect.id && it.kind==effect.kind }.map { clip to it }
    }
    private fun span(c: Clip,e: Effect)=TimelineSpan(c.start+e.from,min(c.end,c.start+e.to))
    private val run=TimelineRules.union(matching.map { (c,e) -> span(c,e) }).firstOrNull {
        it.contains(owner.start+effect.from)
    } ?: span(owner,effect)
    private val parts=matching.filter { (c,e) -> e===effect || span(c,e).intersection(run)!=null }
    val start get()=run.start
    val end get()=run.end
    val shared get()=parts.size>1
    val movable get()=effect.subtitle==null && effect.kind !in setOf("Freeze Frame","Placement","Step Printing","Undercranking")
    fun select(editor: Editor, all: Boolean) {
        editor.clearSelection()
        if (all) editor.selected.addAll(parts.map { it.first.id }) else editor.selected.add(owner.id)
    }

    fun apply(editor: Editor, from: Double, to: Double) {
        require(editor.project===project && project.clips.any { it===owner } && owner.effects.any { it===effect }) { "Reopen the effect to edit its timing" }
        require(movable && from>=0 && to<=project.duration && to-from>=1.0/project.fps-.000001)
        if (from==start && to==end) return
        val range=TimelineSpan(from,to)
        val targets=project.clips.filter(::accepts).mapNotNull { c ->
            range.intersection(TimelineSpan(c.start,c.end))?.let { c to it }
        }.sortedBy { it.second.start }
        require(targets.isNotEmpty()) { "Choose a range containing media on this track" }
        require(targets.zipWithNext().none { it.first.second.end>it.second.second.start+.000001 }) {
            "Select a single layer before moving an effect across overlaps"
        }
        val nextId=if (parts.size==matching.size) effect.id else uid()
        val updates=targets.map { (clip,window) ->
            val old=parts.firstOrNull { it.first.id==clip.id }?.second
            val template=old ?: effect
            require(clip.effects.none { e -> e!==old && e.kind==effect.kind &&
                span(clip,e).intersection(window)!=null && effect.kind !in setOf("Text","Image") }) {
                "This range overlaps another ${effect.kind} effect"
            }
            require(old!=null || template.motion==null && template.parameters.none { it.keyframes.isNotEmpty() } &&
                template.values["matteJournal"]==null && template.kind!="Stabilize") {
                "Animated or tracked effects need a separate edit on this source"
            }
            val moved=template.copyEffect().copy(id=nextId,from=window.start-clip.start,to=window.end-clip.start)
            if (old==null) {
                moved.phase=null
                moved.values.remove("clockEnd")
                moved.values.remove("origin")
            }
            Triple(clip,old,moved)
        }
        editor.change {
            for ((clip,fx) in parts) if (updates.none { it.second===fx }) clip.effects.remove(fx)
            for ((clip,old,moved) in updates) {
                if (old==null) clip.effects.add(moved) else clip.effects[clip.effects.indexOf(old)]=moved
            }
            editor.clearSelection()
            editor.cursor=targets.first().second.start
        }
    }
}
