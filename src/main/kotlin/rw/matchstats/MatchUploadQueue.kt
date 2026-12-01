package rw.matchstats

import org.json.JSONObject
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal class MatchUploadQueue(
    private val archive: Path,
    private val findReplay: (Long, Long, Set<String>) -> ReplayCandidate?,
    private val upload: (Path, Path?, String?) -> String,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val jobs = archive.resolve("outbox/jobs")
    private val receipts = archive.resolve("outbox/receipts")
    private var worker: ScheduledExecutorService? = null
    private var lastWorkerError: String? = null

    private data class Job(
        val folder: Path, val filename: String, val startMs: Long, val endMs: Long,
        val attempts: Int = 0, val retryAt: Long = 0, val blocked: Boolean = false,
        val reason: String? = null, val replayPrepared: Boolean = false,
        val replayName: String? = null, val replayKey: String? = null
    ) {
        val id: String get() = folder.fileName.toString()
        val stats: Path get() = folder.resolve("stats.json")
        val replay: Path get() = folder.resolve("replay.bin")
        val state: Path get() = folder.resolve("state.json")
    }

    @Synchronized fun start() {
        if (worker != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { action ->
            Thread(action, "MatchStats-Upload").apply { isDaemon = true }
        }
        worker = executor
        executor.scheduleWithFixedDelay({ runWorker { processNext() } }, 0, 2, TimeUnit.SECONDS)
    }

    @Synchronized fun close() {
        worker?.shutdownNow()
        worker = null
    }

    fun save(filename: String, json: String, startMs: Long, durationMs: Long) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val id = digest(bytes)
        val target = jobs.resolve(id)
        Files.createDirectories(jobs)
        if (!Files.isDirectory(target) && !Files.isRegularFile(receipt(id))) {
            val staged = Files.createTempDirectory(jobs, ".pending-")
            try {
                val job = Job(staged, filename, startMs, startMs + durationMs)
                Files.write(job.stats, bytes)
                writeState(job)
                move(staged, target)
            } finally {
                if (Files.isDirectory(staged)) deleteJob(staged)
            }
        }
        saveLocal(filename, bytes, id)
    }

    @Synchronized fun saveLocal(filename: String, bytes: ByteArray, id: String = digest(bytes)) {
        val name = Path.of(filename)
        require(name.fileName.toString() == filename && !name.isAbsolute && filename.endsWith(".json"))
        var target = archive.resolve(name)
        if (Files.isRegularFile(target)) {
            if (Files.readAllBytes(target).contentEquals(bytes)) return
            target = archive.resolve("recovered-$id.json")
        }
        atomicWrite(target) { Files.write(it, bytes) }
    }

    fun status(): String {
        val files = jobFolders()
        val delivered = filesIn(receipts).filter { it.fileName.toString().endsWith(".json") }
        var pending = 0
        var blocked = 0
        var unreadable = 0
        val reasons = mutableListOf<String>()
        for (folder in files) {
            if (Files.isRegularFile(receipt(folder.fileName.toString()))) continue
            val job = readJob(folder)
            when {
                job == null -> unreadable++
                job.blocked -> blocked++
                else -> pending++
            }
            if (reasons.size < 3 && job?.reason != null) reasons.add(job.reason)
        }
        val localReports = filesIn(archive).count { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
        val detail = if (reasons.isEmpty()) "" else " · 待处理原因 ${reasons.distinct().joinToString("、")}"
        return "本地战报 $localReports · 待上传 $pending · 已入库 ${delivered.size} · 需人工处理 $blocked · 队列损坏 $unreadable$detail"
    }

    @Synchronized fun retry(): Boolean {
        val executor = worker ?: return false
        executor.execute {
            runWorker {
                var count = 0
                for (folder in jobFolders()) {
                    val job = readJob(folder) ?: continue
                    if ((!job.blocked && job.retryAt == 0L) || Files.isRegularFile(receipt(job.id))) continue
                    writeState(job.copy(attempts = 0, retryAt = 0, blocked = false, reason = null))
                    count++
                }
                log("已重新排队 $count 场战报")
            }
        }
        return true
    }

    private fun runWorker(action: () -> Unit) {
        try {
            if (!Files.isDirectory(jobs)) return
            FileChannel.open(jobs.parent.resolve("worker.lock"), CREATE, WRITE).use { file ->
                val lock = try { file.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lock != null) lock.use { action() }
            }
            lastWorkerError = null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            val code = error.javaClass.simpleName
            if (lastWorkerError != code) log("上传队列暂时不可用（$code），将继续检查")
            lastWorkerError = code
        }
    }

    // One worker handles replay assignment, retries, and receipts in sequence.
    internal fun processNext() {
        val pending = jobFolders().mapNotNull { folder ->
            if (Files.isRegularFile(receipt(folder.fileName.toString()))) {
                deleteJob(folder)
                null
            } else readJob(folder)
        }.filter { !it.blocked && it.retryAt <= now() }
        val next = pending.minWithOrNull(compareBy<Job> { it.endMs }.thenBy { it.id }) ?: return
        var job = next
        try {
            if (!Files.isRegularFile(job.stats)) throw UploadFailure("队列中的战报文件缺失", retryable = false)
            val bytes = Files.readAllBytes(job.stats)
            if (digest(bytes) != job.id) throw UploadFailure("队列中的战报校验失败", retryable = false)
            saveLocal(job.filename, bytes, job.id)
            if (!job.replayPrepared) {
                if (job.replayName == null || !Files.isRegularFile(job.replay)) {
                    val claimed = claimedReplays().filterNot { it == job.replayKey }.toSet()
                    val candidate = findReplay(job.startMs, job.endMs, claimed)
                    job = job.copy(replayName = candidate?.path?.fileName?.toString(), replayKey = candidate?.key)
                    writeState(job)
                    if (candidate != null) {
                        atomicWrite(job.replay) { staged ->
                            Files.copy(candidate.path, staged, REPLACE_EXISTING)
                            if (candidate != ReplayCandidate.read(candidate.path)) throw IOException("Replay changed while copying")
                        }
                    }
                }
                job = job.copy(replayPrepared = true)
                writeState(job)
            }
            if (job.replayName != null && !Files.isRegularFile(job.replay)) {
                throw UploadFailure("队列中的回放文件缺失", retryable = false)
            }
            val recordId = upload(job.stats, job.replay.takeIf { job.replayName != null }, job.replayName)
            val receipt = JSONObject().put("recordId", recordId).put("filename", job.filename)
                .put("replayKey", job.replayKey).put("deliveredAt", now())
            atomicWrite(receipt(job.id)) { Files.writeString(it, receipt.toString()) }
            log("网站已入库 $recordId · ${job.filename} · 回放 ${job.replayName ?: "无"}")
        } catch (error: IOException) {
            if (Thread.currentThread().isInterrupted) return
            val attempts = (job.attempts + 1).coerceAtMost(RETRY_SECONDS.size)
            val reason = (error as? UploadFailure)?.message ?: error.javaClass.simpleName
            val blocked = error is UploadFailure && !error.retryable
            val delay = RETRY_SECONDS[attempts - 1]
            writeState(job.copy(attempts = attempts, retryAt = now() + delay * 1000, blocked = blocked, reason = reason))
            if (blocked) log("战报需人工处理 · ${job.filename} · $reason")
            else log("战报待补传 · ${job.filename} · $reason · ${delay} 秒后重试")
            return
        }
        deleteJob(job.folder)
    }

    private fun receipt(id: String) = receipts.resolve("$id.json")

    private fun claimedReplays(): Set<String> = buildSet {
        for (path in filesIn(receipts)) readJson(path)?.optString("replayKey")?.takeIf { it.isNotEmpty() }?.let(::add)
        for (folder in jobFolders()) readJob(folder)?.replayKey?.let(::add)
    }

    private fun readJob(folder: Path): Job? {
        val data = readJson(folder.resolve("state.json")) ?: return null
        return runCatching {
            Job(folder, data.getString("filename"), data.getLong("startMs"), data.getLong("endMs"),
                data.optInt("attempts").coerceIn(0, RETRY_SECONDS.size), data.optLong("retryAt"),
                data.optBoolean("blocked"), data.optString("reason").ifEmpty { null },
                data.optBoolean("replayPrepared"), data.optString("replayName").ifEmpty { null },
                data.optString("replayKey").ifEmpty { null })
        }.getOrNull()
    }

    private fun writeState(job: Job) {
        val state = JSONObject().put("filename", job.filename).put("startMs", job.startMs).put("endMs", job.endMs)
            .put("attempts", job.attempts).put("retryAt", job.retryAt).put("blocked", job.blocked)
            .put("reason", job.reason).put("replayPrepared", job.replayPrepared)
            .put("replayName", job.replayName).put("replayKey", job.replayKey)
        atomicWrite(job.state) { Files.writeString(it, state.toString()) }
    }

    private fun jobFolders() = filesIn(jobs).filter { ID.matches(it.fileName.toString()) && Files.isDirectory(it) }

    private fun deleteJob(folder: Path) {
        for (name in listOf("state.json", "replay.bin", "stats.json")) Files.deleteIfExists(folder.resolve(name))
        for (path in filesIn(folder)) {
            val name = path.fileName.toString()
            if (name.startsWith(".write-") && name.endsWith(".tmp") && Files.isRegularFile(path)) Files.deleteIfExists(path)
        }
        try { Files.deleteIfExists(folder) }
        catch (_: DirectoryNotEmptyException) { /* Keep files that were not created by the queue. */ }
    }

    companion object {
        private val ID = Regex("[0-9a-f]{64}")
        private val RETRY_SECONDS = longArrayOf(15, 45, 120, 300)

        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        private fun readJson(path: Path) = runCatching { JSONObject(Files.readString(path)) }.getOrNull()

        private fun atomicWrite(path: Path, write: (Path) -> Unit) {
            Files.createDirectories(path.parent)
            val staged = Files.createTempFile(path.parent, ".write-", ".tmp")
            try {
                write(staged)
                move(staged, path)
            } finally { Files.deleteIfExists(staged) }
        }

        private fun move(from: Path, to: Path) {
            try { Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(from, to, REPLACE_EXISTING) }
        }
    }
}

internal fun filesIn(directory: Path): List<Path> = if (!Files.isDirectory(directory)) emptyList()
else Files.list(directory).use { it.iterator().asSequence().toList() }
