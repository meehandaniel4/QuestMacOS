package dev.questmac.core
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
class RoomTest {
    private fun near(a: Vec3, b: Vec3, e: Float = 1e-3f) = assertTrue("$a vs $b", (a - b).length < e)
    private val head = Pose(Vec3(0.2f, 1.5f, 0.3f), Quat.yaw(0.4f))
    private fun aimAt(p: Vec3, from: Vec3 = head.position) = Pose(from, Quat.facing(from - p))
    @Test fun poseMath() { val a = Pose(Vec3(1f,2f,3f), Quat.yaw(1f)*Quat.pitch(.3f)); val b = Pose(Vec3(.1f,-.2f,.5f), Quat.roll(.7f)); near((a*b).position, a.point(b.position)); near((a.inverse*(a*b)).position, b.position) }
    @Test fun curvedHitMatchesPoseAt() { for (c in listOf(0f,.1f,.5f,1f)) { val s = shape(Pose(head.point(Vec3(0f,0f,-1.3f)), Quat.yaw(.4f)), 1.4f, .6f, c); for (u in listOf(.02f,.3f,.5f,.97f)) for (v in listOf(.1f,.8f)) { val p=s.at(u,v); val h=s.hit(aimAt(p))!!; assertEquals("c $c", u, h.u, 1e-3f); assertEquals(v, h.v, 1e-3f); assertEquals((p-head.position).length, h.distance, 1e-3f) } } }
    @Test fun curvedEdgesComeTowardTheViewer() { val s = shape(Pose(Vec3(0f,0f,-1f)), 1f, .5f, .8f); assertTrue(s.at(0f,.5f).z > s.at(.5f,.5f).z); near(s.poseAt(.5f,.5f,.1f).position, Vec3(0f,0f,-.9f)) }
    @Test fun resizeKeepsOppositeSide() {
        for (c in listOf(0f,.4f)) for (hx in -1..1) for (hy in -1..1) { if (hx==0&&hy==0) continue
            val s = shape(Pose(head.point(Vec3(0f,0f,-1.3f)), Quat.yaw(.4f)), 1.2f, .6f, c)
            val gu=.5f+hx*.5f; val gv=.5f+hy*.5f; val r = Resize(s, c, Handle(hx,hy), false, gu, gv)
            r.update(aimAt(s.at(gu+hx*.1f, gv+hy*.1f)))
            assertEquals(1.2f+abs(hx)*.12f, r.width, 2e-3f); assertEquals(.6f+abs(hy)*.06f, r.height, 2e-3f)
            val n = shape(r.pose, r.width, r.height, r.newCurve)
            near(n.at(.5f-hx*.5f,.5f-hy*.5f), s.at(.5f-hx*.5f,.5f-hy*.5f), 5e-3f)
        } }
    @Test fun lockedRatio() { val s=Quad(Pose(Vec3(0f,0f,-1f)),1f,.5f); val r=Resize(s,0f,Handle(1,1),true,1f,1f); r.update(aimAt(s.at(1.5f,1.1f),Vec3(0f,0f,0f))); assertEquals(2f, r.width/r.height,1e-4f); assertEquals(1.5f,r.width,1e-3f) }
    @Test fun pointsModes() {
        assertEquals(Points(1920,1080), Points.fit(1920f,1083f)); assertEquals(Points(1920,1080), Resize.points(ResizeMode.SCALE, Points(1920,1080),1f,.5625f,2f,1.125f))
        println(Resize.points(ResizeMode.RESOLUTION, Points(1920,1080),1.1f,.62f,1.65f,.62f)); println(Resize.points(ResizeMode.SCALE, Points(1920,1080),1.1f,.62f,.62f,1.1f)); println(Points.fit(9000f,1000f)); println(Points.fit(100f,3000f)); println(Points.fit(1f,100f)) }
    @Test fun grabFollowsRayAndFaces() { val m=Pose(head.point(Vec3(.1f,-.2f,-1.3f)), Quat.yaw(.4f)); val hand=Vec3(.4f,1.2f,.1f); val g=Grab(m, aimAt(m.position,hand), head, false)
        near(g.update(aimAt(m.position,hand), true, 0f, .01f).position, m.position); val b=g.update(aimAt(m.position,hand), true, 0f, .01f); near(b.rotation.rotate(Vec3(0f,0f,1f)), m.rotation.rotate(Vec3(0f,0f,1f)))
        val q=g.update(Pose(hand, Quat.yaw(1f)*aimAt(m.position,hand).rotation), true, 0f,.01f); assertEquals((m.position-hand).length,(q.position-hand).length,1e-3f)
        val f=Grab(m, aimAt(m.position,hand), head, true); near(f.update(aimAt(m.position,hand), true,0f,.01f).position, m.position)
        var p=m; repeat(100){ p=g.update(aimAt(m.position,hand), false, 1f, .01f) }; assertTrue((p.position-hand).length > (m.position-hand).length*3) }
    @Test fun arc() {
        val a = Arc.standard()
        for ((l, r) in listOf(a[1] to a[0], a[0] to a[2])) assertTrue((l.shape.at(1f, .5f) - r.shape.at(0f, .5f)).length in .015f..0.045f)
        assertTrue(a[1].pose.position.x < -0.8f && a[2].pose.position.x > 0.8f)
        var l = a
        repeat(6) { val n = Arc.added(l)!!; l = l + n }
        for (i in l.indices) for (j in 0 until i) assertTrue("${l[i].id} on ${l[j].id}", (l[i].pose.position - l[j].pose.position).length > 0.5f)
        assertEquals(null, Arc.added((1..31).map { a[0].copy(id = it) }))
        val s = Arrange.desktops(a, Pose(Vec3(0f, 0f, 0f)), 1).associateBy { it.id }
        assertEquals(Arrange.Spot(1, 0, 0), s[1]); assertEquals(-2560, s[2]!!.x); assertEquals(1920, s[3]!!.x)
        val up = a[0].copy(id = 9, pose = Pose(Vec3(0f, 0.8f, -1.2f)), points = Points(1280, 720))
        assertEquals(Arrange.Spot(9, 0, -720), Arrange.desktops(a + up, Pose(Vec3(0f, 0f, 0f)), 1).first { it.id == 9 })
    }
    @Test fun layoutOpensInFrontAnywhere() {
        val l = Layout("a", "b", Arc.standard(), home = Pose(Vec3(.1f, .2f, .3f), Quat.yaw(.5f)))
        val h = Pose(Vec3(3f, 1.4f, -2f), Quat.yaw(2f) * Quat.pitch(-.5f))
        near((l.baseFor(h) * l.home).position, h.position)
        assertEquals(0f, l.baseFor(h).rotation.x, 1e-4f)
    }
    @Test fun edit() {
        val m = Arc.standard()[0]; val me = Pose(Vec3(0f, 0f, 0f))
        fun hand(p: Vec3) = Hand(Hand.CONTROLLER, aimAt(p, me.position), true, false, false)
        val grip = m.shape.at(1f, 1f)
        val e = Edit.begin(m, Region.Edge(Handle(1, 1)), hand(grip).ray, 1f, 1f, me)!!
        e.update(hand(m.shape.at(1.5f, 1f)), .01f); val r = e.finish()
        assertEquals(1.65f, r.width, 1e-2f); assertTrue(r.placed); assertEquals(1920f * 1080, r.points.width.toFloat() * r.points.height, 40000f)
        val e2 = Edit.begin(m.copy(mode = ResizeMode.RESOLUTION), Region.Edge(Handle(1, 0)), hand(m.shape.at(1f, .5f)).ray, 1f, .5f, me)!!
        e2.update(hand(m.shape.at(1.5f, .5f)), .01f); assertEquals(Points(2880, 1080), e2.finish().points)
        assertEquals(null, Edit.begin(m.copy(locked = true), Region.Bar, me, 0f, 0f, me))
        val main = Edit.begin(m.copy(id = 0), Region.Edge(Handle(1, 0)), hand(m.shape.at(1f, .5f)).ray, 1f, .5f, me)!!
        val x = main.update(hand(m.shape.at(1.5f, .5f)), .01f); assertEquals(m.width / m.height, x.width / x.height, 1e-3f)
    }
    @Test fun snap() {
        val a = Arc.standard(); val c = a[0]
        val spot = c.shape.at(1f, .5f) + Vec3(Arc.GAP + a[2].width / 2, 0f, 0f)
        val near = a[2].copy(pose = Pose(spot + Vec3(.02f, .02f, .01f), Quat.yaw(-.1f)))
        val s = Snap.apply(near, listOf(c)); assertTrue(s.pose != near.pose); assertEquals(0f, s.pose.position.y, 1e-3f)
        val far = near.copy(pose = Pose(spot + Vec3(.3f, .2f, 0f))); assertEquals(far, Snap.apply(far, listOf(c)))
        assertEquals(near, Snap.apply(near, listOf(c.copy(hidden = true))))
    }
    @Test fun emptyGlassLetsRaysThrough() {
        val log = ArrayList<Int?>()
        val p = PointerLogic(object : PointerSink { override fun hover(target: Int?, u: Float, v: Float) { log += target }; override fun move(target: Int, u: Float, v: Float) {}
            override fun down(target: Int, button: Int, u: Float, v: Float) {}; override fun up(target: Int, button: Int, u: Float, v: Float) {}; override fun scroll(target: Int, dx: Float, dy: Float) {} })
        val h = Hand(Hand.HAND, Pose(Vec3(0f, 0f, 0f)), false, false, false)
        val t = mapOf(1 to Target(Quad(Pose(Vec3(0f, 0f, -1f)), 1f, 1f)) { _, _ -> false }, 2 to Target(Quad(Pose(Vec3(0f, 0f, -2f)), 1f, 1f)))
        p.update(listOf(h, Hand.absent), t, .01f); assertEquals(2, log.last())
    }
    @Test fun jsonRound() { val l=Layout("a","B",Arc.standard(),true,"x-y"); assertEquals(l.monitors.size, Layout.parse(org.json.JSONObject(l.json().toString())).monitors.size); val r=Layout.parse(org.json.JSONObject(l.json().toString())); assertEquals(l.monitors.map{it.points}, r.monitors.map{it.points}); assertEquals("x-y", r.anchor) }
    @Test fun chrome() { val c=Chrome(1.1f,.62f); fun at(x:Float,y:Float)=c.region(x/c.outerWidth+.5f,.5f-(y+c.drop)/c.outerHeight)
        assertEquals(null, at(0f,0f)); assertEquals(Region.Dot, at(c.dotX,c.barY)); assertEquals(Region.Bar, at(c.barX,c.barY)); assertEquals(Region.Edge(Handle(1,0)), at(.57f,0f)); assertEquals(Region.Edge(Handle(-1,-1)), at(-.56f,.32f)); assertEquals(Region.Edge(Handle(1,1)), at(.56f,-.32f)); assertEquals(Region.Edge(Handle(0,-1)), at(.1f,.33f)); assertEquals(Region.Edge(Handle(0,1)), at(.4f,-.32f)); assertEquals(null, at(.3f,-.37f)) }
    private fun finite(p: Pose) = listOf(p.position.x, p.position.y, p.position.z, p.rotation.x, p.rotation.y, p.rotation.z, p.rotation.w).all { it.isFinite() }
    private fun layoutJson(pose: String = "[0,0,-1.3,0,0,0,1]", id: Int = 1, extra: String = "") = """{"id":"a","monitors":[{"id":$id,"w":1920,"h":1080,"pose":$pose$extra}]}"""

    @Test fun parseDefaultsIgnoredAndClamped() {
        val m = Layout.parse(org.json.JSONObject(layoutJson(extra = ""","width":99,"unknownField":[1,2]"""))).monitors.single()
        assertEquals(Resize.MAX_W, m.width, 1e-6f)
        assertEquals(0f, m.curve, 0f); assertEquals(ResizeMode.SCALE, m.mode); assertFalse(m.locked)
        assertEquals("Monitor", m.name); assertEquals(0.675f, m.height, 1e-6f)
    }
    @Test fun parseRejectsDamage() {
        for (bad in listOf(layoutJson("[0,0,-1.3,0,0,0]"), layoutJson("[\"NaN\",0,-1.3,0,0,0,1]"), layoutJson(id = 40)))
            assertThrows(ProtocolException::class.java) { Layout.parse(org.json.JSONObject(bad)) }
    }
    @Test fun firstMonitorWinsOnDuplicateId() {
        val j = org.json.JSONObject("""{"id":"a","monitors":[{"id":3,"name":"First","w":1920,"h":1080,"pose":[0,0,-1,0,0,0,1]},{"id":3,"name":"Second","w":2560,"h":1440,"pose":[0,0,-1,0,0,0,1]}]}""")
        val l = Layout.parse(j).monitors
        assertEquals(1, l.size); assertEquals("First", l[0].name)
    }
    @Test fun desktopsNeverOverlap() {
        var l = Arc.standard()
        repeat(3) { l = l + Arc.added(l)!! }
        val spots = Arrange.desktops(l, Pose(Vec3(0f, 0f, 0f)), 1).associateBy { it.id }
        assertEquals(l.size, spots.size)
        for (i in l.indices) for (j in 0 until i) {
            val a = spots.getValue(l[i].id); val b = spots.getValue(l[j].id)
            val pa = l[i].points; val pb = l[j].points
            val overlap = a.x < b.x + pb.width && b.x < a.x + pa.width && a.y < b.y + pb.height && b.y < a.y + pa.height
            assertFalse("${l[i].id} overlaps ${l[j].id}", overlap)
        }
    }
    @Test fun resizeIgnoresRayThatPointsAway() {
        val s = Quad(Pose(Vec3(0f, 0f, -1f)), 1f, .5f)
        val r = Resize(s, 0f, Handle(1, 1), false, 1f, 1f)
        assertTrue(r.update(aimAt(s.at(1.2f, 1.1f), Vec3(0f, 0f, 0f))))
        val w = r.width; val h = r.height
        assertFalse(r.update(Pose(Vec3(0f, 0f, 0f), Quat.yaw(Math.PI.toFloat()))))
        assertEquals(w, r.width, 0f); assertEquals(h, r.height, 0f)
    }
    @Test fun barDragTowardCeilingStaysFinite() {
        val m = Arc.standard()[0]; val me = Pose(Vec3(0f, 0f, 0f))
        val e = Edit.begin(m, Region.Bar, aimAt(m.pose.position, me.position), 0f, 0f, me)!!
        repeat(60) { i ->
            val pitch = Math.toRadians(80.0 * i / 59).toFloat()
            val s = e.update(Hand(Hand.CONTROLLER, Pose(me.position, Quat.pitch(pitch)), true, false, false), 1f / 72)
            assertTrue("frame $i", finite(s.pose) && s.pose.position.y.isFinite())
        }
        assertTrue(finite(e.finish().pose))
    }
    @Test fun editKeepsLastSpecWhenHandIsLost() {
        val m = Arc.standard()[0]; val me = Pose(Vec3(0f, 0f, 0f))
        val e = Edit.begin(m, Region.Bar, aimAt(m.pose.position, me.position), 0f, 0f, me)!!
        val moved = e.update(Hand(Hand.CONTROLLER, Pose(me.position, Quat.pitch(.2f)), true, false, false), .01f)
        assertNotEquals(m.pose, moved.pose)
        assertEquals(moved, e.update(Hand.absent, .01f)); assertEquals(moved, e.spec)
    }
}
