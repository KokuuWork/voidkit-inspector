package org.voidkit.inspector

/** 除堆叠数外必须逐项相等，包括模组组件、能力、嵌套物品与数据类型。 */
internal object StackEvidence {
    fun sameKind(a: ByteArray?, b: ByteArray?): Boolean {
        if (a == null || b == null) return false
        if (a.contentEquals(b)) return true
        val left = Nbt.decode(a) ?: return false
        val right = Nbt.decode(b) ?: return false
        left.remove("Count")
        right.remove("Count")
        return left == right
    }

    fun allowed(id: String, bytes: ByteArray?, approved: Set<String>): Boolean {
        val tag = Nbt.decode(bytes) ?: return false
        if (tag.getString("id") != id || tag.getInt("Count") <= 0) return false
        // 无法从记录证明外部存储、绑定关系或唯一标识可复制，默认不做补物。
        if (!id.startsWith("minecraft:") && id !in approved) return false
        return tag.allKeys.all { it == "id" || it == "Count" }
    }
}
