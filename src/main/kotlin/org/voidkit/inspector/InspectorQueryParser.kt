package org.voidkit.inspector

/** 所有入口先验证完整条件，再创建 QuerySpec。null 只表示调用方确实没传该条件。 */
internal object InspectorQueryParser {
    data class Center(val world: String, val x: Int, val y: Int, val z: Int)

    private val whitespace = Regex("\\s+")
    private val resource = Regex("[a-z0-9_.-]+:[a-z0-9_./-]+")
    private val webKeys = setOf("world", "x", "y", "z", "r", "actor", "action", "material", "limit", "token")

    private fun id(value: String): String {
        val name = when (value) {
            "石头" -> "minecraft:stone"
            else -> if (':' in value) value.lowercase() else "minecraft:" + value.lowercase()
        }
        require(resource.matches(name)) { "请使用注册 ID，例如 minecraft:stone" }
        return name
    }

    private fun action(value: String): Int = when (value.lowercase()) {
        "place", "放置" -> Actions.PLACE
        "break", "destroy", "破坏" -> Actions.BREAK
        "before", "变化前" -> Actions.STATE_BEFORE
        "after", "变化后" -> Actions.STATE_AFTER
        "open", "打开", "开箱" -> Actions.OPEN
        "put", "放入" -> Actions.CONTAINER_PUT
        "take", "取出" -> Actions.CONTAINER_TAKE
        "kill", "击杀" -> Actions.KILL
        "drop", "丢出" -> Actions.DROP
        "pickup", "捡起" -> Actions.PICKUP
        "fire", "点火", "lava", "岩浆" -> Actions.PLACE_FIRE
        "rollback", "回滚" -> Actions.ROLLBACK
        else -> value.toIntOrNull()?.takeIf { it in Actions.NAMES }
            ?: throw IllegalArgumentException("未知动作，请使用 open、place、break、put、take 等有效动作")
    }

    private fun number(value: String, range: IntRange, key: String): Int =
        value.toIntOrNull()?.takeIf { it in range }
            ?: throw IllegalArgumentException("$key 应为 $range 范围内的整数")

    private fun parseFields(args: String, rollback: Boolean): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        for (token in args.trim().split(whitespace)) {
            if (token == "--text" || token == "--restore-items") {
                require(token == (if (rollback) "--restore-items" else "--text")) { "此处不支持 $token" }
                require(fields.put(token, token) == null) { "重复选项 $token" }
                continue
            }
            val raw = token.substringBefore(':').lowercase()
            val key = when (raw) {
                "u", "user", "player" -> "actor"
                "t", "time" -> "time"
                "r", "radius" -> "r"
                "a", "action" -> "action"
                "b", "i", "m", "material", "block", "item" -> "material"
                "p", "size", "limit" -> "limit"
                "w", "world" -> "world"
                "x", "y", "z" -> raw
                else -> throw IllegalArgumentException("未知参数 $token")
            }
            require(!rollback || key in setOf("actor", "time", "r", "action", "material")) {
                "回滚不支持 $raw，仅允许 u、t、r、a、b 和 --restore-items"
            }
            val value = token.substringAfter(':', "")
            require(value.isNotBlank() && fields.put(key, value) == null) { "参数 $raw 为空或重复" }
        }
        return fields
    }

    data class Command(val spec: InspectorDb.QuerySpec, val text: Boolean)

    fun command(args: String, center: Center?, rollbackRadius: Int? = null): Command {
        val rollback = rollbackRadius != null
        val fields = parseFields(args, rollback)
        val explicit = fields.keys.any { it in setOf("world", "x", "y", "z") }
        require(center != null || explicit) { "控制台示例：/inspect lookup world:minecraft:overworld x:0 y:64 z:0 r:10 --text" }
        val spec = spec(fields, if (explicit) null else center, web = false, rollback = rollback)
        if (rollbackRadius != null) {
            require(center != null && spec.actor != null && spec.since != null) { "回滚必须指定 u:玩家 和 t:时间窗，并先用相同参数 preview" }
            require(requireNotNull(spec.radius) <= rollbackRadius) { "半径超过回滚上限 $rollbackRadius" }
            require(spec.action == null || spec.action == Actions.PLACE || spec.action == Actions.BREAK ||
                spec.action == Actions.CONTAINER_TAKE) { "仅支持回滚 place、break 或单独补物 take" }
            require(("--restore-items" in fields) == (spec.action == Actions.CONTAINER_TAKE)) {
                "补物须单独指定 a:take --restore-items 并核对取走者背包"
            }
        }
        return Command(spec, center == null || "--text" in fields)
    }

    fun web(fields: Map<String, String>): InspectorDb.QuerySpec {
        require(fields.keys.all { it in webKeys }) { "未知查询参数" }
        return spec(fields, null, web = true, rollback = false)
    }

    private fun spec(f: Map<String, String>, center: Center?, web: Boolean, rollback: Boolean): InspectorDb.QuerySpec {
        val spatial = !web || f.keys.any { it in setOf("x", "y", "z", "r") }
        val world = center?.world ?: f["world"]?.also { require(resource.matches(it)) { "维度应为完整 ID，如 minecraft:overworld" } }
        fun coordinate(key: String) = f[key]?.let { number(it, -30000000..30000000, key) }
        val x = center?.x ?: coordinate("x")
        val y = center?.y ?: coordinate("y")
        val z = center?.z ?: coordinate("z")
        require(!spatial || (world != null && x != null && y != null && z != null)) { "请同时指定 world、x、y、z" }
        val actor = f["actor"]?.also { require(it.isNotBlank() && it == it.trim()) { "玩家名无效" } }
        val radius = f["r"]?.let { number(it, if (web) 0..200 else 1..200, "r") } ?: if (web) null else 10
        val limit = f["limit"]?.let { number(it, if (web) 1..500 else 1..100, "limit") }
        return InspectorDb.QuerySpec(
            world = world, x = x, y = y, z = z, radius = radius, actor = actor,
            action = f["action"]?.let(::action), material = f["material"]?.let(::id),
            since = f["time"]?.let { System.currentTimeMillis() - duration(it) },
            limit = limit ?: when { rollback -> 500; web -> 20; else -> 10 },
        )
    }

    fun chainWindow(filters: String, defaultMs: Long): Long {
        if (filters.isBlank()) return defaultMs
        val token = filters.trim()
        require(token.substringBefore(':').lowercase() in setOf("t", "time") && ':' in token) { "操作链只支持 t:时间窗" }
        return duration(token.substringAfter(':'))
    }

    private fun duration(s: String): Long = runCatching {
        var total = 0L
        var digits = 0
        var n = 0L
        for (c in s.lowercase()) {
            if (c in '0'..'9') {
                n = Math.addExact(Math.multiplyExact(n,10L),(c-'0').toLong())
                digits++
            } else {
                require(digits > 0)
                val unit = when (c) {
                    's' -> 1000L
                    'm' -> 60000L
                    'h' -> 3600000L
                    'd' -> 86400000L
                    else -> error("时间单位无效")
                }
                total = Math.addExact(total,Math.multiplyExact(n,unit))
                n = 0
                digits = 0
            }
        }
        Math.addExact(total,Math.multiplyExact(n,1000L)).takeIf { it in 1..System.currentTimeMillis() }
    }.getOrNull() ?: throw IllegalArgumentException("时间窗无效，例如 t:1h30m")
}
