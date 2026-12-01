package rw.matchstats

import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Stable match attribution within one set of servers. Never used as admission proof. */
internal class RatingIdentity private constructor(private val secret: SecretKeySpec) {
    fun idFor(clientId: String): String? {
        val normalized = normalizeClientId(clientId) ?: return null
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(secret)
        val digest = mac.doFinal("rwrk:matchstats:rating:v1\u0000$normalized".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("", prefix = "rp_") { "%02x".format(it) }
    }

    companion object {
        const val KEY_FILENAME = "rating-identity.key"
        private const val ALGORITHM = "HmacSHA256"
        private const val KEY_BYTES = 32
        private val hex = Regex("[a-f0-9]{16,128}")
        private val uuid = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

        fun normalizeClientId(value: String): String? {
            val text = value.trim().lowercase(Locale.ROOT)
            val normalized = when {
                hex.matches(text) -> text
                uuid.matches(text) -> text.replace("-", "")
                else -> return null
            }
            return normalized.takeIf { id -> id.any { it != '0' } }
        }

        fun ambiguousClients(players: List<Pair<Int, String>>): Set<String> =
            players.mapNotNull { (slot, id) -> normalizeClientId(id)?.let { it to slot } }
                .distinct().groupingBy { it.first }.eachCount()
                .filterValues { it > 1 }.keys

        @Synchronized fun open(path: Path): RatingIdentity {
            val target = path.toAbsolutePath().normalize()
            val parent = target.parent
            Files.createDirectories(parent)
            val key = FileChannel.open(parent.resolve(".rating-identity.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    if (Files.notExists(target)) createKey(target)
                    require(Files.size(target) == KEY_BYTES.toLong()) { "Invalid rating identity key size" }
                    Files.readAllBytes(target).also { bytes ->
                        require(bytes.size == KEY_BYTES && bytes.any { it != 0.toByte() }) { "Invalid rating identity key" }
                    }
                }
            }
            return RatingIdentity(SecretKeySpec(key, ALGORITHM))
        }

        private fun createKey(target: Path) {
            val parent = target.parent
            val staged = if (Files.getFileStore(parent).supportsFileAttributeView("posix")) {
                val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                Files.createTempFile(parent, ".rating-", ".key", ownerOnly)
            } else Files.createTempFile(parent, ".rating-", ".key")
            try {
                val bytes = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
                Files.write(staged, bytes)
                FileChannel.open(staged, WRITE).use { it.force(true) }
                try { Files.move(staged, target, ATOMIC_MOVE) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(staged, target) }
            } finally { Files.deleteIfExists(staged) }
        }
    }
}
