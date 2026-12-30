package org.myrec.app

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlin.math.*

// Register each picture against its predecessor. The camera may
// shift its optical center during a lens switch, so also search for offset.
private class ZoomFrame(val b: Bitmap) {
    val w=b.width
    val h=b.height
    val data=IntArray(w*h)
    init {
        b.getPixels(data,0,w,0,0,w,h)
        for(i in data.indices) {
            val p=data[i]
            data[i]=(p shr 16 and 255)+2*(p shr 8 and 255)+(p and 255)
        }
    }
    // At a physical lens change the two image centers can show different
    // objects. Track features in overlapping crops with the same pixel scale.
    // Choose the offset by inlier count, independent of the expected zoom.
    fun track(cur: ZoomFrame): Pair<Double,Double>? {
        var best=0
        var result: Pair<Double,Double>?=null
        fun ratio(m: FloatArray)=hypot(m[0],m[1]).toDouble()
        // Search wider offsets first, then finer offsets at higher resolution.
        for ((size,spacing) in listOf(288 to 20,384 to 20,512 to 20,512 to 32,640 to 32)) {
            val scale=size.toDouble()/max(w,h)
            fun reduced(image: Bitmap)=Bitmap.createScaledBitmap(image,(w*scale).roundToInt(),(h*scale).roundToInt(),true)
            val first=reduced(b)
            val second=reduced(cur.b)
            try {
                for (i in -4..4) for (j in -4..4) {
                    val dx=i*first.width/spacing
                    val dy=j*first.height/spacing
                    fun overlap(image: Bitmap,sign: Int)=Bitmap.createBitmap(image,max(0,sign*dx),max(0,sign*dy),
                        image.width-abs(dx),image.height-abs(dy))
                    val left=overlap(first,1)
                    val right=overlap(second,-1)
                    try {
                        val forward=Native.similarity(left,right)
                        if (forward[4]<=best) continue
                        val reverse=Native.similarity(right,left)
                        val inliers=min(forward[4],reverse[4]).toInt()
                        if (inliers>best && inliers>=6 && abs(ln(ratio(forward)*ratio(reverse)))<.03) {
                            best=inliers
                            result=ratio(forward) to ratio(reverse)
                        }
                    } finally {
                        if (left!==first) left.recycle()
                        if (right!==second) right.recycle()
                    }
                }
            } finally {
                if (first!==b) first.recycle()
                if (second!==cur.b) second.recycle()
            }
            if (best>=12) break
        }
        return result
    }

    fun estimate(cur: ZoomFrame):Pair<Double,Double> {
        check(w==cur.w && h==cur.h && min(w,h)>=400)
        val n=28
        val m=18
        val a=IntArray(n*m)
        val x=IntArray(n*m)
        val y=IntArray(n*m)
        var s=0.0
        var ss=0.0
        for(i in a.indices) {
            x[i]=((i%n-(n-1)*.5)*w*.64/n).roundToInt()
            y[i]=((i/n-(m-1)*.5)*h*.64/m).roundToInt()
            val v=cur.data[(h/2+y[i])*w+w/2+x[i]]
            a[i]=v
            s+=v
            ss+=v*v
        }
        val variance=ss-s*s/a.size
        check(variance>0)
        var best=-1.0
        var z=0.0
        var dx=0
        var dy=0
        val pos=IntArray(a.size)
        fun search(scales:List<Double>,xs:IntProgression,ys:IntProgression) {
            for(scale in scales) {
                if (scale<.74 || scale>1.3) continue
                for(i in pos.indices)pos[i]=(h/2+(y[i]/scale).roundToInt())*w+w/2+(x[i]/scale).roundToInt()
                for(j in ys)for(k in xs) {
                    var r=0
                    var rr=0
                    var ra=0
                    val off=j*w+k
                    for(i in a.indices) {
                        val v=data[pos[i]+off]
                        r+=v
                        rr+=v*v
                        ra+=a[i]*v
                    }
                    val similarity=(ra-r*s/a.size)/sqrt(variance*(rr-r.toDouble()*r/a.size))
                    if(similarity>best) { best=similarity;z=scale;dx=k;dy=j }
                }
            }
        }
        search((37..63).map{it/50.0},-18..18 step 3,-18..18 step 3)
        search((-6..6).map { z+it*.005 },dx-3..dx+3,dy-3..dy+3)
        search((-6..6).map { z+it*.001 },dx-1..dx+1,dy-1..dy+1)
        // Whole-pixel matches bias small steps towards 1.0. Refine the
        // transform with bilinear samples before accumulating the ratios.
        var cx=dx.toDouble()
        var cy=dy.toDouble()
        for (delta in listOf(.6,.3,.15,.075)) {
            val center=z
            val left=cx
            val top=cy
            best=-1.0
            for (dz in -1..1) for (j in -1..1) for (k in -1..1) {
                val scale=center+dz*delta*.01
                val dx=left+k*delta
                val dy=top+j*delta
                var r=0.0
                var rr=0.0
                var ra=0.0
                for (i in a.indices) {
                    val u=w/2+dx+x[i]/scale
                    val v=h/2+dy+y[i]/scale
                    val p=v.toInt()*w+u.toInt()
                    val fx=u-u.toInt()
                    val fy=v-v.toInt()
                    val upper=data[p]+fx*(data[p+1]-data[p])
                    val lower=data[p+w]+fx*(data[p+w+1]-data[p+w])
                    val b=upper+fy*(lower-upper)
                    r+=b
                    rr+=b*b
                    ra+=a[i]*b
                }
                val score=(ra-r*s/a.size)/sqrt(variance*(rr-r*r/a.size))
                if (score>best) { best=score; z=scale; cx=dx; cy=dy }
            }
        }
        return z to best
    }
}

object ZoomMotion {
    private data class Step(val at: Double, val dt: Double, val change: Double)

    // Match YouRec's check-preset-zoom.py acceptance limits. Only the two
    // uninterrupted double-tap sweeps belong to this measurement.
    fun checkTake(path: String, report: (String) -> Unit) {
        val extractor=MediaExtractor()
        val times=sortedSetOf<Long>()
        try {
            extractor.setDataSource(path)
            extractor.selectTrack((0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true
            })
            while (extractor.sampleTime in 0..7500000L) {
                times.add(extractor.sampleTime)
                if (!extractor.advance()) break
            }
        } finally { extractor.release() }
        val moves=mutableListOf<MutableList<Step>>()
        var confidence=1.0
        VideoDecoder(path).use { decoder ->
            fun at(t: Long): ZoomFrame {
                val b=checkNotNull(decoder.frame(t/1e6,800,800)) { "No decoded zoom frame at $t µs" }
                return ZoomFrame(b)
            }
            var prev=at(times.first())
            var before=times.first()
            for (t in times.drop(1)) {
                val current=at(t)
                var (zoom,score)=prev.estimate(current)
                // Interpolation smooths only the resampled side. Register
                // both ways so this bias doesn't accumulate over 30 frames.
                var (reverse,backScore)=current.estimate(prev)
                confidence=minOf(confidence,score,backScore)
                if (min(score,backScore)<=.6 || abs(ln(zoom*reverse))>=.03 || zoom !in .77..1.27 || reverse !in .77..1.27) {
                    val tracked=checkNotNull(prev.track(current)) { "Insufficient consistent features at $t µs" }
                    zoom=tracked.first
                    reverse=tracked.second
                    report("Feature tracking at $t µs: $zoom vs ${1/reverse}")
                }
                prev.b.recycle()
                check(abs(ln(zoom*reverse))<.03) { "Ambiguous scale at $t µs: $zoom vs ${1/reverse}" }
                val step=Step(t/1e6,(t-before)/1e6,(ln(reverse)-ln(zoom))*.5)
                if (step.change>.003) {
                    if (moves.isEmpty() || step.at-moves.last().last().at>.25) moves.add(mutableListOf())
                    moves.last().add(step)
                }
                prev=current
                before=t
            }
            prev.b.recycle()
        }
        report("Decoded ${times.size} frames, minimum correlation $confidence")
        var count=0
        for (move in moves) {
            val ratio=exp(move.sumOf { it.change })
            val elapsed=move.last().at-move.first().at
            if (ratio<1.10) continue
            report("Widening $ratio× in $elapsed s, largest step ${expm1(move.maxOf { it.change })*100}%")
            if (ratio !in 5.5..6.5) continue
            check(elapsed in .7..1.1) { "Expected a one-second zoom" }
            for (step in move) {
                check(step.dt>0 && step.dt<.055) {
                    "Zoom frame interval ${step.dt*1000} ms at ${step.at} s must be positive and below 55 ms"
                }
                val limit=ln(6.0)*1.875*step.dt+ln(1.03)
                check(step.change<=limit) {
                    "Discontinuous zoom at ${step.at} s over ${step.dt} s: ${expm1(step.change)} exceeds ${expm1(limit)}"
                }
            }
            count++
        }
        check(count==2) { "Expected two complete 6× to 1× sweeps, measured $count" }
    }
}
