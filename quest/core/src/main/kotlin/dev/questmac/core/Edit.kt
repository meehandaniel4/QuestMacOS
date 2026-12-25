package dev.questmac.core

/** Moves or resizes one monitor while its bar, edge or corner is held. */
class Edit(
    private val start: MonitorSpec, region: Region, ray: Pose, grabU: Float, grabV: Float, head: Pose,
    free: Boolean = false, lockRatio: Boolean = start.lockRatio, private val snap: (MonitorSpec) -> MonitorSpec = { it },
) {
    private val grab = if (region is Region.Bar) Grab(start.pose, ray, head, free) else null
    // The MacBook's own screen has a fixed shape.
    private val resize = (region as? Region.Edge)?.let { Resize(start.shape, start.curve, it.handle, lockRatio || start.id == MonitorSpec.MAIN, grabU, grabV) }
    private val smooth = Smoother()
    var spec = start; private set
    val id get() = start.id
    val resizing get() = resize != null

    fun update(hand: Hand, dt: Float): MonitorSpec {
        if (hand.kind == Hand.NONE) return spec
        val ray = if (hand.kind == Hand.HAND) smooth.filter(hand.ray, dt) else hand.ray
        grab?.let { spec = snap(start.copy(pose = it.update(ray, hand.kind == Hand.HAND, hand.stickY, dt), placed = true)) }
        resize?.let { if (it.update(ray)) spec = start.copy(pose = it.pose, width = it.width, height = it.height, curve = it.newCurve, placed = true) }
        return spec
    }

    /** The final monitor, with the desktop size the Mac should switch to. */
    fun finish(): MonitorSpec {
        if (resize == null || start.id == MonitorSpec.MAIN) return spec
        return spec.copy(points = Resize.points(start.mode, start.points, start.width, start.height, spec.width, spec.height))
    }

    companion object {
        /** Null when this part of this monitor can't be dragged. */
        fun begin(m: MonitorSpec, region: Region, ray: Pose, u: Float, v: Float, head: Pose, free: Boolean = false, lockRatio: Boolean = m.lockRatio, snap: (MonitorSpec) -> MonitorSpec = { it }) =
            if (m.locked || region is Region.Dot) null else Edit(m, region, ray, u, v, head, free, lockRatio, snap)
    }
}

/** Takes the shake out of a hand's ray without adding noticeable lag to fast moves. */
class Smoother {
    private val f = List(6) { OneEuro(2.5f, if (it < 3) 6f else 10f) }
    fun filter(p: Pose, dt: Float): Pose {
        val d = p.forward
        val v = listOf(d.x, d.y, d.z, p.position.x, p.position.y, p.position.z).mapIndexed { i, x -> f[i].filter(x, dt) }
        return Pose(Vec3(v[3], v[4], v[5]), Quat.facing(Vec3(-v[0], -v[1], -v[2])))
    }
}
