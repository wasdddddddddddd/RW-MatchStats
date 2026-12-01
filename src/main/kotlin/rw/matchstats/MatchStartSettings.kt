package rw.matchstats

import net.rwhps.server.game.headless.core.AbstractGameModule
import org.json.JSONObject

/** Room rules at the start event, not a census of spawned units or player balances. */
internal object MatchStartSettings {
    private const val CNKD_OPTIONS = "net.rwhps.server.plugin.internal.headless.support.StartModeGameOptionSupport"
    private val creditPresets = intArrayOf(4000, 0, 1000, 2000, 5000, 10000, 50000, 100000, 200000)

    fun capture(module: AbstractGameModule): String {
        val room = read { module.gameLinkServerData } ?: return "null"
        val startUnitPreset = read { room.startingunits }?.takeIf { it >= 0 }
        val startingCredits = startingCredits(module.javaClass.classLoader) { read { room.credits } }
        val fogMode = read { room.fog }?.takeIf { it in 0..2 }
        val incomeMultiplier = read { room.income }?.takeIf { it.isFinite() && it > 0f }
        // Despite its name, the host's `nukes` flag means noNukes.
        val nukesEnabled = read { !room.nukes }
        if (startUnitPreset == null && startingCredits == null && fogMode == null &&
            incomeMultiplier == null && nukesEnabled == null) return "null"
        return JSONObject().put("schemaVersion", 1).apply {
            startUnitPreset?.let { put("startUnitPreset", it) }
            startingCredits?.let { put("startingCredits", it) }
            fogMode?.let { put("fogMode", it) }
            // Preserve the room's decimal setting instead of exposing float widening artifacts.
            incomeMultiplier?.let { put("incomeMultiplier", it.toString().toDouble()) }
            nukesEnabled?.let { put("nukesEnabled", it) }
        }.toString()
    }

    private fun startingCredits(loader: ClassLoader, readPreset: () -> Int?): Int? {
        // CNKD may display a custom amount while the engine uses a nearby preset.
        // Query the same value as the lobby when this helper exists.
        val options = try { Class.forName(CNKD_OPTIONS, false, loader) }
            catch (_: ClassNotFoundException) { return readPreset()?.let { creditPresets.getOrNull(it) } }
            catch (_: LinkageError) { return null }
            catch (_: SecurityException) { return null }
        return read {
            val instance = options.getField("INSTANCE").get(null)
            options.getMethod("currentDisplayedCreditsAmount").invoke(instance) as? Int
        }?.takeIf { it >= 0 }
    }

    private inline fun <T> read(block: () -> T): T? = try { block() }
    catch (error: java.lang.reflect.InvocationTargetException) {
        val cause = error.cause
        if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
        null
    }
    catch (_: Exception) { null }
    catch (_: LinkageError) { null }
}
