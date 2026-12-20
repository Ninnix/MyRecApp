package org.myrec.app

import android.content.*
import android.graphics.Bitmap
import android.os.*
import java.io.Closeable
import java.util.concurrent.*

/** The camera worker owns this client. A driver failure retires its process
 * and leaves the original CPU model available to the same preview pipeline. */
class PersonGpu(context: Context, private val mode:Int=0) : Closeable {
    private val context=context.applicationContext
    private class Connection : ServiceConnection {
        val ready=CountDownLatch(1)
        val started=SystemClock.uptimeMillis()
        @Volatile var remote: IBinder?=null
        @Volatile var pid=0
        override fun onServiceConnected(name: ComponentName,service: IBinder) { remote=service;ready.countDown() }
        override fun onServiceDisconnected(name: ComponentName) { remote=null;ready.countDown() }
        override fun onBindingDied(name: ComponentName) { remote=null;ready.countDown() }
        override fun onNullBinding(name: ComponentName) { ready.countDown() }
    }
    private var connection: Connection?=null
    private var worker: ExecutorService?=null
    private var input: FloatArray?=null
    private var memory:SharedMemory?=null
    private var initialized=false
    private var warmup: Future<FloatArray>?=null
    private var warmupAt=0L
    @Volatile internal var inferenceNs=0L;private set
    @Volatile var backend=0;private set
    val active get()=backend!=0 && initialized
    private var disabled=false
    companion object {
        const val HEXAGON=1
        const val VULKAN=2
        internal const val protocol="org.myrec.app.person"
        internal const val hello=IBinder.FIRST_CALL_TRANSACTION
        internal const val infer=hello+1
        @Volatile private var unavailable=false
    }
    internal val processId get()=connection?.pid ?: 0

    fun mask(bitmap: Bitmap, overlap: FutureTask<*>?=null): FloatArray? {
        if (unavailable || disabled) return null
        try {
            val state=connection ?: Connection().also {
                connection=it
                check(context.bindService(Intent(context,PersonGpuService::class.java),it,Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT))
            }
            if (state.ready.count>0) {
                check(SystemClock.uptimeMillis()-state.started<3000)
                return null
            }
            val remote=state.remote ?: error("GPU person service disconnected")
            val pixels=input ?: FloatArray(3*192*192).also { input=it }
            val shared=memory ?: SharedMemory.create("person",pixels.size*4).also { memory=it }
            val executor=worker ?: Executors.newSingleThreadExecutor().also { worker=it }
            fun request()=executor.submit<FloatArray> {
                val data=Parcel.obtain();val reply=Parcel.obtain()
                try {
                    if (state.pid==0) {
                        data.writeInterfaceToken(protocol)
                        check(remote.transact(hello,data,reply,0));reply.readException();state.pid=reply.readInt()
                        data.setDataSize(0);data.setDataPosition(0);reply.setDataSize(0);reply.setDataPosition(0)
                    }
                    shared.floats { values ->
                        values.put(pixels)
                        data.writeInterfaceToken(protocol)
                        data.writeInt(mode)
                        shared.writeToParcel(data,0)
                        check(remote.transact(infer,data,reply,0));reply.readException()
                        inferenceNs=reply.readLong()
                        backend=reply.readInt()
                        if (backend==0) return@submit FloatArray(0)
                        values.rewind()
                        FloatArray(192*192).also { values.get(it) }
                    }
                } finally { data.recycle();reply.recycle() }
            }
            // Warm-up results belong to an old frame. Keep CPU rendering until
            // shaders are ready, then request a mask for the current input.
            if (!initialized) {
                val pending=warmup
                if (pending==null) {
                    Native.personInput(bitmap,pixels);warmupAt=SystemClock.uptimeMillis();warmup=request();return null
                }
                if (!pending.isDone) {
                    check(SystemClock.uptimeMillis()-warmupAt<3000);return null
                }
                if (pending.get().isEmpty()) { disabled=true;close();return null }
                warmup=null;initialized=true
            }
            Native.personInput(bitmap,pixels)
            val pending=request()
            // The input is already copied. Use the waiting thread for the
            // backdrop without queuing a second inference or another bitmap.
            overlap?.run()
            val result=try { pending.get(500,TimeUnit.MILLISECONDS) }
                catch (error: Exception) { pending.cancel(true);throw error }
            if (result.isEmpty()) { disabled=true;close();return null }
            return result
        } catch (error: Exception) {
            android.util.Log.w("MyRec","Using CPU person masks",error)
            unavailable=true;backend=0
            connection?.pid?.takeIf { it>0 && it!=Process.myPid() }?.let { runCatching { Process.killProcess(it) } }
            close();return null
        }
    }
    override fun close() {
        connection?.let { runCatching { context.unbindService(it) } };connection=null
        warmup?.cancel(true);warmup=null
        worker?.shutdownNow();worker=null;backend=0;initialized=false
        memory?.close();memory=null
    }
}
