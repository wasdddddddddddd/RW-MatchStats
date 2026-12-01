package rw.matchstats

import net.rwhps.server.util.log.Log
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 服务端内部 API 兼容层（反射双签名，适配 CNKD NEXT 2.2.5）：
 * - PlayerHess.sendSystemMessage：旧服务端为 (String)；2.2.5 起为 (String, SystemMessageTextMode)
 * - AbstractGameFunction.suspendMainThreadOperations：旧服务端返回 void；2.2.5 起返回 boolean（方法描述符改变）
 *
 * 编译期仅引用旧签名（对齐本地 RW-HPS SDK），运行时反射探测实际签名后调用，
 * 新旧两代服务端均可运行，避免 NoSuchMethodError。
 */
internal object ServerCompat {

    /** 按接收者类缓存解析结果：发送方法 + 第二参数实例（旧签名为 null） */
    private val sendCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Pair<Method?, Any?>>()
    private val gameDispatch = object : ClassValue<Method>() {
        override fun computeValue(type: Class<*>): Method =
            type.getMethod("suspendMainThreadOperations", Runnable::class.java)
    }

    /** 双签名兼容发系统消息：优先 2.2.5 新签名，回退旧签名；任何失败只记日志不抛出，不中断业务 */
    fun sendSystemMessage(player: Any, text: String) = send(player, text, multiline = false)

    fun sendSystemLines(player: Any, lines: List<String>) = send(player, lines.joinToString("\n"), multiline = true)

    private fun send(player: Any, text: String, multiline: Boolean) {
        try {
            val cls = player.javaClass
            val (m, mode) = sendCache.getOrPut(cls) { resolveSend(cls) }
            when {
                m != null && mode != null -> {
                    val layout = if (multiline) mode.javaClass.enumConstants
                        ?.firstOrNull { (it as? Enum<*>)?.name == "CONFIG_NOTICE" } else null
                    m.invoke(player, if (multiline && layout == null) text.replace("\n", " | ") else text, layout ?: mode)
                }
                m != null -> m.invoke(player, if (multiline) text.replace("\n", " | ") else text)
                else -> Log.error("[ServerCompat] 未找到 sendSystemMessage 可用签名：${cls.name}")
            }
        } catch (e: Throwable) {
            Log.error("[ServerCompat] sendSystemMessage 调用失败：${e.message}")
        }
    }

    /** Older hosts return void; newer hosts report when the action was rejected. */
    fun suspendMainThreadOperations(gameFunction: Any, r: Runnable): Boolean =
        gameDispatch.get(gameFunction.javaClass).invoke(gameFunction, r) as? Boolean ?: true

    private fun resolveSend(cls: Class<*>): Pair<Method?, Any?> {
        val methods = cls.methods
        // 新签名优先：sendSystemMessage(String, X) 且 X 可取得实例
        val two = methods.firstOrNull {
            it.name == "sendSystemMessage" && it.parameterCount == 2 &&
                it.parameterTypes[0] == String::class.java
        }
        if (two != null) {
            val mode = instanceFor(two.parameterTypes[1])
            if (mode != null) return two to mode
        }
        // 旧签名：sendSystemMessage(String)
        val one = methods.firstOrNull {
            it.name == "sendSystemMessage" && it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        }
        return one to null
    }

    /** SystemMessageTextMode 实例探测：枚举取首值 → Kotlin object 的同类型静态字段（含 INSTANCE） */
    private fun instanceFor(modeClass: Class<*>): Any? = try {
        modeClass.enumConstants?.firstOrNull()
            ?: modeClass.declaredFields.firstOrNull { f ->
                Modifier.isStatic(f.modifiers) && f.type == modeClass
            }?.let { f ->
                f.isAccessible = true
                f.get(null)
            }
    } catch (e: Throwable) {
        null
    }
}
