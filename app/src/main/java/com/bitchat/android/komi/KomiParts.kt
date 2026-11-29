package com.bitchat.android.komi

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Splits Komi messages that are too long for one private mesh message, and joins them again.
 *
 * A private message's text can be at most 255 bytes (its TLV length is one byte); longer ones are dropped by the mesh
 * without a word. So a longer Komi message goes as parts: "⟦komi⟧+<id>:<index>/<count>:<piece>", each within
 * [MAX_WIRE_BYTES], and the receiver joins them once all have come (in any order).
 */
object KomiParts {
    /** What fits in one private message, with room to spare. */
    const val MAX_WIRE_BYTES = 240
    const val MAX_PARTS = 40
    private const val EXPIRE_MS = 2 * 60_000L
    const val PART_PREFIX = KomiLink.PREFIX + "+"

    /** The private messages that carry [wire] (PREFIX + JSON): itself when it fits, parts otherwise; empty when too long. */
    fun split(wire: String, id: String = UUID.randomUUID().toString().take(8)): List<String> {
        if (wire.toByteArray(Charsets.UTF_8).size <= MAX_WIRE_BYTES) return listOf(wire)
        val body = wire.removePrefix(KomiLink.PREFIX)
        // The header is at most PART_PREFIX + id + ":99/99:".
        val room = MAX_WIRE_BYTES - (PART_PREFIX + id + ":99/99:").toByteArray(Charsets.UTF_8).size
        val pieces = mutableListOf<String>()
        val piece = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < body.length) {
            val cp = body.codePointAt(i)
            val ch = String(Character.toChars(cp))
            val n = ch.toByteArray(Charsets.UTF_8).size
            if (bytes + n > room) { pieces += piece.toString(); piece.clear(); bytes = 0 }
            piece.append(ch); bytes += n
            i += Character.charCount(cp)
        }
        if (piece.isNotEmpty()) pieces += piece.toString()
        if (pieces.size > MAX_PARTS) return emptyList()
        return pieces.mapIndexed { index, p -> "$PART_PREFIX$id:$index/${pieces.size}:$p" }
    }

    private class Pending(val count: Int, val startedAt: Long) { val parts = arrayOfNulls<String>(count) }

    private val pending = ConcurrentHashMap<String, Pending>()

    /**
     * Takes one part from [peerID]. Returns the whole message (PREFIX + JSON) once every part is in, else null
     * (also for a malformed part).
     */
    fun join(peerID: String, part: String, now: Long = System.currentTimeMillis()): String? {
        if (!part.startsWith(PART_PREFIX)) return null
        val rest = part.removePrefix(PART_PREFIX)
        val head = Regex("""^([A-Za-z0-9-]{1,16}):(\d{1,2})/(\d{1,2}):""").find(rest) ?: return null
        val (id, idxS, countS) = head.destructured
        val idx = idxS.toInt()
        val count = countS.toInt()
        if (count !in 2..MAX_PARTS || idx !in 0 until count) return null
        pending.entries.removeIf { now - it.value.startedAt > EXPIRE_MS }
        val key = "$peerID|$id"
        val p = pending.getOrPut(key) { Pending(count, now) }
        if (p.count != count) return null
        synchronized(p) {
            p.parts[idx] = rest.substring(head.value.length)
            if (p.parts.any { it == null }) return null
        }
        pending.remove(key)
        return KomiLink.PREFIX + p.parts.joinToString("")
    }
}
