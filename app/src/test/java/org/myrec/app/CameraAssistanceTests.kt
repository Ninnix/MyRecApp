package org.myrec.app

import kotlin.math.*

object CameraAssistanceTests {
    fun run(test: (String,()->Unit)->Unit) {
        fun near(a: Double,b: Double,tolerance: Double=1e-7) { check(abs(a-b)<tolerance) { "$a != $b" } }
        test("zoom uses exposure times and never skips a step after a stalled callback") {
            for (fps in listOf(24,30,60)) for ((from,to) in listOf(6f to 1f, 1f to 6f, 2f to .5f)) {
                val ramp = ZoomTransition(from,to,1f,fps)
                var time = 1_000_000_000L
                repeat(fps) { frame ->
                    val before = ramp.value
                    time += (if (frame == fps / 2) 3 else 1) * 1_000_000_000L / fps
                    val value = ramp.advance(time)
                    check(ramp.advance(time) == value)
                    check(abs(ln(value / before)) <= abs(ln(to / from)) * 1.875 / fps + 1e-5)
                }
                check(ramp.value == to)
                val reverse = ZoomTransition(to,from,0f,fps)
                check(reverse.advance(time) == from)
            }
        }
        test("a zoom bridge requires exactly one missing exposure during motion") {
            for (fps in listOf(24,30,60)) {
                val dt=1_000_000_000L/fps
                fun gap(n: Int,to: Float=1.05f)=ZoomStep(dt,dt+n*dt,1f,to).missingFrame(fps)
                check(gap(2) && gap(2,.95f))
                check(!gap(1) && !gap(3) && !gap(2,1f) && !gap(2,2f))
            }
            check(ZoomStep(0,68_700_000,1.3765f,1.4433f).missingFrame(30))
            check(ZoomStep(0,51_429_563,1.377f,1.4438f).missingFrame(30))
        }
        test("zoom bridges only intervals that round to exactly two frame periods") {
            for (fps in listOf(24,30,60)) {
                val first=(1_500_000_000L+fps-1)/fps
                val end=(2_500_000_000L+fps-1)/fps
                fun gap(ns: Long)=ZoomStep(0,ns,1.05f,1f).missingFrame(fps)
                check(!gap(first-1) && gap(first))
                check(gap(end-1) && !gap(end))
            }
        }
        test("zoom respects variable exposure rates and matches only the intended camera frames") {
            for (fps in listOf(24,25,30,50,60)) {
                val dt=1_000_000_000L/fps
                val start=5_000_000_000_000L
                fun step(prior: Long)=ZoomStep(start,start+2*dt,.97f,1.03f,priorInterval=prior)
                val change=step(dt)
                check(change.crossesWide && change.missingFrame(fps))
                check(change.first(start+1_000_000L) && change.second(start+2*dt-1_000_000L))
                check(!change.first(start+dt) && !change.second(start+dt))
                check(!step(dt*2).missingFrame(fps) && !step(dt*3).missingFrame(fps))
                check(!ZoomStep(start,start+dt,1f,1.1f).crossesWide)
            }
        }
        test("lens registration offsets a shift, preserves the crop and settles at native framing") {
            val native=CameraFraming()
            fun grid(scale: Double,dx: Double)=IntArray(160*90) {
                val x=(it%160-80-dx)/scale
                val y=(it/160-45)/scale
                (400+100*sin(.32*x)+100*sin(.48*y)+100*cos(.03*x*y)).roundToInt()
            }
            val ref=grid(1.0,0.0)
            val correction=checkNotNull(LensCorrection.measure(0,ref,grid(1.0,-.8),160,90,1.0,null))
            val crop=correction.framing(native,0)
            val map=CameraProjection(160.0,90.0,160.0,90.0,crop)
            near(map.source(.5,.5).x,.495,.001)
            near(map.source(.5,.5).y,.5,.001)
            val middle=CameraProjection(160.0,90.0,160.0,90.0,crop.magnified(1.025))
            near(map.source(.5,.5).x,middle.source(.5,.5).x)
            near(map.source(.5,.5).y,middle.source(.5,.5).y)
            check(correction.framing(native,140_000_000).zoom in 1.0..crop.zoom)
            check(correction.framing(native,LensCorrection.DURATION)==native)
            val parallax=LensCorrection(0,1.10,.06,.02)
            near(parallax.framing(native,0).zoom,1.05)
            val follow=CameraFraming(zoom=1.6)
            val wide=checkNotNull(LensCorrection.measure(0,ref,grid(.73/.67,0.0),160,90,1/.67,null))
            near(wide.framing(follow,0).zoom*.73,1.6*.67,.004)
            check(wide.framing(follow,LensCorrection.DURATION)==follow)
            check(LensCorrection.measure(0,IntArray(ref.size),ref,160,90,1.0,null)==null)
            check(LensCorrection.measure(0,ref,IntArray(ref.size),160,90,1.0,null)==null)
        }
        test("camera recovery prefers the original lens and never substitutes one during a take") {
            val cameras = mapOf("rear" to 1, "selfie" to 0, "wide" to 0)
            fun choose(ids: Map<String, Int>, recording: Boolean = false, failed: Boolean = false) =
                CameraLenses.replacement(ids, "selfie", 0, "rear", recording, failed)
            check(choose(cameras) == "selfie")
            check(choose(cameras, recording = true) == "selfie")
            check(choose(cameras - "selfie") == "wide")
            check(choose(cameras, failed = true) == "wide")
            check(choose(cameras - "wide", failed = true) == "rear")
            check(choose(emptyMap()) == null)
            check(choose(cameras - "selfie", recording = true) == null)
            check(choose(cameras, recording = true, failed = true) == null)
        }
        test("dual layout uses bounded reference dividers and canvas-aware inset shapes") {
            val l=CameraLayout()
            for ((w,h) in listOf(1920.0 to 1080.0,1080.0 to 1920.0)) {
                val r=l.regions(0,w,h)[1]
                near(r.width,min(w,h)*.32); near(r.width,r.height)
                near(r.center.x,w*.77)
                val circle=l.regions(5,w,h)[1]; near(circle.width,circle.height)
                l.insetX=1.0; l.insetY=1.0
                val edge=l.regions(0,w,h)[1]; check(edge.right<=w && edge.bottom<=h)
                l.insetX=.77; l.insetY=.28
            }
            l.vertical=1.0; l.horizontal=-1.0
            near(l.regions(1,100.0,100.0)[0].right,85.0)
            near(l.regions(2,100.0,100.0)[0].bottom,15.0)
            l.resize(0,2.0,1,1920.0,1080.0)
            near(l.regions(0,1920.0,1080.0)[1].width/l.regions(0,1920.0,1080.0)[1].height,2.0)
            near(l.regions(5,1920.0,1080.0)[1].width/l.regions(5,1920.0,1080.0)[1].height,1.0)
            l.reset(); check(l.framing.all { it==CameraFraming() }); near(l.vertical,.5)
        }
        test("diagonal selection and round inset hit testing share their rendered masks") {
            val l=CameraLayout()
            check(l.slot(3,20.0,20.0,100.0,100.0)==0)
            check(l.slot(3,80.0,80.0,100.0,100.0)==1)
            l.diagonalFlipped=true
            check(l.slot(3,80.0,20.0,100.0,100.0)==0)
            check(l.slot(3,20.0,80.0,100.0,100.0)==1)
            val r=l.regions(5,100.0,200.0)[1]
            check(l.slot(5,r.left+1,r.top+1,100.0,200.0)==0)
            check(l.slot(5,r.center.x,r.center.y,100.0,200.0)==1)
        }
        test("face selection holds identity through brief loss and clips partly visible faces") {
            val t=CameraFaceTarget()
            val near=CameraRect(.2,.2,.4,.5); val far=CameraRect(.65,.2,.95,.6)
            t.observe(listOf(near),0.0)
            t.observe(listOf(far,near.copy(left=.22,right=.42)),.1)
            check(t.current(.2)?.left==.22)
            t.observe(listOf(far),.3); check(t.current(.49)!=null && t.current(.51)==null)
            t.observe(listOf(far),1.0); check(t.current(1.1)==far)
            t.observe(listOf(CameraRect(-.1,.2,.1,.4)),2.0); near(t.current(2.0)!!.left,0.0)
            t.observe(listOf(CameraRect(Double.NaN,0.0,1.0,1.0)),3.0); check(t.current(3.0)==null)
        }
        test("face following obeys existing overscan, dead zone and bounded smooth motion") {
            val face=CameraRect(.75,.35,.95,.65)
            val full=CameraFraming()
            check(CameraFaceFraming.follow(face,1920.0,1080.0,1920.0,1080.0,full,.03)==full)
            var f=full.copy(zoom=2.0)
            val first=CameraFaceFraming.follow(face,1920.0,1080.0,1920.0,1080.0,f,.03)
            check(first.x>f.x && first.x-f.x<=.0451); near(first.y,.5)
            repeat(300) { f=CameraFaceFraming.follow(face,1920.0,1080.0,1920.0,1080.0,f,.03) }
            check(f.x in .95..1.0 && f.zoom==2.0)
            check(CameraFaceFraming.follow(null,1920.0,1080.0,1920.0,1080.0,f,.03)==f)
            check(CameraFaceFraming.follow(CameraRect(.48,.4,.52,.6),1920.0,1080.0,1920.0,1080.0,full.copy(zoom=2.0),.03).x==.5)
            var diagonal=CameraFraming(zoom=2.0)
            repeat(120) { diagonal=CameraFaceFraming.follow(CameraRect(.45,.45,.55,.55),1920.0,1080.0,1920.0,1080.0,diagonal,1.0/30,CameraPoint(.5,.25)) }
            check(.5*2-diagonal.y<.31) { "The face should lie inside its triangle" }
        }
        test("camera point rotation and preview mirroring round trip in all orientations") {
            val p=CameraPoint(.2,.7)
            for (r in listOf(0,90,180,270)) for (mirror in listOf(false,true)) {
                val q=CameraFraming.oriented(p,r,mirror)
                val back=CameraFraming.oriented(if (mirror) CameraPoint(1-q.x,q.y) else q,-r)
                near(p.x,back.x); near(p.y,back.y)
            }
        }
        test("framing guides invert the rendered mirror, crop and horizon without revealing edges") {
            for ((w,h) in listOf(1920.0 to 1080.0,1080.0 to 1920.0)) for (mirror in listOf(false,true)) for (angle in listOf(-9.0,0.0,9.0)) {
                val level=HorizonFraming(angle*PI/180,HorizonFraming.scale(9.0,w,h))
                for (frame in listOf(CameraFraming(),CameraFraming(.0,1.0,2.0),CameraFraming(1.0,.0,4.0))) {
                    val map=CameraProjection(w,h,w/2,h,frame,level,mirror)
                    for (x in listOf(0.0,.3,1.0)) for (y in listOf(0.0,.7,1.0)) {
                        val source=map.source(x,y); check(source.x in -1e-7..1.0000001 && source.y in -1e-7..1.0000001)
                        val back=map.screen(source); near(x,back.x); near(y,back.y)
                    }
                }
            }
            val angle=3*PI/180; val map=CameraProjection(1920.0,1080.0,1920.0,1080.0,CameraFraming(),HorizonFraming(angle,HorizonFraming.scale(9.0,1920.0,1080.0)))
            val a=map.source(.1,.5); val b=map.source(.9,.5)
            near(atan2((b.y-a.y)*1080,(b.x-a.x)*1920),angle)
        }
        test("horizon follows small roll smoothly and neutralizes ambiguous or absent gravity") {
            near(HorizonFraming.degrees(9.25),9.5); near(HorizonFraming.degrees(Double.NaN),9.0)
            near(HorizonFraming.scale(9.0,1920.0,1080.0),cos(PI/20)+1920.0/1080*sin(PI/20))
            near(HorizonEstimate.roll(sin(.1),-cos(.1),90.0)!!,-.1)
            check(HorizonEstimate.roll(0.0,0.0,90.0)==null)
            check(HorizonEstimate.roll(Double.NaN,-1.0,90.0)==null)
            val h=HorizonEstimate(); var angle=0.0
            repeat(100) { angle=h.correction(.08,it/30.0,9.0,false) }; near(angle,.08,1e-6)
            repeat(100) { angle=h.correction(PI/4,(100+it)/30.0,9.0,false) }; check(abs(angle)<1e-5)
            repeat(100) { angle=h.correction(null,(200+it)/30.0,9.0,false) }; check(abs(angle)<1e-5)
            repeat(100) { angle=h.correction(.4,(300+it)/30.0,.5,false); check(abs(angle)<=.5*PI/180) }
        }
        test("scene horizon needs a long coherent edge and cannot vote far from gravity") {
            val w=192; val h=128
            val slope=tan(3.0*PI/180)
            val luma=ByteArray(w*h) { i -> if (i/w>64+(i%w-w/2)*slope) 200.toByte() else 30 }
            val line=HorizonLine.estimate(luma,w,h) ?: error("No horizon")
            near(line,3*PI/180,.6*PI/180)
            check(HorizonLine.estimate(ByteArray(w*h),w,h)==null)
            val visual=HorizonEstimate()
            visual.observeScene(line,1.0); visual.observeScene(line,1.25)
            check(visual.sceneRoll(1.25)==null)
            visual.observeScene(line,1.5)
            near(visual.sceneRoll(1.6)!!,line)
            check(visual.sceneRoll(2.4)==null)
            visual.observeScene(-line,2.5)
            check(visual.sceneRoll(2.5)==null)
            val estimate=HorizonEstimate()
            repeat(60) { estimate.observe(20*PI/180,0.0,it/30.0) }
            near(estimate.correction(0.0,2.0,9.0,false),0.0)
        }
        test("horizon visual consensus refines gravity, holds briefly and fades without a jump") {
            val rad=PI/180; val estimate=HorizonEstimate()
            repeat(120) { i -> if (i%9==0) estimate.observe(4*rad,3*rad,i/30.0); estimate.correction(3*rad,i/30.0,10.0,false) }
            near(estimate.correction(3*rad,4.0,10.0,false)/rad,4.0,.1)
            estimate.observe(null,3*rad,4.01)
            check(estimate.correction(3*rad,4.02,10.0,false)>3.9*rad)
            repeat(100) { estimate.correction(-20*rad,4+(it+1)/30.0,3.0,true) }
            val limited=estimate.correction(-20*rad,7.4,3.0,true)
            check(limited>=-3*rad && limited< -2.95*rad)
            check(abs(estimate.correction(-20*rad,7.41,.5,true))<=.5*rad)
            repeat(100) { estimate.correction(null,7.4+(it+1)/30.0,3.0,false) }
            check(abs(estimate.correction(null,11.0,3.0,false))<.01*rad)
        }
    }
}
