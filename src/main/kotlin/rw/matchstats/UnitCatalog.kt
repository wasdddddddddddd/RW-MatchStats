package rw.matchstats

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

internal object UnitCatalog {
    /** ar.ae is the engine registry, including the currently loaded custom/mod types. */
    fun capture(loader: ClassLoader): Map<String, String> {
        val registry = Class.forName("com.corrodinggames.rts.game.units.ar", false, loader).getField("ae").get(null) as Iterable<*>
        val rows = linkedMapOf<String, String>()
        for (type in registry) {
            if (type == null) continue
            val id = type.javaClass.getMethod("i").apply { isAccessible = true }.invoke(type) as String
            val name = runCatching { type.javaClass.getMethod("e").apply { isAccessible = true }.invoke(type) as String }.getOrDefault(id)
            rows[id] = name
        }
        require(rows.isNotEmpty()) { "empty-engine-unit-registry" }
        for (id in FactoryLevels.baseTypes) {
            rows[id]?.let { name -> rows.putIfAbsent(FactoryLevels.key(id, 2), "$name (T2)") }
        }
        return rows
    }

    fun write(directory: Path, rows: Map<String, String>) {
        val csv = "\uFEFFunitType,displayName,killWeight,lossWeight\r\n" + rows.toSortedMap().entries.joinToString("\r\n", postfix="\r\n") {
            quote(it.key) + "," + quote(it.value) + ",,"
        }
        Files.createDirectories(directory)
        val catalog = directory.resolve("unit-catalog.csv")
        if (!Files.isRegularFile(catalog) || Files.readString(catalog) != csv) {
            val staged = Files.createTempFile(directory, ".unit-catalog-", ".tmp")
            try {
                Files.writeString(staged, csv)
                try { Files.move(staged, catalog, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(staged, catalog, StandardCopyOption.REPLACE_EXISTING) }
            } finally { Files.deleteIfExists(staged) }
        }
        // User edits are never overwritten; current runtime inventory is a separate file.
        try { Files.writeString(directory.resolve("单位权重.csv"), csv, CREATE_NEW, WRITE) }
        catch (_: FileAlreadyExistsException) { /* An operator may have supplied a weights file. */ }
    }
    private fun quote(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
}
