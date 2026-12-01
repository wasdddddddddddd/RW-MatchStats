package rw.matchstats

import net.rwhps.asm.api.listener.RedirectionListener
import net.rwhps.asm.data.MethodTypeInfoValue
import net.rwhps.asm.data.manager.ListenerRedirectionsDataManager
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicReference

/** Observes commands accepted into the game queue after both network paths converge. */
internal class CommandApm(private val log: (String) -> Unit) {
    private var installed = false
    private var session: Session? = null

    fun install() {
        try {
            ListenerRedirectionsDataManager.addPartialMethodListener(
                MethodTypeInfoValue("com/corrodinggames/rts/gameFramework/j/ad", "a",
                    "(Lcom/corrodinggames/rts/gameFramework/e;)V", false, null),
                RedirectionListener { _, _, args -> args.getOrNull(0)?.let(::observe) })
            installed = true
            log("指令 APM 监听已登记，等待引擎回调（需完整重启）")
        } catch (error: Exception) {
            log("指令 APM 监听不可用：${error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            log("指令 APM 监听不可用：${error.javaClass.simpleName}")
        }
    }

    @Synchronized fun begin(loader: ClassLoader, roster: List<DamageRecorder.Player>) {
        session = if (installed && roster.isNotEmpty() && roster.size <= 100 && roster.map { it.index }.toSet().size == roster.size &&
            roster.all { it.index >= 0 }) Session(loader, roster) else null
    }

    @Synchronized fun clear() { session = null }

    @Synchronized private fun observe(command: Any) {
        val s = session ?: return
        if (s.failed || command.javaClass.classLoader !== s.loader) return
        s.callbacks++
        try {
            val cmd = command.javaClass
            if (s.field(cmd, "r").getBoolean(command)) return // engine/system action
            val issuer = s.field(cmd, "p").get(command) ?: return // actual network issuer, includes shared control
            val player = s.players[s.index(issuer)] ?: return
            if (s.endedAt.containsKey(player.index)) return
            val realOwner = s.owner(player.index)
            if (issuer !== realOwner || s.ended(issuer)) return
            s.playerCallbacks++
            val action = s.field(cmd, "k").get(command)
            val actionId = action?.let { s.method(it.javaClass, "a").invoke(it) as String }
            if (actionId?.startsWith("c_6_") == true) return // native map ping
            val order = s.field(cmd, "j").get(command)
            val queueFlag = s.field(cmd, "g").getBoolean(command)
            val append = s.field(cmd, "e").getBoolean(command)
            val ids = s.field(cmd, "A").get(command) as List<*>
            val units = s.field(cmd, "v").get(command) as List<*>
            if (ids.isEmpty() && units.isEmpty()) return
            val now = s.time()
            if (now !in 0 until MAX_GAME_MS) { s.failed = true; return }
            val type = order?.let { (s.field(it.javaClass, "a").get(it) as? Enum<*>)?.name }
            val category = when (type) {
                "move", "patrol", "follow", "guard", "guardAt" -> "move"
                "attack", "attackMove", "setPassiveTarget" -> "attack"
                "build" -> "build"
                else -> if (type != null || action == null || actionId == "-1") "other" else {
                    val unit = units.firstOrNull() ?: (ids.firstOrNull() as? Number)?.let { s.lookupUnit(it.toLong()) }
                    val resolved = unit?.let { s.method(it.javaClass, "a", action.javaClass).invoke(it, action) }
                    val kind = resolved?.let { (s.method(it.javaClass, "f").invoke(it) as? Enum<*>)?.name }
                    when (kind) {
                        "queueUnit" -> if (queueFlag) "cancel" else "production"
                        "upgrade" -> if (queueFlag) "cancel" else "upgrade"
                        "building" -> if (queueFlag) "cancel" else "build"
                        "infoOnly", "infoOnlyNoBox", "infoOnlyStockpile" -> return
                        null -> "other"
                        else -> "ability"
                    }
                }
            }
            val row = s.counts.getValue(player.index)
            // Collapse repeated tactical orders only. Two queue additions/shift orders can both matter.
            if (order != null && !append && category in TACTICAL) {
                var sum = 0L
                var xor = 0L
                for (selected in if (ids.isNotEmpty()) ids else units) {
                    val id = if (selected is Number) selected.toLong() else s.field(selected!!.javaClass, "eh").getLong(selected)
                    val mixed = (id xor (id ushr 33)) * -49064778989728563L
                    sum += mixed; xor = xor xor mixed
                }
                val target = s.field(order.javaClass, "h").get(order)
                val rawTargetId = s.field(order.javaClass, "g").getLong(order)
                val key = Fingerprint(type, if (ids.isNotEmpty()) ids.size else units.size, sum, xor, s.field(order.javaClass, "e").getFloat(order).toBits(),
                    s.field(order.javaClass, "f").getFloat(order).toBits(), target?.let { s.field(it.javaClass, "eh").getLong(it) } ?: rawTargetId)
                val previous = row.recent.put(key, now)
                if (row.recent.size > MAX_RECENT) row.recent.remove(row.recent.keys.first())
                if (previous != null && now - previous in 0..DEDUP_MS) return
            }
            row.categories[category] = (row.categories[category] ?: 0L) + 1
            row.minutes[(now / MINUTE).toInt()]++
            row.lastCommand = now
            s.commands++
        } catch (error: Exception) {
            s.failed = true
            log("指令 APM 已停止本局采集：${error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            s.failed = true
            log("指令 APM 已停止本局采集：${error.javaClass.simpleName}")
        }
    }

    fun sample(gameFunction: Any, end: Boolean = false, isCurrent: () -> Boolean) {
        val active = synchronized(this) { session?.takeUnless { it.failed } } ?: return
        val reading = AtomicReference<Pair<Long, List<Int>>?>()
        try {
            ServerCompat.suspendMainThreadOperations(gameFunction, Runnable {
                if (!isCurrent()) return@Runnable
                try {
                    val time = active.time()
                    if (time !in 1 until MAX_GAME_MS) return@Runnable
                    val ended = active.players.keys.filter { active.owner(it)?.let(active::ended) == true }
                    reading.set(time to ended)
                } catch (_: Exception) { /* no validated sample */ }
                catch (_: LinkageError) { /* no validated sample */ }
            })
        } catch (_: Exception) { return }
        catch (_: LinkageError) { return }
        val (time, ended) = reading.get() ?: return
        synchronized(this) {
            if (session !== active || active.failed) return
            if (time < active.lastSample) { active.failed = true; return }
            if (active.lastSample < 0 && time > 5000 || active.lastSample >= 0 && time - active.lastSample > 7000) active.gap = true
            active.lastSample = time
            ended.forEach { active.endedAt.putIfAbsent(it, time) }
            if (end) active.end = time
        }
    }

    @Synchronized fun finish(eligible: Boolean): JSONObject {
        val s = session
        session = null
        val status = when {
            !eligible || s == null -> "unavailable"
            s.failed || s.gap || s.end <= 0L -> "incomplete"
            s.playerCallbacks == 0L -> "unavailable"
            else -> "observed"
        }
        val reason = when {
            !eligible -> "ineligible-match"
            !installed -> "listener-unavailable"
            s == null -> "invalid-start-roster"
            s.failed -> "engine-read-failed"
            s.end <= 0L -> "missing-end-clock"
            s.gap -> "clock-sample-gap"
            s.callbacks == 0L -> "no-engine-callbacks"
            s.playerCallbacks == 0L -> "no-identified-player-callbacks"
            else -> null
        }
        val rows = JSONArray()
        if (status == "observed" && s != null) for ((index, row) in s.counts) {
            val active = maxOf(s.endedAt[index] ?: s.end, row.lastCommand + 1)
            val total = row.categories.values.sum()
            val buckets = ((active + MINUTE - 1) / MINUTE).toInt()
            rows.put(JSONObject().put("playerIndex", index).put("activeGameMs", active).put("commands", total)
                .put("categories", JSONObject(row.categories as Map<*, *>))
                .put("minuteCounts", JSONArray(row.minutes.take(buckets))))
        }
        if (eligible) log("指令 APM 结算：状态=$status，回调=${s?.callbacks ?: 0}，计数=${s?.commands ?: 0}，原因=${reason ?: "无"}")
        return JSONObject().put("schemaVersion", 1).put("status", status).put("reason", reason ?: JSONObject.NULL)
            .put("observedCallbacks", s?.callbacks ?: 0L).put("countedCommands", s?.commands ?: 0L)
            .put("dedupWindowMs", DEDUP_MS).put("players", rows)
    }

    private data class Fingerprint(val type: String?, val count: Int, val sum: Long, val xor: Long, val x: Int, val y: Int, val target: Long)
    private class Row {
        val recent = LinkedHashMap<Fingerprint, Long>(16, 0.75f, true)
        val categories = linkedMapOf<String, Long>()
        val minutes = LongArray((MAX_GAME_MS / MINUTE).toInt())
        var lastCommand = -1L
    }

    private class Session(val loader: ClassLoader, roster: List<DamageRecorder.Player>) {
        val players = roster.associateBy { it.index }
        val counts = players.mapValues { Row() }
        val endedAt = HashMap<Int, Long>()
        private val fields = HashMap<Pair<Class<*>, String>, Field>()
        private val methods = HashMap<Triple<Class<*>, String, Class<*>?>, Method>()
        private val engine by lazy { Class.forName("com.corrodinggames.rts.gameFramework.l", false, loader) }
        private val ownerType by lazy { Class.forName("com.corrodinggames.rts.game.n", false, loader) }
        private val engineGetter by lazy { engine.getMethod("B") }
        private val slotLookup by lazy { ownerType.getMethod("k", Int::class.javaPrimitiveType) }
        private val clock by lazy { field(engine, "by") }
        private val unitLookup by lazy { Class.forName("com.corrodinggames.rts.gameFramework.w", false, loader)
            .getMethod("b", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType) }
        var failed = false
        var gap = false
        var callbacks = 0L
        var playerCallbacks = 0L
        var commands = 0L
        var end = -1L
        var lastSample = -1L

        fun time() = (clock.get(engineGetter.invoke(null)) as Number).toLong()
        fun owner(index: Int): Any? = slotLookup.invoke(null, index)
        fun lookupUnit(id: Long): Any? = unitLookup.invoke(null, id, true)
        fun index(owner: Any) = field(ownerType, "k").getInt(owner)
        fun ended(owner: Any) = field(ownerType, "E").getBoolean(owner) || field(ownerType, "F").getBoolean(owner) ||
            field(ownerType, "G").getBoolean(owner) || method(ownerType, "b").invoke(owner) == true

        fun field(type: Class<*>, name: String): Field = fields.getOrPut(type to name) {
            var current: Class<*>? = type
            while (current != null) {
                try { return@getOrPut current.getDeclaredField(name).apply { isAccessible = true } }
                catch (_: NoSuchFieldException) { current = current.superclass }
            }
            throw NoSuchFieldException(name)
        }

        fun method(type: Class<*>, name: String, arg: Class<*>? = null): Method = methods.getOrPut(Triple(type, name, arg)) {
            (if (arg == null) type.getMethod(name) else type.getMethod(name, arg)).apply { isAccessible = true }
        }
    }

    companion object {
        private const val MINUTE = 60_000L
        private const val MAX_GAME_MS = 24 * 60 * MINUTE
        private const val MAX_RECENT = 64
        private const val DEDUP_MS = 300L
        private val TACTICAL = setOf("move", "attack")
    }
}
