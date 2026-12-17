package org.myrec.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.*
import android.view.Choreographer
import java.io.Closeable
import java.io.File
import java.io.InterruptedIOException
import java.lang.ref.WeakReference

internal class RestorationModel(private val kind:Int, directory:File, gpu:Boolean) : Closeable {
    private val handle=if (kind==2) Native.studioLoad(directory.path,2,gpu)
                       else Native.neuralLoad(directory.path,kind,2,gpu)
    init { check(handle!=0L) { "Cannot load the audio model" } }
    fun process(samples:FloatArray) = if (kind==2) Native.studioProcess(handle,samples)
                                      else Native.neuralProcess(handle,samples)
    override fun close() {
        if (kind==2) Native.studioFree(handle) else Native.neuralFree(handle)
    }
}

// One outstanding mono window per job. Keep driver faults outside the editor.
class AudioGpuService : Service() {
    private var model:RestorationModel?=null
    private var loaded:Pair<Int,String>?=null
    private val binder=object : Binder() {
        override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
            if (code!=hello && code!=infer) return super.onTransact(code,data,reply,flags)
            data.enforceInterface(protocol)
            if (reply==null) return false
            if (code==hello) {
                reply.writeNoException()
                reply.writeInt(Process.myPid())
                return true
            }
            val kind=data.readInt()
            val path=requireNotNull(data.readString())
            require(kind in 1..2)
            data.samples(if (kind==2) 192000 else 112455) { samples ->
                synchronized(this@AudioGpuService) {
                    val key=kind to path
                    if (loaded!=key) {
                        model?.close()
                        model=null
                        loaded=null
                        model=RestorationModel(kind,File(path),true)
                        loaded=key
                    }
                    val result=checkNotNull(model).process(samples)
                    check(result.size==samples.size)
                    reply.writeNoException()
                    result
                }
            }
            return true
        }
    }
    override fun onBind(intent:Intent)=binder
    @Synchronized override fun onDestroy() {
        model?.close()
        model=null
        super.onDestroy()
    }
}

internal class AudioAcceleration(private val kind:Int,private val directory:File,frames:Long,
                                private val cancelled:()->Boolean) : Closeable {
    companion object {
        @Volatile private var activity=WeakReference<MainActivity>(null)
        @Volatile private var unavailable=false
        fun configure(a:MainActivity) { activity=WeakReference(a) }
    }
    private val app=activity.get()?.applicationContext
    private val power=app?.getSystemService(PowerManager::class.java)
    // Shader compilation costs several short windows. VoiceFixer can stall
    // display composition even with a single dispatch in the command queue.
    private val candidate=frames>=30L*(if (kind==1) 44100 else 48000)
    private val started=SystemClock.uptimeMillis()
    private var cpu:RestorationModel?=null
    private var remote:InferenceWorker?=null
    private var memory:SharedMemory?=null
    private val ui=Handler(Looper.getMainLooper())
    @Volatile private var watching=false
    @Volatile private var stalled=false
    private val clock=object:Choreographer.FrameCallback {
        @Volatile var last=0L
        override fun doFrame(time:Long) {
            if (!watching) return
            if (last!=0L && time-last>50_000_000L) stalled=true
            last=time
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun allowed():Boolean {
        if (unavailable || stalled || !candidate || power==null || power.isPowerSaveMode ||
            MediaThermalGate.currentStatus()>=PowerManager.THERMAL_STATUS_MODERATE) return false
        if (watching && clock.last!=0L && System.nanoTime()-clock.last>80_000_000L) return false
        val interactive=power.isInteractive
        return (!interactive || kind==2) && activity.get()?.canUseAudioGpu(interactive,started)==true
    }

    internal val accelerated get()=remote!=null
    internal val processId get()=remote?.pid ?: 0
    fun process(samples:FloatArray):FloatArray {
        if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
        if (app!=null && cpu==null && allowed()) {
            try {
                if (!watching && power?.isInteractive==true) {
                    watching=true
                    ui.post { if (watching) Choreographer.getInstance().postFrameCallback(clock) }
                }
                val worker=remote ?: InferenceWorker(app,AudioGpuService::class.java).also { remote=it }
                val shared=memory ?: SharedMemory.create("audio",samples.size*4).also { memory=it }
                val output=shared.floats { values ->
                    values.put(samples)
                    worker.run({ cancelled() || !allowed() },{
                        it.writeInt(kind)
                        it.writeString(directory.path)
                        shared.writeToParcel(it,0)
                    },{})
                    values.rewind()
                    FloatArray(samples.size).also { values.get(it) }
                }
                check(output.size==samples.size && output.all { it.isFinite() })
                return output
            } catch (_:InterruptedIOException) {
                if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
            } catch (_:Exception) {
                unavailable=true
            }
        }
        stopGpu()
        if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
        val model=cpu ?: RestorationModel(kind,directory,false).also { cpu=it }
        return model.process(samples)
    }

    private fun stopGpu() {
        if (watching) {
            watching=false
            ui.post { Choreographer.getInstance().removeFrameCallback(clock) }
        }
        remote?.close()
        remote=null
        memory?.close()
        memory=null
    }
    override fun close() {
        stopGpu()
        cpu?.close()
        cpu=null
    }
}
