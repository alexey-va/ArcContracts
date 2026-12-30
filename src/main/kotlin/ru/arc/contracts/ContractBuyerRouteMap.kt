package ru.arc.contracts

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class BuyerPoint(val x: Double, val y: Double, val z: Double) {
    fun distance(to: BuyerPoint): Double = sqrt(squared(x - to.x, y - to.y, z - to.z))

    fun towards(to: BuyerPoint, fraction: Double) = BuyerPoint(
        x + (to.x - x) * fraction, y + (to.y - y) * fraction, z + (to.z - z) * fraction,
    )
}

private fun squared(x: Double, y: Double, z: Double) = x * x + y * y + z * z

/** Block centres, with the standing height (including half slabs) on Origin's public walkways. */
private fun at(x: Int, y: Number, z: Int) = BuyerPoint(x + .5, y.toDouble(), z + .5)

internal enum class BuyerDesk(val group: String, val place: String, val approach: BuyerPoint, val action: String) {
    ARTHUR("bank_orders", "Палата сделок", at(-59, 72, 12), "Открыть заказы"),
    MATEO("food_orders", "Бар", at(-52, 72, 57), "«Сдать продукты»"),
    GRIGORY("guild_orders", "Гильдия", at(55, 72, 34), "«Продать ресурсы»"),
    MILA("forge_orders", "Кузница", at(69, 70, 64), "Открыть заказы"),
    MAKAR("furniture_orders", "Мебельная мастерская", at(-42, 71, -59), "«Сдать материалы»"),
}

/** A bearing relative to Minecraft yaw. Diagonal Unicode arrows are absent from the default font. */
internal fun buyerArrow(from: BuyerPoint, yaw: Float, aim: BuyerPoint): String {
    val bearing = Math.toDegrees(atan2(from.x - aim.x, aim.z - from.z))
    val angle = Math.IEEEremainder(bearing - yaw, 360.0)
    return when {
        angle in -19.0..19.0 -> "↑"
        angle !in -155.0..155.0 -> "↓"
        angle > 0.0 -> "→"
        else -> "←"
    }
}

internal class BuyerPath(val points: List<BuyerPoint>) {
    val length = (1 until points.size).sumOf { points[it - 1].distance(points[it]) }

    /** Follow bends, never extend the trail through a counter beyond its public side. */
    fun pointAt(distance: Double): BuyerPoint {
        var remaining = distance
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val length = a.distance(b)
            if (length > 0.0 && remaining <= length) return a.towards(b, remaining / length)
            remaining -= length
        }
        return points.last()
    }
}

/**
 * Spawn survey, 2026-12-28. The two curved ramps, the auction entrances and the raised
 * guild floor are not connected across their railings. Join the nearest street at the
 * player's elevation, including when leaving a different buyer. No terrain scan or chunk tickets.
 */
internal object ContractBuyerRouteMap {
    private class Street(val a: BuyerPoint, val b: BuyerPoint) {
        private val dx = b.x - a.x
        private val dz = b.z - a.z
        private val horizontal = dx * dx + dz * dz
        val length = a.distance(b)

        fun fraction(p: BuyerPoint) = (((p.x - a.x) * dx + (p.z - a.z) * dz) / horizontal).coerceIn(0.0, 1.0)

        fun distanceSquared(p: BuyerPoint): Double {
            val t = fraction(p)
            // A stair tread can be a whole block below its interpolated slope. Counting
            // that as another level would send the arrow back to the previous landing.
            val dy = (abs(p.y - a.y - (b.y - a.y) * t) - 1.0).coerceAtLeast(.0)
            return squared(p.x - a.x - dx * t, 2.0 * dy, p.z - a.z - dz * t)
        }
    }

    private val streets = buildList {
        fun road(vararg points: BuyerPoint) {
            for (i in 1 until points.size) add(Street(points[i - 1], points[i]))
        }

        val spawn = at(0, 71, 0)
        val west = at(-21, 67, -13)
        val workshopTurn = at(-30, 67, -21)
        val eastRoad = at(24, 67, 0)
        val eastRamp = at(21, 67, 12)
        val east = at(21, 67, 24)
        val south = at(-26, 67.5, 22)
        val auction = at(-42, 71, 0)
        val lobby = at(-59, 72, 0)
        val guild = at(35, 69, 46)
        val guildDoor = at(57, 72, 48)
        val guildDesk = at(55, 72, 37)
        val courtyard = at(57, 69, 62)
        road(spawn, at(0, 70, -3), at(-3, 70, -11), at(-6, 69.5, -14), at(-12, 68.5, -14),
            at(-17, 67.5, -13), west)
        road(spawn, at(0, 70, 3), at(3, 70, 10), at(6, 69.5, 14), at(12, 68.5, 14),
            at(18, 67, 12), eastRamp, east)
        road(west, at(-21, 67, -21), at(-6, 67, -24), at(9, 67, -22), at(21, 67, -18), eastRoad, eastRamp)
        road(west, at(-21, 67, 13), south)
        road(south, at(-20, 67, 19), at(-13, 67, 22), at(-3, 67, 24), east)
        road(west, workshopTurn, at(-36, 68, -21), at(-42, 70, -20), at(-42, 70, -7),
            at(-42, 71, -6), auction)
        road(workshopTurn, at(-30, 68, -24), at(-38, 68, -40), at(-38, 69, -42), at(-38, 69, -46),
            at(-38, 70, -48), at(-41, 71, -51), BuyerDesk.MAKAR.approach)
        road(south, at(-36, 68, 22), at(-42, 70, 21), at(-42, 70, 8), at(-42, 71, 7), auction)
        road(auction, at(-48, 71, 0), at(-50, 72, 0), lobby, BuyerDesk.ARTHUR.approach)
        road(lobby, at(-70, 72, 0), at(-73, 70, 0), at(-78, 70, 0))
        road(south, at(-28, 68, 29), at(-28, 68, 34), at(-28, 69, 36), at(-28, 69, 49),
            at(-31, 69, 56), at(-33, 70, 56), at(-36, 70, 56), at(-38, 72, 56), BuyerDesk.MATEO.approach)
        road(east, at(30, 67.5, 34), at(34, 69, 39), guild)
        road(guild, at(39, 69, 48), at(42, 72, 48), guildDoor, at(56, 72, 42), guildDesk, BuyerDesk.GRIGORY.approach)
        road(eastRoad, at(39, 67, 0), at(49, 69, 0), at(49, 69, 5), at(49, 71, 7),
            at(49, 71, 14), at(41, 71, 14), at(40, 72, 20), at(40, 72, 32),
            at(52, 72, 32), at(53, 72, 33), at(53, 72, 37), guildDesk)
        road(guildDoor, at(57, 72, 50), at(57, 69, 53), courtyard)
        road(guild, at(38, 69, 53), at(45, 69, 60), courtyard, at(61, 69, 64),
            at(64, 69, 66), at(68, 69.5, 65), BuyerDesk.MILA.approach)
    }

    private class Directions(end: BuyerPoint) {
        val distance = mutableMapOf(end to 0.0)
        val next = mutableMapOf<BuyerPoint, BuyerPoint>()

        init {
            // Build one routing table per buyer instead of searching on each pulse.
            val frontier = mutableSetOf(end)
            while (frontier.isNotEmpty()) {
                val point = frontier.minBy { distance.getValue(it) }
                frontier.remove(point)
                for (street in streets) {
                    val other = when (point) {
                        street.a -> street.b
                        street.b -> street.a
                        else -> continue
                    }
                    val cost = distance.getValue(point) + street.length
                    if (cost >= (distance[other] ?: Double.POSITIVE_INFINITY)) continue
                    distance[other] = cost
                    next[other] = point
                    frontier.add(other)
                }
            }
        }
    }

    private val directions = BuyerDesk.entries.associateWith { Directions(it.approach) }

    fun path(from: BuyerPoint, desk: BuyerDesk): BuyerPath {
        val street = streets.minBy { it.distanceSquared(from) }
        val table = directions.getValue(desk)
        val t = street.fraction(from)
        val viaA = t * street.length + table.distance.getValue(street.a)
        val viaB = (1 - t) * street.length + table.distance.getValue(street.b)
        val junction = street.a.towards(street.b, t)
        return BuyerPath(buildList {
            add(from)
            if (hypot(junction.x - from.x, junction.z - from.z) > 1.5) add(junction)
            var cursor: BuyerPoint? = if (viaA < viaB) street.a else street.b
            while (cursor != null) {
                val stop = cursor
                if (stop != last()) add(stop)
                cursor = table.next[stop]
            }
        })
    }
}
