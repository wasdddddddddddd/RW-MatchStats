package rw.matchstats

import net.rwhps.asm.api.listener.RedirectionListener
import net.rwhps.asm.data.MethodTypeInfoValue
import net.rwhps.asm.data.manager.ListenerRedirectionsDataManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/** Read actual credit deltas. Reconcile against independent engine balances before exposing a rate. */
internal class CreditLedger(private val log: (String) -> Unit) {
    private enum class Kind { MOVEMENT, CREDIT, REFUND }
    private data class Hook(val owner: String, val method: String, val descriptor: String, val kind: Kind)
    private data class Frame(val hook: Hook, val owner: Any, val row: Row, val before: Double, var nested: Double = 0.0)
    private class Row {
        var start: Double? = null
        var owner: Any? = null
        var last: Double? = null
        var failed = false
        var spent = 0.0
        var refunds = 0.0
        var received = 0.0
    }
    private class Session(val loader: ClassLoader, indexes: Set<Int>, val expectedOpening: Int?) {
        val rows = indexes.associateWith { Row() }
        val stack = ArrayDeque<Frame>()
        val player by lazy { playerType(loader) }
        val unitOwner by lazy { Class.forName("com.corrodinggames.rts.game.units.am", false, loader).getField("bX") }
        val index by lazy { player.getField("k") }
        val balance by lazy { player.getField("o") }
        val slot by lazy { player.getMethod("k", Int::class.javaPrimitiveType) }
        val engine by lazy { Class.forName("com.corrodinggames.rts.gameFramework.l", false, loader) }
        val engineGetter by lazy { engine.getMethod("B") }
        val clock by lazy { engine.getField("by") }
        fun time() = (clock.get(engineGetter.invoke(null)) as Number).toLong()
        var failed = false
        var ended = false
        var events = 0L
    }
    private var installed = false
    private var session: Session? = null

    fun install() {
        try {
            for (hook in HOOKS) for (enter in listOf(true, false)) {
                ListenerRedirectionsDataManager.addPartialMethodListener(
                    MethodTypeInfoValue(hook.owner, hook.method, hook.descriptor, enter, null),
                    RedirectionListener { value, _, args -> observe(hook, enter, value, args.getOrNull(0)) })
            }
            installed = true
            log("资金流水监听已登记，结算前核对引擎余额")
        } catch (error: Exception) { log("资金流水监听不可用：${error.javaClass.simpleName}") }
        catch (error: LinkageError) { log("资金流水监听不可用：${error.javaClass.simpleName}") }
    }

    @Synchronized fun begin(loader: ClassLoader, roster: List<DamageRecorder.Player>, expectedOpening: Int?) {
        val ids = roster.map { it.index }.toSet()
        session = if (installed && ids.size == roster.size && ids.size in 1..100 && ids.all { it >= 0 })
            Session(loader, ids, expectedOpening?.takeIf { it >= 0 }) else null
    }

    @Synchronized fun clear() { session = null }

    @Synchronized private fun observe(hook: Hook, enter: Boolean, value: Any, arg: Any?) {
        val s = session ?: return
        if (s.failed || s.ended || value.javaClass.classLoader !== s.loader) return
        try {
            val owner = if (hook.kind == Kind.CREDIT) value else arg?.let(s.unitOwner::get) ?: return
            val row = s.rows[s.index.getInt(owner)] ?: return
            if (row.failed && (enter || s.stack.peek()?.owner !== owner || s.stack.peek()?.hook != hook)) return
            if (enter && row.start == null) baseline(s, row, owner, s.time())
            if (row.owner !== owner) return // require a valid opening snapshot for this slot
            if (enter) {
                if (s.stack.size >= 32) { s.failed = true; s.stack.clear(); return }
                val before = s.balance.getDouble(owner)
                if (s.stack.none { it.owner === owner } && !close(before, row.last!!)) row.failed = true
                // A nested refund wrapper may call the regular income method. Leave the
                // nested change to the refund frame to avoid treating returns as earnings.
                s.stack.push(Frame(hook, owner, row, before))
                return
            }
            val top = s.stack.peek()
            if (top == null || top.hook != hook || top.owner !== owner) { s.failed = true; return }
            s.stack.pop()
            val after = s.balance.getDouble(owner)
            val delta = after - top.before
            val parent = s.stack.firstOrNull { it.owner === owner }
            val refundParent = s.stack.any { it.owner === owner && it.hook.kind == Kind.REFUND }
            if (hook.kind != Kind.REFUND && refundParent) return
            if (parent != null) parent.nested += delta else row.last = after
            val own = delta - top.nested
            if (!own.isFinite()) { row.failed = true; return }
            if (own == 0.0) return
            s.events++
            if (own < 0 && hook.kind == Kind.MOVEMENT) row.spent -= own
            else if (own > 0 && hook.kind == Kind.REFUND) row.refunds += own
            else if (own > 0 && hook.kind == Kind.CREDIT) row.received += own
            else row.failed = true
        } catch (error: Exception) { s.failed = true; log("资金流水读取失败：${error.javaClass.simpleName}") }
        catch (error: LinkageError) { s.failed = true; log("资金流水读取失败：${error.javaClass.simpleName}") }
    }

    fun sample(gameFunction: Any, end: Boolean = false, isCurrent: () -> Boolean) {
        val active = synchronized(this) { session?.takeUnless { it.failed || it.ended } } ?: return
        val ran = AtomicBoolean(false)
        try {
            ServerCompat.suspendMainThreadOperations(gameFunction, Runnable {
                synchronized(this) {
                    if (session !== active || active.failed || active.ended || !isCurrent()) return@synchronized
                    try {
                        val time = active.time()
                        if (time < 0 || active.stack.isNotEmpty()) return@synchronized
                        for ((index, row) in active.rows) {
                            val owner = active.slot.invoke(null, index)
                            if (owner == null) { if (end) row.failed = true; continue }
                            val actual = active.balance.getDouble(owner)
                            if (!actual.isFinite() || actual < 0.0) { row.failed = true; continue }
                            if (row.start == null) {
                                baseline(active, row, owner, time)
                                if (time > OPENING_MS || end) row.failed = true
                            } else if (row.owner !== owner || !close(actual, row.last!!) ||
                                !close(actual, row.start!! + row.received + row.refunds - row.spent)) row.failed = true
                        }
                        if (end) active.ended = true
                        ran.set(true)
                    } catch (_: Exception) { active.failed = true }
                    catch (_: LinkageError) { active.failed = true }
                }
            })
        } catch (_: Exception) { /* incomplete if final read fails */ }
        catch (_: LinkageError) { /* incomplete if final read fails */ }
        if (end && !ran.get()) synchronized(this) { if (session === active) active.failed = true }
    }

    private fun baseline(s: Session, row: Row, owner: Any, time: Long) {
        val balance = s.balance.getDouble(owner)
        // The start event can miss tick zero. Accept only a real early balance that
        // agrees with the independently read room preset, never assume the preset.
        if (time !in 0..OPENING_MS || s.expectedOpening == null || !close(balance, s.expectedOpening.toDouble())) return
        row.start = balance; row.last = balance; row.owner = owner
    }

    @Synchronized fun finish(eligible: Boolean, observerSlots: Set<Int> = emptySet()): JSONObject {
        val s = session
        session = null
        val rows = JSONArray()
        var reconciled = 0
        if (eligible && s != null && !s.failed && s.ended && s.events > 0 && s.stack.isEmpty()) for ((index, row) in s.rows) {
            if (index in observerSlots) continue
            val start = row.start ?: continue
            val balance = row.last ?: continue
            if (row.failed) continue
            val available = start + row.received
            val net = row.spent - row.refunds
            val rate = if (available > 0 && net >= 0 && net <= available) net / available else null
            rows.put(JSONObject().put("playerIndex", index).put("openingCredits", start).put("receivedCredits", row.received)
                .put("grossSpentCredits", row.spent).put("refundedCredits", row.refunds).put("endingCredits", balance)
                .put("conversionRate", rate ?: JSONObject.NULL))
            reconciled++
        }
        val status = when {
            !eligible || s == null -> "unavailable"
            reconciled == s.rows.keys.count { it !in observerSlots } -> "reconciled"
            reconciled > 0 -> "partial"
            else -> "incomplete"
        }
        return JSONObject().put("schemaVersion", 1).put("status", status).put("players", rows)
    }

    companion object {
        private fun playerType(loader: ClassLoader) = Class.forName("com.corrodinggames.rts.game.n", false, loader)

        // Same source as the ledger's independent balance check. Read only on the game thread.
        fun balanceReader(loader: ClassLoader): (Int) -> Double? {
            val reader = runCatching {
                val player = playerType(loader)
                player.getMethod("k", Int::class.javaPrimitiveType) to player.getField("o")
            }.getOrNull()
            return { slot ->
                reader?.let { (lookup, balance) ->
                    runCatching { lookup.invoke(null, slot)?.let(balance::getDouble) }.getOrNull()
                }
            }
        }

        private const val COST = "com/corrodinggames/rts/game/units/custom/d/b"
        private const val UNIT = "Lcom/corrodinggames/rts/game/units/am;"
        private const val OPENING_MS = 1000L
        private val HOOKS = listOf(
            Hook("com/corrodinggames/rts/game/n", "d", "(F)V", Kind.CREDIT),
            Hook(COST, "a", "(${UNIT})V", Kind.MOVEMENT), Hook(COST, "a", "(${UNIT}D)V", Kind.MOVEMENT),
            Hook(COST, "g", "(${UNIT})V", Kind.REFUND), Hook(COST, "h", "(${UNIT})V", Kind.REFUND),
            Hook(COST, "a", "(${UNIT}DZ)V", Kind.REFUND),
        )
        private fun close(a: Double, b: Double) = kotlin.math.abs(a - b) < 0.01
    }
}
