package rw.matchstats

import net.rwhps.asm.api.listener.RedirectionListener
import net.rwhps.asm.data.MethodTypeInfoValue
import net.rwhps.asm.data.manager.ListenerRedirectionsDataManager
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.ArrayDeque

/** Observe effective health/shield loss through the CNKD projectile damage path. */
internal class DamageRecorder(private val log: (String) -> Unit) {
    data class Player(val identity: String, val index: Int, val team: Int)
    private data class UnitFields(val hp: Field, val shield: Field, val dead: Field, val owner: Field)
    private data class OwnerFields(val index: Field, val team: Field)
    private data class Frame(val target: Any, val source: Any?, var snapshot: Snapshot? = null)
    private data class Snapshot(val hp: Double, val shield: Double, val attacker: Any?, val victim: Any?)
    private data class PairKey(val attacker: Int, val victim: Int)
    private data class Totals(var hp: Double = 0.0, var shield: Double = 0.0, var hits: Long = 0)
    private class Session(val loader: ClassLoader, val roster: Map<Int, Player>, var failures: Long) {
        val stacks = HashMap<Thread, ArrayDeque<Frame>>()
        val pairs = LinkedHashMap<PairKey, Totals>()
        val fields = HashMap<Class<*>, UnitFields>()
        val ownerFields = HashMap<Class<*>, OwnerFields>()
        var callbacks = 0L
        var observedHits = 0L
    }

    @Volatile private var installed = false
    private var installError: String? = null
    private var session: Session? = null

    fun install() {
        if (installed) return
        try {
            val method = "(Lcom/corrodinggames/rts/game/units/am;Lcom/corrodinggames/rts/game/units/am;FLcom/corrodinggames/rts/game/f;Z)V"
            for (before in listOf(true, false)) {
                ListenerRedirectionsDataManager.addPartialMethodListener(
                    MethodTypeInfoValue("com/corrodinggames/rts/game/f", "a", method, before, null),
                    RedirectionListener { _, _, args ->
                        if (installed) {
                            if (before) enter(args.getOrNull(0), args.getOrNull(1), args.getOrNull(2))
                            else exit(args.getOrNull(0), args.getOrNull(1))
                        }
                    })
            }
            installed = true
            log("伤害监听已登记；等待引擎回调（需完整重启）")
        } catch (error: Throwable) {
            rethrowFatal(error)
            installError = error.javaClass.simpleName
            log("伤害监听不可用：$installError；击毁和原战报继续记录")
        }
    }

    @Synchronized fun begin(loader: ClassLoader, roster: List<Player>) {
        val ids = roster.associateBy { it.index }
        val valid = ids.size == roster.size && roster.size <= 100 && roster.all { it.index >= 0 && it.team >= 0 }
        session = Session(loader, if (valid) ids else emptyMap(), if (valid) 0 else 1)
    }

    @Synchronized private fun enter(source: Any?, target: Any?, amount: Any?) {
        val s = session ?: return
        if (target == null || target.javaClass.classLoader !== s.loader) return
        val thread = Thread.currentThread()
        val stack = s.stacks.getOrPut(thread) { ArrayDeque() }
        val frame = Frame(target, source)
        stack.push(frame)
        s.callbacks++
        try {
            val power = (amount as Number).toDouble()
            check(power.isFinite())
            // A nested hit on the same object cannot be separated from its enclosing hit.
            val parents = stack.iterator()
            parents.next()
            var nested = false
            while (parents.hasNext()) {
                val parent = parents.next()
                if (parent.target === target) { parent.snapshot = null; nested = true }
            }
            if (nested) { s.failures++; return }
            if (power <= 0.0) return
            val fields = unitFields(s, target)
            if (fields.dead.getBoolean(target)) return
            val hp = available(fields.hp, target)
            val shield = available(fields.shield, target)
            frame.snapshot = Snapshot(hp, shield, source?.let { unitFields(s, it).owner.get(it) }, fields.owner.get(target))
        } catch (error: Throwable) {
            rethrowFatal(error)
            s.failures++
        }
    }

    @Synchronized private fun exit(source: Any?, target: Any?) {
        val s = session ?: return
        if (target == null || target.javaClass.classLoader !== s.loader) return
        val thread = Thread.currentThread()
        val stack = s.stacks[thread]
        val frame = stack?.pollFirst()
        if (stack?.isEmpty() == true) s.stacks.remove(thread)
        if (frame == null || frame.target !== target || frame.source !== source) {
            s.stacks.remove(thread)
            s.failures++
            return
        }
        val before = frame.snapshot ?: return
        try {
            val fields = unitFields(s, target)
            val hp = (before.hp - available(fields.hp, target)).coerceAtLeast(0.0)
            val shield = (before.shield - available(fields.shield, target)).coerceAtLeast(0.0)
            if (hp == 0.0 && shield == 0.0) return
            s.observedHits++
            if (fields.owner.get(target) !== before.victim || source?.let { unitFields(s, it).owner.get(it) } !== before.attacker) {
                s.failures++
                return
            }
            val attacker = before.attacker?.let { player(s, it) }
            val victim = before.victim?.let { player(s, it) }
            if (attacker == null || victim == null || attacker.team == victim.team) return
            val totals = s.pairs.getOrPut(PairKey(attacker.index, victim.index)) { Totals() }
            totals.hp += hp
            totals.shield += shield
            totals.hits++
        } catch (error: Throwable) {
            rethrowFatal(error)
            s.failures++
        }
    }

    @Synchronized fun finish(roster: List<Player>, observerSlots: Set<Int> = emptySet()): String {
        val s = session
        session = null
        val rows = JSONArray()
        var failures = s?.failures ?: 0L
        var rosterMismatch = false
        var enemyHits = 0L
        if (s != null) {
            failures += s.stacks.values.sumOf { it.size.toLong() }
            rosterMismatch = roster.size != s.roster.size || roster.any { s.roster[it.index] != it }
            for ((key, value) in s.pairs) {
                if (key.attacker in observerSlots || key.victim in observerSlots) continue
                enemyHits += value.hits
                rows.put(JSONObject().put("attackerIndex", key.attacker).put("victimIndex", key.victim)
                    .put("hp", value.hp).put("shield", value.shield).put("hits", value.hits))
            }
        }
        val status = when {
            !installed || s == null -> "unavailable"
            failures > 0 || rosterMismatch -> "incomplete"
            s.callbacks == 0L -> "unavailable"
            else -> "observed-unverified"
        }
        log("伤害采集结束：$status；正向扣减=${s?.observedHits ?: 0}，敌对命中=$enemyHits，读取异常=$failures，名单不一致=$rosterMismatch")
        return JSONObject().put("schemaVersion", 1).put("collector", "cnkd-unit-damage-v1")
            .put("status", status).put("observedHits", s?.observedHits ?: 0L)
            .put("enemyHits", enemyHits).put("readFailures", failures).put("rosterMismatch", rosterMismatch)
            .put("listenerError", installError ?: JSONObject.NULL).put("enemyPairs", rows).toString()
    }

    @Synchronized fun clear() { session = null }

    private fun unitFields(s: Session, unit: Any) = s.fields.getOrPut(unit.javaClass) {
        UnitFields(field(unit.javaClass, "cu"), field(unit.javaClass, "cx"), field(unit.javaClass, "bV"), field(unit.javaClass, "bX"))
    }

    private fun player(s: Session, owner: Any): Player? {
        val fields = s.ownerFields.getOrPut(owner.javaClass) { OwnerFields(field(owner.javaClass, "k"), field(owner.javaClass, "r")) }
        return s.roster[fields.index.getInt(owner)]?.also { check(it.team == fields.team.getInt(owner)) }
    }

    private fun available(field: Field, target: Any): Double = field.getFloat(target).toDouble().also {
        check(it.isFinite())
    }.coerceAtLeast(0.0)

    private fun field(type: Class<*>, name: String): Field {
        var cls: Class<*>? = type
        while (cls != null) {
            try { return cls.getDeclaredField(name).apply { isAccessible = true } }
            catch (_: NoSuchFieldException) { cls = cls.superclass }
        }
        throw NoSuchFieldException(name)
    }

    private fun rethrowFatal(error: Throwable) {
        if (error is VirtualMachineError || error is ThreadDeath) throw error
    }
}
