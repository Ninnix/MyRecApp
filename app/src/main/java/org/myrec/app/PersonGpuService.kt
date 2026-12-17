package org.myrec.app

import android.app.Service
import android.content.Intent
import android.os.*
import java.io.File

class PersonGpuService : Service() {
    private external fun openHtp(path:String):Long
    private external fun maskHtp(handle:Long,input:FloatArray):FloatArray?
    private external fun closeHtp(handle:Long)
    private var htp=0L
    private var tried=false
    private var handle=0L
    private fun asset(name: String,size: Long): File {
        val file=File(cacheDir,"gpu-$name")
        if (file.length()!=size) {
            val temporary=File(file.path+".tmp")
            assets.open("models/$name").use { input -> temporary.outputStream().use { input.copyTo(it) } }
            check(temporary.length()==size && temporary.renameTo(file))
        }
        return file
    }
    @Synchronized private fun mask(input:FloatArray,mode:Int):Pair<Int,FloatArray?> {
        require(input.size==3*192*192)
        val weights=asset("person-preview.bin",6131756)
        if (mode!=PersonGpu.VULKAN) {
            if (!tried) {
                tried=true
                if (File(applicationInfo.nativeLibraryDir,"libqwen_asr_htp.so").isFile) try {
                    System.loadLibrary("qwen_asr_htp")
                    htp=openHtp(weights.path)
                } catch (_: UnsatisfiedLinkError) {}
            }
            if (htp!=0L) {
                val result=maskHtp(htp,input)
                if (result!=null) return PersonGpu.HEXAGON to result
                closeHtp(htp)
                htp=0
            }
            if (mode==PersonGpu.HEXAGON) return 0 to null
        }
        if (handle==0L) handle=Native.personGpuLoad(asset("person-preview.param",16535).path,weights.path)
        check(handle!=0L)
        return PersonGpu.VULKAN to Native.personGpuMask(handle,input)
    }
    private val binder=object : Binder() {
        override fun onTransact(code: Int,data: Parcel,reply: Parcel?,flags: Int): Boolean {
            if (code!=PersonGpu.hello && code!=PersonGpu.infer) return super.onTransact(code,data,reply,flags)
            data.enforceInterface(PersonGpu.protocol)
            if (reply==null) return false
            if (code==PersonGpu.hello) { reply.writeNoException();reply.writeInt(Process.myPid());return true }
            val mode=data.readInt()
            data.samples(3*192*192) { input ->
                val start=System.nanoTime()
                val (backend,result)=mask(input,mode)
                if (backend!=0) check(result!=null && result.size==192*192)
                reply.writeNoException()
                reply.writeLong(System.nanoTime()-start)
                reply.writeInt(backend)
                result
            }
            return true
        }
    }
    override fun onBind(intent: Intent)=binder
    @Synchronized override fun onDestroy() {
        if (htp!=0L) closeHtp(htp)
        htp=0
        if (handle!=0L) Native.personGpuFree(handle)
        handle=0;super.onDestroy()
    }
}
