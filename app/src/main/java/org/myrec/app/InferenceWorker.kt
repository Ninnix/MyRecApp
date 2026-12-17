package org.myrec.app

import android.app.Service
import android.content.*
import android.os.*
import java.io.Closeable
import java.io.InterruptedIOException
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.*

internal const val protocol="org.myrec.app.inference"
internal const val hello=IBinder.FIRST_CALL_TRANSACTION
internal const val infer=hello+1

// Binder copies float arrays element by element on some Android releases.
// Pass only a descriptor. A single request owns the buffer until its reply.
internal inline fun <T> SharedMemory.floats(block:(FloatBuffer)->T):T {
    val buffer=mapReadWrite()
    try { return block(buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()) }
    finally { SharedMemory.unmap(buffer) }
}

internal inline fun Parcel.samples(size:Int,block:(FloatArray)->FloatArray?) =
    SharedMemory.CREATOR.createFromParcel(this).use { memory ->
        require(memory.size==size*4)
        memory.floats { values ->
            val input=FloatArray(size)
            values.get(input)
            val output=block(input)
            if (output!=null) {
                check(output.size<=size)
                values.rewind()
                values.put(output)
            }
        }
    }

internal class InferenceWorker(private val app:Context, private val type:Class<out Service>) : ServiceConnection,Closeable {
    private val ready=CountDownLatch(1)
    private val worker=Executors.newSingleThreadExecutor()
    @Volatile private var service:IBinder?=null
    @Volatile var pid=0
        private set
    private var bound=false
    override fun onServiceConnected(name:ComponentName,binder:IBinder) {
        if (ready.count>0) { service=binder;ready.countDown() }
    }
    override fun onServiceDisconnected(name:ComponentName) { service=null;ready.countDown() }
    override fun onBindingDied(name:ComponentName)=onServiceDisconnected(name)
    override fun onNullBinding(name:ComponentName)=onServiceDisconnected(name)

    private fun <T> call(code:Int,write:(Parcel)->Unit,read:(Parcel)->T):T {
        val data=Parcel.obtain()
        val reply=Parcel.obtain()
        try {
            data.writeInterfaceToken(protocol)
            write(data)
            check(service?.transact(code,data,reply,0)==true)
            reply.readException()
            return read(reply)
        } finally { data.recycle();reply.recycle() }
    }

    fun <T> run(cancelled:()->Boolean,write:(Parcel)->Unit,read:(Parcel)->T):T {
        if (!bound) {
            bound=app.bindService(Intent(app,type),this,Context.BIND_AUTO_CREATE)
            check(bound && ready.await(4,TimeUnit.SECONDS))
        }
        val result=worker.submit<T> {
            if (pid==0) pid=call(hello,{},{ it.readInt() })
            call(infer,write,read)
        }
        val deadline=SystemClock.elapsedRealtime()+if (type==AudioGpuService::class.java) 15000 else 120000
        try {
            while (true) {
                if (cancelled()) throw InterruptedIOException("Inference cancelled")
                try { return result.get(30,TimeUnit.MILLISECONDS) }
                catch (e:TimeoutException) { if (SystemClock.elapsedRealtime()>=deadline) throw e }
            }
        } finally {
            if (!result.isDone && pid>0 && pid!=Process.myPid() && service?.isBinderAlive==true)
                Process.killProcess(pid)
        }
    }

    override fun close() {
        if (bound) app.unbindService(this)
        bound=false
        worker.shutdownNow()
    }
}
