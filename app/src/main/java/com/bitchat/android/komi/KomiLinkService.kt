package com.bitchat.android.komi

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.security.MessageDigest

/**
 * The link Komi Phone Agent, on this phone, uses to reach Komi on the owner's other phones over KomBLE's mesh
 * ([KomiLink]). A bound service with a [Messenger]; it only answers Phone Agent, checked on every message by the
 * calling app's package and signing certificate, so other apps can't send or read Komi messages.
 *
 * Messages (what = ..., data in the Bundle):
 *  - REGISTER (replyTo): incoming Komi messages are sent to replyTo as INCOMING {peer_id, nickname, text}
 *  - NEARBY (replyTo, request_id) → NEARBY_RESULT {request_id, peers: ArrayList of "peerId\tnickname\tconnected"}
 *  - SEND {peer_id, text, request_id} (replyTo) → SEND_RESULT {request_id, error?}
 *  - JOIN {room_id, room_key, name}: joins the store's Komi room (KomiLink)
 *  - SAY {text, thread?, turn, mentions: ArrayList, meta?: JSON} (replyTo, request_id) → SEND_RESULT {request_id, error?};
 *    meta's fields travel with the message as x_<name> (a discussion's mode, phase and id); with via_name (and human),
 *    a line Komi Desktop or the owner at the computer said, relayed by this phone, shown under that name
 *  - MEMBERS (replyTo, request_id) → NEARBY_RESULT {request_id, peers: "peerId\tname\ttrue"}
 */
class KomiLinkService : Service() {
    companion object {
        private const val TAG = "KomiLinkService"
        const val REGISTER = 1
        const val NEARBY = 2
        const val NEARBY_RESULT = 3
        const val SEND = 4
        const val SEND_RESULT = 5
        const val INCOMING = 6
        const val JOIN = 7
        const val SAY = 8
        const val MEMBERS = 9

        /** Komi Phone Agent: its package and the SHA-256 of its signing certificate. */
        private const val PHONE_AGENT = "com.realmchat.phoneagent"
        private val PHONE_AGENT_CERTS = setOf("5d2049690b87d229d41d673c9dcc622aa9877d37181028b8fa78112dc29ec82a")
    }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!isPhoneAgent(msg.sendingUid)) {
                Log.w(TAG, "Refused a request from uid ${msg.sendingUid}: not Komi Phone Agent")
                return
            }
            val data = msg.data ?: Bundle()
            when (msg.what) {
                REGISTER -> {
                    val client = msg.replyTo ?: return
                    KomiLink.listener = { inc ->
                        val m = Message.obtain(null, INCOMING)
                        m.data = Bundle().apply {
                            putString("peer_id", inc.peerID)
                            putString("nickname", inc.nickname)
                            putString("text", inc.text)
                        }
                        runCatching { client.send(m) }.onFailure { KomiLink.listener = null }
                    }
                }
                NEARBY -> reply(msg, NEARBY_RESULT, Bundle().apply {
                    putString("request_id", data.getString("request_id"))
                    putStringArrayList("peers", ArrayList(KomiLink.nearby().map { "${it.peerID}\t${it.nickname.replace('\t', ' ')}\t${it.connected}" }))
                })
                JOIN -> KomiLink.join(applicationContext, data.getString("room_id").orEmpty(), data.getString("room_key").orEmpty(),
                    data.getString("name").orEmpty())
                SAY -> {
                    val meta = data.getString("meta")?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    val id = KomiLink.say(data.getString("text").orEmpty(), thread = data.getString("thread"), turn = data.getInt("turn"),
                        mentions = data.getStringArrayList("mentions").orEmpty(), meta = meta,
                        human = data.getBoolean("human", false), viaName = data.getString("via_name"))
                    reply(msg, SEND_RESULT, Bundle().apply {
                        putString("request_id", data.getString("request_id"))
                        if (id == null) putString("error", "Not in the Komi room yet: Phone Agent joins it once it's online.") else putString("id", id)
                    })
                }
                MEMBERS -> reply(msg, NEARBY_RESULT, Bundle().apply {
                    putString("request_id", data.getString("request_id"))
                    putStringArrayList("peers", ArrayList(KomiLink.members().map { "${it.peerID}\t${it.name.replace('\t', ' ')}\ttrue" }))
                })
                SEND -> {
                    val error = KomiLink.send(data.getString("peer_id").orEmpty(), data.getString("text").orEmpty())
                    reply(msg, SEND_RESULT, Bundle().apply {
                        putString("request_id", data.getString("request_id"))
                        error?.let { putString("error", it) }
                    })
                }
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        KomiLink.listener = null
        return false
    }

    private fun reply(request: Message, what: Int, data: Bundle) {
        val to = request.replyTo ?: return
        val m = Message.obtain(null, what)
        m.data = data
        runCatching { to.send(m) }
    }

    private fun isPhoneAgent(uid: Int): Boolean = runCatching {
        val pm = packageManager
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        if (PHONE_AGENT !in pkgs) return false
        val signers = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(PHONE_AGENT, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } ?: return false
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(PHONE_AGENT, PackageManager.GET_SIGNATURES).signatures ?: return false
        }
        signers.any { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } in PHONE_AGENT_CERTS
        }
    }.getOrDefault(false)
}
