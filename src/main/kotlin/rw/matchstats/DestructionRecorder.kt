package rw.matchstats

import net.rwhps.asm.api.listener.RedirectionListener
import net.rwhps.asm.data.MethodTypeInfoValue
import net.rwhps.asm.data.manager.ListenerRedirectionsDataManager
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue

/** Observe the engine's own kill-credit path, never replace simulation behavior. */
internal class DestructionRecorder(private val directory: Path, private val log: (String) -> Unit) {
    data class Player(val index: Int, val name: String, val team: Int, val slot: Int)
    data class UnitInfo(
        val id: Long, val death: Long, val owner: Int, val type: String, val displayName: String, val level: Int? = null,
        val air: Boolean? = null, val baseCredits: Int? = null
    )
    private data class CountKey(val killer: Int?, val victim: Int, val type: String, val level: Int?, val relation: String)
    private data class TimedDestruction(val timeMs: Long, val countKey: CountKey)
    private var installed = false
    private var installError: String? = null
    private var session: Session? = null
    private var loader: ClassLoader? = null
    private val players = linkedMapOf<Int, Player>()
    private var weights = UnitWeights.parse("unitType,killWeight,lossWeight\n")
    private var weightError: String? = null

    fun install() {
        try {
            // bg.a is called for damage; only bV=true means the engine credited a destruction.
            ListenerRedirectionsDataManager.addPartialMethodListener(MethodTypeInfoValue(
                "com/corrodinggames/rts/gameFramework/bg", "a",
                "(Lcom/corrodinggames/rts/game/units/am;Lcom/corrodinggames/rts/game/units/am;F)V", true, null),
                RedirectionListener { _, _, args ->
                    try { observe(args.getOrNull(0), args.getOrNull(1)) }
                    catch (error: Throwable) {
                        if (error is VirtualMachineError || error is ThreadDeath) throw error
                        synchronized(this) { session?.failures = (session?.failures ?: 0) + 1 }
                    }
                })
            installed = true
            log("击毁监听已登记，等待引擎回调；需要完全重启服务器，不能热加载")
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            installError = error.javaClass.simpleName
            log("击毁监听不可用：$installError；原战报继续记录")
        }
    }

    @Synchronized fun begin(engineLoader: ClassLoader, roster: List<Player>) {
        session?.stop()
        loader = engineLoader
        players.clear(); roster.forEach { players[it.index] = it }
        weightError = null
        weights = try { UnitWeights.load(directory.parent.resolve("单位权重.csv")) }
        catch (error: Exception) { weightError = error.javaClass.simpleName; UnitWeights.parse("unitType,killWeight,lossWeight\n") }
        session = Session(directory)
        if (!installed) log("本局无击毁监听：${installError ?: "not-installed"}")
    }

    @Synchronized private fun observe(attacker: Any?, victim: Any?) {
        val current = session ?: return
        if (!current.active || victim == null || victim.javaClass.classLoader !== loader) return
        current.callbacks++
        if (field(victim, "bV") != true) return
        val target = read(victim, current.air)
        val source = attacker?.let { read(it, current.air) }
        val engine = Class.forName("com.corrodinggames.rts.gameFramework.l", false, loader)
        val instance = engine.getMethod("B").invoke(null)
        val gameTimeMs = (field(instance, "by") as Number).toLong()
        record(current, source, target, gameTimeMs)
    }

    /** Also used by isolated tests; production entry is the engine listener above. */
    @Synchronized fun record(source: UnitInfo?, target: UnitInfo, timeMs: Long) {
        session?.let { record(it, source, target, timeMs) }
    }

    private fun record(s: Session, source: UnitInfo?, target: UnitInfo, timeMs: Long) {
        if (!s.active || target.id to target.death in s.seen) return
        if (s.seen.size >= 1000000) { s.failures++; return }
        s.seen.add(target.id to target.death)
        val killer = source?.let { players[it.owner] }
        val victim = players[target.owner]
        val relation = when {
            source == null -> "unattributed"
            source.owner == target.owner -> "self"
            killer == null || victim == null -> "unknown"
            killer.team < 0 || victim.team < 0 -> "neutral"
            killer.team == victim.team -> "friendly"
            else -> "enemy"
        }
        s.air.record(source, target, relation, victim != null)
        val event = JSONObject().put("sequence", ++s.count).put("gameTimeMs", timeMs)
            .put("relation", relation).put("killer", person(killer)).put("victim", person(victim))
            .put("attackerUnit", source?.let { unit(it) } ?: JSONObject.NULL).put("destroyedUnit", unit(target))
        val weight = weights.get(target.type, target.level)
        event.put("killWeight", weight?.first ?: JSONObject.NULL).put("lossWeight", weight?.second ?: JSONObject.NULL)
        val key = CountKey(source?.owner, target.owner, target.type, target.level, relation)
        if (relation == "enemy" && !s.timelineOverflow) {
            if (s.timeline.size < MAX_TIMELINE_ROWS && timeMs >= 0) {
                s.timeline.add(TimedDestruction(timeMs, key))
            } else {
                s.timelineOverflow = true
                s.timeline.clear()
            }
        }
        s.totals[key] = (s.totals[key] ?: 0) + 1
        s.types[target.type] = target.displayName
        if (!s.queue.offer(event.toString())) s.dropped++
        if (s.count == 1L) log("已收到真实击毁回调，逐次记录到 ${s.file.fileName}")
    }

    @Synchronized fun observedKillers(): Set<Int> = session?.totals?.keys.orEmpty().asSequence()
        .filter { it.relation == "enemy" }.mapNotNull { it.killer }.toSet()

    @Synchronized fun finish(humanOnly: Boolean = false, observerSlots: Set<Int> = emptySet()): String {
        val s = session ?: return JSONObject().put("status", "not-started").toString()
        s.stop()
        // This runs on the result collector, never on the simulation callback.
        s.worker.join(5000)
        val rows = JSONArray()
        val totals = if (observerSlots.isEmpty()) s.totals else s.totals.filterKeys {
            it.killer !in observerSlots && it.victim !in observerSlots
        }
        for ((key, count) in totals) rows.put(JSONObject().put("killerIndex", key.killer ?: JSONObject.NULL)
            .put("victimIndex", key.victim).put("unitType", key.type)
            .put("level", key.level ?: JSONObject.NULL).put("weightKey", weightKey(key.type, key.level))
            .put("relation", key.relation).put("count", count))
        val weightedPlayers = JSONArray()
        for (p in players.values) {
            if (p.index in observerSlots) continue
            var kills = java.math.BigDecimal.ZERO; var losses = java.math.BigDecimal.ZERO
            var unknownKills = 0L; var unknownLosses = 0L
            for ((key, count) in totals) {
                val w = weights.get(key.type, key.level); val n = java.math.BigDecimal.valueOf(count)
                if (key.killer == p.index && key.relation == "enemy") {
                    if (w == null) unknownKills += count else kills += w.first * n
                }
                if (key.victim == p.index) {
                    if (w == null) unknownLosses += count else losses += w.second * n
                }
            }
            weightedPlayers.put(JSONObject().put("player", person(p)).put("knownKillValue", kills).put("knownLossValue", losses)
                .put("unweightedKills", unknownKills).put("unweightedLosses", unknownLosses)
                .put("weightedKills", if (unknownKills == 0L && weightError == null) kills else JSONObject.NULL)
                .put("weightedLosses", if (unknownLosses == 0L && weightError == null) losses else JSONObject.NULL))
        }
        val timelineComplete = installed && s.callbacks > 0 && s.failures == 0L && s.dropped == 0L &&
            s.writeError == null && !s.worker.isAlive && !s.timelineOverflow
        val timedDestructions = if (humanOnly && timelineComplete && s.timeline.isNotEmpty()) {
            // Index into counts in the exact order serialized above. Both the native
            // curve and these timestamps use the engine simulation clock (l.by).
            val rowIndexes = totals.keys.withIndex().associate { it.value to it.index }
            val timedRows = JSONArray()
            for (event in s.timeline.sortedBy { it.timeMs }) {
                val rowIndex = rowIndexes[event.countKey] ?: continue
                timedRows.put(JSONArray().put(event.timeMs).put(rowIndex))
            }
            if (timedRows.length() > 0) JSONObject().put("schemaVersion", 1).put("humanOnly", true).put("rows", timedRows)
            else JSONObject.NULL
        } else JSONObject.NULL
        val airStatus = when {
            !humanOnly || !installed || s.callbacks == 0L -> "unavailable"
            s.failures > 0 -> "incomplete"
            else -> "observed"
        }
        val result = JSONObject().put("schemaVersion", 1).put("timedDestructions", timedDestructions)
            .put("airExchange", s.air.toJson(airStatus, observerSlots)).put("status", when {
            !installed -> "unavailable"
            s.failures > 0 || s.dropped > 0 || s.writeError != null || s.worker.isAlive -> "incomplete"
            s.callbacks == 0L -> "awaiting-engine-callback"
            else -> "observed-unverified"
        }).put("events", totals.values.sum()).put("readFailures", s.failures).put("droppedJournalEvents", s.dropped)
            .put("journalError", s.writeError ?: JSONObject.NULL).put("journalPending", s.worker.isAlive)
            .put("journal", "destructions/${s.file.fileName}").put("counts", rows)
            .put("weightError", weightError ?: JSONObject.NULL).put("weightedPlayers", weightedPlayers)
            .put("unitTypes", JSONObject(s.types as Map<*, *>)).put("listenerError", installError ?: JSONObject.NULL).toString()
        log("击毁采集结束：${s.count}次；回调=${s.callbacks}，读取失败=${s.failures}，明细丢失=${s.dropped}；尚未经实服校验")
        return result
    }

    @Synchronized fun disable() { session?.let { it.stop(); it.worker.join(5000) }; session = null; loader = null }

    private fun person(p: Player?): Any = p?.let { JSONObject().put("index", it.index).put("name", it.name)
        .put("rawTeam", it.team).put("slot", it.slot) } ?: JSONObject.NULL
    private fun unit(u: UnitInfo) = JSONObject().put("id", u.id.toString()).put("ownerIndex", u.owner)
        .put("type", u.type).put("displayName", u.displayName)
        .put("level", u.level ?: JSONObject.NULL).put("weightKey", weightKey(u.type, u.level))

    private fun weightKey(type: String, level: Int?): Any =
        if (level == null && type in FactoryLevels.baseTypes) JSONObject.NULL else FactoryLevels.key(type, level)

    private fun read(unit: Any, air: AirExchange): UnitInfo {
        val type = unit.javaClass.getMethod("r").invoke(unit)
        val id = type.javaClass.getMethod("i").apply { isAccessible = true }.invoke(type) as String
        val display = runCatching { type.javaClass.getMethod("e").apply { isAccessible = true }.invoke(type) as String }.getOrDefault(id)
        val profile = air.profile(type)
        return UnitInfo((field(unit, "eh") as Number).toLong(), (field(unit, "bW") as Number).toLong(),
            field(unit, "bX")?.let { (field(it, "k") as Number).toInt() } ?: -1, id, display,
            FactoryLevels.read(unit, id), profile.air, profile.credits)
    }

    private class Session(directory: Path) {
        val file: Path = directory.resolve("${UUID.randomUUID()}.jsonl")
        val queue = ArrayBlockingQueue<String>(8192)
        val seen = hashSetOf<Pair<Long, Long>>()
        val totals = linkedMapOf<CountKey, Long>()
        val air = AirExchange()
        val timeline = ArrayList<TimedDestruction>()
        var timelineOverflow = false
        val types = linkedMapOf<String, String>()
        var count = 0L; var callbacks = 0L; var failures = 0L; var dropped = 0L
        @Volatile var active = true
        @Volatile var writeError: String? = null
        val worker = Thread({
            try {
                Files.createDirectories(directory)
                Files.newBufferedWriter(file).use { writer ->
                    while (active || queue.isNotEmpty()) {
                        val row = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                        writer.write(row); writer.newLine()
                        if (queue.isEmpty()) writer.flush()
                    }
                }
            } catch (error: Exception) { writeError = error.javaClass.simpleName }
        }, "MatchStats-Destructions").apply { isDaemon = true; start() }
        fun stop() { active = false }
    }

    companion object {
        private const val MAX_TIMELINE_ROWS = 100_000

        fun engineLoader(bridges: List<Any>, fallback: ClassLoader): ClassLoader = bridges.firstNotNullOfOrNull { bridge ->
            runCatching { field(bridge, "playerData")?.takeIf { it.javaClass.name.startsWith("com.corrodinggames.rts.game.") }?.javaClass?.classLoader }.getOrNull()
        } ?: fallback

        private fun field(value: Any, name: String): Any? {
            var cls: Class<*>? = value.javaClass
            while (cls != null) {
                try { return cls.getDeclaredField(name).apply { isAccessible = true }.get(value) }
                catch (_: NoSuchFieldException) { cls = cls.superclass }
            }
            throw NoSuchFieldException(name)
        }
    }
}
