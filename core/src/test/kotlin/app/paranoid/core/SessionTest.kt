package app.paranoid.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private class GateRelay : Relay {
    private val boxes = HashMap<String, MutableList<Record>>()
    private val byWrite = HashMap<String, String>()

    @Volatile var gate: CountDownLatch? = null
    @Volatile var entered = CountDownLatch(1)
    @Volatile var down = false
    @Volatile var acks = 0

    private fun hold() {
        val g = gate ?: return
        entered.countDown()
        g.await(10, TimeUnit.SECONDS)
    }

    override fun check() {}

    override fun createBox(readPub: ByteArray): Pair<ByteArray, ByteArray> = synchronized(boxes) {
        val id = randomBytes(16)
        val w = randomBytes(16)
        boxes[b64(id)] = ArrayList()
        byWrite[b64(w)] = b64(id)
        id to w
    }

    override fun deposit(writeId: ByteArray, blob: ByteArray): Long {
        hold()
        if (down) throw RelayException("relais injoignable")
        return synchronized(boxes) {
            val l = boxes[byWrite[b64(writeId)]]!!
            l.add(Record(l.size + 1L, 0, blob))
            l.size.toLong()
        }
    }

    override fun fetch(boxId: ByteArray, readSeed: ByteArray, after: Long, limit: Int): Pair<List<Record>, Boolean> {
        hold()
        return synchronized(boxes) { boxes[b64(boxId)]!!.filter { it.seq > after } to false }
    }

    override fun ack(boxId: ByteArray, readSeed: ByteArray, upto: Long) {
        acks++
    }

    override fun deleteBox(boxId: ByteArray, readSeed: ByteArray) {
        if (down) throw RelayException("relais injoignable")
    }
}

class SessionTest {
    private val relay = GateRelay()
    private val ref = RelayRef("https://relais.test", randomBytes(32))

    @Volatile private var disk = ByteArray(0)

    private fun open(s: AppState, p: (AppState) -> Unit = {}) = Messenger(s, p, { relay }, { _, _ -> relay }, {})

    private fun save(s: AppState) {
        disk = s.encode()
    }

    private fun pair(a: Messenger, an: String, b: Messenger, bn: String) {
        b.join(an, a.invite(bn))
        a.poll()
    }

    private class Trio(val a: Messenger, val b: Messenger, val c: Messenger, val key: String)

    private fun trio(bc: Boolean = true): Trio {
        val a = open(AppState.newIdentity(ref), ::save)
        val b = open(AppState.newIdentity(ref))
        val c = open(AppState.newIdentity(ref))
        pair(a, "a", b, "b")
        pair(a, "a", c, "c")
        if (bc) pair(b, "b", c, "c")
        val t = Trio(a, b, c, a.createGroup("g", listOf("b", "c")))
        round(t)
        return t
    }

    private fun round(t: Trio) = repeat(3) {
        listOf(t.a, t.b, t.c).forEach { it.flushOutbox() }
        listOf(t.a, t.b, t.c).forEach { it.poll() }
    }

    private fun held(block: () -> Unit): () -> Unit {
        relay.entered = CountDownLatch(1)
        val g = CountDownLatch(1)
        relay.gate = g
        val t = thread { runCatching(block) }
        assertTrue(relay.entered.await(5, TimeUnit.SECONDS))
        relay.gate = null
        return {
            g.countDown()
            t.join(10_000)
            assertFalse(t.isAlive)
        }
    }

    @Test
    fun lateGroupSendCannotRollBackState() {
        val t = trio()
        val finish = held { t.a.sendGroup(t.key, "lent") }
        t.a.close()
        val a2 = open(AppState.decode(disk), ::save).also { it.recover() }
        a2.send("b", "après")
        val ns = a2.state.contacts["b"]!!.session!!.ns
        finish()
        val d = AppState.decode(disk).contacts["b"]!!
        assertEquals("après", d.messages.last().text)
        assertEquals(ns, d.session!!.ns)
    }

    @Test
    fun lateWorkCannotRestoreDestroyedIdentity() {
        val t = trio()
        t.a.renameGroup(t.key, "nouveau")
        val works = listOf<() -> Unit>({ t.a.sendGroup(t.key, "lent") }, { t.a.send("b", "lent") }, { t.a.flushOutbox() }, { t.a.poll() })
        val finish = works.map { held(it) }
        t.a.close()
        val fresh = AppState.newIdentity(ref)
        save(fresh)
        finish.forEach { it() }
        val d = AppState.decode(disk)
        assertArrayEquals(fresh.ik, d.ik)
        assertTrue(d.contacts.isEmpty())
    }

    @Test
    fun closedSessionNeverAcksUnsavedMessages() {
        val t = trio()
        t.b.send("a", "important")
        val before = relay.acks
        val finish = held { t.a.poll() }
        t.a.close()
        finish()
        assertEquals(before, relay.acks)
        val a2 = open(AppState.decode(disk), ::save)
        a2.poll()
        assertEquals("important", a2.state.contacts["b"]!!.messages.last().text)
    }

    @Test
    fun closeDoesNotWaitForNetwork() {
        val t = trio()
        val finish = held { t.a.poll() }
        val done = CountDownLatch(1)
        thread {
            t.a.close()
            synchronized(t.a) { done.countDown() }
        }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        finish()
    }

    @Test
    fun interruptedSendsCanBeResent() {
        val t = trio()
        val f1 = held { t.a.sendGroup(t.key, "groupe") }
        val f2 = held { t.a.send("b", "direct") }
        t.a.close()
        val a2 = open(AppState.decode(disk), ::save).also { it.recover() }
        f1()
        f2()
        val g = a2.state.groups[t.key]!!.messages.last()
        val d = a2.state.contacts["b"]!!.messages.last()
        assertEquals(MessageStatus.FAILED, g.status)
        assertEquals(MessageStatus.FAILED, d.status)
        a2.resendGroup(t.key, g.id)
        assertTrue(a2.resend("b", d.id))
        assertEquals(2, g.sent)
        t.b.poll()
        t.c.poll()
        assertEquals(1, t.b.state.groups[t.key]!!.messages.count { it.text == "groupe" })
        assertEquals(1, t.c.state.groups[t.key]!!.messages.count { it.text == "groupe" })
        assertEquals(1, t.b.state.contacts["a"]!!.messages.count { it.text == "direct" })
    }

    @Test
    fun contactRemovedWhileRelayIsDown() {
        val t = trio()
        relay.down = true
        t.a.removeContact("b")
        assertFalse("b" in AppState.decode(disk).contacts)
    }

    @Test
    fun warningClearsAfterPairing() {
        val t = trio(bc = false)
        assertEquals(1, t.a.missingPairs(t.key).size)
        pair(t.b, "b", t.c, "c")
        round(t)
        for (m in listOf(t.a, t.b, t.c)) assertTrue(m.missingPairs(t.key).isEmpty())
    }

    @Test
    fun onlyRealCreatorCanCreateGroup() {
        val t = trio()
        val g = t.a.state.groups[t.key]!!
        t.c.deleteGroup(t.key)
        val b = t.b.state.ik
        val c = t.c.state.ik
        for (salt in listOf(g.salt!!, randomBytes(16))) {
            t.c.receiveGroupForTest(b, TYPE_GROUP_CTL, GroupCodec.ctl(GroupCtl(g.id, GROUP_ACT_LIST, 9, GroupCodec.list(GroupList("faux", listOf(b, c), false, salt)))), 0)
        }
        assertTrue(t.c.state.groups.isEmpty())
        t.a.renameGroup(t.key, "vrai")
        round(t)
        assertEquals("vrai", t.c.state.groups[t.key]!!.name)
        assertArrayEquals(t.a.state.ik, t.c.state.groups[t.key]!!.creator)
    }

    @Test
    fun closedSessionRefusesNewWork() {
        val t = trio()
        t.a.close()
        for (w in listOf<() -> Unit>({ t.a.send("b", "x") }, { t.a.sendGroup(t.key, "x") }, { t.a.poll() }, { t.a.invite("z") }, { t.a.renameGroup(t.key, "x") })) {
            try {
                w()
                fail("session fermée acceptée")
            } catch (e: ClosedException) {
            }
        }
        assertNotNull(AppState.decode(disk).groups[t.key])
    }
}
