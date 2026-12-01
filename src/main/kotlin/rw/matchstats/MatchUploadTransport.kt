package rw.matchstats

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

internal class UploadFailure(message: String, val retryable: Boolean) : IOException(message)

internal class MatchUploadTransport(base: String, private val token: String) {
    private val url = URI("$base/api/matchstats").also {
        require(it.scheme in setOf("http", "https") && it.host != null && it.userInfo == null)
    }.toURL()

    fun upload(stats: Path, replay: Path?, replayName: String?): String {
        require((replay == null) == (replayName == null))
        val boundary = "----RWStats-${UUID.randomUUID()}"
        val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"stats\"\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n\r\n").toByteArray(Charsets.UTF_8)
        val replayHead = if (replay != null && replayName != null) {
            val name = replayName.map { if (it.isISOControl() || it == '"' || it == '\\') '_' else it }.joinToString("")
            ("\r\n--$boundary\r\nContent-Disposition: form-data; name=\"replay\"; filename=\"$name\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n").toByteArray(Charsets.UTF_8)
        } else ByteArray(0)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setFixedLengthStreamingMode(
                head.size + Files.size(stats) + replayHead.size + (replay?.let(Files::size) ?: 0L) + tail.size
            )
            connection.outputStream.use { sink ->
                sink.write(head)
                Files.copy(stats, sink)
                if (replay != null) {
                    sink.write(replayHead)
                    Files.copy(replay, sink)
                }
                sink.write(tail)
            }
            val code = connection.responseCode
            if (code != 200 && code != 201) {
                throw UploadFailure("HTTP $code", code == 408 || code == 429 || code in 500..599)
            }
            val data = connection.inputStream.use { it.readNBytes(MAX_RECEIPT_BYTES + 1) }
            if (data.size <= MAX_RECEIPT_BYTES) {
                val receipt = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
                val match = receipt?.optJSONObject("matchStats")
                val id = match?.optString("id")
                if (receipt?.optBoolean("ok") == true && match != null && id != null && RECEIPT_ID.matches(id)) {
                    val replayId = match.opt("replayId") as? String
                    if (replay != null && replayId.isNullOrBlank()) {
                        throw UploadFailure("战报 $id 已入库，回放未绑定", retryable = false)
                    }
                    return id
                }
            }
            throw UploadFailure("网站未返回有效入库回执", retryable = true)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val MAX_RECEIPT_BYTES = 256 * 1024
        private val RECEIPT_ID = Regex("[a-zA-Z0-9_-]{1,128}")
    }
}

internal data class ReplayCandidate(val path: Path, val modifiedMs: Long, val size: Long) {
    val key: String get() = "${path.fileName}:$modifiedMs:$size"

    companion object {
        fun read(path: Path): ReplayCandidate? = runCatching {
            val info = Files.readAttributes(path, BasicFileAttributes::class.java)
            if (info.isRegularFile && info.size() > 0) ReplayCandidate(path, info.lastModifiedTime().toMillis(), info.size())
            else null
        }.getOrNull()
    }
}

internal class MatchReplayPicker(private val directory: Path, private val toleranceSec: Long) {
    fun find(startMs: Long, endMs: Long, claimed: Set<String>): ReplayCandidate? {
        if (!Files.isDirectory(directory)) return null
        val afterEnd = (toleranceSec.coerceAtMost(Long.MAX_VALUE / 1000)) * 1000
        val latest = endMs + afterEnd.coerceAtMost(Long.MAX_VALUE - endMs)
        val deadline = System.nanoTime() + 15_000_000_000L
        var previous: ReplayCandidate? = null
        while (true) {
            val candidates = filesIn(directory).asSequence()
                .filter { it.fileName.toString().substringAfterLast('.').lowercase(Locale.ROOT) in setOf("rpv", "replay") }
                .mapNotNull(ReplayCandidate::read)
                .filter { it.modifiedMs in startMs..latest && it.key !in claimed }
                .sortedBy { abs(it.modifiedMs - endMs) }
                .take(2).toList()
            val first = candidates.firstOrNull()
            val unique = first?.takeIf { best ->
                val other = candidates.getOrNull(1)
                other == null || abs(best.modifiedMs - endMs) != abs(other.modifiedMs - endMs)
            }
            if (unique != null && unique == previous) return unique
            if (System.nanoTime() >= deadline) return null
            previous = unique
            Thread.sleep(800)
        }
    }
}
