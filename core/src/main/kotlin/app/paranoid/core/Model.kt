package app.paranoid.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class MyBox(val relay: RelayRef, val boxId: ByteArray, val writeId: ByteArray, val readSeed: ByteArray, var lastSeq: Long = 0)

class TheirBox(val relay: RelayRef, val writeId: ByteArray)

enum class MessageStatus { SENDING, SENT, FAILED, RECEIVED, ALERT, RELAY_CHANGE }

class Retry(val ik: ByteArray, val blob: ByteArray)

class ChatMessage(val id: ByteArray, val outgoing: Boolean, val ts: Long, val text: String, var status: MessageStatus) {
    val retries: MutableList<Retry> = mutableListOf()
}

enum class GroupEvent { CREATED, ADDED_ME, MEMBERS_ADDED, MEMBERS_REMOVED, LEFT, RENAMED, REMOVED_ME, ALERT, RELAY_CHANGE, FROZEN }

enum class Gone { LEFT, ALERT, RELAY_CHANGE }

class GroupMessage(
    val id: ByteArray,
    val outgoing: Boolean,
    val ts: Long,
    val author: ByteArray?,
    val text: String,
    var status: MessageStatus,
    val event: GroupEvent? = null,
    val subjects: List<ByteArray> = emptyList(),
) {
    var sent: Int = 0
    var total: Int = 0
    val retries: MutableList<Retry> = mutableListOf()
}

class GroupAck(val version: Int, val missing: List<ByteArray>)

class Group(val id: ByteArray, var name: String, val creator: ByteArray, val salt: ByteArray? = null) {
    var version: Int = 0
    var members: List<ByteArray> = emptyList()
    val gone: MutableMap<String, Gone> = LinkedHashMap()
    val acks: MutableMap<String, GroupAck> = LinkedHashMap()
    var removed: Boolean = false
    var frozen: Boolean = false
    val messages: MutableList<GroupMessage> = mutableListOf()
    val seen: ArrayDeque<String> = ArrayDeque()

    val key: String get() = b64(id)

    fun isMember(ik: ByteArray) = members.any { it.contentEquals(ik) }
}

class PendingGroup(val from: ByteArray, val type: Byte, val id: ByteArray, val ts: Long, val body: ByteArray, val received: Long)

class OutItem(val ik: ByteArray, val blob: ByteArray, val created: Long)

class Contact(val name: String) {
    var ik: ByteArray? = null
    var xk: ByteArray? = null
    var myBox: MyBox? = null
    var their: TheirBox? = null
    var session: Session? = null
    val seen: ArrayDeque<String> = ArrayDeque()
    val messages: MutableList<ChatMessage> = mutableListOf()

    var burned: Boolean = false

    var pairSecret: ByteArray? = null

    val ready: Boolean get() = ik != null && myBox != null && their != null
}

class AppState(
    val identitySeed: ByteArray,
    val x25519Priv: ByteArray,
    val relay: RelayRef,
    val contacts: MutableMap<String, Contact> = LinkedHashMap(),
) {
    var historySeconds: Long = 0
    val groups: MutableMap<String, Group> = LinkedHashMap()
    val pendingGroup: MutableList<PendingGroup> = mutableListOf()
    val outbox: MutableList<OutItem> = mutableListOf()

    val ik: ByteArray get() = Ed25519.publicOf(identitySeed)
    val xk: ByteArray get() = X25519.publicOf(x25519Priv)

    fun encode(): ByteArray = StateCodec.encode(this)

    companion object {
        fun newIdentity(relay: RelayRef) = AppState(Ed25519.newSeed(), X25519.generatePrivate(), relay)
        fun decode(data: ByteArray): AppState = StateCodec.decode(data)
    }
}

internal object StateCodec {
    private const val MAGIC = 0x50524E44
    private const val VERSION = 8

    fun encode(s: AppState): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { o ->
            o.writeInt(MAGIC); o.writeInt(VERSION)
            o.bytes(s.identitySeed); o.bytes(s.x25519Priv); o.relay(s.relay)
            o.writeInt(s.contacts.size)
            for (c in s.contacts.values) o.contact(c)
            o.writeLong(s.historySeconds)
            o.writeInt(s.groups.size)
            for (g in s.groups.values) o.group(g)
            o.writeInt(s.pendingGroup.size)
            for (p in s.pendingGroup) { o.bytes(p.from); o.writeByte(p.type.toInt()); o.bytes(p.id); o.writeLong(p.ts); o.bytes(p.body); o.writeLong(p.received) }
            o.writeInt(s.outbox.size)
            for (x in s.outbox) { o.bytes(x.ik); o.bytes(x.blob); o.writeLong(x.created) }
        }
        return bos.toByteArray()
    }

    fun decode(data: ByteArray): AppState {
        DataInputStream(ByteArrayInputStream(data)).use { i ->
            require(i.readInt() == MAGIC) { tr("état illisible", "unreadable state") }
            val version = i.readInt()
            require(version in 1..VERSION) { tr("version d'état inconnue", "unknown state version") }
            val s = AppState(i.bytes(), i.bytes(), i.relay())
            repeat(i.readInt()) { val c = i.contact(version); s.contacts[c.name] = c }
            if (version >= 6) s.historySeconds = i.readLong().coerceAtLeast(0)
            if (version >= 7) {
                repeat(i.readInt()) { val g = i.group(version); s.groups[g.key] = g }
                repeat(i.readInt()) { s.pendingGroup.add(PendingGroup(i.bytes(), i.readByte(), i.bytes(), i.readLong(), i.bytes(), i.readLong())) }
                repeat(i.readInt()) { s.outbox.add(OutItem(i.bytes(), i.bytes(), i.readLong())) }
            }
            return s
        }
    }

    private fun DataOutputStream.bytes(b: ByteArray) { writeInt(b.size); write(b) }
    private fun DataInputStream.bytes(): ByteArray {
        val n = readInt(); require(n in 0..(1 shl 20)); return ByteArray(n).also { readFully(it) }
    }
    private fun DataOutputStream.opt(b: ByteArray?) { writeBoolean(b != null); if (b != null) bytes(b) }
    private fun DataInputStream.opt(): ByteArray? = if (readBoolean()) bytes() else null

    private fun DataOutputStream.relay(r: RelayRef) { writeUTF(r.url); bytes(r.fp) }
    private fun DataInputStream.relay() = RelayRef(readUTF(), bytes())

    private fun DataOutputStream.chain(c: ChainState?) {
        writeBoolean(c != null); if (c != null) { bytes(c.dh); bytes(c.ck); writeLong(c.n) }
    }
    private fun DataInputStream.chain(): ChainState? = if (readBoolean()) ChainState(bytes(), bytes(), readLong()) else null

    private fun DataOutputStream.session(s: Session?) {
        writeBoolean(s != null)
        if (s == null) return
        writeBoolean(s.initiator); bytes(s.rk); bytes(s.dhsPriv); opt(s.dhr); opt(s.cks); opt(s.ckr)
        writeLong(s.ns); writeLong(s.nr); writeLong(s.pn)
        writeInt(s.skipped.size)
        for (k in s.skipped) { bytes(k.dh); writeLong(k.n); bytes(k.mk) }
        chain(s.bootSend); chain(s.bootRecv)
    }

    private fun DataInputStream.session(): Session? {
        if (!readBoolean()) return null
        val s = Session(readBoolean(), bytes(), bytes(), opt(), opt(), opt(), readLong(), readLong(), readLong())
        repeat(readInt()) { s.skipped.add(SkippedKey(bytes(), readLong(), bytes())) }
        s.bootSend = chain(); s.bootRecv = chain()
        return s
    }

    private fun DataOutputStream.retries(r: List<Retry>) {
        writeInt(r.size); for (x in r) { bytes(x.ik); bytes(x.blob) }
    }

    private fun DataInputStream.retries(into: MutableList<Retry>) {
        repeat(readInt()) { into.add(Retry(bytes(), bytes())) }
    }

    private fun DataOutputStream.group(g: Group) {
        bytes(g.id); writeUTF(g.name); bytes(g.creator); opt(g.salt); writeInt(g.version)
        writeInt(g.members.size); for (m in g.members) bytes(m)
        writeInt(g.gone.size); for ((k, v) in g.gone) { writeUTF(k); writeInt(v.ordinal) }
        writeInt(g.acks.size)
        for ((k, a) in g.acks) { writeUTF(k); writeInt(a.version); writeInt(a.missing.size); for (m in a.missing) bytes(m) }
        writeBoolean(g.removed); writeBoolean(g.frozen)
        writeInt(g.seen.size); for (id in g.seen) writeUTF(id)
        writeInt(g.messages.size)
        for (m in g.messages) {
            bytes(m.id); writeBoolean(m.outgoing); writeLong(m.ts); opt(m.author); bytes(m.text.toByteArray())
            writeInt(m.status.ordinal); writeInt(m.event?.ordinal ?: -1)
            writeInt(m.subjects.size); for (x in m.subjects) bytes(x)
            writeInt(m.sent); writeInt(m.total)
            retries(m.retries)
        }
    }

    private fun DataInputStream.group(version: Int): Group {
        val g = Group(bytes(), readUTF(), bytes(), if (version >= 8) opt() else null)
        g.version = readInt()
        g.members = List(readInt()) { bytes() }
        repeat(readInt()) { g.gone[readUTF()] = Gone.entries[readInt()] }
        repeat(readInt()) { val k = readUTF(); val v = readInt(); g.acks[k] = GroupAck(v, List(readInt()) { bytes() }) }
        g.removed = readBoolean(); g.frozen = readBoolean()
        repeat(readInt()) { g.seen.addLast(readUTF()) }
        repeat(readInt()) {
            val id = bytes(); val out = readBoolean(); val ts = readLong(); val author = opt(); val text = bytes().toString(Charsets.UTF_8)
            val status = MessageStatus.entries[readInt()]
            val ev = readInt().let { if (it < 0) null else GroupEvent.entries[it] }
            val subjects = List(readInt()) { bytes() }
            val m = GroupMessage(id, out, ts, author, text, status, ev, subjects)
            m.sent = readInt(); m.total = readInt()
            retries(m.retries)
            g.messages.add(m)
        }
        return g
    }

    private fun DataOutputStream.contact(c: Contact) {
        writeUTF(c.name); opt(c.ik); opt(c.xk)
        val b = c.myBox
        writeBoolean(b != null)
        if (b != null) { relay(b.relay); bytes(b.boxId); bytes(b.writeId); bytes(b.readSeed); writeLong(b.lastSeq) }
        val t = c.their
        writeBoolean(t != null)
        if (t != null) { relay(t.relay); bytes(t.writeId) }
        session(c.session)
        writeInt(c.seen.size); for (id in c.seen) writeUTF(id)
        writeInt(c.messages.size)
        for (m in c.messages) {
            bytes(m.id); writeBoolean(m.outgoing); writeLong(m.ts); bytes(m.text.toByteArray()); writeInt(m.status.ordinal)
            retries(m.retries)
        }
        writeBoolean(c.burned)
        opt(c.pairSecret)
    }

    private fun DataInputStream.contact(version: Int): Contact {
        val c = Contact(readUTF())
        c.ik = opt(); c.xk = opt()
        if (readBoolean()) c.myBox = MyBox(relay(), bytes(), bytes(), bytes(), readLong())
        if (readBoolean()) c.their = TheirBox(relay(), bytes())
        c.session = session()
        repeat(readInt()) { c.seen.addLast(readUTF()) }
        repeat(readInt()) {
            val m = ChatMessage(bytes(), readBoolean(), readLong(), bytes().toString(Charsets.UTF_8), MessageStatus.entries[readInt()])
            if (version >= 7) retries(m.retries)
            c.messages.add(m)
        }
        if (version < 5) readInt()
        if (version >= 2) c.burned = readBoolean()
        if (version == 3 && readBoolean()) readUTF()
        if (version >= 5) c.pairSecret = opt()
        return c
    }
}
