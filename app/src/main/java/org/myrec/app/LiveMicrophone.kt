package org.myrec.app

import android.annotation.SuppressLint
import android.media.*
import android.os.Build
import android.os.Handler
import java.io.Closeable
import java.util.concurrent.Executors
import kotlin.math.*

/** Camera sessions never own this input. Every published buffer is an owned 48 kHz stereo copy. */
@SuppressLint("MissingPermission")
class LiveMicrophone(
    private val ui: Handler,
    private val changed: () -> Unit,
    private val failure: (Throwable) -> Unit,
    private val gainForDevice: (AudioDeviceInfo) -> Float,
    private val sample: (FloatArray, Long) -> Unit,
) : Closeable {
    val gain = RecordingGain()
    val readings = RecordingReadings()
    private val worker = Executors.newSingleThreadExecutor()
    private val stateLock = Any()
    @Volatile private var input: AudioRecord? = null
    @Volatile private var generation = 0
    @Volatile private var closed = false
    @Volatile var actual: AudioDeviceInfo? = null
        private set
    @Volatile var requested: AudioDeviceInfo? = null
        private set
    private var source = MediaRecorder.AudioSource.CAMCORDER
    @Volatile private var starting = false
    val running get() = input?.recordingState == AudioRecord.RECORDSTATE_RECORDING
    val sessionId get() = input?.audioSessionId
    val configuration get() = if (Build.VERSION.SDK_INT >= 29) input?.activeRecordingConfiguration else null

    private fun routedInput(record: AudioRecord, configuration: AudioRecordingConfiguration?): AudioDeviceInfo? =
        record.routedDevice ?: configuration?.audioDevice
            ?: if (Build.VERSION.SDK_INT >= 36) record.routedDevices.firstOrNull() else null

    private fun activeBuiltInInput(record: AudioRecord, preferred: AudioDeviceInfo): AudioDeviceInfo? =
        // Some camera audio modes report the individual microphones but omit the array's route.
        runCatching {
            preferred.takeIf { device ->
                record.activeMicrophones.any { mic ->
                    mic.type == device.type && mic.address == device.address
                }
            }
        }.getOrNull()

    fun start(device: AudioDeviceInfo?, source: Int) {
        if (closed) return
        if (starting && this.source == source && requested?.id == device?.id) return
        if (running && this.source == source) {
            if (requested?.id != device?.id || actual?.id != device?.id) {
                check(input?.setPreferredDevice(device) == true) { "The selected microphone could not be requested" }
                requested = device
            }
            return
        }
        stop()
        val ticket = synchronized(stateLock) {
            this.source = source
            requested = device
            starting = true
            ++generation
        }
        worker.execute {
            if (ticket != generation || closed) return@execute
            var record: AudioRecord? = null
            var routing: AudioRouting.OnRoutingChangedListener? = null
            var problem: Throwable? = null
            try {
                var negotiation: Throwable? = null
                for (channels in intArrayOf(if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) 1 else 2, 1).distinct()) {
                    try {
                        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                        val minimum = AudioRecord.getMinBufferSize(48000, mask, AudioFormat.ENCODING_PCM_FLOAT)
                        check(minimum > 0) { "The microphone cannot provide 48 kHz PCM" }
                        val next = AudioRecord.Builder().setAudioSource(source)
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                            .setBufferSizeInBytes(max(minimum * 2, 4800 * channels * 4)).build()
                        try {
                            check(next.state == AudioRecord.STATE_INITIALIZED)
                            check(next.setPreferredDevice(device)) { "The selected microphone could not be requested" }
                            next.startRecording()
                            check(next.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        } catch (e: Throwable) { next.release(); throw e }
                        record = next
                        break
                    } catch (e: Throwable) { negotiation = e }
                }
                val current = record ?: throw negotiation ?: IllegalStateException("Microphone is unavailable")
                synchronized(stateLock) {
                    if (ticket != generation || closed) return@execute
                    input = current
                    starting = false
                }
                routing = AudioRouting.OnRoutingChangedListener { route ->
                    val reported = route.routedDevice ?: routedInput(current, configuration)
                    val active = synchronized(stateLock) {
                        if (input !== current) false else {
                            if (reported != null) {
                                actual = reported
                                gain.set(gainForDevice(reported))
                            }
                            true
                        }
                    }
                    if (active) changed()
                }
                current.addOnRoutingChangedListener(routing, ui)
                val channels = current.channelCount
                val buffer = FloatArray(480 * channels)
                val stamp = AudioTimestamp()
                val clock = MicrophoneClock()
                var readFrames = 0L
                var fallback: AudioDeviceInfo? = null
                var nextRouteCheck = 0L
                while (ticket == generation && !closed) {
                    val n = current.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    check(n > 0) { if (n == AudioRecord.ERROR_DEAD_OBJECT) "Microphone connection was lost" else "Microphone audio stopped ($n)" }
                    check(n % channels == 0)
                    val frames = n / channels
                    val before = readFrames
                    readFrames += frames
                    val hardware=if (current.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC)==AudioRecord.SUCCESS)
                        stamp.nanoTime+(before-stamp.framePosition)*1_000_000_000L/48000 else null
                    val now = System.nanoTime()
                    val time=clock.block(frames,now,hardware)
                    val configuration = if (Build.VERSION.SDK_INT >= 29) current.activeRecordingConfiguration else null
                    val reported = routedInput(current, configuration)
                    val preferred = requested?.takeIf {
                        reported == null && source == MediaRecorder.AudioSource.CAMCORDER &&
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address.isNotEmpty() &&
                            (Build.VERSION.SDK_INT < 29 || configuration?.isClientSilenced != true)
                    }
                    if (preferred == null) {
                        fallback = null
                        nextRouteCheck = 0L
                    } else if (now >= nextRouteCheck) {
                        fallback = activeBuiltInInput(current, preferred)
                        nextRouteCheck = now + 250_000_000L
                    }
                    val route = reported ?: fallback?.takeIf { it.id == preferred?.id }
                    synchronized(stateLock) {
                        // A read started before stop can still return a final buffer.
                        if (ticket != generation || input !== current || closed) return@execute
                        if (route?.id != actual?.id) {
                            actual = route
                            route?.let { gain.set(gainForDevice(it)) }
                            ui.post { if (input === current) changed() }
                        }
                        if (Build.VERSION.SDK_INT >= 29 && configuration?.isClientSilenced == true) readings.reset()
                        else {
                            val pcm = gain.process(buffer, n, channels)
                            readings.update(pcm, now)
                            sample(pcm, time)
                        }
                    }
                }
            } catch (e: Throwable) {
                problem = e
            } finally {
                synchronized(stateLock) {
                    if (ticket == generation) starting = false
                    if (input === record) { input = null; actual = null }
                }
                routing?.let { listener -> runCatching { record?.removeOnRoutingChangedListener(listener) } }
                runCatching { record?.stop() }
                record?.release()
                problem?.let { error ->
                    if (ticket == generation && !closed) ui.post { if (ticket == generation && !closed) failure(error) }
                }
            }
        }
    }

    fun stop() {
        val old = synchronized(stateLock) {
            generation++
            starting = false
            input.also { input = null; actual = null; readings.reset() }
        }
        runCatching { old?.stop() }
    }

    override fun close() { closed = true; stop(); worker.shutdown() }
}
