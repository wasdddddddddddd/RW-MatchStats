package rw.matchstats

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale

internal enum class MatchStatsWebQuery(private val path: String, val label: String) {
    LATEST_RATING("/api/matchstats/latest-rating", "Rating"),
    TOP_TEAMS("/api/teams/ranking/top10", "战队榜");

    fun fetch(base: String): List<String> {
        val connection = URI("${base.trimEnd('/')}$path").toURL()
            .openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode != 200) throw IOException("Query returned HTTP ${connection.responseCode}")
            val body = connection.inputStream.use { it.readNBytes(MAX_BYTES + 1) }
            if (body.size > MAX_BYTES) throw IOException("Query response exceeds size limit")
            return format(JSONObject(body.toString(Charsets.UTF_8)))
        } finally {
            connection.disconnect()
        }
    }

    fun format(response: JSONObject): List<String> {
        if (!response.optBoolean("ok")) throw IOException("Query response unavailable")
        return when (this) {
            LATEST_RATING -> ratingLines(response)
            TOP_TEAMS -> teamLines(response)
        }
    }

    private fun ratingLines(response: JSONObject): List<String> {
        val players = response.getJSONArray("players")
        if (players.length() == 0) return listOf("网站暂无战报。")
        if (players.length() > 100) throw IOException("Rating response exceeds player limit")
        val sorted = List(players.length()) { i ->
            val player = players.getJSONObject(i)
            val name = cleanName(player.getString("name"))
            val rating = (player.opt("rating") as? Number)?.toDouble()?.takeIf { it.isFinite() }
            name to rating
        }.sortedWith(compareByDescending<Pair<String, Double?>> { it.second })
        val lines = sorted.map { (name, rating) ->
            val value = rating?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"
            "$name  $value"
        }
        val mvp = (response.opt("mvp") as? String)?.let(::cleanName) ?: "—"
        return lines + "MVP  $mvp"
    }

    private fun teamLines(response: JSONObject): List<String> {
        val teams = response.getJSONArray("teams")
        if (teams.length() == 0) return listOf("网站暂无上榜战队。")
        if (teams.length() > 10) throw IOException("Too many ranked teams")
        return List(teams.length()) { i ->
            val team = teams.getJSONObject(i)
            val rank = team.getInt("rank")
            val points = team.getInt("points")
            val name = cleanName(team.getString("name"))
            if (rank !in 1..10 || points < 0) throw IOException("Invalid rank or points")
            Triple(rank, name, points)
        }.sortedWith(compareBy<Triple<Int, String, Int>> { it.first }.thenByDescending { it.third })
            .map { (rank, name, points) -> "$rank. $name  $points 分" }
    }

    private fun cleanName(name: String) = name.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }
        .trim().take(64).ifEmpty { "未命名" }

    companion object {
        private const val MAX_BYTES = 64 * 1024
    }
}
