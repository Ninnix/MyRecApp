package org.myrec.app

import org.json.*
import kotlin.math.*

// Model identifiers describe the recipe the destination will run. Do not
// substitute a different model when importing a newer recipe.
internal object YouRecAudio {
    private data class Model(val kind: String,val id: String,val hash: String,val runtime: String) {
        fun encode()=JSONObject().put("id",id).put("weightsSHA256",hash).put("runtime",runtime)
        fun matches(value: JSONObject?)=value!=null && value.optString("id")==id &&
            value.optString("weightsSHA256")==hash && value.optString("runtime")==runtime
    }
    private val models=mapOf(
        "AI voice isolation" to Model("voiceIsolation","rnnoise-v0.1-cdf196b1",
            "f0cdb52b30501aab489f90fedbc7a023c719d91b337db2da7f26fc3036556b95","yourec-rnnoise-c-v1"),
        "Noise reduction" to Model("voiceIsolation","deepfilternet3-dfc12319",
            "1114ff972e25679e7f9707da85eee62659e1bdf50199035ecacba12e4ec0425d","yourec-dfn3-coreml-cpu-v1-dsp3dd66dea-milc2141d48"),
        "Speech detail" to Model("studioVoice","lavasr-v2-33ac0408",
            "1ef7557e72c9b2ee78ccb35cf3ab3400c0c73be1838ab16ff7dde52934f4d2cf","yourec-coreml-fp32-lava-dsp-v1"),
        "Studio restoration" to Model("studioRestoration","voicefixer-aae2253c",
            "67971970d18c06c1220dc63df11aa0186f787dc961c829dcd1624dad3d612360","yourec-voicefixer-coreml-44100-context256-overlap-v2"))
    private val filters=mapOf("Low-cut filter" to "highPass","Voice EQ" to "equalizer","Output gain" to "gain")

    private fun encode(fx: Effect): JSONObject {
        val model=models[if (fx.kind=="Studio clarity") "Speech detail" else fx.kind]
        val kind=model?.kind ?: filters[fx.kind] ?: error("Use a MyRec ZIP to keep ${fx.kind}")
        require(model!=null || AudioFilter.modern(fx)) { "YouRec cannot preserve legacy audio processing" }
        require(fx.number("animate")==0f) { "Use a MyRec ZIP to retain audio automation" }
        val freq=fx.number("frequency",if (fx.kind=="Low-cut filter") 80f else 1800f)
        val amount=if (model==null) fx.number("gain") else fx.number("strength",1f)
        require(freq in 20f..20000f && (if (model==null) amount in -24f..24f else amount in 0f..1f)) {
            "Use a MyRec ZIP to keep this ${fx.kind} setting"
        }
        val out=JSONObject().put("id",YouRecDocument.uuid(fx.id)).put("kind",kind).put("enabled",fx.enabled)
            .put("implementationVersion",1).put("frequency",freq).put("amount",amount)
        if (model!=null) out.put("model",model.encode())
        return out
    }

    // YouRec allows several effects per region but no overlapping regions.
    // Split on the destination clock so rounding cannot introduce overlaps.
    fun regions(clip: Clip): JSONArray {
        fun ticks(t: Double)=(t*240000).roundToLong()
        val effects=clip.effects.filter { it.kind in Effects.audio }
        val edges=sortedMapOf<Long,MutableList<Int>>()
        for ((i,fx) in effects.withIndex()) {
            val a=ticks(fx.from)
            val b=ticks(min(fx.to,clip.duration))
            require(a>=0 && a<b) { "An audio effect is shorter than one YouRec tick" }
            edges.getOrPut(a) { mutableListOf() }.add(i)
            edges.getOrPut(b) { mutableListOf() }.add(i)
        }
        val recipes=effects.map(::encode)
        val active=sortedSetOf<Int>()
        val out=JSONArray()
        var start=0L
        var count=0
        for ((time,changes) in edges) {
            if (active.isNotEmpty()) {
                count+=active.size
                require(count<=50000) { "This audio chain exceeds the archive size limit" }
                val interval=JSONObject().put("start",JSONObject().put("ticks",start)).put("end",JSONObject().put("ticks",time))
                out.put(JSONObject().put("id",YouRecDocument.uuid("${clip.id}:region:$start")).put("interval",interval)
                    .put("effects",JSONArray(active.map { recipes[it] })))
            }
            for (i in changes) if (!active.remove(i)) active.add(i)
            start=time
        }
        return out
    }

    fun decode(value: JSONObject,from: Double,to: Double): Effect {
        require(value.optInt("implementationVersion",1)==1)
        val kind=value.getString("kind")
        val freq=value.getDouble("frequency")
        val amount=value.getDouble("amount")
        val filter=filters.entries.firstOrNull { it.value==kind }?.key
        val name=filter ?: models.entries.firstOrNull {
            it.value.kind==kind && it.value.matches(value.optJSONObject("model"))
        }?.key ?: error("Unrecognized YouRec audio model for $kind")
        require(freq in 20.0..20000.0 && (if (filter==null) amount in 0.0..1.0 else amount in -24.0..24.0))
        return AudioFilter.effect(name).copy(id=value.getString("id"),from=from,to=to,enabled=value.getBoolean("enabled")).apply {
            if (filter==null) values["strength"]=amount.toString()
            else {
                values["frequency"]=freq.toString()
                values["gain"]=amount.toString()
            }
        }
    }
}
