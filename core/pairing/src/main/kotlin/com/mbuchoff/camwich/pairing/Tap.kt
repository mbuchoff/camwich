package com.mbuchoff.camwich.pairing

import com.mbuchoff.camwich.protocol.Wire
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

enum class Role(val wire: String) {
    CAMERA("camera"),
    REMOTE("remote");

    fun other() = if (this == CAMERA) REMOTE else CAMERA

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.wire == value }
    }
}

class Phone(val id: String, val name: String, val key: String) {
    fun copy(id: String = this.id, name: String = this.name, key: String = this.key) = Phone(id, name, key)

    fun hello(pair: Pairing?) = JSONObject()
        .put("v", Tap.VERSION)
        .put("phone", id)
        .put("name", Tap.shortName(name))
        .put("pair", pair?.id.orEmpty())
        .put("role", pair?.role?.wire.orEmpty())
}

class Pairing(
    val id: String,
    val peer: Phone,
    val network: String,
    val password: String,
    val host: Boolean,
    val role: Role,
    val swaps: Long = 0
) {
    // Swap keeps the Wi-Fi Direct host fixed so the existing TLS connection stays up.
    fun withRole(role: Role, swaps: Long) = Pairing(id, peer, network, password, host, role, swaps)

    /** Shared on both phones. Credentials and display names are excluded. */
    fun diagnosticFingerprint(local: Phone): String {
        val owner = if (host) local else peer
        val joiner = if (host) peer else local
        val fields = listOf(id, network, owner.id, owner.key, joiner.id, joiner.key)
        val digest = MessageDigest.getInstance("SHA-256")
        fields.forEach { field ->
            digest.update(field.encodeToByteArray())
            digest.update(0)
        }
        return digest.digest().take(8).joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun encode(): String = JSONObject()
        .put("pair", id)
        .put("phone", peer.id)
        .put("name", peer.name)
        .put("key", peer.key)
        .put("ssid", network)
        .put("pass", password)
        .put("host", host)
        .put("role", role.wire)
        .put("swaps", swaps)
        .toString()

    companion object {
        fun restore(text: String): Pairing? = runCatching {
            val json = JSONObject(text)
            val (id, network, password) = Tap.credentials(json)
            Pairing(
                id, Tap.phone(json), network, password, json.getBoolean("host"),
                requireNotNull(Role.parse(json.getString("role"))), json.getLong("swaps").also { require(it >= 0) }
            )
        }.getOrNull()
    }
}

object Tap {
    const val VERSION = Wire.VERSION
    private val random = SecureRandom()
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val identifier = Regex("[a-f0-9]{8}")
    private val fingerprint = Regex("[A-Za-z0-9_-]{43}")
    private val networkName = Regex("DIRECT-[A-Za-z0-9]{2}-Camwich")
    private val passwordText = Regex("[A-Za-z0-9]{16}")
    private val select = byteArrayOf(0, 0xA4.toByte(), 4, 0, 7, 0xF0.toByte(), 0x52, 0x43, 0x41, 0x4D, 0x50, 0x32, 0)
    private val selectWithoutLe = select.copyOf(12)
    private val ok = byteArrayOf(0x90.toByte(), 0)
    private val invalid = byteArrayOf(0x6A, 0x80.toByte())
    private val denied = byteArrayOf(0x69, 0x85.toByte())
    val SELECT get() = select.copyOf()
    val CONDITIONS_NOT_SATISFIED get() = denied.copyOf()

    fun isCamwichNetworkName(name: String): Boolean = networkName.matches(name)

    fun isSelect(command: ByteArray) = command.contentEquals(select) || command.contentEquals(selectWithoutLe)

    class Reply(val response: ByteArray, val pair: Pairing? = null, val samePair: Boolean = false, val refusedDuringRecording: Boolean = false)

    fun randomId() = String.format(Locale.ROOT, "%08x", random.nextInt())

    private fun secret(length: Int) = (1..length).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    fun shortName(value: String): String {
        val count = value.codePointCount(0, value.length)
        return value.substring(0, value.offsetByCodePoints(0, minOf(30, count)))
            .filterNot(Char::isISOControl)
    }

    fun request(local: Phone, pair: Pairing?): ByteArray {
        val payload = JSONObject()
            .put("v", VERSION)
            .put("phone", local.id)
            .put("name", shortName(local.name))
            .put("pair", pair?.id.orEmpty())
            .put("key", local.key)
            .toString().toByteArray()
        require(payload.size <= 255)
        return byteArrayOf(0x80.toByte(), 0x10, 0, 0, payload.size.toByte()) + payload + byteArrayOf(0)
    }

    fun respond(local: Phone, stored: Pairing?, command: ByteArray, accepting: Boolean, recording: Boolean): Reply {
        if (!accepting) return Reply(denied.copyOf())
        if (isSelect(command)) {
            return Reply(encode(local.hello(stored)))
        }
        return runCatching {
            val request = decodeRequest(command)
            require(request.getInt("v") == VERSION)
            val peer = phone(request)
            require(peer.id != local.id && peer.key != local.key)
            val requestPair = request.getString("pair")
            require(requestPair.isEmpty() || identifier.matches(requestPair))
            val same = stored != null && requestPair == stored.id && peer.id == stored.peer.id && peer.key == stored.peer.key
            if (!same && recording) return Reply(denied.copyOf(), refusedDuringRecording = true)
            val pair = if (same) requireNotNull(stored) else Pairing(
                randomId(), peer, "DIRECT-${secret(2)}-Camwich", secret(16), true, Role.CAMERA
            )
            val reply = JSONObject().put("pair", pair.id).put("role", pair.role.wire).put("key", local.key)
            if (same) {
                Reply(encode(reply), samePair = true)
            } else {
                reply.put("ssid", pair.network).put("pass", pair.password)
                Reply(encode(reply), pair = pair)
            }
        }.getOrElse { Reply(invalid.copyOf()) }
    }

    fun readReply(local: Phone, hello: JSONObject, stored: Pairing?, response: ByteArray): Pairing {
        require(hello.getInt("v") == VERSION)
        val reply = body(response)
        val pairId = reply.getString("pair").also { require(identifier.matches(it)) }
        val role = requireNotNull(Role.parse(reply.getString("role")))
        val peer = Phone(hello.getString("phone"), shortName(hello.getString("name")), reply.getString("key"))
        require(identifier.matches(peer.id) && peer.id != local.id && fingerprint.matches(peer.key) && peer.key != local.key)
        if (stored != null && stored.id == pairId && stored.peer.id == peer.id && stored.peer.key == peer.key) {
            require(!reply.has("ssid") && !reply.has("pass"))
            return stored
        }
        val (_, network, password) = credentials(reply)
        require(role == Role.CAMERA)
        return Pairing(pairId, peer, network, password, false, Role.REMOTE)
    }

    fun body(response: ByteArray): JSONObject {
        require(response.size in 3..257 && response.takeLast(2).toByteArray().contentEquals(ok))
        return JSONObject(response.decodeToString(0, response.size - 2, throwOnInvalidSequence = true))
    }

    internal fun phone(json: JSONObject) = Phone(
        json.getString("phone").also { require(identifier.matches(it)) },
        shortName(json.getString("name")),
        json.getString("key").also { require(fingerprint.matches(it)) }
    )

    internal fun credentials(json: JSONObject) = Triple(
        json.getString("pair").also { require(identifier.matches(it)) },
        json.getString("ssid").also { require(isCamwichNetworkName(it)) },
        json.getString("pass").also { require(passwordText.matches(it)) }
    )

    private fun encode(json: JSONObject): ByteArray {
        val data = json.toString().toByteArray()
        require(data.size <= 255)
        return data + ok
    }

    private fun decodeRequest(command: ByteArray): JSONObject {
        require(command.size in 7..261)
        require(command[0] == 0x80.toByte() && command[1] == 0x10.toByte() && command[2] == 0.toByte() && command[3] == 0.toByte())
        val end = 5 + (command[4].toInt() and 0xff)
        require(end == command.size && end > 5 || end == command.lastIndex && command.last() == 0.toByte())
        return JSONObject(command.decodeToString(5, end, throwOnInvalidSequence = true))
    }
}
