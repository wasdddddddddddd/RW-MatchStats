package rw.matchstats

import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap

/** Uses the engine's unit type, including replacements, rather than display names. */
internal class AirExchange {
    data class Profile(val air: Boolean?, val credits: Int?)
    private data class Loss(val killer: Int?, val victim: Int, val source: String?, val target: String,
                            val kind: String, val credits: Int?)
    private val profiles = IdentityHashMap<Any, Profile>()
    private val counts = linkedMapOf<Loss, Long>()
    private var overflow = false

    fun profile(type: Any): Profile = profiles.getOrPut(type) {
        // Cache per type object for this game; a reloaded mod gets a new cache.
        if (profiles.size >= 4096) return Profile(null, null)
        val movement = runCatching { type.javaClass.getMethod("o").apply { isAccessible = true }.invoke(type) as Enum<*> }.getOrNull()
        val air = when (movement?.name) {
            "AIR" -> true
            "NONE", "LAND", "BUILDING", "WATER", "HOVER", "OVER_CLIFF", "OVER_CLIFF_WATER" -> false
            else -> null
        }
        val price = if (air == true) runCatching {
            (type.javaClass.getMethod("c").apply { isAccessible = true }.invoke(type) as Int).takeIf { it > 0 }
        }.getOrNull() else null
        Profile(air, price)
    }

    fun record(source: DestructionRecorder.UnitInfo?, target: DestructionRecorder.UnitInfo, relation: String, knownVictim: Boolean) {
        if (target.air == false || !knownVictim || relation != "enemy" && relation != "unknown" && relation != "unattributed") return
        val kind = when {
            target.air == null || relation != "enemy" || source?.air == null -> "unknown"
            source.air -> "airToAir"
            else -> "surfaceToAir"
        }
        val key = Loss(if (relation == "enemy") source?.owner else null, target.owner, source?.type,
            target.type, kind, target.baseCredits)
        if (key !in counts && counts.size >= 4096) { overflow = true; return }
        counts[key] = (counts[key] ?: 0) + 1
    }

    fun toJson(status: String, observerSlots: Set<Int> = emptySet()): JSONObject {
        val state = if (status == "observed" && overflow) "incomplete" else status
        val rows = JSONArray()
        if (state == "observed") for ((key, count) in counts) {
            if (key.killer in observerSlots || key.victim in observerSlots) continue
            rows.put(JSONObject().put("kind", key.kind)
                .put("killerIndex", key.killer ?: JSONObject.NULL).put("victimIndex", key.victim)
                .put("attackerType", key.source ?: JSONObject.NULL).put("destroyedType", key.target)
                .put("count", count).put("unitBaseCredits", key.credits ?: JSONObject.NULL))
        }
        return JSONObject().put("schemaVersion", 1).put("status", state).put("rows", rows)
    }
}
