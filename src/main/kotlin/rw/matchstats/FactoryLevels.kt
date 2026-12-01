package rw.matchstats

internal object FactoryLevels {
    private val engineClasses = mapOf(
        "landFactory" to "com.corrodinggames.rts.game.units.d.m",
        "airFactory" to "com.corrodinggames.rts.game.units.d.a"
    )

    val baseTypes: Set<String> get() = engineClasses.keys

    // Both native factories retain their type after upgrading. Their V() reports the completed level.
    fun read(unit: Any, type: String): Int? {
        val expected = engineClasses[type] ?: return null
        val engineClass = generateSequence(unit.javaClass as Class<*>) { it.superclass }
            .firstOrNull { it.name == expected } ?: return null
        return try {
            val getter = engineClass.getMethod("V")
            if (getter.returnType != Int::class.javaPrimitiveType) null
            else (getter.invoke(unit) as Int).takeIf { it == 1 || it == 2 }
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun key(type: String, level: Int?): String =
        if (level == 2 && type in baseTypes) "${type}T2" else type
}
