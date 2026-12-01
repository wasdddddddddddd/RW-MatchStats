package rw.matchstats

import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.security.MessageDigest

/**
 * Samples the same native read-only snapshot as CNKD Analytics, on the game thread.
 * Result shaping and scheduling stay on the MatchStats worker. No exclusive stream,
 * journal, network activity, or persistent connection identities.
 */
internal class MatchAnalytics private constructor(
    private val source: Any,
    private val snapshot: Method,
    roster: List<Participant>,
    private val partialRoster: Boolean,
    private val readCredits: (Int) -> Double?
) {
    data class Participant(val id: String, val slot: Int, val connectionId: String)
    private sealed interface Capture {
        data class ClockOnly(val time: Long) : Capture
        data class Full(val native: Map<*, *>, val credits: Map<Int, Double?>, val probeUsable: Boolean) : Capture
    }
    private data class Frame(
        val time: Long, val values: List<List<Int>?>, val gapBefore: Boolean,
        val credits: List<Double?>, val creditsGapBefore: Boolean = false
    )

    private val rosterById = roster.associateBy { it.id }
    private val slots = roster.map { it.slot }.toIntArray()
    private val expected = roster.associate { p ->
        p.slot to MessageDigest.getInstance("SHA-256").digest(p.connectionId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private val frames = ArrayList<Frame>(MAX_FRAMES)
    private var interval = BASE_INTERVAL
    private var partial = partialRoster
    private var gap = false
    private var creditsGap = false
    private var invalidated = false
    private var lastTime = -1L
    private var hasEndSample = false
    private var timeProbeEnabled = true
    private val issues = linkedMapOf<String, Int>()
    private val verifiedSlots = hashSetOf<Int>()
    private var identityChanged = false

    fun slotFor(id: String): Int? = rosterById[id]?.slot
    fun hasValidEnd(): Boolean = hasEndSample
    fun isRosterVerified(): Boolean = slots.isNotEmpty() && !partialRoster && !identityChanged && slots.all { it in verifiedSlots }

    fun sample(gameFunction: Any, ending: Boolean = false, isCurrent: () -> Boolean) {
        if (invalidated) return
        // This operation completes before return on the supported host. If rejected or
        // timed out, the isolated holder is discarded and cannot alter this match.
        val result = java.util.concurrent.atomic.AtomicReference<Capture?>()
        val previous = frames.lastOrNull()
        val probe = !ending && previous != null && timeProbeEnabled
        val spacing = interval
        try {
            val accepted = ServerCompat.suspendMainThreadOperations(gameFunction, Runnable {
                if (!isCurrent()) return@Runnable
                val probeTime = if (probe) readTimeWithoutRoster() else null
                if (probeTime != null && previous != null && probeTime >= previous.time &&
                    probeTime - previous.time < spacing) {
                    result.set(Capture.ClockOnly(probeTime))
                    return@Runnable
                }
                val native = snapshot.invoke(source, slots) as? Map<*, *> ?: return@Runnable
                val time = (native["simulationMs"] as? Number)?.toLong() ?: return@Runnable
                val credits = if (ending || previous == null || time - previous.time >= spacing) {
                    slots.associateWith { slot -> readCredits(slot)?.takeIf { it.isFinite() && it in 0.0..1e12 } }
                } else emptyMap()
                result.set(Capture.Full(native, credits, !probe || probeTime == time))
            })
            if (!accepted) { markGap("dispatch-rejected"); return }
        } catch (_: Exception) {
            markGap("snapshot-exception")
            return
        } catch (_: LinkageError) {
            markGap("snapshot-linkage-error")
            invalidated = true
            return
        }
        val sample = result.get() ?: run { markGap("no-sample-result"); return }
        if (sample is Capture.ClockOnly) {
            observeTime(sample.time)
            return
        }
        sample as Capture.Full
        if (!sample.probeUsable) timeProbeEnabled = false
        val time = (sample.native["simulationMs"] as? Number)?.toLong()
        val tick = (sample.native["tick"] as? Number)?.toLong()
        val rows = sample.native["players"] as? List<*>
        if (time == null || tick == null || time < 0 || tick <= 0 || rows == null) {
            markGap("invalid-snapshot")
            return
        }
        if (!observeTime(time)) return

        val seen = HashSet<Int>()
        val duplicated = HashSet<Int>()
        val bySlot = HashMap<Int, List<Int>>()
        for (entry in rows) {
            val row = entry as? Map<*, *> ?: continue
            val slot = row["slot"] as? Int ?: continue
            if (!seen.add(slot)) {
                duplicated.add(slot); bySlot.remove(slot); verifiedSlots.remove(slot); identityChanged = true
                continue
            }
            if (slot in duplicated) continue
            if (slot !in expected) continue
            if (expected[slot] != row["connectionHash"]) {
                val actual = row["connectionHash"] as? String
                if (slot in verifiedSlots && !actual.isNullOrBlank() && actual != EMPTY_ID_HASH) identityChanged = true
                continue
            }
            val native = row["values"] as? List<*> ?: continue
            if (native.size != 4 || native.any { it !is Int }) continue
            bySlot[slot] = native.map { it as Int }
            verifiedSlots.add(slot)
        }

        // Keep valid zeroes; missing/identity mismatch is explicit even if the
        // whole snapshot is missing. Retain the gap through any downsampling.
        val values = slots.map { bySlot[it] }
        val credits = slots.map { if (bySlot[it] != null) sample.credits[it] else null }
        if (values.any { it == null }) { partial = true; noteIssue("missing-player-snapshot") }
        val replace = previous?.time == time
        if (!replace && !ending && previous != null && time - previous.time < interval) {
            if (values.any { it == null }) gap = true
            return
        }
        if (replace) {
            // Paused simulation can return the same timestamp. Do not add another point.
            // Preserve the first point at this time unless replacing it at settlement.
            if (!ending) {
                if (values.any { it == null }) gap = true
                return
            }
            frames[frames.lastIndex] = Frame(time, values, previous!!.gapBefore || gap,
                credits, previous.creditsGapBefore || creditsGap)
        } else {
            if (frames.size == MAX_FRAMES) compact()
            frames.add(Frame(time, values, gap, credits, creditsGap))
        }
        gap = false
        creditsGap = false
        if (ending) hasEndSample = values.isNotEmpty() && values.all { it != null }
    }

    /** The CNKD host returns the same game time for an empty slot request, without copying players. */
    private fun readTimeWithoutRoster(): Long? {
        val probe = try { snapshot.invoke(source, NO_SLOTS) as? Map<*, *> ?: return null }
            catch (_: Exception) { return null }
        if ((probe["players"] as? List<*>)?.isEmpty() != true) return null
        if (((probe["tick"] as? Number)?.toLong() ?: 0L) <= 0L) return null
        return (probe["simulationMs"] as? Number)?.toLong()?.takeIf { it >= 0 }
    }

    private fun observeTime(time: Long): Boolean {
        if (time < lastTime) {
            markGap("simulation-time-reversed")
            invalidated = true
            return false
        }
        if (lastTime >= 0 && time - lastTime > 2 * BASE_INTERVAL) markGap("simulation-time-gap")
        if (lastTime < 0 && time > 2 * BASE_INTERVAL) markGap("late-first-sample")
        lastTime = time
        return true
    }

    private fun noteIssue(reason: String) { issues[reason] = (issues[reason] ?: 0) + 1 }

    private fun markGap(reason: String) {
        partial = true
        gap = true
        noteIssue(reason)
    }

    private fun compact() {
        val retained = ArrayList<Frame>(MAX_FRAMES / 2)
        var betweenGap = false
        var betweenCreditsGap = false
        frames.forEachIndexed { index, frame ->
            betweenGap = betweenGap || frame.gapBefore || frame.values.any { it == null }
            betweenCreditsGap = betweenCreditsGap || frame.creditsGapBefore
            if (index % 2 == 0) {
                retained.add(frame.copy(gapBefore = betweenGap, creditsGapBefore = betweenCreditsGap))
                betweenGap = false
                betweenCreditsGap = false
            } else {
                betweenCreditsGap = betweenCreditsGap || frame.credits.any { it == null }
            }
        }
        frames.clear()
        frames.addAll(retained)
        gap = gap || betweenGap
        creditsGap = creditsGap || betweenCreditsGap
        interval *= 2
    }

    fun toJson(missingReportPlayers: Boolean, observerSlots: Set<Int> = emptySet()): String {
        val columns = slots.indices.filter { slots[it] !in observerSlots }
        if (frames.none { frame -> columns.any { frame.values[it] != null } }) return "null"
        val hasCredits = frames.any { frame -> columns.any { frame.credits[it] != null } }
        val validEnd = hasEndSample && columns.isNotEmpty() && columns.all { frames.last().values[it] != null }
        val captureIssues = JSONObject(issues as Map<*, *>)
        if (partialRoster || missingReportPlayers) captureIssues.put("incomplete-roster", 1)
        if (!validEnd) captureIssues.put("missing-end-sample", 1)
        return JSONObject()
            .put("schemaVersion", 1)
            .put("source", "cnkd-native-snapshot")
            .put("status", if (partial || !validEnd || missingReportPlayers) "partial" else "complete")
            .put("hasEndSample", validEnd)
            .put("captureIssues", captureIssues)
            .put("intervalMs", interval)
            .put("playerSlots", JSONArray(columns.map { slots[it] }))
            .put("frames", JSONArray(frames.map { frame ->
                val row = JSONObject().put("timeMs", frame.time)
                    .put("gapBefore", frame.gapBefore)
                    .put("values", JSONArray(columns.map { frame.values[it]?.let(::JSONArray) ?: JSONObject.NULL }))
                if (hasCredits) row.put("credits", JSONArray(columns.map { frame.credits[it] ?: JSONObject.NULL }))
                    .put("creditsGapBefore", frame.creditsGapBefore)
                row
            })).toString()
    }

    companion object {
        private const val MAX_FRAMES = 600
        private const val BASE_INTERVAL = 3_000L
        private const val EMPTY_ID_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        private val NO_SLOTS = IntArray(0)

        fun open(source: Any, candidates: List<Participant>, readCredits: (Int) -> Double? = { null }): MatchAnalytics? {
            val method = try {
                source.javaClass.getMethod("statisticsSnapshot", IntArray::class.java)
                    .takeIf { Map::class.java.isAssignableFrom(it.returnType) }
            } catch (_: Exception) { null }
              catch (_: LinkageError) { null }
            if (method == null) return null
            val duplicateSlots = candidates.groupingBy { it.slot }.eachCount()
            val roster = candidates.filter { it.slot in 0..99 && it.connectionId.isNotBlank() && duplicateSlots[it.slot] == 1 }
                .sortedBy { it.slot }
            return roster.takeIf { it.isNotEmpty() }?.let { MatchAnalytics(source, method, it, roster.size != candidates.size, readCredits) }
        }
    }
}
