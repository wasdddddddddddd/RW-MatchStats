package rw.matchstats

import net.rwhps.server.game.player.PlayerHess

/** Reads CNKD's heartbeat display value without scheduling another network probe. */
internal class MatchLatency(private val log: (String) -> Unit) {
    private data class Sample(val pingMs: Int, val capturedAtNs: Long)
    data class Summary(val averageMs: Double, val sampleCount: Int, val peakMs: Int, val spikeCount: Int?)
    private val samples = mutableMapOf<String, MutableList<Sample>>()
    private val readPing: ((PlayerHess) -> Int)? = try {
        val type = Class.forName(
            "net.rwhps.server.plugin.internal.headless.support.StartModeLatencyHeartbeatSupport",
            false, PlayerHess::class.java.classLoader
        )
        val receiver = type.getField("INSTANCE").get(null)
        val method = type.getMethod("displayPingMillis", PlayerHess::class.java)
        val read: (PlayerHess) -> Int = { player -> (method.invoke(receiver, player) as Number).toInt() }
        read
    } catch (error: ReflectiveOperationException) {
        log("当前核心没有可用的玩家延迟接口：${error.javaClass.simpleName}")
        null
    } catch (error: LinkageError) {
        log("当前核心的玩家延迟接口不可用：${error.javaClass.simpleName}")
        null
    }
    private var readFailed = false

    fun sample(playerId: String, player: PlayerHess) {
        if (readFailed || readPing == null || player.isAi || player.team < 0 || player.con == null) return
        try {
            record(playerId, readPing.invoke(player))
        } catch (error: ReflectiveOperationException) {
            readFailed = true
            log("本局停止延迟采样：${error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            readFailed = true
            log("本局停止延迟采样：${error.javaClass.simpleName}")
        }
    }

    internal fun record(playerId: String, pingMs: Int, capturedAtNs: Long = System.nanoTime()) {
        // CNKD returns zero when a player's heartbeat state has no display value.
        if (pingMs !in 1..9999) return
        samples.getOrPut(playerId) { mutableListOf() }.add(Sample(pingMs, capturedAtNs))
    }

    fun summarize(playerId: String): Summary? {
        val player = samples[playerId] ?: return null
        val sortedPings = player.map { it.pingMs }.sorted()
        val count = sortedPings.size
        val median = (sortedPings[(count - 1) / 2] + sortedPings[count / 2]) / 2.0
        val spikes = if (count >= MIN_STABILITY_SAMPLES) countSpikes(player, maxOf(150.0, median + 80.0)) else null
        return Summary(sortedPings.average(), count, sortedPings.last(), spikes)
    }

    private fun countSpikes(player: List<Sample>, threshold: Double): Int {
        var bursts = 0
        var lastHighAt: Long? = null
        for (sample in player) {
            if (sample.pingMs < threshold) {
                lastHighAt = null
                continue
            }
            if (lastHighAt == null || sample.capturedAtNs - lastHighAt > MAX_BURST_GAP_NS) bursts++
            lastHighAt = sample.capturedAtNs
        }
        return bursts
    }

    companion object {
        private const val MIN_STABILITY_SAMPLES = 10
        // MatchStats polls every two seconds. Treat interrupted observations as separate runs.
        private const val MAX_BURST_GAP_NS = 5_000_000_000L
    }
}
