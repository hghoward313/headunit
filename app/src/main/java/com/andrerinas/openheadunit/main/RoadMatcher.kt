package com.andrerinas.openheadunit.main

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** Finds the road being ridden in the data made by tools/roads/build_roads.py. No Android here. */
object RoadMatcher {

    const val CELL = 20000 // cell size in millionths of a degree
    private const val METRES = 111200.0
    private const val REACH = 30.0

    class Segment(
        val lat1: Double, val lon1: Double, val lat2: Double, val lon2: Double,
        val forward: Int, val backward: Int, val flags: Int, val layer: Int
    )

    data class Road(val limit: Int, val estimate: Boolean, val layer: Int)

    class Camera(val lat: Double, val lon: Double, val bearing: Int?)

    fun decode(data: ByteArray, key: Long): List<Segment> {
        val south = (key / 100000) * CELL
        val west = (key % 100000) * CELL
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val segments = ArrayList<Segment>(data.size / 12)
        while (buffer.remaining() >= 12) {
            val lat1 = (south + buffer.short) / 1e6
            val lon1 = (west + buffer.short) / 1e6
            val lat2 = (south + buffer.short) / 1e6
            val lon2 = (west + buffer.short) / 1e6
            val forward = buffer.get().toInt() and 0xff
            val backward = buffer.get().toInt() and 0xff
            val flags = buffer.get().toInt()
            val layer = buffer.get().toInt()
            segments.add(Segment(lat1, lon1, lat2, lon2, forward, backward, flags, layer))
        }
        return segments
    }

    /** The smallest angle between two compass headings. */
    private fun turn(a: Double, b: Double): Double = abs(((a - b) % 360 + 540) % 360 - 180)

    /**
     * The road that lies closest and runs the way we are heading. [previous] is favoured, so a
     * flyover or a side street does not take over for one stray fix.
     */
    fun match(segments: List<Segment>, lat: Double, lon: Double, heading: Double, previous: Road?): Road? {
        val shrink = cos(Math.toRadians(lat))
        var best: Road? = null
        var bestScore = Double.MAX_VALUE
        for (s in segments) {
            val ax = (s.lon1 - lon) * shrink
            val ay = s.lat1 - lat
            val dx = (s.lon2 - s.lon1) * shrink
            val dy = s.lat2 - s.lat1
            val length = dx * dx + dy * dy
            val t = if (length == 0.0) 0.0 else (-(ax * dx + ay * dy) / length).coerceIn(0.0, 1.0)
            val distance = hypot(ax + t * dx, ay + t * dy) * METRES
            if (distance > REACH || length == 0.0) continue
            val along = Math.toDegrees(atan2(dx, dy))
            var off = turn(heading, along)
            var backwards = false
            if (s.flags and 1 == 0 && turn(heading, along + 180) < off) {
                off = turn(heading, along + 180)
                backwards = true
            }
            if (off > 45) continue
            val limit = if (backwards) s.backward else s.forward
            val estimate = s.flags and (if (backwards) 4 else 2) != 0
            var score = distance + off * 0.2 + if (estimate) 2.0 else 0.0
            if (previous != null) {
                if (s.layer != previous.layer) score += 10.0
                if (limit != previous.limit) score += 3.0
            }
            if (score < bestScore) {
                bestScore = score
                best = Road(limit, estimate, s.layer)
            }
        }
        return best
    }

    /** True while a camera that watches this direction is within 500 m ahead. */
    fun cameraAhead(cameras: List<Camera>, lat: Double, lon: Double, heading: Double): Boolean {
        val shrink = cos(Math.toRadians(lat))
        return cameras.any { camera ->
            val north = (camera.lat - lat) * METRES
            val east = (camera.lon - lon) * METRES * shrink
            val distance = hypot(north, east)
            distance <= 500 &&
                (camera.bearing == null || turn(heading, camera.bearing.toDouble()) <= 90) &&
                (distance <= 25 || turn(heading, Math.toDegrees(atan2(east, north))) <= 60)
        }
    }

    /** Holds the shown road steady: a change needs two fixes in a row. */
    class Tracker {
        var road: Road? = null
            private set
        private var pending: Road? = null
        private var missed = 0

        fun update(seen: Road?): Road? {
            if (seen == null) {
                pending = null
                if (++missed >= 3) road = null
            } else {
                missed = 0
                val current = road
                val next = pending
                if (current == null || same(seen, current) || (next != null && same(seen, next))) {
                    road = seen
                    pending = null
                } else {
                    pending = seen
                }
            }
            return road
        }

        private fun same(a: Road, b: Road) = a.limit == b.limit && a.estimate == b.estimate
    }
}
