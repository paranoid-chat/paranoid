package app.paranoid.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class FakeRelay : Relay {
    class Box(val writeId: ByteArray) {
        val msgs = ArrayList<Record>()
        var seq = 0L
    }

    private val boxes = HashMap<String, Box>()
    private val byWrite = HashMap<String, Box>()
    val failing = HashSet<String>()

    @Synchronized override fun check() {}

    @Synchronized override fun createBox(readPub: ByteArray): Pair<ByteArray, ByteArray> {
        val id = randomBytes(16)
        val w = randomBytes(16)
        val b = Box(w)
        boxes[b64(id)] = b
        byWrite[b64(w)] = b
        return id to w
    }

    @Synchronized override fun deposit(writeId: ByteArray, blob: ByteArray): Long {
        if (b64(writeId) in failing) throw RelayException("panne simulée")
        val b = byWrite[b64(writeId)] ?: throw RelayException("boîte inconnue", 404)
        b.seq++
        b.msgs.add(Record(b.seq, 0, blob))
        return b.seq
    }

    @Synchronized override fun fetch(boxId: ByteArray, readSeed: ByteArray, after: Long, limit: Int): Pair<List<Record>, Boolean> {
        val all = boxes[b64(boxId)]!!.msgs.filter { it.seq > after }
        return all.take(limit) to (all.size > limit)
    }

    @Synchronized override fun ack(boxId: ByteArray, readSeed: ByteArray, upto: Long) {
        boxes[b64(boxId)]!!.msgs.removeAll { it.seq <= upto }
    }

    @Synchronized override fun deleteBox(boxId: ByteArray, readSeed: ByteArray) {}
}

private class World {
    val relay = FakeRelay()
    val ref = RelayRef("https://relais.test", randomBytes(32))
    val people = LinkedHashMap<String, Messenger>()

    fun person(name: String): Messenger =
        Messenger(AppState.newIdentity(ref), persist = {}, clientFor = { relay }, alertClientFor = { _, _ -> relay }, pause = {})
            .also { people[name] = it }

    fun pair(a: String, b: String) {
        val inv = people[a]!!.invite(b)
        people[b]!!.join(a, inv)
        people[a]!!.poll()
        assertTrue(people[a]!!.state.contacts[b]!!.ready)
    }

    fun round() {
        repeat(4) {
            for (m in people.values) m.flushOutbox()
            for (m in people.values) m.poll()
        }
    }
}

private fun world(vararg names: String, skip: Set<Pair<String, String>> = emptySet()): World {
    val w = World()
    names.forEach { w.person(it) }
    for (i in names.indices) for (j in i + 1 until names.size) {
        val p = names[i] to names[j]
        if (p !in skip && (p.second to p.first) !in skip) w.pair(names[i], names[j])
    }
    return w
}

private fun Messenger.only(): Group = state.groups.values.single()

private fun Group.texts() = messages.filter { it.event == null }.map { it.text }

private fun Group.events() = messages.mapNotNull { it.event }

class GroupTest {
    @Test
    fun createSendReceive() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        for (n in listOf("b", "c")) {
            val g = w.people[n]!!.only()
            assertEquals(key, g.key)
            assertEquals("Projet", g.name)
            assertEquals(3, g.members.size)
            assertEquals(listOf(GroupEvent.ADDED_ME), g.events())
        }
        assertEquals(2, a.only().acks.size)
        val sent = w.people["b"]!!.sendGroup(key, "bonjour")
        assertEquals(2, sent.sent)
        assertEquals(MessageStatus.SENT, sent.status)
        w.round()
        assertEquals(listOf("bonjour"), a.only().texts())
        assertEquals(listOf("bonjour"), w.people["c"]!!.only().texts())
        assertArrayEquals(w.people["b"]!!.state.ik, a.only().messages.last().author)
        assertTrue(a.missingPairs(key).isEmpty())
        assertTrue(w.people["c"]!!.missingPairs(key).isEmpty())
    }

    @Test
    fun missingPair() {
        val w = world("a", "b", "c", skip = setOf("b" to "c"))
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        val b = w.people["b"]!!
        val c = w.people["c"]!!
        val mb = b.missingPairs(key)
        assertEquals(1, mb.size)
        assertArrayEquals(c.state.ik, mb[0].first)
        assertNull(mb[0].second)
        val ma = a.missingPairs(key)
        assertEquals(1, ma.size)
        assertEquals(setOf(b64(b.state.ik), b64(c.state.ik)), setOf(b64(ma[0].first), b64(ma[0].second!!)))
        b.sendGroup(key, "salut")
        w.round()
        assertEquals(listOf("salut"), a.only().texts())
        assertTrue(c.only().texts().isEmpty())
        w.pair("b", "c")
        a.renameGroup(key, "Projet 2")
        w.round()
        assertTrue(b.missingPairs(key).isEmpty())
        assertTrue(a.missingPairs(key).isEmpty())
    }

    @Test
    fun messageBeforeList() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        a.sendGroup(key, "tôt")
        val b = w.people["b"]!!
        b.poll()
        assertTrue(b.state.groups.isEmpty())
        assertEquals(1, b.state.pendingGroup.size)
        w.round()
        assertEquals(listOf("tôt"), b.only().texts())
        assertTrue(b.state.pendingGroup.isEmpty())
    }

    @Test
    fun listRules() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val b = w.people["b"]!!
        val c = w.people["c"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        val g = c.only()
        val forged = GroupCodec.ctl(GroupCtl(g.id, GROUP_ACT_LIST, 9, GroupCodec.list(GroupList("Piraté", listOf(b.state.ik, c.state.ik), false))))
        b.enqueueForTest(c.state.ik, TYPE_GROUP_CTL, forged)
        w.round()
        assertEquals("Projet", c.only().name)
        assertEquals(1, c.only().version)
        a.renameGroup(key, "Nouveau")
        w.round()
        assertEquals("Nouveau", c.only().name)
        assertEquals(2, c.only().version)
        val old = GroupCodec.ctl(GroupCtl(g.id, GROUP_ACT_LIST, 2, GroupCodec.list(GroupList("Ancien", listOf(a.state.ik, b.state.ik, c.state.ik), false))))
        a.enqueueForTest(c.state.ik, TYPE_GROUP_CTL, old)
        w.round()
        assertEquals("Nouveau", c.only().name)
        assertTrue(GroupEvent.RENAMED in c.only().events())
    }

    @Test
    fun removeAndLeave() {
        val w = world("a", "b", "c", "d")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c", "d"))
        w.round()
        a.removeMember(key, w.people["d"]!!.state.ik)
        w.round()
        val d = w.people["d"]!!.only()
        assertTrue(d.removed)
        assertEquals(GroupEvent.REMOVED_ME, d.events().last())
        try {
            w.people["d"]!!.sendGroup(key, "x")
            fail("envoi accepté après retrait")
        } catch (e: IllegalStateException) {
        }
        assertEquals(GroupEvent.MEMBERS_REMOVED, w.people["b"]!!.only().events().last())
        w.people["c"]!!.leaveGroup(key)
        assertTrue(w.people["c"]!!.state.groups.isEmpty())
        w.round()
        val ga = a.only()
        assertEquals(2, ga.members.size)
        assertEquals(1, ga.events().count { it == GroupEvent.LEFT })
        val gb = w.people["b"]!!.only()
        assertEquals(1, gb.events().count { it == GroupEvent.LEFT })
        assertEquals(2, gb.members.size)
        a.sendGroup(key, "reste")
        w.round()
        assertEquals(listOf("reste"), gb.texts())
        assertTrue(w.people["c"]!!.state.groups.isEmpty())
        assertTrue(d.texts().isEmpty())
    }

    @Test
    fun destroyedMembers() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        w.people["c"]!!.sendAlerts(5_000)
        w.round()
        val gb = w.people["b"]!!.only()
        assertEquals(Gone.ALERT, gb.gone[b64(w.people["c"]!!.state.ik)])
        assertEquals(GroupEvent.ALERT, gb.events().last())
        assertFalse(gb.frozen)
        a.sendAlerts(5_000, TYPE_RELAY_CHANGE)
        w.round()
        assertTrue(gb.frozen)
        assertEquals(listOf(GroupEvent.RELAY_CHANGE, GroupEvent.FROZEN), gb.events().takeLast(2))
        try {
            w.people["b"]!!.sendGroup(key, "seul")
            fail("envoi sans destinataire")
        } catch (e: IllegalStateException) {
        }
    }

    @Test
    fun resendAndDedup() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        val c = w.people["c"]!!
        val cBox = a.state.contacts["c"]!!.their!!.writeId
        w.relay.failing.add(b64(cBox))
        val m = a.sendGroup(key, "une fois")
        assertEquals(1, m.sent)
        assertEquals(2, m.total)
        assertEquals(1, m.retries.size)
        w.relay.failing.clear()
        a.resendGroup(key, m.id)
        assertEquals(2, m.sent)
        assertTrue(m.retries.isEmpty())
        a.resendGroup(key, m.id)
        w.round()
        assertEquals(listOf("une fois"), c.only().texts())
        assertEquals(listOf("une fois"), w.people["b"]!!.only().texts())
    }

    @Test
    fun resendOneToOne() {
        val w = world("a", "b")
        val a = w.people["a"]!!
        w.relay.failing.add(b64(a.state.contacts["b"]!!.their!!.writeId))
        try {
            a.send("b", "coucou")
            fail("dépôt réussi")
        } catch (e: RelayException) {
        }
        val m = a.state.contacts["b"]!!.messages.single()
        assertEquals(MessageStatus.FAILED, m.status)
        assertEquals(1, m.retries.size)
        val back = AppState.decode(a.state.encode()).contacts["b"]!!.messages.single()
        assertEquals(1, back.retries.size)
        w.relay.failing.clear()
        assertTrue(a.resend("b", m.id))
        assertEquals(MessageStatus.SENT, m.status)
        w.round()
        assertEquals(listOf("coucou"), w.people["b"]!!.state.contacts["a"]!!.messages.map { it.text })
    }

    @Test
    fun limits() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        try {
            a.createGroup("Seul", listOf("b"))
            fail("groupe de 2 accepté")
        } catch (e: IllegalArgumentException) {
        }
        try {
            a.createGroup("  ", listOf("b", "c"))
            fail("nom vide accepté")
        } catch (e: IllegalArgumentException) {
        }
        for (i in 1..19) {
            val c = Contact("x$i")
            c.ik = Ed25519.publicOf(Ed25519.newSeed())
            c.xk = X25519.publicOf(X25519.generatePrivate())
            c.myBox = MyBox(w.ref, randomBytes(16), randomBytes(16), randomBytes(32))
            c.their = TheirBox(w.ref, randomBytes(16))
            a.state.contacts[c.name] = c
        }
        try {
            a.createGroup("Trop", (1..18).map { "x$it" } + listOf("b", "c"))
            fail("21 membres acceptés")
        } catch (e: IllegalArgumentException) {
        }
        val key = a.createGroup("Plein", (1..17).map { "x$it" } + listOf("b", "c"))
        assertEquals(20, a.state.groups[key]!!.members.size)
        try {
            a.addMembers(key, listOf("x18"))
            fail("21e membre accepté")
        } catch (e: IllegalArgumentException) {
        }
        val ok = String(CharArray(MAX_GROUP_TEXT) { 'a' })
        assertEquals(1945, MAX_GROUP_TEXT)
        assertEquals(MAX_GROUP_TEXT, GroupCodec.text(GroupCodec.text(GroupText(randomBytes(16), 1, ok.toByteArray())))!!.text.size)
        try {
            a.sendGroup(key, ok + "a")
            fail("1946 octets acceptés")
        } catch (e: IllegalArgumentException) {
        }
        assertNull(GroupCodec.list(GroupCodec.list(GroupList("n", List(20) { randomBytes(32) }, false)) + randomBytes(32)))
    }

    @Test
    fun pendingQueue() {
        val w = world("a", "b")
        val b = w.people["b"]!!
        val from = w.people["a"]!!.state.ik
        val now = System.currentTimeMillis() / 1000
        repeat(60) {
            b.receiveGroupForTest(from, TYPE_GROUP_TEXT, GroupCodec.text(GroupText(randomBytes(16), 1, "x".toByteArray())), now - 8 * 86_400L)
        }
        assertEquals(GROUP_PENDING_MAX, b.state.pendingGroup.size)
        b.poll()
        assertTrue(b.state.pendingGroup.isEmpty())
    }

    @Test
    fun stateRoundTripAndV6() {
        val w = world("a", "b", "c")
        val a = w.people["a"]!!
        val key = a.createGroup("Projet", listOf("b", "c"))
        w.round()
        w.people["b"]!!.sendGroup(key, "persisté")
        w.round()
        val back = AppState.decode(a.state.encode())
        val g = back.groups[key]!!
        assertEquals("Projet", g.name)
        assertEquals(listOf("persisté"), g.texts())
        assertEquals(2, g.acks.size)
        assertArrayEquals(a.state.ik, g.creator)

        val st = AppState.newIdentity(w.ref)
        st.contacts["z"] = Contact("z")
        val v7 = st.encode()
        val v6 = v7.copyOfRange(0, v7.size - 12)
        v6[7] = 6
        val old = AppState.decode(v6)
        assertNotNull(old.contacts["z"])
        assertTrue(old.groups.isEmpty())
    }
}
