package org.myrec.app

import java.util.UUID
import org.json.*
import kotlin.math.*

/* Refuse edits that cannot be translated before publishing media. */
object YouRecDocument {
    fun uuid(value: String)=runCatching { UUID.fromString(value).toString() }.getOrElse { UUID.nameUUIDFromBytes(value.toByteArray()).toString() }
    private fun array(o: JSONObject,key: String)=o.optJSONArray(key) ?: JSONArray()
    private fun objects(a: JSONArray)=(0 until a.length()).map { a.getJSONObject(it) }
    private fun time(seconds: Double)=JSONObject().put("ticks",(seconds*240000).roundToLong())
    private fun seconds(o: JSONObject)=o.getLong("ticks")/240000.0
    private fun unsupported(name: String): Nothing=error("YouRec interchange cannot preserve $name yet. The original project has been kept.")
    private val names=linkedMapOf("RGB Offset" to "rgbOffset","Negative Strobe" to "negativeStrobe","Night fix" to "nightFix",
        "Color Correction" to "colorCorrection","Silent Tint" to "silentTint","Three-Strip" to "threeStrip","Bleach Bypass" to "bleachBypass",
        "Day for Night" to "dayForNight","Color Isolation" to "colorIsolation","Noir" to "noir","Expressionism" to "expressionism",
        "Quantization" to "quantization","Dolly Zoom" to "dollyZoom","Crash Zoom" to "crashZoom","Kaleidoscope" to "kaleidoscope",
        "Widescreen 1953" to "widescreen","Freeze Frame" to "freezeFrame","Step Printing" to "stepPrinting","Undercranking" to "undercranking",
        "Halation" to "halation","16mm" to "sixteenMM","Super 8" to "superEight","Chroma Key" to "chromaKey","Auto Background" to "autoBackground")
    private fun nativeValue(value: EffectValue): JSONObject {
        val (key,data)=when (value) {
            is EffectValue.Number -> "number" to value.value
            is EffectValue.Toggle -> "toggle" to value.value
            is EffectValue.Choice -> "choice" to value.value
            is EffectValue.Color -> "color" to JSONObject().put("red",value.red).put("green",value.green).put("blue",value.blue)
            is EffectValue.Media -> "media" to (value.path ?: JSONObject.NULL)
        }
        return JSONObject().put(key,JSONObject().put("_0",data))
    }
    private fun value(o: JSONObject): EffectValue {
        val key=o.keys().asSequence().single();val data=o.getJSONObject(key).opt("_0")
        return when (key) {
            "number" -> EffectValue.Number((data as Number).toDouble())
            "toggle" -> EffectValue.Toggle(data as Boolean)
            "choice" -> EffectValue.Choice(data as String)
            "color" -> (data as JSONObject).let { EffectValue.Color(it.getDouble("red"),it.getDouble("green"),it.getDouble("blue")) }
            "media" -> EffectValue.Media(if (data==null || data==JSONObject.NULL) null else data as String)
            else -> unsupported("effect value $key")
        }
    }
    private fun parameter(p: EffectParameter,initial: EffectValue,animatable: Boolean): JSONObject {
        if (!animatable && p.keyframes.isNotEmpty()) unsupported("animation of ${p.id}")
        val kind=when (val k=p.kind) {
            is ParameterKind.Slider -> JSONObject().put("slider",JSONObject().put("min",k.min).put("max",k.max).put("defaultValue",(initial as EffectValue.Number).value).put("step",k.step))
            is ParameterKind.Stepper -> JSONObject().put("stepper",JSONObject().put("values",JSONArray(k.values)).put("defaultValue",(initial as EffectValue.Number).value))
            is ParameterKind.Picker -> JSONObject().put("picker",JSONObject().put("options",JSONArray(k.values)).put("defaultValue",(initial as EffectValue.Choice).value))
            ParameterKind.Toggle -> JSONObject().put("toggle",JSONObject().put("defaultValue",(initial as EffectValue.Toggle).value))
            ParameterKind.Color -> JSONObject().put("color",JSONObject().put("defaultValue",nativeValue(initial).getJSONObject("color").getJSONObject("_0")))
            ParameterKind.Media -> JSONObject().put("media",JSONObject().put("image",true).put("video",true))
        }
        return JSONObject().put("id",p.id).put("title",p.id).put("kind",kind).put("value",nativeValue(p.value)).put("animatable",animatable)
            .put("keyframes",JSONArray(p.keyframes.map { JSONObject().put("id",uuid(it.id)).put("time",it.time).put("value",nativeValue(it.value)) }))
    }
    private fun quantization(fx: Effect, out: JSONObject) {
        fun colors(list: IntArray) = JSONArray(list.map { rgb ->
            JSONObject().put("red",(rgb shr 16 and 255)/255.0).put("green",(rgb shr 8 and 255)/255.0).put("blue",(rgb and 255)/255.0)
        })
        Quantization.colors(fx.values["savedColors"])?.let { out.put("palette",colors(it)) }
        Quantization.colors(fx.values["lockedColors"])?.let { list ->
            val thresholds=fx.values["thresholds"]?.split(',')?.map { it.toDouble() }
                ?: (1 until list.size).map { it.toDouble()/list.size }
            require(thresholds.size==list.size-1 && thresholds.all { it in 0.0..1.0 } && thresholds.zipWithNext().all { it.first<=it.second })
            out.put("lockedPalette",JSONObject().put("colors",colors(list)).put("thresholds",JSONArray(thresholds)))
        }
    }

    private fun readQuantization(o: JSONObject, result: Effect) {
        fun colors(array: JSONArray): String {
            require(array.length() in 2..16)
            return objects(array).joinToString("") { rgb ->
                listOf("red","green","blue").joinToString("") {
                    val value=rgb.getDouble(it)
                    require(value in 0.0..1.0)
                    (value*255).roundToInt().toString(16).padStart(2,'0')
                }
            }
        }
        o.optJSONArray("palette")?.let { result.values["savedColors"]=colors(it) }
        o.optJSONObject("lockedPalette")?.let {
            val thresholds=it.getJSONArray("thresholds")
            val list=it.getJSONArray("colors")
            require(thresholds.length()==list.length()-1)
            val bounds=(0 until thresholds.length()).map { i -> thresholds.getDouble(i) }
            require(bounds.all { b -> b in 0.0..1.0 } && bounds.zipWithNext().all { pair -> pair.first<=pair.second })
            result.values["lockedColors"]=colors(list)
            result.values["thresholds"]=bounds.joinToString(",")
        }
        val fields=Quantization.parameters().associateBy { it.id }
        for (p in objects(o.getJSONArray("parameters"))) {
            if (array(p,"keyframes").length()!=0) unsupported("animated quantization")
            val id=p.getString("id")
            val v=value(p.getJSONObject("value"))
            require(fields.getValue(id).kind.accepts(v))
            val key=when(id) { "intensity" -> "strength"; "monochrome" -> "bw"; "dithering" -> "dither"; else -> id }
            result.values[key]=when(v) {
                is EffectValue.Number -> v.value.toString()
                is EffectValue.Toggle -> if (v.value) "1" else "0"
                is EffectValue.Choice -> (fields.getValue(id).kind as ParameterKind.Picker).values.indexOf(v.value).toString()
                else -> unsupported("quantization value")
            }
        }
        if (result.values["lockPalette"]!="1") result.values.remove("lockedColors")
    }

    private fun nativeEffect(fx: Effect,clip: Clip): JSONObject {
        if (fx.kind=="Freeze Frame") {
            require(clip.frozen!=null && fx.enabled && fx.from==0.0 && fx.to>=clip.duration && fx.number("pushIn") in 0f.. .15f) { "This held-frame style needs a MyRec ZIP" }
            val hold=fx.number("hold",(clip.frozen!!.offset+clip.duration).toFloat()).toDouble()
            val params=listOf(
                EffectParameter("hold",ParameterKind.Slider(.5,10.0,.1),EffectValue.Number(hold)),
                EffectParameter("push",ParameterKind.Slider(0.0,.15,.01),EffectValue.Number(fx.number("pushIn").toDouble())),
                EffectParameter("style",ParameterKind.Picker(listOf("Clean","Print")),EffectValue.Choice(fx.values["style"] ?: "Clean")),
                EffectParameter("audio",ParameterKind.Picker(listOf("Cut","Continue","Fade out over hold")),EffectValue.Choice(when (fx.values["audio"]) { "Fade out" -> "Fade out over hold";null -> "Cut";else -> fx.values.getValue("audio") })))
            require(params.all { it.valid() })
            return JSONObject().put("id",uuid(fx.id)).put("kind","freezeFrame").put("enabled",true).put("version",1).put("algorithm",1)
                .put("start",clip.sourceIn).put("end",clip.sourceOut).put("parameters",JSONArray(params.map { parameter(it,it.value,it.id!="hold") }))
        }
        val kind=names[fx.kind] ?: unsupported(fx.kind)
        val quantized=fx.kind=="Quantization"
        val parameters=if (quantized) Quantization.parameters(fx) else fx.parameters
        if (parameters.isEmpty()) unsupported("legacy ${fx.kind} processing")
        if (quantized && (fx.number("animate")!=0f || parameters.any { !it.valid() })) unsupported("animated or invalid quantization")
        if (fx.motion!=null && fx.kind!="Color Correction") unsupported("${fx.kind} pose animation")
        val start=clip.sourceTime(clip.start+fx.from)
        val origin=fx.phase?.origin ?: fx.values["origin"]?.toDoubleOrNull() ?: start
        if (origin<start && fx.from>0) unsupported("scoped ${fx.kind} phase")
        val defaults=(if (quantized) Quantization.parameters() else Effect.create(fx.kind).parameters).associateBy { it.id }
        val out=JSONObject().put("id",uuid(fx.id)).put("kind",kind).put("enabled",fx.enabled).put("version",1)
            .put("start",min(origin,start)).put("end",if (clip.frozen!=null) clip.sourceOut else clip.sourceTime(clip.start+min(fx.to,clip.duration)))
            .put("parameters",JSONArray(parameters.map { p -> parameter(p,defaults.getValue(p.id).value,
                ExistingEffects.animatable(fx.kind,p.id) && !(fx.kind=="Negative Strobe" && p.id in listOf("timedBurst","burstLength"))) }))
        if (quantized) quantization(fx,out)
        if (fx.kind=="Widescreen 1953") {
            val toggle=EffectParameter("ovalBokeh",ParameterKind.Toggle,EffectValue.Toggle(fx.values["ovalBokeh"]=="1"))
            out.getJSONArray("parameters").put(parameter(toggle,EffectValue.Toggle(false),true))
        }
        if (fx.to>=clip.duration) fx.values["clockEnd"]?.toDoubleOrNull()?.let { out.put("end",max(it,out.getDouble("end"))) }
        val phase=fx.phase
        if (fx.kind=="Negative Strobe") {
            val actual=phase ?: EffectPhase(origin)
            val points=if (actual.clock.isNotEmpty()) actual.clock else listOf(EffectTimePoint(origin,0.0),EffectTimePoint(clip.sourceOut,max(0.0,clip.sourceOut-origin)))
            if (points.size>1) out.put("strobeTimeMap",JSONArray(points.map { JSONObject().put("source",it.source).put("elapsed",it.elapsed) }))
            out.put("phaseOffset",actual.offset)
        }
        fx.values["release"]?.toDoubleOrNull()?.let {
            if (fx.kind!="Crash Zoom" || origin+it>=out.getDouble("end")) unsupported("scoped manual zoom release")
            out.put("releaseTime",origin+it)
        }
        fx.motion?.let { out.put("motion",motion(it)) }
        out.put("algorithm",if (fx.kind in listOf("Color Isolation","Chroma Key")) 2 else 1)
        return out
    }
    private fun effect(o: JSONObject,clip: Clip): Effect {
        val kind=names.entries.firstOrNull { it.value==o.getString("kind") }?.key ?: unsupported(o.getString("kind"))
        if (o.getInt("version")!=1 || o.optInt("algorithm",0)!=(if (kind in listOf("Color Isolation","Chroma Key")) 2 else 1)) unsupported("$kind algorithm version")
        if (kind=="Freeze Frame") {
            require(clip.frozen!=null && o.getBoolean("enabled"))
            val p=objects(o.getJSONArray("parameters")).associateBy { it.getString("id") }
            require(p.keys==setOf("hold","push","style","audio") && p.values.all { array(it,"keyframes").length()==0 }) { "Animated held-frame styling needs a newer reader" }
            fun number(key: String)=(value(p.getValue(key).getJSONObject("value")) as EffectValue.Number).value
            fun choice(key: String)=(value(p.getValue(key).getJSONObject("value")) as EffectValue.Choice).value
            require(number("hold") in .5..10.0 && number("push") in 0.0.. .15 && choice("style") in listOf("Clean","Print") && choice("audio") in listOf("Cut","Continue","Fade out over hold"))
            return Effect(id=o.getString("id"),kind=kind,to=clip.duration,values=mutableMapOf("hold" to number("hold").toString(),"pushIn" to number("push").toString(),
                "style" to choice("style"),"audio" to if (choice("audio")=="Fade out over hold") "Fade out" else choice("audio")))
        }
        if (o.has("analysisFile") || o.has("analysisDataFile") || kind!="Quantization" && (o.has("palette") || o.has("lockedPalette"))) unsupported("$kind saved analysis")
        val result=Effect.create(kind).copy(id=o.getString("id"),enabled=o.getBoolean("enabled"))
        val parameters=objects(o.getJSONArray("parameters"))
        if (kind=="Quantization") readQuantization(o,result)
        else for (stored in parameters) {
            if (result.parameter(stored.getString("id"))==null && array(stored,"keyframes").length()==0) {
                val v=value(stored.getJSONObject("value"))
                if (stored.getString("id")=="intensity" && v==EffectValue.Number(1.0)) continue
                if (kind=="Widescreen 1953" && stored.getString("id")=="ovalBokeh" && v is EffectValue.Toggle) {
                    if (v.value) result.values["ovalBokeh"]="1"
                    continue
                }
            }
            val p=result.parameter(stored.getString("id")) ?: unsupported("$kind parameter ${stored.getString("id")}")
            p.value=value(stored.getJSONObject("value"));p.keyframes.clear()
            p.keyframes.addAll(objects(array(stored,"keyframes")).map { EffectKeyframe(it.getDouble("time"),value(it.getJSONObject("value")),it.getString("id")) })
            require(p.valid()) { "Invalid $kind parameter" }
        }
        result.from=if (clip.frozen!=null) 0.0 else clip.timelineOffset(max(clip.sourceIn,o.getDouble("start"))).coerceAtLeast(0.0)
        result.to=if (clip.frozen!=null) clip.duration else clip.timelineOffset(min(clip.sourceOut,o.getDouble("end"))).coerceAtMost(clip.duration)
        val origin=o.getDouble("start")-if (kind=="Crash Zoom") o.optDouble("phaseOffset",0.0) else 0.0
        result.values["origin"]=origin.toString()
        if (kind in TimeEffects.kinds)
            result.phase=EffectPhase(o.getDouble("start"),o.optDouble("phaseOffset",0.0),objects(array(o,"strobeTimeMap")).map { EffectTimePoint(it.getDouble("source"),it.getDouble("elapsed")) })
        if (o.has("releaseTime")) result.values["release"]=(o.getDouble("releaseTime")-origin).toString()
        result.motion=o.optJSONObject("motion")?.let(::motion)
        return result
    }
    internal fun motion(m: EffectMotion): JSONObject {
        fun pose(p: Map<String,Double>)=JSONObject().put("values",JSONObject(p))
        return JSONObject().put("a",pose(m.a)).put("b",pose(m.b)).put("duration",m.duration).put("frame",m.frame)
            .put("timing",JSONObject().put("curve",m.timing.curve.name.replaceFirstChar { it.lowercase() }).put("rise",m.timing.rise)
                .put("release",m.timing.release).put("ramp",m.timing.ramp.name.replaceFirstChar { it.lowercase() }))
            .put("clock",JSONArray(m.clock.map { JSONObject().put("source",it.source).put("elapsed",it.elapsed) }))
    }
    internal fun motion(o: JSONObject): EffectMotion {
        fun pose(key: String): Map<String,Double> {
            val p=o.getJSONObject(key);if (!p.isNull("lut") || !p.isNull("look")) unsupported("animated LUT selection")
            val v=p.getJSONObject("values");return v.keys().asSequence().associateWith { v.getDouble(it) }
        }
        val t=o.getJSONObject("timing")
        fun curve(key: String)=EffectCurve.entries.firstOrNull { it.name.equals(t.getString(key),true) } ?: unsupported("animation curve")
        return EffectMotion(pose("a"),pose("b"),EffectTiming(curve("curve"),t.getDouble("rise"),t.getDouble("release"),curve("ramp")),o.getDouble("duration"),o.getDouble("frame"),
            objects(array(o,"clock")).map { EffectTimePoint(it.getDouble("source"),it.getDouble("elapsed")) })
    }
    private val looks=listOf("natural","warm","cool","cinema","mono","portrait","daylight","goldenHour","mutedFilm","richContrast","pastel","night","silver","ink")

    private fun grade(fx: Effect): JSONObject {
        if (fx.values["source"] !in listOf(null,"Recorded")) unsupported("manual Log interpretation")
        val look=CubeLut.looks.indexOf(fx.values["lut"] ?: "Natural")
        require(look in looks.indices)
        val color=JSONObject().put("id",uuid(fx.id)).put("look",looks[look]).put("amount",fx.number("strength",1f))
        for (key in listOf("exposure","highlights","localRecovery","warmth","tint")) color.put(key,fx.number(key))
        fx.values["path"]?.let {
            val input=when (fx.values["input"]) {
                "Apple Log" -> "appleLog"
                "Apple Log 2" -> "appleLog2"
                "O-Log" -> unsupported("O-Log LUTs")
                else -> "rec709"
            }
            color.put("imported",JSONObject().put("filename",it).put("name",fx.values["name"] ?: "Imported LUT").put("input",input))
        }
        fx.motion?.let { color.put("motion",motion(it)) }
        return color
    }

    private fun grade(o: JSONObject,paths: Map<String,String>): Effect {
        val index=looks.indexOf(o.getString("look"))
        require(index>=0)
        val fx=Effect(id=o.getString("id"),kind="Color LUTs",values=mutableMapOf("lut" to CubeLut.looks[index],
            "strength" to o.getDouble("amount").toString(),"balanceModel" to "2"))
        for (key in listOf("exposure","highlights","localRecovery","warmth","tint")) fx.values[key]=o.optDouble(key,0.0).toString()
        fx.motion=o.optJSONObject("motion")?.let(::motion)
        o.optJSONObject("imported")?.let { lut ->
            fx.values["path"]=paths.getValue(lut.getString("filename"))
            fx.values["name"]=lut.getString("name")
            fx.values["input"]=when (lut.getString("input")) {
                "appleLog" -> "Apple Log"
                "appleLog2" -> "Apple Log 2"
                "rec709" -> "Rec.709"
                else -> unsupported("this LUT input color space")
            }
        }
        return fx
    }

    private fun clock(clip: Clip,local: Double): Double {
        val time=local.coerceIn(0.0,clip.duration)
        return clip.frozen?.let { it.sourceTime+it.offset+time } ?: clip.sourceTime(clip.start+time)
    }

    private fun activeRange(clip: Clip,fx: Effect): JSONObject? {
        if (fx.from<=0 && fx.to>=clip.duration) return null
        val start=clock(clip,fx.from);val end=clock(clip,fx.to)
        require(start<end) { "An effect has no representable source range" }
        return JSONObject().put("start",start).put("end",end)
    }

    private fun scoped(clip: Clip,fx: Effect,range: JSONObject?): Effect? {
        if (range==null) return fx.copy(from=0.0,to=clip.duration)
        val start=range.getDouble("start");val end=range.getDouble("end")
        require(start.isFinite() && end.isFinite() && start>=0 && start<end && end<=604800)
        val lo=clock(clip,0.0);val hi=clock(clip,clip.duration)
        if (start>=hi || end<=lo) return null
        fun local(source: Double) = if (clip.frozen!=null) source-lo else clip.timelineOffset(source)
        return fx.copy(from=local(max(lo,start)),to=local(min(hi,end)))
    }

    private fun framingRecipe(fx: Effect,clip: Clip,canvas: Pair<Int,Int>,shape: (String)->Pair<Int,Int>): JSONObject {
        if (!fx.enabled || fx.number("strength",1f)!=1f || fx.number("animate")!=0f)
            unsupported("disabled or blended framing")
        return when (fx.kind) {
            "Crop","Zoom" -> {
                if (fx.values["geometry"]!="source" && clip.effects.any { it.kind=="Mirror" && activeRange(clip,it)!=null })
                    unsupported("legacy crop over a ranged mirror")
                YouRecGeometry.crop(fx,clip,canvas,shape)
            }
            "Mirror" -> JSONObject().put("id",uuid(fx.id))
                .put("horizontal",fx.number("horizontal",if (fx.number("vertical")==0f) 1f else 0f)>0)
                .put("vertical",fx.number("vertical")>0)
            else -> {
                if (!StabilizationSettings.modern(fx)) unsupported("legacy stabilization")
                val (start,end)=StabilizationSettings.range(fx,clip)
                JSONObject().put("id",uuid(fx.id)).put("level",StabilizationSettings.level(fx).name.lowercase())
                    .put("version",1).put("referenceStart",start).put("referenceEnd",end)
            }
        }
    }

    private fun framingName(kind: String) = when (kind) {
        "Crop","Zoom" -> "crop"
        "Mirror" -> "mirror"
        else -> "stabilization"
    }

    private fun effectWindows(body: JSONObject): Map<String,List<JSONObject>> {
        val windows=mutableMapOf<String,List<JSONObject>>()
        when (val data=body.opt("effectWindows")) {
            null, JSONObject.NULL -> Unit
            is JSONArray -> {
                require(data.length()%2==0)
                for (i in 0 until data.length() step 2)
                    require(windows.put(data.getString(i),objects(data.getJSONArray(i+1)))==null)
            }
            is JSONObject -> for (key in data.keys()) windows[key]=objects(data.getJSONArray(key))
            else -> error("Invalid effect windows")
        }
        for (spans in windows.values) {
            require(spans.isNotEmpty() && spans.size<=10000 && spans.all { span ->
                val start=span.getDouble("start");val end=span.getDouble("end")
                start.isFinite() && end.isFinite() && start>=0 && start<end && end<=604800
            } && spans.zipWithNext().all { (a,b) -> a.getDouble("end")<b.getDouble("start") }) { "Invalid effect windows" }
        }
        return windows
    }

    private fun readFraming(body: JSONObject,clip: Clip,windows: Map<String,List<JSONObject>>,used: MutableSet<String>): List<Effect> {
        val kinds=listOf("crop","mirror","stabilization")
        val recipes=kinds.mapNotNull { key -> body.optJSONObject(key)?.let { key to it } }.toMutableList()
        for (variant in objects(array(body,"framingVariants"))) {
            val key=variant.keys().asSequence().single()
            require(key in kinds)
            val payload=variant.getJSONObject(key)
            val recipe=payload.getJSONObject(if (key=="stabilization") "_1" else "_0")
            if (key=="stabilization") require(payload.getString("_0")==recipe.getString("id"))
            require(windows.containsKey(recipe.getString("id"))) { "A framing variant has no windows" }
            recipes.add(key to recipe)
        }
        val result=mutableListOf<Effect>()
        for ((kind,recipe) in recipes) {
            val id=recipe.optString("id",uuid(clip.group+":stabilization"))
            require(used.add(id)) { "Duplicate native framing identity" }
            val fx=when (kind) {
                "crop" -> YouRecGeometry.crop(recipe,clip.duration)
                "mirror" -> Effect(id=id,kind="Mirror",values=mutableMapOf(
                    "horizontal" to if (recipe.getBoolean("horizontal")) "1" else "0",
                    "vertical" to if (recipe.getBoolean("vertical")) "1" else "0"))
                else -> {
                    require(recipe.optInt("version",1)==1)
                    Effect.create("Stabilize").copy(id=id,to=clip.duration).apply {
                        values["level"]=recipe.getString("level").replaceFirstChar { it.uppercase() }
                        values["referenceStart"]=recipe.optDouble("referenceStart",body.getDouble("start")).toString()
                        values["referenceEnd"]=recipe.optDouble("referenceEnd",body.getDouble("end")).toString()
                        require(StabilizationSettings.valid(this,clip))
                    }
                }
            }
            val spans=windows[id]
            val range=recipe.optJSONObject("activeRange")
            if (spans==null) {
                scoped(clip,fx,range)?.let(result::add)
                continue
            }
            for ((index,span) in spans.withIndex()) {
                val intersection=if (range==null) span else JSONObject()
                    .put("start",max(span.getDouble("start"),range.getDouble("start")))
                    .put("end",min(span.getDouble("end"),range.getDouble("end")))
                if (intersection.getDouble("start")>=intersection.getDouble("end")) continue
                val effect=scoped(clip,fx,intersection) ?: continue
                if (spans.size==1) result.add(effect)
                else result.add(effect.copy(id=if (index==0) id else uuid("$id:window:$index"),
                    values=effect.values.toMutableMap().apply { put("nativeFramingId",id) }))
            }
        }
        for (same in result.groupBy { it.kind }.values) if (same.sortedBy { it.from }.zipWithNext().any { (a,b) -> a.to>b.from })
            unsupported("overlapping native framing variants")
        return result
    }

    private fun restrict(clip: Clip,fx: Effect,windows: List<JSONObject>?): List<Effect> {
        if (windows==null) return listOf(fx)
        return windows.mapIndexedNotNull { index,window ->
            val span=scoped(clip,fx,window) ?: return@mapIndexedNotNull null
            val from=max(fx.from,span.from)
            val to=min(fx.to,span.to)
            if (from>=to) return@mapIndexedNotNull null
            if (fx.kind=="Freeze Frame") unsupported("a partially scoped inserted hold")
            val result=fx.copyEffect().copy(from=from,to=to,id=if (index==0) fx.id else uuid("${fx.id}:window:$index"))
            if (fx.kind=="Text" && fx.phase==null) {
                result.phase=if (clip.frozen==null) EffectPhase.anchor(clip,0.0) else {
                    val start=clock(clip,0.0)
                    EffectPhase(start,clock=listOf(EffectTimePoint(start,0.0),EffectTimePoint(start+clip.duration,clip.duration)))
                }
                result.values["titleOrigin"]=fx.from.toString()
                result.values["titleDuration"]=(fx.to-fx.from).toString()
            }
            result
        }
    }

    private fun content(clip: Clip,source: String,canvas: Pair<Int,Int>,shape: (String)->Pair<Int,Int>): JSONObject {
        if (clip.effects.any { it.values["matteJournal"]!=null }) unsupported("recorded background masks; use a MyRec archive or rendered video")
        val framing=setOf("Crop","Zoom","Mirror","Stabilize","Color LUTs")
        if (clip.frozen!=null && clip.effects.any { it.kind !in Effects.audio && it.kind !in framing && (it.from>0 || it.to<clip.duration) }) unsupported("locally scoped held-frame layers")
        val out=JSONObject().put("id",uuid(clip.id)).put("sourceID",source).put("start",clip.sourceIn).put("end",clip.sourceOut)
        val effects=JSONArray()
        val grades=clip.effects.filter { it.kind=="Color LUTs" }.sortedBy { it.from }
        if (grades.any { !it.enabled } || grades.zipWithNext().any { (a,b) -> a.to>b.from })
            unsupported("disabled or stacked color grades")
        if (grades.size==1 && activeRange(clip,grades.single())==null) out.put("color",grade(grades.single()))
        else if (grades.isNotEmpty()) out.put("colorRegions",JSONArray(grades.map { fx ->
            val range=activeRange(clip,fx) ?: unsupported("overlapping color grades")
            range.put("grade",grade(fx))
        }))
        val variants=JSONArray()
        val windows=JSONArray()
        for ((kind,items) in clip.effects.filter { it.kind in framing && it.kind!="Color LUTs" }.groupBy { framingName(it.kind) }) {
            val sorted=items.sortedBy { it.from }
            if (sorted.zipWithNext().any { (a,b) -> a.to>b.from }) unsupported("overlapping $kind recipes")
            val recipes=sorted.groupBy { effect ->
                val root=effect.values["nativeFramingId"] ?: effect.id
                framingRecipe(effect,clip,canvas,shape).put("id",uuid(root)).toString()
            }
            for ((index,entry) in recipes.entries.withIndex()) {
                val recipe=JSONObject(entry.key)
                val intervals=entry.value.map { activeRange(clip,it) }
                if (index==0 && intervals.size==1) out.put(kind,recipe.put("activeRange",intervals.single()))
                else {
                    val id=recipe.getString("id")
                    if ((0 until windows.length() step 2).any { windows.getString(it)==id } || index>0 && out.optJSONObject(kind)?.optString("id")==id)
                        unsupported("framing variants with conflicting identities")
                    if (intervals.any { it==null }) unsupported("overlapping $kind recipes")
                    windows.put(id).put(JSONArray(intervals))
                    if (index==0) out.put(kind,recipe)
                    else {
                        val payload=if (kind=="stabilization") JSONObject().put("_0",id).put("_1",recipe)
                            else JSONObject().put("_0",recipe)
                        variants.put(JSONObject().put(kind,payload))
                    }
                }
            }
        }
        if (windows.length()>0) out.put("effectWindows",windows)
        if (variants.length()>0) out.put("framingVariants",variants)
        for (fx in clip.effects) when (fx.kind) {
            in Effects.audio -> Unit
            in names -> effects.put(nativeEffect(fx,clip))
            in framing -> Unit
            "Image" -> {
                if (!fx.enabled) unsupported("disabled image overlays")
                val images=out.optJSONArray("images") ?: JSONArray().also { out.put("images",it) }
                images.put(YouRecGeometry.image(fx,clip,canvas,shape))
            }
            "Placement" -> Unit
            "Text" -> {
                if (fx.subtitle!=null) continue
                if (!fx.enabled) unsupported("disabled text layers")
                val texts=out.optJSONArray("texts") ?: JSONArray().also { out.put("texts",it) }
                texts.put(nativeText(fx,clip))
            }
            else -> unsupported(fx.kind)
        }
        if (effects.length()>0) out.put("videoEffects",effects)
        require(clip.rate in editSpeed) { "YouRec cannot preserve this speed setting" }
        clip.speedEditId?.let { out.put("speed",JSONObject().put("id",uuid(it)).put("rate",clip.rate)) }
        clip.frozen?.let { out.put("frozenFrame",JSONObject().put("sourceTime",it.sourceTime).put("duration",it.duration).put("offset",it.offset)) }
        return out
    }
    private fun ink(value: String): JSONObject {
        val hex=value.removePrefix("#");val n=hex.toLong(16)
        return JSONObject().put("rgba",if (hex.length==6) n*256+255 else (n and 0xffffff)*256+(n ushr 24))
    }
    private fun ink(o: JSONObject): String {
        val n=o.getLong("rgba");return "#%08x".format(java.util.Locale.US,((n and 255) shl 24) or (n ushr 8))
    }
    private fun titleDesign(d: Map<String,String>): JSONObject {
        if (TitleStyle.families.none { it.id==d["face"] } && FontLibrary.Reference.parse(d.getValue("face"))==null) unsupported("device-specific fonts")
        FontLibrary.Reference.parse(d.getValue("face"))?.let {
            require(java.io.File(d.getValue("path")).name=="font-${it.digest}.sfnt") { "Invalid imported font asset" }
        }
        val design=JSONObject().put("face",d.getValue("face")).put("weight",d.getValue("weight").toInt()).put("italic",d.getValue("italic").toBoolean())
            .put("alignment",d.getValue("align").lowercase()).put("fill",ink(d.getValue("color"))).put("border",ink(d.getValue("border")))
            .put("shade",ink(d.getValue("shade"))).put("backing",ink(d.getValue("backing"))).put("outlined",d.getValue("outlined").toBoolean()).put("shadow",d.getValue("shadow").toBoolean())
            .put("plate",when (d["plate"]) { "One box" -> "block";"Each line" -> "lines";else -> "off" })
        for (key in listOf("tracking","lineSpacing","borderWidth","shadowBlur","shadowOffset","padding","radius")) design.put(key,d.getValue(key).toDouble())
        d["gradientFirst"]?.let { design.put("gradient",JSONObject().put("first",ink(it)).put("last",ink(d.getValue("gradientLast"))).put("angle",d.getValue("gradientAngle").toDouble())) }
        return design
    }
    private fun nativeText(fx: Effect,clip: Clip): JSONObject {
        if (fx.subtitle!=null) unsupported("subtitle ownership")
        if (fx.values["design"]!="1") unsupported("legacy title layout")
        val d=TitleStyle.defaults+fx.values
        val out=JSONObject().put("id",uuid(fx.id)).put("text",d["text"] ?: "Your text").put("start",clip.sourceTime(clip.start+fx.from))
            .put("end",if (clip.frozen!=null) clip.sourceOut else clip.sourceTime(clip.start+min(fx.to,clip.duration))).put("x",fx.number("x",.5f)).put("y",fx.number("y",.5f)).put("size",fx.number("size",.065f))
            .put("style","bold").put("color","white")
        if (TitleCard.enabled(fx)) {
            val card=JSONObject().put("fill",ink(d["card.fill"] ?: TitleCard.fill))
                .put("border",ink(d["card.border"] ?: TitleCard.border))
            for ((key,value) in TitleCard.dimensions) card.put(key,fx.number("card.$key",value))
            val group=JSONObject().put("label",d["label"] ?: "").put("labelScale",fx.number("labelScale",.36f))
                .put("headlineScale",fx.number("headlineScale",1f)).put("card",card)
            for (part in listOf("label","headline")) {
                if (d.containsKey("card.$part.x") || d.containsKey("card.$part.y"))
                    card.put("${part}Offset",JSONObject().put("x",fx.number("card.$part.x")).put("y",fx.number("card.$part.y")))
                group.put("${part}Style",titleDesign(TitleCard.style(fx,part)))
            }
            out.put("labelHeadline",group)
        } else out.put("appearance",titleDesign(d))
        val m=JSONObject()
        for (key in listOf("entrance","exit","inDirection","outDirection")) m.put(key,(d[key] ?: if (key.endsWith("Direction")) "Up" else "None").lowercase())
        for (key in listOf("inSeconds","outSeconds")) m.put(key,fx.number(key,.35f))
        out.put("motion",m)
        val phase=fx.phase
        if (phase!=null && (m.getString("entrance")!="none" || m.getString("exit")!="none")) {
            val origin=d["titleOrigin"]?.toDoubleOrNull() ?: 0.0
            val lower=clock(clip,fx.from)
            val upper=clock(clip,min(fx.to,clip.duration))
            fun elapsed(time: Double)=phase.offset+phase.elapsed(time)-origin
            val localDuration=min(fx.to,clip.duration)-fx.from
            val duration=d["titleDuration"]?.toDoubleOrNull()?.takeIf { it in .000001..604800.0 }
                ?: max(localDuration,elapsed(upper))
            val changedStart=m.getString("entrance")!="none" && abs(elapsed(lower))>.000001
            val changedEnd=m.getString("exit")!="none" && abs(elapsed(upper)-duration)>.000001
            if (changedStart || changedEnd) {
                val points=(listOf(lower,upper)+phase.clock.map { it.source }.filter { it>lower && it<upper }).distinct().sorted()
                out.put("playbackClock",JSONObject().put("duration",duration).put("points",
                    JSONArray(points.map { JSONObject().put("source",it).put("elapsed",elapsed(it)) })))
            }
        }
        return out
    }
    private fun titleDesign(d: JSONObject,paths: Map<String,String>): Map<String,String> = TitleStyle.defaults.toMutableMap().apply {
        put("face",d.getString("face"));put("weight",d.getInt("weight").toString());put("italic",d.getBoolean("italic").toString())
        put("align",d.getString("alignment").replaceFirstChar { it.uppercase() })
        for ((key,name) in mapOf("color" to "fill","border" to "border","shade" to "shade","backing" to "backing")) put(key,ink(d.getJSONObject(name)))
        for (key in listOf("tracking","lineSpacing","borderWidth","shadowBlur","shadowOffset","padding","radius")) put(key,d.getDouble(key).toString())
        for (key in listOf("outlined","shadow")) put(key,d.getBoolean(key).toString())
        put("plate",when (d.getString("plate")) { "block" -> "One box";"lines" -> "Each line";else -> "None" })
        FontLibrary.Reference.parse(getValue("face"))?.let {
            put("path",paths.getValue("font-${it.digest}.sfnt"));put("fontIndex",it.index.toString());put("fontName",it.postScript)
        }
        d.optJSONObject("gradient")?.let {
            put("gradientFirst",ink(it.getJSONObject("first")));put("gradientLast",ink(it.getJSONObject("last")));put("gradientAngle",it.getDouble("angle").toString())
        }
    }

    private fun text(o: JSONObject,clip: Clip,paths: Map<String,String>): Effect {
        val fx=Effect(kind="Text",id=o.getString("id"),from=if (clip.frozen!=null) 0.0 else clip.timelineOffset(max(clip.sourceIn,o.getDouble("start"))),to=if (clip.frozen!=null) clip.duration else clip.timelineOffset(min(clip.sourceOut,o.getDouble("end"))))
        fx.values.putAll(TitleStyle.defaults);fx.values["text"]=o.getString("text");fx.values["x"]=o.getDouble("x").toString();fx.values["y"]=o.getDouble("y").toString();fx.values["size"]=o.getDouble("size").toString()
        val group=o.optJSONObject("labelHeadline")
        val design=o.optJSONObject("appearance")
        if (design!=null) fx.values.putAll(titleDesign(design,paths))
        else if (group==null) unsupported("legacy title design")
        if (group!=null) {
            fx.values["grouped"]="true"
            fx.values["label"]=group.getString("label")
            val card=group.getJSONObject("card")
            for (key in listOf("fill","border")) fx.values["card.$key"]=ink(card.getJSONObject(key))
            for (key in TitleCard.dimensions.keys) fx.values["card.$key"]=card.getDouble(key).toString()
            for (part in listOf("label","headline")) {
                fx.values["${part}Scale"]=group.getDouble("${part}Scale").toString()
                for ((key,value) in titleDesign(group.getJSONObject("${part}Style"),paths)) fx.values["$part.$key"]=value
                card.optJSONObject("${part}Offset")?.let { offset ->
                    for (axis in listOf("x","y")) fx.values["card.$part.$axis"]=offset.getDouble(axis).toString()
                }
            }
            require(TitleCard.valid(fx)) { "Invalid YouRec title card" }
        }
        o.optJSONObject("motion")?.let { m ->
            for (key in listOf("entrance","exit","inDirection","outDirection")) if (m.has(key)) fx.values[key]=m.getString(key).replaceFirstChar { it.uppercase() }
            for (key in listOf("inSeconds","outSeconds")) fx.values[key]=m.getDouble(key).toString()
        }
        o.optJSONObject("playbackClock")?.let { clock ->
            val duration=clock.getDouble("duration")
            require(duration.isFinite() && duration in .000001..604800.0) { "Invalid title animation duration" }
            val raw=objects(clock.getJSONArray("points")).map { EffectTimePoint(it.getDouble("source"),it.getDouble("elapsed")) }
            require(raw.isNotEmpty() && raw.zipWithNext().all { (a,b) -> a.source<=b.source && a.elapsed<=b.elapsed })
            if (raw.zipWithNext().any { (a,b) -> a.source==b.source && a.elapsed!=b.elapsed }) unsupported("a discontinuous title playback clock")
            val bias=max(0.0,-raw.first().elapsed)
            val phase=EffectPhase(raw.first().source,clock=raw.distinct().map { it.copy(elapsed=it.elapsed+bias) })
            require(phase.valid()) { "Invalid title animation clock" }
            fx.phase=phase
            fx.values["titleOrigin"]=bias.toString()
            fx.values["titleDuration"]=duration.toString()
        }
        return fx
    }
    private fun mapping(clip: Clip)=JSONObject().put("runs",JSONArray().apply {
        val hold=clip.frozen
        if (hold!=null) put(JSONObject().put("duration",time(hold.duration)).put("sourceStart",hold.sourceTime).put("sourceEnd",hold.sourceTime).put("silent",true))
        else {
            var total=0.0;var ticks=0L
            val under=clip.effects.filter { it.kind=="Undercranking" && it.enabled }
            for (span in clip.playbackSpans) {
                val boundaries=(listOf(span.start,span.end)+under.flatMap { fx ->
                    fx.parameter("mute")?.keyframes.orEmpty().map { it.time }+listOf(clip.sourceTime(clip.start+fx.from),clip.sourceTime(clip.start+min(fx.to,clip.duration)))
                }.filter { it>span.start && it<span.end }).distinct().sorted()
                for (i in 1 until boundaries.size) {
                    val start=boundaries[i-1];val end=boundaries[i];val mid=(start+end)/2
                    total+=span.duration*(end-start)/(span.end-span.start)
                    val boundary=(total*240000).roundToLong();val length=boundary-ticks;ticks=boundary
                    if (length<=0) continue
                    val muted=under.any { it.active(clip.timelineOffset(mid)) && (it.parameter("mute")?.at(mid) as? EffectValue.Toggle)?.value==true }
                    put(JSONObject().put("duration",JSONObject().put("ticks",length)).put("sourceStart",start).put("sourceEnd",end).put("silent",muted))
                }
            }
        }
    })
    fun snapshot(project: Project,sources: Map<String,String>,captureCount: Int,shape: (String)->Pair<Int,Int> = ProjectStore::shape): JSONObject {
        require(project.duration<=604800 && project.width%2==0 && project.height%2==0 && project.fps in listOf(24,25,30,50,60)) { "YouRec requires an even canvas, a supported frame rate and a timeline under seven days" }
        val picture=JSONArray();val sound=JSONArray();val links=linkedMapOf<String,MutableList<String>>()
        val linkedVideo=project.clips.filter { it.video && !it.audio && it.link!=null }.groupBy { it.link }
        var subtitles: JSONObject?=null
        for (clip in project.clips) {
            if (clip.effects.any { it.subtitle!=null } && !clip.audio) unsupported("video-owned legacy captions")
            if (!clip.video && clip.effects.any { it.kind !in Effects.audio && it.subtitle==null && !(clip.frozen!=null && it.kind=="Freeze Frame") }) unsupported("audio-owned video processing")
            val map=mapping(clip)
            if (clip.video) picture.put(JSONObject().put("occurrenceID",uuid(clip.occurrence)).put("start",time(clip.start)).put("content",content(clip,sources.getValue(clip.path),project.width to project.height,shape))
                .put("layer",clip.track).put("localOrigin",time(0.0)).put("mapping",map))
            if (clip.audio) {
                require(clip.gainDb.isFinite() && clip.gainDb in -60f..12f && clip.volumeDb in -60f..12f) {
                    "YouRec supports −60 to +12 dB. An edit or history step exceeds this range. Use a MyRec ZIP to keep the mix."
                }
                val audioId=if (clip.video) uuid(clip.id+":audio") else uuid(clip.id)
                val item=JSONObject().put("id",audioId).put("occurrenceID",uuid(clip.occurrence)).put("sourceID",sources.getValue(clip.path))
                    .put("start",time(clip.start)).put("mapping",map).put("localOrigin",time(0.0)).put("volumeDB",clip.volumeDb).put("muted",clip.gainDb<=-60).put("enhancements",JSONArray())
                if (clip.video) { item.put("followsVideo",uuid(clip.id));links.getOrPut(clip.link ?: clip.group) { mutableListOf() }.addAll(listOf(uuid(clip.id),audioId)) }
                else if (clip.frozen!=null) {
                    val owner=project.clips.singleOrNull { it.video && it.occurrence==clip.occurrence && clip.link!=null && it.link==clip.link && abs(it.start-clip.start)<.00001 && abs(it.duration-clip.duration)<.00001 }
                        ?: unsupported("unlinked held-frame audio")
                    item.put("followsVideo",uuid(owner.id))
                }
                else {
                    // A link may also join independent tracks. Only let the picture
                    // drive Speed when the original pair still shares its clock.
                    val owner=linkedVideo[clip.link]?.singleOrNull {
                        it.group==clip.group && it.occurrence==clip.occurrence && it.path==clip.path &&
                            TimelineMove.time(it.start)==TimelineMove.time(clip.start) &&
                            it.frozen==null && it.playbackSpans==clip.playbackSpans && it.speedId==clip.speedId
                    }
                    if (owner!=null) item.put("followsVideo",uuid(owner.id))
                    else clip.speedEditId?.let {
                        require(clip.rate in editSpeed) { "YouRec cannot preserve this audio speed setting" }
                        item.put("speed",JSONObject().put("id",uuid(it)).put("rate",clip.rate))
                    }
                }
                clip.fadeIn?.let { item.put("fadeIn",JSONObject().put("seconds",it.seconds).put("elapsed",it.elapsed)) }
                clip.fadeOut?.let { item.put("fadeOut",JSONObject().put("seconds",it.seconds).put("elapsed",it.elapsed)) }
                item.put("enhancements",YouRecAudio.regions(clip))
                item.put("censorRegions",JSONArray(clip.censors.map { r -> JSONObject().put("id",uuid(r.id)).put("interval",interval(r.from,r.to)).put("phaseOrigin",time(r.phaseOrigin))
                    .put("envelopeInterval",interval(r.envelopeFrom,r.envelopeTo)).put("settings",JSONObject().put("frequency",r.settings.frequency).put("levelDB",r.settings.levelDb)
                        .put("waveform",r.settings.waveform.name.lowercase()).put("envelope",r.settings.envelope.name.lowercase())) }))
                val words=JSONArray();val seen=mutableSetOf<String>()
                for (fx in clip.effects.filter { it.subtitle!=null }) {
                    if (!fx.enabled) unsupported("disabled caption phrases")
                    val phrase=fx.subtitle!!;val settings=nativeText(fx.copy(subtitle=null),clip)
                    for (key in listOf("text","start","end")) settings.remove(key)
                    settings.put("id",uuid(phrase.series)).put("maxWords",6).put("language","Auto").put("timingFingerprint","")
                    if (subtitles==null) subtitles=settings else if (subtitles.toString()!=settings.toString()) unsupported("independent caption designs")
                    for (w in phrase.words) if (seen.add(w.id)) words.put(JSONObject().put("id",uuid(w.id)).put("phraseID",uuid(phrase.id)).put("text",w.text).put("start",w.start).put("end",w.end))
                }
                if (words.length()>0) item.put("subtitleWords",words)
                sound.put(item)
            }
            if (clip.link!=null && !(clip.video && clip.audio)) links.getOrPut(clip.link!!) { mutableListOf() }.add(uuid(clip.id))
        }
        val timeline=JSONObject().put("video",picture).put("audio",sound).put("links",JSONArray(links.filter { it.value.distinct().size>1 }.map { (key,members) -> JSONObject().put("id",uuid(key)).put("members",JSONArray(members.distinct())) }))
            .put("bookmarks",JSONArray()).put("placements",JSONArray()).put("transitions",JSONArray()).put("generated",JSONArray())
        val bookmarks=JSONArray();val seen=mutableSetOf<String>()
        for (mark in project.bookmarks) bookmarks.put(JSONObject().put("id",uuid(mark.id)).put("label",mark.label).put("anchor",JSONObject().put("project",JSONObject().put("_0",time(mark.time)))))
        for (clip in project.clips) for (mark in (clip.bookmarks+clip.marks.map(::recordingBookmark)).distinctBy { it.id }) {
            val id=uuid("${clip.occurrence}:${mark.id}");if (!seen.add(id)) continue
            val anchor=if (mark.local) JSONObject().put("local",JSONObject().put("occurrence",uuid(clip.occurrence)).put("offset",time(mark.time)))
                else JSONObject().put("source",JSONObject().put("occurrence",uuid(clip.occurrence)).put("source",sources.getValue(clip.path)).put("time",mark.time))
            bookmarks.put(JSONObject().put("id",id).put("label",mark.label).put("anchor",anchor))
        }
        timeline.put("bookmarks",bookmarks)
        timeline.put("placements",placements(project,shape))
        subtitles?.let { timeline.put("subtitles",it) }
        timeline.put("transitions",JSONArray(project.transitions.map(::transition)))
        timeline.put("generated",JSONArray(project.transitions.map { t ->
            if (t.end>project.duration+.00001) unsupported("transition tails beyond the source timeline")
            JSONObject().put("id",uuid(t.id+":generated")).put("owner",uuid(t.id)).put("interval",interval(max(0.0,t.begin),max(0.0,t.end)))
                .apply { if (t.kind=="Still") t.leftId?.let { put("freezeVideo",uuid(it)) } }
        }))
        return JSONObject().put("captureCursor",captureCount).put("state",JSONObject().put("timeline",timeline).put("outputSize",JSONArray(listOf(project.width,project.height))))
    }
    private fun placements(project: Project,shape: (String)->Pair<Int,Int>): JSONArray {
        val videos=project.clips.filter { it.video };val result=linkedMapOf<Set<String>,JSONObject>()
        if (videos.none { c -> c.effects.any { it.kind=="Placement" } }) return JSONArray()
        val events=java.util.TreeMap<Double,MutableList<Pair<Clip,Boolean>>>()
        for (c in videos) {
            events.getOrPut(c.start) { mutableListOf() }.add(c to true);events.getOrPut(c.end) { mutableListOf() }.add(c to false)
            for (fx in c.effects.filter { it.kind=="Placement" }) for (at in listOf(c.start+fx.from,c.start+min(c.duration,fx.to))) if (at>c.start && at<c.end) events.getOrPut(at) { mutableListOf() }
        }
        require(events.size<=200000)
        val used=mutableSetOf<String>();val activeById=linkedMapOf<String,Clip>();val order=videos.withIndex().associate { it.value.id to it.index }
        var work=0L
        for ((entry,next) in events.entries.toList().zipWithNext()) {
            for ((clip,present) in entry.value) if (present) activeById[clip.id]=clip else activeById.remove(clip.id)
            val a=entry.key;val b=next.key
            if (b<=a) continue
            work+=activeById.size;require(work<=2000000) { "This placement layout exceeds the compatible archive limit" }
            val members=activeById.values.map(ArchiveGeometry::owner).toSet()
            val selected=activeById.values.associateWith { c -> c.effects.lastOrNull { it.kind=="Placement" && it.active((a+b)/2-c.start) && ArchiveGeometry.matches(it,members) } }
            if (selected.values.none { it!=null }) continue
            val active=activeById.values.sortedWith(compareBy<Clip> { selected[it]?.number("order",it.track.toFloat()) ?: it.track.toFloat() }.thenBy { order.getValue(it.id) })
            require(active.size>1) { "A single-picture placement needs a MyRec ZIP" }
            val settings=JSONArray()
            for ((rank,c) in active.withIndex()) {
                val fx=selected[c]
                if (fx!=null) {
                    used.add(fx.id)
                    if (fx.values["geometry"]!="canvas") {
                        val size=shape(c.path)
                        require(abs(size.first.toDouble()/size.second-project.width.toDouble()/project.height)<.00001 &&
                            c.effects.none { it.enabled && it.kind in listOf("Crop","Zoom","Image","Text","Rotation","Mirror") }) {
                            "This legacy placement combines source framing or overlays. Use a MyRec ZIP to preserve it."
                        }
                    }
                }
                settings.put(uuid(c.id));settings.put(YouRecGeometry.placement(fx ?: Effect(kind="Placement",values=mutableMapOf("geometry" to "canvas","reframe" to "1")),
                    project.width to project.height,rank))
            }
            val ids=active.map { uuid(it.id) }.toSet()
            val region=JSONObject().put("id",uuid("placement:"+ids.sorted().joinToString())).put("participants",JSONArray(ids.toList())).put("videos",settings)
            val prior=result[ids]
            require(prior==null || prior.toString()==region.toString()) { "Changing placement for the same pictures needs a MyRec ZIP" }
            result[ids]=region
        }
        val stored=videos.flatMap { c -> c.effects.filter { it.kind=="Placement" && it.values["members"]!=null }.map { c to it } }
        for ((members,saved) in stored.filter { it.second.id !in used }.groupBy { it.second.values.getValue("members") }) {
            val owners=members.split(',').toSet();val participants=owners.map { owner ->
                val candidates=videos.filter { ArchiveGeometry.owner(it)==owner }
                require(candidates.size==1) { "An inactive layout with split source maps needs a MyRec ZIP" }
                val clip=candidates.single();clip to (saved.firstOrNull { it.first.id==clip.id }?.second ?: clip.effects.first { it.values["members"]==members })
            }.sortedBy { it.second.number("order",it.first.track.toFloat()) }
            val ids=participants.map { uuid(it.first.id) }.toSet();val settings=JSONArray()
            for ((rank,pair) in participants.withIndex()) { settings.put(uuid(pair.first.id));settings.put(YouRecGeometry.placement(pair.second,project.width to project.height,rank)) }
            val region=JSONObject().put("id",uuid("placement:"+ids.sorted().joinToString())).put("participants",JSONArray(ids.toList())).put("videos",settings)
            require(result[ids]==null || result[ids].toString()==region.toString()) { "Conflicting saved placement layouts need a MyRec ZIP" }
            result[ids]=region;saved.forEach { used.add(it.second.id) }
        }
        require(videos.flatMap { it.effects }.none { it.kind=="Placement" && (!it.enabled || it.id !in used) }) { "An isolated placement needs a MyRec ZIP" }
        return JSONArray(result.values.toList())
    }
    private fun placements(timeline: JSONObject,project: Project) {
        val regions=objects(array(timeline,"placements"))
        if (regions.isEmpty()) return
        require(regions.size<=100000)
        val owners=objects(array(timeline,"video")).map { it.getJSONObject("content").getString("id") }.toSet()
        val clips=project.clips.filter { it.video }.groupBy { it.group };var work=0
        for (region in regions) {
            val ids=array(region,"participants").let { (0 until it.length()).map(it::getString).toSet() }
            require(ids.size>1 && owners.containsAll(ids)) { "Invalid native placement owners" }
            val settings=region.getJSONArray("videos");require(settings.length()==ids.size*2)
            val data=(0 until settings.length() step 2).associate { settings.getString(it) to settings.getJSONObject(it+1) };require(data.keys==ids)
            for (owner in ids) for (c in clips.getValue(owner)) {
                require(++work<=2000000) { "This native layout exceeds the import limit" }
                c.effects.add(YouRecGeometry.placement(data.getValue(owner),uuid("${region.getString("id")}:${c.id}"),0.0,c.duration).apply {
                    values["region"]=region.getString("id");values["members"]=ids.sorted().joinToString(",");values["owner"]=owner
                })
            }
        }
    }

    internal fun schema(snapshot: JSONObject): Int {
        val timeline=snapshot.getJSONObject("state").getJSONObject("timeline")
        if (objects(array(timeline,"audio")).any { !it.isNull("speed") }) return 17
        return objects(array(timeline,"video")).maxOfOrNull { item ->
            val body=item.getJSONObject("content")
            when {
                body.optJSONObject("speed")?.getDouble("rate")?.let { it !in .25..4.0 } == true -> 17
                body.has("effectWindows") || body.has("framingVariants") -> 16
                objects(array(body,"texts")).any { !it.isNull("playbackClock") } -> 16
                listOf("crop","mirror","stabilization").any { body.optJSONObject(it)?.has("activeRange")==true } -> 15
                objects(array(body,"texts")).any { !it.isNull("labelHeadline") } -> 14
                body.has("colorRegions") -> 13
                else -> 12
            }
        } ?: 12
    }

    fun project(snapshot: JSONObject,header: JSONObject,paths: Map<String,String>,shape: (String)->Pair<Int,Int>? = { null }): Project {
        val state=snapshot.getJSONObject("state");val timeline=state.getJSONObject("timeline")
        val subtitles=timeline.optJSONObject("subtitles")
        val sources=objects(header.getJSONArray("sources")).associateBy { it.getString("id") }
        val video=objects(array(timeline,"video"))
        val pictures=video.map { it.getJSONObject("content") }.associateBy { it.getString("id") }
        val size=state.optJSONArray("outputSize")?.let { it.getInt(0) to it.getInt(1) } ?: run {
            val reference=state.optString("canvasReference")
            val item=video.firstOrNull { it.getJSONObject("content").getString("sourceID")==reference }
                ?: video.minByOrNull { seconds(it.getJSONObject("start")) }
            item?.let { sources.getValue(it.getJSONObject("content").getString("sourceID")).getString("filename") }
                ?.let(shape)?.let { (w,h) -> ((w+1) and -2) to ((h+1) and -2) }
        } ?: (1920 to 1080)
        var movie=YouRecMovieSettings.decode(header.optJSONObject("exportSettings"))
        if (header.optString("myrecExportColor")==ExportColor.HLG.name) movie=movie.copy(color=ExportColor.HLG,matchSource=false)
        else if (!header.isNull("myrecExportColor")) movie=movie.copy(matchSource=header.optBoolean("myrecMatchSource",false))
        val result=Project(id=header.getString("id"),name=header.getString("title"),width=size.first,height=size.second,
            fps=header.optInt("myrecTimelineFrameRate",movie.fps ?: 30),captureCount=0,movieSettings=movie)
        val membership=objects(array(timeline,"links")).flatMap { link -> (0 until link.getJSONArray("members").length()).map { link.getJSONArray("members").getString(it) to link.getString("id") } }.toMap()
        fun add(item: JSONObject,video: Boolean) {
            val body=if (video) item.getJSONObject("content") else item
            val source=sources.getValue(body.getString("sourceID"));val filename=source.getString("filename")
            var cursor=seconds(item.getJSONObject("start"));val owner=body.getString("id")
            val picture=if (video) body else pictures[item.optString("followsVideo")]
            val speed = body.optJSONObject("speed") ?: picture?.optJSONObject("speed")
            speed?.let { require(it.getDouble("rate") in editSpeed) { "Invalid YouRec speed setting" } }
            for ((index,run) in objects(item.getJSONObject("mapping").getJSONArray("runs")).withIndex()) {
                val from=run.getDouble("sourceStart");val to=run.getDouble("sourceEnd");val duration=seconds(run.getJSONObject("duration"))
                require(duration>0 && from>=0 && to>=from && to<=source.getDouble("duration")+.001)
                val hold=from==to
                val frozen=picture?.optJSONObject("frozenFrame")
                if (hold && video && frozen==null) unsupported("held source maps without a frozen-frame recipe")
                if (hold && frozen!=null) require(abs(frozen.getDouble("sourceTime")-from)<.000001 && abs(frozen.getDouble("duration")-duration)<.00001) { "A frozen-frame recipe has a different source clock" }
                val freeze=picture?.let { objects(array(it,"videoEffects")).firstOrNull { fx -> fx.getString("kind")=="freezeFrame" } }
                val offset=frozen?.optDouble("offset",0.0) ?: 0.0
                val rate = if (hold) 1.0 else speed?.getDouble("rate")?.takeIf {
                    abs((to - from) / it - duration) <= .5 / 240000
                } ?: (to - from) / duration
                val continueAudio=hold && freeze?.let { fx -> objects(array(fx,"parameters")).firstOrNull { it.getString("id")=="audio" }?.let { value(it.getJSONObject("value"))!=EffectValue.Choice("Cut") } }==true
                val c=Clip(id=if (index==0) owner else uuid("$owner:$index"),path=paths.getValue(filename),sourceIn=from,sourceOut=if (hold) max(from+.000001,min(source.getDouble("duration"),picture?.optDouble("end",from+1.0/result.fps) ?: from+1.0/result.fps)) else to,
                    start=cursor,track=if (video) item.optInt("layer",0) else 0,rate=rate,
                    video=video,audio=!video,linked=membership.containsKey(owner),group=picture?.getString("id") ?: owner,
                    originalName=sourceName(source),
                    occurrence=item.getString("occurrenceID"),link=membership[owner],photo=source.optBoolean("isStillPhoto",false),
                    gainDb=if (item.optBoolean("muted",false) || !video && run.optBoolean("silent",false) && !continueAudio) -60f else item.optDouble("volumeDB",0.0).toFloat(),frozen=if (hold) FrozenFrame(from,duration,offset) else null,
                    speedId=speed?.getString("id")?.let(::uuid)?.takeUnless { hold })
                if (!video && item.optBoolean("muted")) {
                    val level=item.optDouble("volumeDB",0.0).toFloat()
                    require(level in -60f..12f) { "Invalid muted volume" }
                    if (level>-60f) c.mutedGainDb=level
                }
                require(c.frozen?.valid()!=false && (!hold || from<source.getDouble("duration"))) { "Invalid held-frame clock" }
                fun active(o: JSONObject)=o.getDouble("start")<(if (hold) from+.0000001 else to) && o.getDouble("end")>from
                if (video) {
                    val allowed=setOf("id","sourceID","start","end","speed","frozenFrame","videoEffects","texts","color","colorRegions",
                        "mirror","stabilization","crop","images","effectWindows","framingVariants")
                    for (key in body.keys()) if (key !in allowed && body.opt(key)!=JSONObject.NULL) unsupported(key)
                    val windows=effectWindows(body)
                    val used=mutableSetOf<String>()
                    fun scopedItems(key: String,convert: (JSONObject)->Effect) {
                        for (recipe in objects(array(body,key))) {
                            val id=recipe.getString("id")
                            require(used.add(id)) { "Duplicate video effect identity" }
                            if (active(recipe)) c.effects.addAll(restrict(c,convert(recipe),windows[id]))
                        }
                    }
                    scopedItems("videoEffects") { effect(it,c).apply {
                        if (kind in listOf("Undercranking","Step Printing")) {
                            parameter("speed")?.let { p -> p.value=EffectValue.Number(1.0);p.keyframes.clear() }
                            motion=motion?.let { m -> m.copy(a=m.a-"speed",b=m.b-"speed").takeIf { it.a.isNotEmpty() } }
                        }
                    } }
                    scopedItems("texts") { text(it,c,paths) }
                    c.effects.addAll(readFraming(body,c,windows,used))
                    scopedItems("images") { YouRecGeometry.image(it,c,result.width to result.height,paths) }
                    if (windows.keys.any { it !in used }) unsupported("effect windows with no matching recipe")
                    val colors=objects(array(body,"colorRegions"))
                    require(colors.zipWithNext().all { (a,b) -> a.getDouble("end")<=b.getDouble("start") })
                    body.optJSONObject("color")?.let {
                        require(colors.isEmpty())
                        c.effects.add(grade(it,paths).copy(to=c.duration))
                    }
                    val gradeIds=mutableSetOf<String>()
                    for ((index,region) in colors.withIndex()) {
                        val fx=grade(region.getJSONObject("grade"),paths)
                        val local=if (gradeIds.add(fx.id)) fx else fx.copy(id=uuid("${fx.id}:color:$index"))
                        scoped(c,local,region)?.let(c.effects::add)
                    }
                } else {
                    if (hold && freeze!=null) c.effects.add(effect(freeze,c))
                    for ((phrase,words) in objects(array(item,"subtitleWords")).groupBy { it.getString("phraseID") }) {
                        val settings=subtitles ?: unsupported("caption words without a design")
                        val kept=words.filter { it.getDouble("start")<to && it.getDouble("end")>from }.map { SubtitleWord(it.getString("id"),it.getString("text"),it.getDouble("start"),it.getDouble("end")) }
                        if (kept.isEmpty()) continue
                        val title=JSONObject(settings.toString()).put("id",uuid("$owner:$phrase")).put("text",kept.joinToString(" ") { it.text }).put("start",from).put("end",to)
                        val fx=text(title,c,paths);fx.subtitle=SubtitlePhrase(settings.getString("id"),phrase,kept)
                        fx.values["subtitleOwner"]="audio";c.effects.add(fx)
                    }
                    val offset=cursor-seconds(item.getJSONObject("start"))
                    val usedAudio=c.effects.mapTo(mutableSetOf()) { it.id }
                    for (region in objects(array(item,"enhancements"))) {
                        val span=region.getJSONObject("interval");val lo=max(0.0,seconds(span.getJSONObject("start"))-offset);val hi=min(duration,seconds(span.getJSONObject("end"))-offset)
                        if (hi<=lo) continue
                        for (fx in objects(region.getJSONArray("effects"))) {
                            val recipe=YouRecAudio.decode(fx,lo,hi)
                            val id=if (usedAudio.add(recipe.id)) recipe.id else uuid("${recipe.id}:window:${c.effects.size}")
                            c.effects.add(recipe.copy(id=id))
                        }
                    }
                    for (r in objects(array(item,"censorRegions"))) {
                        val span=r.getJSONObject("interval");val settings=r.getJSONObject("settings");val envelope=r.optJSONObject("envelopeInterval") ?: span
                        val region=AudioCensorRegion(r.getString("id"),seconds(span.getJSONObject("start")),seconds(span.getJSONObject("end")),seconds(r.getJSONObject("phaseOrigin")),
                            AudioCensorSettings(settings.getDouble("frequency"),settings.getDouble("levelDB"),CensorWaveform.entries.first { it.name.equals(settings.getString("waveform"),true) },CensorEnvelope.entries.first { it.name.equals(settings.getString("envelope"),true) }),
                            seconds(envelope.getJSONObject("start")),seconds(envelope.getJSONObject("end")))
                        region.sliced(offset,offset+duration)?.let(c.censors::add)
                    }
                    item.optJSONObject("fadeIn")?.let { c.fadeIn=AudioEdgeFade(it.getDouble("seconds"),it.optDouble("elapsed",0.0)+cursor-seconds(item.getJSONObject("start"))).takeIf { fade -> fade.valid() } }
                    item.optJSONObject("fadeOut")?.let {
                        val length=objects(item.getJSONObject("mapping").getJSONArray("runs")).sumOf { r -> seconds(r.getJSONObject("duration")) }
                        c.fadeOut=AudioEdgeFade(it.getDouble("seconds"),it.optDouble("elapsed",0.0)+seconds(item.getJSONObject("start"))+length-cursor-duration).takeIf { fade -> fade.valid() }
                    }
                }
                result.clips.add(c);cursor+=duration
            }
        }
        video.forEach { add(it,true) };objects(array(timeline,"audio")).forEach { add(it,false) }
        placements(timeline,result)
        for (o in objects(array(timeline,"bookmarks"))) {
            val anchor=o.getJSONObject("anchor");val id=o.getString("id");val label=o.getString("label")
            anchor.optJSONObject("project")?.let { result.bookmarks.add(SourceBookmark(id,seconds(it.getJSONObject("_0")),label)) }
                ?: run {
                    val local=anchor.has("local");val body=anchor.getJSONObject(if (local) "local" else "source")
                    val mark=SourceBookmark(id,if (local) seconds(body.getJSONObject("offset")) else body.getDouble("time"),label,local)
                    for (clip in result.clips.filter { it.occurrence==body.getString("occurrence") }) clip.bookmarks.add(mark)
                }
        }
        val byPath = sources.values.associateBy { paths.getValue(it.getString("filename")) }
        for (clip in result.clips) {
            val source=byPath.getValue(clip.path)
            for (event in objects(array(source,"events")).filter { it.getString("kind")=="bookmark" }) {
                val at=event.getDouble("time")
                if (clip.bookmarks.none { !it.local && abs(it.time-at)<.000001 }) clip.bookmarks.add(SourceBookmark(event.getString("id"),at,event.optString("detail")))
            }
        }
        for (o in objects(array(timeline,"transitions"))) result.transitions.add(transition(o,result))
        for (o in objects(array(timeline,"generated"))) {
            val owner=result.transitions.singleOrNull { it.id==o.getString("owner") } ?: unsupported("unowned generated frames")
            val interval=o.getJSONObject("interval");val lo=seconds(interval.getJSONObject("start"));val hi=seconds(interval.getJSONObject("end"))
            if (hi>result.duration+.00001) unsupported("generated tail frames beyond the source timeline")
            require(abs(lo-max(0.0,owner.begin))<.00001 && abs(hi-max(0.0,owner.end))<.00001) { "A generated transition has a different clock" }
            val freeze=o.optString("freezeVideo").takeIf { it.isNotEmpty() && it!="null" }
            val expected=if (owner.kind=="Still") result.clips.firstOrNull { it.id==owner.leftId }?.group else null
            require(freeze==expected) { "Invalid generated still owner" }
        }
        val timing=result.subtitleTimingFingerprint()
        for (fx in result.clips.flatMap { it.effects }.filter { it.subtitle!=null }) fx.values["subtitleTiming"]=timing
        return result
    }
    private fun interval(start: Double,end: Double)=JSONObject().put("start",time(start)).put("end",time(end))
    private val joins=mapOf("Dissolve" to "dissolve","Fade through color" to "fadeBlack","Wipe" to "wipe","Split screen" to "split","Hitchcock" to "hitchcock","Whip pan" to "whip","Flash Cut" to "flashCut","Still" to "still","Defocus" to "defocus")
    private fun transition(t: Transition): JSONObject {
        val c=t.controls ?: unsupported("legacy transition sound curves")
        if (t.windowFrom!=null || t.windowTo!=null || t.phaseFrom!=0f || t.phaseTo!=1f) unsupported("sliced transitions")
        fun framing(f: TransitionFraming)=JSONObject().put("x",f.x).put("y",f.y).put("zoom",f.zoom)
        val settings=JSONObject().put("id",uuid(t.id)).put("style",joins[t.kind] ?: unsupported(t.kind)).put("duration",t.duration).put("axis",if (c.vertical) "vertical" else "horizontal")
            .put("divider",c.divider).put("reverse",c.reverse).put("audio",when (c.audio) { "First clip" -> "first";"Second clip" -> "second";else -> "crossfade" })
            .put("first",framing(c.first)).put("second",framing(c.second)).put("hold",t.hold).put("wipeAngle",t.angle).put("hardEdge",!t.soft)
            .put("flashCount",c.flashCount).put("flashAcceleration",c.flashAcceleration).put("stillDissolve",c.stillDissolve).put("blurAmount",t.amount)
            .put("fadeColor",JSONObject().put("red",((c.color shr 16) and 255)/255.0).put("green",((c.color shr 8) and 255)/255.0).put("blue",(c.color and 255)/255.0))
        c.audioOffset?.let { settings.put("audioOffset",it) };c.audioBlend?.let { settings.put("audioBlend",it) }
        if (t.kind=="Hitchcock") settings.put("highlightsFirst",t.amount<.5f)
        return JSONObject().put("settings",settings).put("factor",t.timingScale).put("origin",time(t.pictureOrigin)).apply {
            t.leftId?.let { put("outgoing",uuid(it)) };t.rightId?.let { put("incoming",uuid(it)) }
        }
    }
    private fun transition(o: JSONObject,p: Project): Transition {
        val s=o.getJSONObject("settings");val factor=o.optDouble("factor",1.0);require(factor in 0.0..1.0)
        fun framing(key: String)=s.getJSONObject(key).let { TransitionFraming(it.getDouble("x"),it.getDouble("y"),it.getDouble("zoom")) }
        val color=s.optJSONObject("fadeColor");val argb=if (color==null) 0xff000000 else 0xff000000L or ((color.getDouble("red")*255).roundToLong() shl 16) or ((color.getDouble("green")*255).roundToLong() shl 8) or (color.getDouble("blue")*255).roundToLong()
        val c=TransitionControls(s.getString("axis")=="vertical",s.getDouble("divider"),s.getBoolean("reverse"),when (s.getString("audio")) { "first" -> "First clip";"second" -> "Second clip";else -> "Crossfade" },
            framing("first"),framing("second"),argb,if (s.has("audioOffset")) s.getDouble("audioOffset") else null,if (s.has("audioBlend")) s.getDouble("audioBlend") else null,
            s.optInt("flashCount",3),s.optDouble("flashAcceleration",2.0),s.optDouble("stillDissolve",0.0))
        require(c.valid())
        fun owner(key: String,last: Boolean)=o.optString(key).takeIf { it.isNotEmpty() }?.let { id ->
            val clips=p.clips.filter { it.video && it.group==id };(if (last) clips.maxByOrNull { it.end } else clips.minByOrNull { it.start })?.id ?: unsupported("transition owner")
        }
        val kind=joins.entries.firstOrNull { it.value==s.getString("style") }?.key ?: unsupported("transition style")
        val amount=if (kind=="Hitchcock") if (s.optBoolean("highlightsFirst",false)) 0f else 1f else s.optDouble("blurAmount",.75).toFloat()
        val t=Transition(id=s.getString("id"),at=0.0,kind=kind,
            duration=s.getDouble("duration"),hold=s.optDouble("hold",0.0),amount=amount,angle=s.optDouble("wipeAngle",if (c.vertical) 90.0 else 0.0).toFloat(),soft=!s.optBoolean("hardEdge",false),controls=c,leftId=owner("outgoing",true),rightId=owner("incoming",false),timingScale=factor)
        val clock=TransitionClock(t)
        t.at=seconds(o.getJSONObject("origin"))+(clock.lower+clock.upper)/2
        t.overlap=when {
            t.rightId==null -> 0.0
            t.leftId==null -> -max(0.0,clock.rightStart)
            else -> clock.overlap
        }
        return t
    }
    fun capture(clip: Clip,source: String,canvas: Pair<Int,Int> = 1920 to 1080,shape: (String)->Pair<Int,Int> = ProjectStore::shape)=content(clip,source,canvas,shape)
    private fun sourceName(source: JSONObject) = (source.opt("originalName") as? String)
        ?.takeIf { it.isNotBlank() && it.length <= 255 && it.none { c -> c.isISOControl() || c == '/' || c == '\\' } }

    fun originals(header: JSONObject,paths: Map<String,String>): List<Clip> = objects(header.getJSONArray("sources")).map {
        val duration=it.getDouble("duration");require(duration.isFinite() && duration in .000001..604800.0)
        Clip(id=uuid(it.getString("id")+":original"),path=paths.getValue(it.getString("filename")),sourceOut=duration,
            video=!it.optBoolean("audioOnly",false),audio=!it.optBoolean("isStillPhoto",false),photo=it.optBoolean("isStillPhoto",false),originalName=sourceName(it),
            bookmarks=objects(array(it,"events")).filter { e -> e.getString("kind")=="bookmark" }.map { e -> SourceBookmark(e.getString("id"),e.getDouble("time"),e.optString("detail")) }.toMutableList()).also { original ->
            // The timeline owns its edited copy. Source settings apply only
            // when reviewing or reinserting the original take.
            for (recipe in objects(array(it,"videoEffects"))) {
                val fx=effect(recipe,original)
                require(fx.from>=0 && fx.from<fx.to && original.effects.none { e -> e.id==fx.id })
                fx.values["sourceRecipe"]="1"
                original.effects.add(fx)
            }
        }
    }

    fun sourceEffects(clip: Clip)=JSONArray(clip.effects.filter { it.values["sourceRecipe"]=="1" }.map { nativeEffect(it,clip) })

    fun materialized(snapshot: JSONObject,header: JSONObject): JSONObject {
        val result=JSONObject(snapshot.toString());val timeline=result.getJSONObject("state").getJSONObject("timeline")
        val ledger=objects(array(header,"captureLedger"));val cursor=result.optInt("captureCursor",0);require(cursor in 0..ledger.size)
        var time=objects(array(timeline,"video")).plus(objects(array(timeline,"audio"))).maxOfOrNull { item -> seconds(item.getJSONObject("start"))+objects(item.getJSONObject("mapping").getJSONArray("runs")).sumOf { seconds(it.getJSONObject("duration")) } } ?: 0.0
        for (region in objects(array(timeline,"generated"))) time=max(time,seconds(region.getJSONObject("interval").getJSONObject("end")))
        var layer=objects(array(timeline,"video")).maxOfOrNull { it.optInt("layer",0) } ?: -1
        val sources=objects(header.getJSONArray("sources")).associateBy { it.getString("id") }
        for (entry in ledger.drop(cursor).filter { !it.getBoolean("insertion") }) {
            val body=entry.getJSONObject("clip");val source=sources.getValue(body.getString("sourceID"))
            val clip=Clip(id=body.getString("id"),path=source.getString("filename"),sourceIn=body.getDouble("start"),sourceOut=body.getDouble("end"),start=time,
                rate=body.optJSONObject("speed")?.getDouble("rate") ?: 1.0,video=!source.optBoolean("audioOnly",false),audio=!source.optBoolean("isStillPhoto",false))
            if (body.has("pauses") || body.has("frozenFrame")) unsupported("capture-ledger retiming")
            clip.effects.addAll(objects(array(body,"videoEffects")).map { effect(it,clip) })
            val map=mapping(clip);val occurrence=clip.id
            if (clip.video) timeline.getJSONArray("video").put(JSONObject().put("content",body).put("start",time(time)).put("layer",++layer).put("occurrenceID",occurrence).put("mapping",map).put("localOrigin",time(0.0)))
            if (clip.audio) {
                val id=UUID.fromString(clip.id)
                val audioId=UUID(id.mostSignificantBits,id.leastSignificantBits xor 0x80L).toString()
                val sound=JSONObject().put("id",audioId).put("sourceID",body.getString("sourceID")).put("start",time(time))
                    .put("occurrenceID",occurrence).put("mapping",map).put("localOrigin",time(0.0)).put("volumeDB",0).put("muted",false).put("enhancements",JSONArray())
                if (clip.video) {
                    sound.put("followsVideo",clip.id)
                    val links=array(timeline,"links").put(JSONObject().put("id",clip.id).put("members",JSONArray(listOf(clip.id,audioId))))
                    timeline.put("links",links)
                }
                timeline.getJSONArray("audio").put(sound)
            }
            time+=clip.duration
        }
        result.put("captureCursor",ledger.size);return result
    }
}
