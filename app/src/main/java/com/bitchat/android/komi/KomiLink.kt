package com.bitchat.android.komi

import android.content.Context
import android.util.Base64
import android.util.Log
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.mesh.BluetoothMeshService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.service.MeshServiceHolder
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.ContactIdentityResolver
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Komi over the mesh, for Komi Phone Agent on this phone (through [KomiLinkService]).
 *
 * **The Komi room**: the store's own Komi devices nearby talk to each other, each under its own name, and the owner
 * reads along and joins in KomBLE's chat ([ROOM_CHANNEL]). Every Komi device of the store gets the same room id and
 * secret key from Komers; nearby devices greet each other privately with a proof (an HMAC of the key over their own
 * Noise key, so it can't be copied to another device), and those whose proof checks out are members. A room message
 * goes privately (Noise-encrypted) to each member; it never goes to KomBLE's public broadcast.
 *
 * **Tasks**: a member (or a mutual favorite) can also hand this phone's Komi a task and get its answer.
 *
 * Every Komi message is a private mesh message whose text starts with [PREFIX]; it's handled here instead of the chat.
 */
object KomiLink {
    private const val TAG = "KomiLink"
    const val PREFIX = "⟦komi⟧"
    /** Where the owner reads and writes the room in KomBLE. */
    const val ROOM_CHANNEL = "#komi"
    /** On KomBLE's main screen's intent: open [ROOM_CHANNEL] (Phone Agent coming back after a look at the phone). */
    const val EXTRA_OPEN_ROOM = "com.komble.mesh.extra.OPEN_KOMI_ROOM"
    /** Mesh messages stay short. */
    const val MAX_TEXT = 1800
    private const val MAX_QUEUED = 30
    private const val GREET_EVERY_MS = 60_000L
    private const val GREET_AGAIN_MS = 5 * 60_000L
    private const val SESSION_WAIT_MS = 45_000L
    /** Fields of a room message Komi's own (meta) fields can't replace; those travel as x_<name>. */
    private val RESERVED = setOf("t", "room", "id", "name", "text", "human", "thread", "turn", "mentions", "local", "via_name")

    data class Peer(val peerID: String, val nickname: String, val connected: Boolean)

    /** A Komi message from a member or paired peer: who sent it, and its JSON text (after [PREFIX]). */
    data class Incoming(val peerID: String, val nickname: String, val text: String)

    data class Room(val id: String, val key: ByteArray, val name: String)

    data class Member(val peerID: String, val name: String, val seenAt: Long)

    private val _room = MutableStateFlow<Room?>(null)
    /** The room this phone is in (set by Phone Agent with the store's id and key), or null. */
    val room: StateFlow<Room?> = _room

    /** Members by Noise key hex. */
    private val members = ConcurrentHashMap<String, Member>()
    private val greeted = ConcurrentHashMap<String, Long>()
    private val seen = ConcurrentHashMap<String, Long>()
    private val queue = ArrayDeque<Incoming>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var greeter: Job? = null

    /** Phone Agent's handler, while it is connected; messages wait (a few) until it is. */
    @Volatile
    var listener: ((Incoming) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) synchronized(queue) { val q = queue.toList(); queue.clear(); q }.forEach(value)
        }

    private fun mesh(): BluetoothMeshService? = MeshServiceHolder.meshService

    // ---------------------------------------------------------------------------------------------- the room

    /** Phone Agent joins the store's room as [name]. Kept across restarts. */
    fun join(context: Context, roomId: String, keyB64: String, name: String) {
        val key = runCatching { Base64.decode(keyB64, Base64.NO_WRAP) }.getOrNull()?.takeIf { it.size >= 16 } ?: return
        val r = Room(roomId.take(32), key, name.take(40).ifBlank { "Komi" })
        context.getSharedPreferences("komi_room", Context.MODE_PRIVATE).edit()
            .putString("id", r.id).putString("key", keyB64).putString("name", r.name).apply()
        start(r)
    }

    /** At start: back into the room this phone joined before. */
    fun restore(context: Context) {
        if (_room.value != null) return
        val p = context.getSharedPreferences("komi_room", Context.MODE_PRIVATE)
        val id = p.getString("id", null) ?: return
        val key = p.getString("key", null)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() } ?: return
        start(Room(id, key, p.getString("name", null) ?: "Komi"))
    }

    private fun start(r: Room) {
        val changed = _room.value?.id != r.id
        val renamed = _room.value?.name != r.name
        _room.value = r
        if (changed) members.clear()
        // Greet everyone again now, so the others learn this phone's (new) name.
        if (changed || renamed) greeted.clear()
        greeter?.cancel()
        greeter = scope.launch {
            while (isActive) {
                runCatching { greetNearby() }
                delay(GREET_EVERY_MS)
            }
        }
    }

    /** The members nearby now. */
    fun members(): List<Member> {
        val nearby = mesh()?.getPeerNicknames()?.keys ?: emptySet()
        return members.values.filter { it.peerID in nearby }.sortedBy { it.name.lowercase() }
    }

    /**
     * Says [text] in the room as [name] (this phone's Komi, or the owner with [human]), to every member nearby, and shows
     * it in [ROOM_CHANNEL]. Returns the message id, or null when this phone isn't in a room.
     */
    fun say(
        text: String, name: String? = null, human: Boolean = false, thread: String? = null, turn: Int = 0,
        mentions: List<String> = emptyList(),
        /** Komi's own fields for a discussion (mode, phase, discussion id...), passed along as they are. */
        meta: JSONObject? = null,
        /**
         * Said by Komi Desktop (or the owner at the computer), carried into the mesh by this phone (Phone Agent's room
         * bridge): shown under that name, as relayed by this phone.
         */
        viaName: String? = null,
    ): String? {
        val r = _room.value ?: return null
        val id = UUID.randomUUID().toString().take(12)
        val msg = JSONObject().put("t", "say").put("room", r.id).put("id", id).put("name", name ?: r.name)
            .put("text", text.take(MAX_TEXT)).put("human", human).put("thread", thread ?: id).put("turn", turn)
            .put("mentions", JSONArray(mentions))
        meta?.let { m -> m.keys().forEach { k -> if (k !in RESERVED) msg.put("x_$k", m.get(k)) } }
        val via = viaName?.trim()?.take(40)?.ifBlank { null }
        via?.let { msg.put("via_name", it) }
        seen[id] = System.currentTimeMillis()
        for (m in members()) sendRaw(m.peerID, msg.toString())
        // Only the owner's own lines show as theirs; this phone's Komi shows under its own name, like the others; a
        // relayed line under the computer's name.
        show(via ?: msg.optString("name"), text, mine = human && via == null)
        // The owner typing in #komi on this phone talks to this phone's Komi too, not only the others.
        if (human && via == null) deliver(Incoming(mesh()?.myPeerID ?: "", msg.optString("name"), JSONObject(msg.toString()).put("local", true).toString()))
        return id
    }

    private fun greetNearby() {
        val r = _room.value ?: return
        val m = mesh() ?: return
        val now = System.currentTimeMillis()
        for (peerID in m.getPeerNicknames().keys) {
            val key = m.getPeerInfo(peerID)?.noisePublicKey ?: continue
            val hex = ContactIdentityResolver.noiseKeyHex(key)
            if (now - (greeted[hex] ?: 0) < GREET_AGAIN_MS) continue
            greet(peerID, hex, r)
        }
    }

    private fun greet(peerID: String, peerKeyHex: String, r: Room) {
        val myKey = mesh()?.getStaticNoisePublicKey() ?: return
        greeted[peerKeyHex] = System.currentTimeMillis()
        sendRaw(peerID, JSONObject().put("t", "hello").put("room", r.id).put("name", r.name)
            .put("proof", proof(r, ContactIdentityResolver.noiseKeyHex(myKey))).toString())
    }

    /** Proves holding the room key, bound to one device's Noise key. */
    internal fun proof(r: Room, noiseKeyHex: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(r.key, "HmacSHA256"))
        return Base64.encodeToString(mac.doFinal("komi-room|${r.id}|$noiseKeyHex".toByteArray()), Base64.NO_WRAP)
    }

    private fun show(name: String, text: String, mine: Boolean) {
        val m = mesh()
        runCatching {
            AppStateStore.addChannelMessage(ROOM_CHANNEL, BitchatMessage(
                sender = name, content = text, timestamp = Date(), isRelay = false,
                senderPeerID = if (mine) m?.myPeerID else null, channel = ROOM_CHANNEL,
            ))
        }
    }

    /**
     * The owner typing on another phone, as #komi shows it: "Owner-3fa1" for the phone whose Komi is "Komi-Pixel-3fa1".
     * Short, since KomBLE cuts names after 15 characters, and never the Komi's own name, so it doesn't look like Komi.
     */
    internal fun ownerLabel(komiName: String): String {
        val tag = komiName.substringAfterLast('-', "").takeIf { it.isNotEmpty() && it != komiName && it.length <= 6 }
        return if (tag != null) "Owner-$tag" else "Owner"
    }

    /** A line from KomBLE itself in [ROOM_CHANNEL] (who joined). */
    private fun showNotice(text: String) {
        runCatching {
            AppStateStore.addChannelMessage(ROOM_CHANNEL, BitchatMessage(
                sender = "system", content = text, timestamp = Date(), isRelay = false, channel = ROOM_CHANNEL,
            ))
        }
    }

    // ---------------------------------------------------------------------------------------------- incoming

    /**
     * Called for every message the mesh delivers. True when it was a Komi message (handled here, kept out of the
     * chat), false for everything else.
     */
    fun consume(message: BitchatMessage): Boolean {
        if (!message.isPrivate || !message.content.startsWith(PREFIX)) return false
        if (seen.putIfAbsent(message.id, System.currentTimeMillis()) != null) return true
        trim(seen)
        val peerID = message.senderPeerID ?: return true
        // A long Komi message comes in parts (KomiParts); it's handled once all are in.
        val content = if (message.content.startsWith(KomiParts.PART_PREFIX)) {
            KomiParts.join(peerID, message.content) ?: return true
        } else message.content
        val o = runCatching { JSONObject(content.removePrefix(PREFIX)) }.getOrNull() ?: return true
        val peerKey = mesh()?.getPeerInfo(peerID)?.noisePublicKey
        val peerHex = peerKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
        when (o.optString("t")) {
            "hello" -> {
                val r = _room.value ?: return true
                if (peerHex == null || o.optString("room") != r.id) return true
                if (!java.security.MessageDigest.isEqual(proof(r, peerHex).toByteArray(), o.optString("proof").toByteArray())) {
                    Log.w(TAG, "A greeting for this room from $peerID didn't prove the key")
                    return true
                }
                val known = members.containsKey(peerHex)
                val name = o.optString("name").take(40).ifBlank { message.sender }
                members[peerHex] = Member(peerID, name, System.currentTimeMillis())
                if (!known) showNotice("$name is in the Komi room")
                // Greet back once, so both know each other.
                if (!known || System.currentTimeMillis() - (greeted[peerHex] ?: 0) > GREET_AGAIN_MS) greet(peerID, peerHex, r)
            }
            "say" -> {
                val r = _room.value ?: return true
                if (o.optString("room") != r.id || peerHex == null || !members.containsKey(peerHex)) return true
                val id = o.optString("id")
                if (id.isEmpty() || seen.putIfAbsent("say:$id", System.currentTimeMillis()) != null) return true
                // The name shown is the member's own (from its greeting), so another member can't speak as it.
                val name = members[peerHex]?.name ?: message.sender
                val text = o.optString("text").take(MAX_TEXT)
                // Relayed from Komi Desktop by this member: shown under the computer's name.
                val via = o.optString("via_name").trim().take(40).ifBlank { null }
                show(via ?: if (o.optBoolean("human")) ownerLabel(name) else name, text, mine = false)
                deliver(Incoming(peerID, name, o.put("name", name).toString()))
            }
            "task", "answer" -> {
                if (!isTrusted(peerID, peerHex)) {
                    Log.w(TAG, "Dropped a Komi task from $peerID: not in the room, not a mutual favorite")
                    return true
                }
                deliver(Incoming(peerID, nickname(peerID) ?: message.sender, o.toString()))
            }
        }
        return true
    }

    private fun deliver(incoming: Incoming) {
        val l = listener
        if (l != null) {
            runCatching { l(incoming) }.onFailure { Log.w(TAG, "Phone Agent didn't take it: ${it.message}") }
        } else {
            synchronized(queue) {
                if (queue.size >= MAX_QUEUED) queue.removeFirst()
                queue.addLast(incoming)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------- tasks

    /** The devices this phone's Komi can hand a task to now: room members, and paired phones (mutual favorites). */
    fun nearby(): List<Peer> {
        val m = mesh() ?: return emptyList()
        return m.getPeerNicknames().mapNotNull { (id, nick) ->
            val hex = m.getPeerInfo(id)?.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
            if (!isTrusted(id, hex)) null
            else Peer(id, hex?.let { members[it]?.name } ?: nick, m.getPeerInfo(id)?.isConnected == true)
        }.sortedBy { it.nickname.lowercase() }
    }

    /** Sends a Komi message (task or answer JSON) to [peerID], a room member or paired phone. Returns why not, or null. */
    fun send(peerID: String, text: String): String? {
        val hex = mesh()?.getPeerInfo(peerID)?.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
        if (!isTrusted(peerID, hex)) return "That device isn't one of this store's Komi devices nearby."
        return sendRaw(peerID, text)
    }

    private fun sendRaw(peerID: String, text: String): String? {
        val m = mesh() ?: return "KomBLE's mesh isn't running. Open KomBLE."
        // A private message holds at most 255 bytes: longer Komi messages go in parts.
        val wires = KomiParts.split(PREFIX + text).ifEmpty { return "That message is too long for the mesh." }
        if (!m.hasEstablishedSession(peerID)) {
            // The mesh drops a private message until the two phones finished their Noise handshake: hold it until then.
            val q = waitingForSession.getOrPut(peerID) { ArrayDeque() }
            synchronized(q) {
                wires.forEach { q.addLast(it) }
                while (q.size > MAX_QUEUED * 4) q.removeFirst()
            }
            runCatching { m.initiateNoiseHandshake(peerID) }
            if (sessionWaiters.putIfAbsent(peerID, true) == null) scope.launch { sendWhenReady(peerID) }
            return null
        }
        return runCatching { wires.forEach { m.sendPrivateMessage(it, peerID, nickname(peerID) ?: peerID) }; null }
            .getOrElse { "The mesh couldn't send it: ${it.message}" }
    }

    private val waitingForSession = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val sessionWaiters = ConcurrentHashMap<String, Boolean>()

    /** Sends what waits for [peerID] once its session is up; gives up after [SESSION_WAIT_MS]. */
    private suspend fun sendWhenReady(peerID: String) {
        try {
            val until = System.currentTimeMillis() + SESSION_WAIT_MS
            var asked = System.currentTimeMillis()
            while (System.currentTimeMillis() < until) {
                val m = mesh() ?: break
                if (m.hasEstablishedSession(peerID)) {
                    val q = waitingForSession.remove(peerID) ?: return
                    val texts = synchronized(q) { q.toList() }
                    for (t in texts) runCatching { m.sendPrivateMessage(t, peerID, nickname(peerID) ?: peerID) }
                    return
                }
                if (System.currentTimeMillis() - asked > 10_000L) {
                    runCatching { m.initiateNoiseHandshake(peerID) }
                    asked = System.currentTimeMillis()
                }
                delay(500)
            }
            waitingForSession.remove(peerID)
            Log.w(TAG, "No secure session with $peerID in time: Komi messages to it were dropped")
        } finally {
            sessionWaiters.remove(peerID)
            // Something queued after the last check: try again.
            if (waitingForSession[peerID]?.isNotEmpty() == true && sessionWaiters.putIfAbsent(peerID, true) == null) {
                scope.launch { sendWhenReady(peerID) }
            }
        }
    }

    private fun nickname(peerID: String): String? = mesh()?.getPeerNicknames()?.get(peerID)

    /** A room member, or both phones favorited each other in KomBLE. */
    private fun isTrusted(peerID: String, peerHex: String?): Boolean {
        if (peerHex != null && members.containsKey(peerHex)) return true
        val key = mesh()?.getPeerInfo(peerID)?.noisePublicKey
        val rel = if (key != null) FavoritesPersistenceService.shared.getFavoriteStatus(key)
        else FavoritesPersistenceService.shared.getFavoriteStatus(peerID)
        return rel?.isMutual == true
    }

    private fun trim(map: ConcurrentHashMap<String, Long>) {
        if (map.size > 1000) map.entries.sortedBy { it.value }.take(500).forEach { map.remove(it.key) }
    }
}
