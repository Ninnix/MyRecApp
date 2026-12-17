package org.myrec.app

import android.app.Service
import android.content.*
import android.os.*
import java.io.Closeable
import java.io.File
import java.io.InterruptedIOException

// Keep vendor driver failures and the DSP session outside the editor process.
class SpeechService : Service() {
    private var handle=0L
    private var model:String?=null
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
            val path=requireNotNull(data.readString())
            val language=requireNotNull(data.readString())
            val audio=requireNotNull(data.createFloatArray())
            require(audio.size in 1..192000)
            synchronized(this@SpeechService) {
                if (model!=path) {
                    if (handle!=0L) Native.asrFree(handle)
                    handle=Native.asrLoad(path,4,true)
                    model=path
                }
                check(handle!=0L) { "Hexagon unavailable" }
                val before=Native.asrOperations(handle)
                val result=Native.asrTranscribe(handle,audio,language)
                val operations=Native.asrOperations(handle)-before
                check(result!=null && operations>0) { "Hexagon inference failed" }
                reply.writeNoException()
                reply.writeInt(operations)
                reply.writeByteArray(result)
            }
            return true
        }
    }

    override fun onBind(intent:Intent)=binder

    @Synchronized override fun onDestroy() {
        if (handle!=0L) Native.asrFree(handle)
        handle=0
        super.onDestroy()
    }
}

class SpeechSession(context:Context?,private val model:File) : Closeable {
    private val app=context?.applicationContext
    private var handle=0L
    private var remote:InferenceWorker?=null
    var operations=0
        private set
    companion object {
        @Volatile private var unavailable=false
    }

    internal val processId get()=remote?.pid ?: 0

    fun transcribe(audio:FloatArray,language:String,cancelled:()->Boolean={ false }):ByteArray? {
        operations=0
        if (cancelled()) throw InterruptedIOException("Captions cancelled")
        if (audio.size !in 1..192000 || audio.any { !it.isFinite() }) return null
        if (app!=null && !unavailable && handle==0L && File(app.applicationInfo.nativeLibraryDir,"libqwen_htp.so").isFile) {
            try {
                val device=remote ?: InferenceWorker(app,SpeechService::class.java).also { remote=it }
                val (count,text)=device.run(cancelled,{
                    it.writeString(model.absolutePath)
                    it.writeString(language)
                    it.writeFloatArray(audio)
                },{ it.readInt() to requireNotNull(it.createByteArray()) })
                operations=count
                return text
            } catch (e:InterruptedIOException) {
                throw e
            } catch (_:Exception) {
                unavailable=true
                remote?.close()
                remote=null
            }
        }
        // Retry only the interrupted chunk. Completed words stay checkpointed.
        if (cancelled()) throw InterruptedIOException("Captions cancelled")
        if (handle==0L) handle=Native.asrLoad(model.absolutePath,minOf(6,Runtime.getRuntime().availableProcessors()))
        check(handle!=0L) { "Cannot load the caption model" }
        return Native.asrTranscribe(handle,audio,language)
    }

    override fun close() {
        remote?.close()
        remote=null
        if (handle!=0L) Native.asrFree(handle)
        handle=0
    }
}
