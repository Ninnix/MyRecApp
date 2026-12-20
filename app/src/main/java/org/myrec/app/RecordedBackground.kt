package org.myrec.app

import android.graphics.Bitmap
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future

/** A candidate cannot change temporal history until the muxer accepts its timestamp. */
class RecordedBackground(val path: File,private val fps: Int,private val publish: (Bitmap,Double)->Unit,private val failure: (Throwable)->Unit,context: android.content.Context?=null) : Closeable {
    private data class Candidate(val bitmap: Bitmap,val effects: List<Effect>,val started:Long)
    // Create and sync the journal on the storage worker only when a mask exists.
    private val writer=lazy { BackgroundJournal.Writer(path,Native::maskPack) }
    // Never compete with camera composition for Vulkan work while recording.
    private val accelerator=context?.let { PersonGpu(it,PersonGpu.HEXAGON) }
    private val backdrop=BackgroundRenderer()
    private val renderer=BackgroundRenderer()
    private val preparation=Executors.newSingleThreadExecutor { task ->
        Thread(task,"mask-preparation")
    }
    private val preparationWork=context?.let { FrameWork(it) }
    internal var stageTime:((String,Double)->Unit)?=null
    private data class Prepared(val mask:FloatArray,val background:Bitmap)
    private val frameWork=context?.let { FrameWork(it) }
    private val worker=Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            task.run()
        },"recorded-background")
    }
    // Bound all three stages together so a slow driver cannot queue stale previews.
    private val candidates=linkedMapOf<Long,Candidate>()
    private var processing=0
    private val storage=Executors.newSingleThreadExecutor()
    private var saved:Future<*>?=null
    private var indexed=false
    private var lastCadence: Pair<List<Effect>,Long>?=null
    private var closed=false
    @Volatile private var problem: Throwable?=null
    @Volatile internal var offered=0;private set
    @Volatile internal var accepted=0;private set
    @Volatile internal var lastInput=0L;private set
    @Volatile internal var lastOutput=0L;private set
    @Volatile var effects: List<Effect> = emptyList()
    @Volatile var running=true
    @Synchronized fun offer(stamp: Long,read: ()->Bitmap) {
        if (closed || !running || problem!=null || effects.none { it.enabled && it.kind in BackgroundEffect.kinds }) return
        val time=stamp/1000
        while (candidates.isNotEmpty() && time-candidates.keys.first()>=500000) rejected(candidates.keys.first())
        if (processing+candidates.size>=3 || time in candidates) return
        val start=System.nanoTime()
        candidates[time]=Candidate(read(),effects,start)
        offered++;lastInput=time
    }
    @Synchronized fun rejected(stamp: Long) {
        candidates.remove(stamp)?.bitmap?.recycle()
    }
    @Synchronized fun accepted(stamp: Long,time: Double,frame: Int=-1) {
        lastOutput=stamp
        val sample=candidates.remove(stamp) ?: return
        stageTime?.invoke("encoder",(System.nanoTime()-sample.started)/1e6)
        accepted++
        if (frame>=0) indexed=true
        processing++
        // Only a standalone effect can read the original bitmap. Other
        // stacks must first apply the effects preceding segmentation.
        val auto=sample.effects.singleOrNull { it.enabled }?.takeIf { it.kind=="Auto Background" }
        val pending=auto?.let { effect -> preparation.submit<Prepared?> {
            val fx=effect.sampled(time)
            if (BackgroundEffect.choice(fx,"view")=="Original" || fx.number("intensity",1f)<=0) return@submit null
            val started=preparationWork?.begin() ?: System.nanoTime()
            try {
                val origin=fx.values["origin"]?.toDoubleOrNull() ?: 0.0
                val background=java.util.concurrent.FutureTask { backdrop.background(sample.bitmap,fx,maxOf(0.0,time-origin)) }
                val mask=accelerator?.mask(sample.bitmap,background) ?: Person.mask(sample.bitmap)
                background.run()
                Prepared(mask,background.get())
            } finally {
                stageTime?.invoke("prepare",(System.nanoTime()-started)/1e6)
                preparationWork?.finish(started)
            }
        } }
        worker.execute {
            try {
                val prepared=pending?.get()
                val start=frameWork?.begin()
                try { render(sample,time,frame,prepared) }
                finally {
                    stageTime?.invoke("read_to_render",(System.nanoTime()-sample.started)/1e6)
                    prepared?.background?.recycle()
                    if (start!=null) frameWork?.finish(start)
                }
            }
            catch (error: Throwable) { sample.bitmap.recycle();problem=error;failure(error) }
            finally { synchronized(this) { processing-- } }
        }
    }
    private fun render(sample: Candidate,time: Double,frame: Int,prepared:Prepared?) {
        val bitmap=sample.bitmap
        val enabled=sample.effects.filter { it.enabled && it.kind!="Dolly Zoom" && (it.kind!="Crash Zoom" || it.values["triggered"]=="1") }
        val chain=enabled.filter { it.kind=="Color LUTs" }+EffectOrder.ordered(enabled).filter { it.kind!="Color LUTs" }
        for (original in chain) {
            val fx=original.sampled(time)
            if (fx.kind in BackgroundEffect.kinds) {
                val track=fx.values["matteTrack"] ?: fx.id
                val prefix=BackgroundEffect.prefix(chain,original).map { it.sampled(time) }
                val signature=renderer.signature(fx,prefix)
                val input=renderer.inputSignature(prefix)
                // Prefix/control changes start a new temporal window, even if the effect id survives.
                renderer.render(bitmap,fx,time,fx.values["origin"]?.toDoubleOrNull() ?: 0.0,"$track:$signature",
                    personMask=prepared?.mask,backgroundFrame=prepared?.background,capture={ raw,final ->
                    saved?.get()
                    val record=BackgroundJournal.Sample(track,signature,raw,final,input,frame=frame)
                    saved=storage.submit { writer.value.append(record) }
                })
            } else {
                if (fx.kind=="Negative Strobe" && TimeEffects.negative(original.copy(phase=EffectPhase(0.0)),time,fps.toDouble())) Native.workingNegative(bitmap,fx.strength(0.0,1.0))
                Effects.correct(bitmap,fx,fx.strength(0.0,1.0),elapsed=time-(fx.values["origin"]?.toDoubleOrNull() ?: 0.0),frame=(time*fps).toLong(),decorate=false)
            }
            FrameEffects.liveGeometry(bitmap,fx,fx.strength(0.0,1.0))
            val id=Effects.pixelId(fx)
            if (id==5) Quantization.apply(bitmap,fx,fx.strength(0.0,1.0))
            else if (id>0) Native.image(bitmap,id,fx.strength(0.0,1.0),fx.number("colors",5f),fx.number("smoothing",.5f),fx.number("dither")==1f,fx.number("palette").toInt(),fx.number("bw")==1f)
        }
        for (fx in chain.filter { it.kind=="Letterbox" || FrameEffects.modern(it) && it.kind=="Widescreen 1953" })
            FrameEffects.decorate(bitmap,fx.sampled(time),fx.strength(0.0,1.0))
        val cadence=EffectCadence(chain.filter { ExistingEffects.modern(it) }.map { it.copyEffect().apply {
            from=values["rangeStart"]?.toDoubleOrNull() ?: values["origin"]?.toDoubleOrNull() ?: 0.0;to=604800.0
        } }).hold(time)
        val held=cadence?.let { sample.effects to it.index }
        if (effects===sample.effects && (held==null || held!=lastCadence)) { lastCadence=held;publish(bitmap,time) } else bitmap.recycle()
    }
    fun finish(source: File?) {
        synchronized(this) {
            closed=true
            candidates.values.forEach { it.bitmap.recycle() }
            candidates.clear()
        }
        if (accepted>0) preparation.execute { preparationWork?.close();accelerator?.close();backdrop.close() }
        preparation.shutdown()
        if (accepted>0) worker.execute { frameWork?.close() }
        worker.shutdown();check(worker.awaitTermination(30,TimeUnit.SECONDS)) { "Recorded masks did not finish" }
        check(preparation.awaitTermination(5,TimeUnit.SECONDS))
        storage.shutdown()
        try {
            saved?.get()
            problem?.let { throw it }
            if (writer.isInitialized() && source!=null && source.isFile && source.length()>0)
                writer.value.finish(SourceAudio.identity(source) { false },if (indexed) movieTimes(source) else null)
        } finally {
            renderer.close()
            if (writer.isInitialized()) {
                writer.value.close()
                if (writer.value.count==0) path.delete()
            }
        }
    }
    override fun close() { finish(null) }
    companion object {
        fun movieTimes(source: File): DoubleArray {
            val extractor=android.media.MediaExtractor()
            try {
                extractor.setDataSource(source.path)
                val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/")==true }
                extractor.selectTrack(track)
                var values=DoubleArray(4096);var count=0
                while (extractor.sampleTime>=0) {
                    require(count<3000000)
                    if (count==values.size) values=values.copyOf(minOf(3000000,count*2))
                    values[count++]=extractor.sampleTime/1_000_000.0;extractor.advance()
                }
                return values.copyOf(count)
            } finally { extractor.release() }
        }
    }
}
