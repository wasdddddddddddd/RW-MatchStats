package rw.matchstats

import org.json.JSONArray
import org.json.JSONObject

internal object IdleObservers {
    data class Kills(val units: Int, val buildings: Int, val experimentals: Int) {
        val isZero: Boolean get() = units == 0 && buildings == 0 && experimentals == 0
    }

    fun classify(apm: JSONObject, kills: Map<Int, Kills>, observedKillers: Set<Int>): Set<Int> {
        if (apm.optString("status") != "observed") return emptySet()
        val rows = apm.getJSONArray("players")
        return buildSet {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val slot = row.getInt("playerIndex")
                if (row.optLong("commands", -1) == 0L && row.optLong("activeGameMs") > 0 &&
                    kills[slot]?.isZero == true && slot !in observedKillers) add(slot)
            }
        }
    }

    fun excludeFromApm(apm: JSONObject, observerSlots: Set<Int>): JSONObject {
        if (observerSlots.isEmpty()) return apm
        val rows = apm.getJSONArray("players")
        val retained = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getInt("playerIndex") !in observerSlots) retained.put(row)
        }
        return apm.put("players", retained)
    }
}
