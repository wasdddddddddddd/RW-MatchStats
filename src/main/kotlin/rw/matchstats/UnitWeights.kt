package rw.matchstats

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

internal class UnitWeights private constructor(private val values: Map<String, Pair<BigDecimal, BigDecimal>>) {
    fun get(type: String, level: Int? = null): Pair<BigDecimal, BigDecimal>? {
        val upgrade = FactoryLevels.key(type, 2)
        // Unrecognized engine levels cannot safely use a different level's configured weight.
        if (type != upgrade && level == null && values.containsKey(upgrade)) return null
        return values[FactoryLevels.key(type, level)] ?: values[type]
    }
    companion object {
        fun load(file: Path): UnitWeights = if (Files.exists(file)) parse(Files.readString(file)) else UnitWeights(emptyMap())
        fun parse(text: String): UnitWeights {
            val rows = csv(text.removePrefix("\uFEFF"))
            if (rows.isEmpty()) return UnitWeights(emptyMap())
            val header = rows.first().map { it.trim() }
            val id = header.indexOf("unitType"); val k = header.indexOf("killWeight"); val l = header.indexOf("lossWeight")
            require(id >= 0 && k >= 0 && l >= 0) { "Expected unitType,killWeight,lossWeight" }
            val values = linkedMapOf<String, Pair<BigDecimal, BigDecimal>>()
            val seen = hashSetOf<String>()
            for (row in rows.drop(1)) {
                if (row.all { it.isBlank() }) continue
                val type = row.getOrElse(id) { "" }.trim()
                require(type.isNotEmpty() && seen.add(type)) { "Empty or duplicate unitType: $type" }
                fun number(index: Int): BigDecimal? {
                    val value = row.getOrElse(index) { "" }.trim()
                    if (value.isEmpty()) return null
                    val n = value.toBigDecimalOrNull()
                    require(n != null && n >= BigDecimal.ZERO && n <= BigDecimal("1000000000") && n.scale() <= 6) { "Invalid weight: $type" }
                    return n
                }
                val kill = number(k); val loss = number(l)
                if (kill != null || loss != null) values[type] = (kill ?: loss!!) to (loss ?: kill!!)
            }
            return UnitWeights(values)
        }
        private fun csv(text: String): List<List<String>> {
            val rows = mutableListOf<List<String>>(); val row = mutableListOf<String>(); val cell = StringBuilder()
            var quoted = false; var i = 0
            while (i < text.length) {
                val c = text[i++]
                when {
                    c == '"' && quoted && i < text.length && text[i] == '"' -> { cell.append('"'); i++ }
                    c == '"' -> quoted = !quoted
                    c == ',' && !quoted -> { row.add(cell.toString()); cell.setLength(0) }
                    (c == '\r' || c == '\n') && !quoted -> {
                        if (c == '\r' && i < text.length && text[i] == '\n') i++
                        row.add(cell.toString()); cell.setLength(0); rows.add(row.toList()); row.clear()
                    }
                    else -> cell.append(c)
                }
            }
            require(!quoted) { "Unclosed CSV quote" }
            if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row.toList()) }
            return rows
        }
    }
}
