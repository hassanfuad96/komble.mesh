package com.bitchat.android.komi

import android.util.Log
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.mesh.BluetoothMeshService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.service.MeshServiceHolder
import java.util.concurrent.ConcurrentHashMap

/**
 * Komi over the mesh: lets Komi Phone Agent, on this phone, send short messages (tasks, questions, answers) to Komi on
 * the owner's other phones nearby, through KomBLE's Bluetooth mesh, even with no internet.
 *
 * A Komi message is a private mesh message (Noise-encrypted to that one peer) whose text starts with [PREFIX]. It is
 * routed here instead of the chat, and only accepted from peers that are *mutual favorites* (both phones favorited
 * each other in KomBLE: that's how the owner pairs their own devices); anything else with the prefix is dropped.
 * Phone Agent talks to this through [KomiLinkService], which only answers Phone Agent.
 */
object KomiLink {
    private const val TAG = "KomiLink"
    const val PREFIX = "⟦komi⟧"
    /** Mesh messages stay short: longer text is cut (an answer says so). */
    const val MAX_TEXT = 1800
    private const val MAX_QUEUED = 20

    data class Peer(val peerID: String, val nickname: String, val connected: Boolean)

    /** A Komi message from a paired peer: who sent it, and its text (after [PREFIX]). */
    data class Incoming(val peerID: String, val nickname: String, val text: String)

    /** Phone Agent's handler, while it is connected; messages wait (a few) until it is. */
    @Volatile
    var listener: ((Incoming) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) synchronized(queue) { val q = queue.toList(); queue.clear(); q }.forEach(value)
        }

    private val queue = ArrayDeque<Incoming>()
    private val seen = ConcurrentHashMap<String, Long>()

    private fun mesh(): BluetoothMeshService? = MeshServiceHolder.meshService

    /**
     * Called for every message the mesh delivers. True when it was a Komi message (handled here, kept out of the
     * chat), false for everything else.
     */
    fun consume(message: BitchatMessage): Boolean {
        if (!message.isPrivate || !message.content.startsWith(PREFIX)) return false
        if (seen.putIfAbsent(message.id, System.currentTimeMillis()) != null) return true
        if (seen.size > 500) seen.entries.sortedBy { it.value }.take(250).forEach { seen.remove(it.key) }
        val peerID = message.senderPeerID ?: return true
        if (!isPaired(peerID)) {
            Log.w(TAG, "Dropped a Komi message from $peerID: not a mutual favorite")
            return true
        }
        val incoming = Incoming(peerID, nickname(peerID) ?: message.sender, message.content.removePrefix(PREFIX))
        val l = listener
        if (l != null) {
            runCatching { l(incoming) }.onFailure { Log.w(TAG, "Phone Agent didn't take it: ${it.message}") }
        } else {
            synchronized(queue) {
                if (queue.size >= MAX_QUEUED) queue.removeFirst()
                queue.addLast(incoming)
            }
        }
        return true
    }

    /** The owner's paired devices (mutual favorites) the mesh can reach now. */
    fun nearby(): List<Peer> {
        val m = mesh() ?: return emptyList()
        return m.getPeerNicknames().mapNotNull { (id, nick) ->
            if (!isPaired(id)) null else Peer(id, nick, m.getPeerInfo(id)?.isConnected == true)
        }.sortedBy { it.nickname.lowercase() }
    }

    /** Sends [text] to [peerID], a paired device. Returns why it couldn't, or null. */
    fun send(peerID: String, text: String): String? {
        val m = mesh() ?: return "KomBLE's mesh isn't running. Open KomBLE."
        if (!isPaired(peerID)) return "That device isn't paired: favorite each other in KomBLE first."
        val nick = nickname(peerID) ?: peerID
        return runCatching {
            m.sendPrivateMessage(PREFIX + text.take(MAX_TEXT), peerID, nick)
            null
        }.getOrElse { "The mesh couldn't send it: ${it.message}" }
    }

    private fun nickname(peerID: String): String? = mesh()?.getPeerNicknames()?.get(peerID)

    /** Both phones favorited each other in KomBLE: the owner's own devices. */
    internal fun isPaired(peerID: String): Boolean {
        val key = mesh()?.getPeerInfo(peerID)?.noisePublicKey
        val rel = if (key != null) FavoritesPersistenceService.shared.getFavoriteStatus(key)
        else FavoritesPersistenceService.shared.getFavoriteStatus(peerID)
        return rel?.isMutual == true
    }
}
