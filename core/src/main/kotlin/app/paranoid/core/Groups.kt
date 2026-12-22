package app.paranoid.core

const val TYPE_GROUP_TEXT: Byte = 4
const val TYPE_GROUP_CTL: Byte = 5

const val GROUP_ACT_LIST: Byte = 1
const val GROUP_ACT_LEAVE: Byte = 2
const val GROUP_ACT_ACK: Byte = 3

const val GROUP_MAX = 20
const val GROUP_MIN_PICK = 2
const val GROUP_ID_LEN = 16
const val MAX_GROUP_TEXT = MAX_TEXT - GROUP_ID_LEN - 2
const val GROUP_PENDING_MAX = 50
const val GROUP_PENDING_SECONDS = 7 * 86_400L
const val OUTBOX_SECONDS = 7 * 86_400L
const val GROUP_NAME_MAX = 32

class GroupText(val gid: ByteArray, val version: Int, val text: ByteArray)

class GroupCtl(val gid: ByteArray, val action: Byte, val version: Int, val data: ByteArray)

class GroupList(val name: String, val members: List<ByteArray>, val departure: Boolean, val salt: ByteArray)

private const val GROUP_ID_INFO = "paranoid-group-v1"

fun groupId(creatorIk: ByteArray, salt: ByteArray): ByteArray =
    sha256(GROUP_ID_INFO.toByteArray(), creatorIk, salt).copyOf(GROUP_ID_LEN)

private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

internal object GroupCodec {
    fun text(t: GroupText): ByteArray {
        require(t.gid.size == GROUP_ID_LEN && t.version in 0..0xffff)
        require(t.text.size <= MAX_GROUP_TEXT) { tr("message trop long (${t.text.size} octets, max $MAX_GROUP_TEXT)", "message too long (${t.text.size} bytes, max $MAX_GROUP_TEXT)") }
        return t.gid + be16(t.version) + t.text
    }

    fun text(b: ByteArray): GroupText? {
        if (b.size < GROUP_ID_LEN + 2 || b.size > GROUP_ID_LEN + 2 + MAX_GROUP_TEXT) return null
        return GroupText(b.copyOfRange(0, GROUP_ID_LEN), u16(b, GROUP_ID_LEN), b.copyOfRange(GROUP_ID_LEN + 2, b.size))
    }

    fun ctl(c: GroupCtl): ByteArray {
        require(c.gid.size == GROUP_ID_LEN && c.version in 0..0xffff)
        val out = c.gid + byteArrayOf(c.action) + be16(c.version) + c.data
        require(out.size <= MAX_TEXT)
        return out
    }

    fun ctl(b: ByteArray): GroupCtl? {
        if (b.size < GROUP_ID_LEN + 3) return null
        return GroupCtl(b.copyOfRange(0, GROUP_ID_LEN), b[GROUP_ID_LEN], u16(b, GROUP_ID_LEN + 1), b.copyOfRange(GROUP_ID_LEN + 3, b.size))
    }

    fun list(l: GroupList): ByteArray {
        val name = l.name.toByteArray(Charsets.UTF_8)
        require(name.size in 1..128 && l.members.size in 2..GROUP_MAX && l.members.all { it.size == 32 } && l.salt.size == GROUP_ID_LEN)
        var out = byteArrayOf(name.size.toByte()) + name + byteArrayOf(l.members.size.toByte())
        for (m in l.members) out += m
        return out + byteArrayOf(if (l.departure) 1 else 0) + l.salt
    }

    fun list(b: ByteArray): GroupList? {
        if (b.isEmpty()) return null
        val nl = b[0].toInt() and 0xff
        if (nl !in 1..128 || b.size < 1 + nl + 1) return null
        val name = b.copyOfRange(1, 1 + nl).toString(Charsets.UTF_8)
        if (name.isBlank() || name.length > GROUP_NAME_MAX) return null
        val n = b[1 + nl].toInt() and 0xff
        if (n !in 2..GROUP_MAX || b.size != 1 + nl + 1 + 32 * n + 1 + GROUP_ID_LEN) return null
        val members = List(n) { b.copyOfRange(2 + nl + 32 * it, 2 + nl + 32 * (it + 1)) }
        if (members.map { b64(it) }.toSet().size != n) return null
        return GroupList(name, members, b[b.size - GROUP_ID_LEN - 1].toInt() == 1, b.copyOfRange(b.size - GROUP_ID_LEN, b.size))
    }

    fun ack(missing: List<ByteArray>): ByteArray {
        var out = byteArrayOf(missing.size.toByte())
        for (m in missing) out += m
        return out
    }

    fun ack(b: ByteArray): List<ByteArray>? {
        if (b.isEmpty()) return null
        val n = b[0].toInt() and 0xff
        if (n > GROUP_MAX || b.size != 1 + 32 * n) return null
        return List(n) { b.copyOfRange(1 + 32 * it, 1 + 32 * (it + 1)) }
    }
}
