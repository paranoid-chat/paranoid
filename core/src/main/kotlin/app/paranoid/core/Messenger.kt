package app.paranoid.core

class ClosedException : IllegalStateException("session fermée")

class Messenger(
    val state: AppState,
    private val persist: (AppState) -> Unit,
    private val clientFor: (RelayRef) -> Relay = { RelayClient(it) },
    private val alertClientFor: (RelayRef, Int) -> Relay = { r, t -> RelayClient(r, t) },
    private val pause: () -> Unit = { Thread.sleep(300L + RNG.nextInt(901)) },
) {
    class PollResult(
        val received: List<Pair<Contact, ChatMessage>>,
        val rejected: Int,
        val errors: List<String>,
        val groupChanges: Int = 0,
    )

    private class Job(val ik: ByteArray, val box: TheirBox, val blob: ByteArray)

    private val me: ByteArray by lazy { state.ik }
    private var groupChanges = 0
    private val persistLock = Any()
    private val pollLock = java.util.concurrent.locks.ReentrantLock()
    private val pairLock = Any()
    private val sendLock = Any()

    @Volatile
    private var closed = false
    private val flushing = java.util.concurrent.atomic.AtomicBoolean(false)

    val safetyNumber: String get() = safetyNumber(state.ik)

    fun close() {
        synchronized(persistLock) { closed = true }
    }

    private fun ensureOpen() {
        if (closed) throw ClosedException()
    }

    private fun save() {
        synchronized(persistLock) {
            ensureOpen()
            persist(state)
        }
    }

    private fun saveIfOpen() {
        try {
            save()
        } catch (ex: ClosedException) {
        }
    }

    @Synchronized
    fun recover() {
        var changed = false
        for (c in state.contacts.values) for (m in c.messages) {
            if (m.status == MessageStatus.SENDING) {
                m.status = MessageStatus.FAILED
                changed = true
            }
        }
        for (g in state.groups.values) for (m in g.messages) {
            if (m.status == MessageStatus.SENDING) {
                m.status = if (m.sent == 0) MessageStatus.FAILED else MessageStatus.SENT
                changed = true
            }
        }
        if (changed) save()
    }

    private fun contact(name: String) = state.contacts[name] ?: throw IllegalArgumentException("contact $name inconnu")

    private fun env(c: Contact) = DrEnv.create(state.ik, state.x25519Priv, c.ik!!, c.xk!!)

    private fun session(c: Contact, env: DrEnv): Session = c.session ?: Session.create(env).also { c.session = it }

    private fun checkName(name: String): String {
        val n = name.trim()
        require(n.isNotEmpty() && n.length <= 32) { tr("nom de contact invalide (1 à 32 caractères)", "invalid contact name (1 to 32 characters)") }
        return n
    }

    private fun newBox(relay: RelayRef): MyBox {
        val readSeed = Ed25519.newSeed()
        val (boxId, writeId) = clientFor(relay).createBox(Ed25519.publicOf(readSeed))
        return MyBox(relay, boxId, writeId, readSeed)
    }

    fun invite(name: String): String = synchronized(pairLock) {
        val n = checkName(name)
        val old = synchronized(this) {
            ensureOpen()
            val c = state.contacts[n]
            if (c?.ik != null) throw InviteException(tr("$n est déjà appairé : supprimer le contact pour recommencer", "$n is already paired: delete the contact to start over"))
            c?.myBox
        }
        val box = old ?: newBox(state.relay)
        synchronized(this) {
            ensureOpen()
            val c = state.contacts[n] ?: Contact(n)
            c.myBox = box
            val secret = c.pairSecret ?: randomBytes(PAIR_SECRET_LEN).also { c.pairSecret = it }
            state.contacts[n] = c
            save()
            Invite(state.ik, state.xk, listOf(InviteRelay(box.relay.url, box.relay.fp, box.writeId)), secret).encode()
        }
    }

    private fun checkNew(n: String, ik: ByteArray) {
        if (state.contacts.containsKey(n)) throw InviteException(tr("le contact $n existe déjà : le supprimer ou choisir un autre nom", "contact $n already exists: delete it or choose another name"))
        contactByIk(ik)?.let {
            throw InviteException(tr("cette identité est déjà enregistrée sous le nom ${it.name}", "this identity is already saved as ${it.name}"))
        }
    }

    fun join(name: String, invite: String): Contact = synchronized(pairLock) {
        val n = checkName(name)
        val inv = Invite.decode(invite)
        if (inv.ik.contentEquals(state.ik)) throw InviteException(tr("c'est votre propre invitation", "this is your own invitation"))
        synchronized(this) {
            ensureOpen()
            checkNew(n, inv.ik)
        }
        val r = inv.relays.first()
        val their = TheirBox(RelayRef(r.url, r.fp), r.writeId)
        val box = newBox(state.relay)
        try {
            val blob = Pairing.seal(state.identitySeed, inv.ik, inv.xk, inv.secret, PairPayload(state.ik, state.xk, box.writeId, box.relay))
            ensureOpen()
            clientFor(their.relay).deposit(their.writeId, blob)
            synchronized(this) {
                ensureOpen()
                checkNew(n, inv.ik)
                val c = Contact(n).also { it.ik = inv.ik; it.xk = inv.xk; it.myBox = box; it.their = their }
                state.contacts[n] = c
                pairsChanged(inv.ik)
                save()
                c
            }
        } catch (ex: Exception) {
            runCatching { clientFor(box.relay).deleteBox(box.boxId, box.readSeed) }
            throw ex
        }
    }

    private fun pairsChanged(ik: ByteArray) {
        for (g in state.groups.values) if (!g.removed && g.isMember(ik) && active(g, ik)) {
            sendAck(g)
            groupChanges++
        }
    }

    private fun completePairing(c: Contact, blob: ByteArray): Boolean {
        val secret = c.pairSecret ?: return false
        val p = Pairing.open(state.x25519Priv, state.ik, secret, blob) ?: return false
        if (p.ik.contentEquals(state.ik)) return false
        if (state.contacts.values.any { it !== c && it.ik?.contentEquals(p.ik) == true }) return false
        c.ik = p.ik
        c.xk = p.xk
        c.their = TheirBox(p.relay, p.writeId)
        secret.fill(0)
        c.pairSecret = null
        pairsChanged(p.ik)
        return true
    }

    fun send(name: String, text: String): ChatMessage = synchronized(sendLock) {
        val job: Job
        val msg: ChatMessage
        synchronized(this) {
            ensureOpen()
            val c = contact(name)
            val their = c.their
            if (c.burned) throw IllegalStateException(tr("$name a effacé son identité : impossible de lui écrire", "$name erased their identity: they can no longer be reached"))
            if (!c.ready || their == null) throw IllegalStateException(tr("$name n'a pas encore scanné votre QR", "$name has not scanned your QR yet"))
            val body = text.toByteArray(Charsets.UTF_8)
            require(body.size <= MAX_TEXT) { tr("message trop long (${body.size} octets, max $MAX_TEXT)", "message too long (${body.size} bytes, max $MAX_TEXT)") }
            val id = randomBytes(16)
            val ts = now()
            job = Job(c.ik!!, their, seal(c, TYPE_TEXT, id, ts, body))
            msg = ChatMessage(id, true, ts, text, MessageStatus.SENDING)
            msg.retries.add(Retry(job.ik, job.blob))
            c.messages.add(msg)
            save()
        }
        deliverOne(msg, job)?.let { throw it }
        msg
    }

    private fun deliverOne(msg: ChatMessage, job: Job): Throwable? {
        val err = runCatching {
            ensureOpen()
            clientFor(job.box.relay).deposit(job.box.writeId, job.blob)
        }.exceptionOrNull()
        synchronized(this) {
            msg.status = if (err == null) MessageStatus.SENT else MessageStatus.FAILED
            if (err == null) msg.retries.clear()
            saveIfOpen()
        }
        return err
    }

    fun resend(name: String, id: ByteArray): Boolean = synchronized(sendLock) {
        val job: Job
        val msg: ChatMessage
        synchronized(this) {
            ensureOpen()
            val c = contact(name)
            msg = c.messages.firstOrNull { it.outgoing && it.id.contentEquals(id) && it.status == MessageStatus.FAILED } ?: return false
            val r = msg.retries.firstOrNull() ?: return false
            val their = c.their
            if (their == null || c.burned) return false
            job = Job(r.ik, their, r.blob)
            msg.status = MessageStatus.SENDING
            save()
        }
        deliverOne(msg, job) == null
    }

    fun poll(): PollResult {
        val received = ArrayList<Pair<Contact, ChatMessage>>()
        val errors = ArrayList<String>()
        var rejected = 0
        pollLock.lock()
        try {
            val contacts = synchronized(this) {
                ensureOpen()
                groupChanges = 0
                state.contacts.values.toList()
            }
            for (c in contacts) {
                try {
                    rejected += pollContact(c, received)
                } catch (ex: ClosedException) {
                    throw ex
                } catch (ex: Exception) {
                    errors.add("${c.name} : ${ex.message}")
                }
            }
            return synchronized(this) {
                val cutoff = now() - GROUP_PENDING_SECONDS
                if (state.pendingGroup.removeAll { it.received < cutoff }) save()
                purgeHistory()
                PollResult(received, rejected, errors, groupChanges)
            }
        } finally {
            pollLock.unlock()
        }
    }

    private fun expired(m: ChatMessage, cutoff: Long) =
        m.ts < cutoff && m.status != MessageStatus.ALERT && m.status != MessageStatus.RELAY_CHANGE

    @Synchronized
    fun countOlderThan(seconds: Long, now: Long = System.currentTimeMillis() / 1000): Int {
        if (seconds <= 0) return 0
        val cutoff = now - seconds
        return state.contacts.values.sumOf { c -> c.messages.count { expired(it, cutoff) } } +
            state.groups.values.sumOf { g -> g.messages.count { it.event == null && it.ts < cutoff } }
    }

    @Synchronized
    fun purgeHistory(now: Long = System.currentTimeMillis() / 1000): Int {
        val seconds = state.historySeconds
        if (seconds <= 0) return 0
        val cutoff = now - seconds
        var n = 0
        for (c in state.contacts.values) {
            val before = c.messages.size
            c.messages.removeAll { expired(it, cutoff) }
            n += before - c.messages.size
        }
        for (g in state.groups.values) {
            val before = g.messages.size
            g.messages.removeAll { it.event == null && it.ts < cutoff }
            n += before - g.messages.size
        }
        if (n > 0) save()
        return n
    }

    @Synchronized
    fun setHistory(seconds: Long): Int {
        require(seconds >= 0)
        state.historySeconds = seconds
        save()
        return purgeHistory()
    }

    private fun pollContact(c: Contact, out: MutableList<Pair<Contact, ChatMessage>>): Int {
        var rejected = 0
        while (true) {
            val box: MyBox
            val after: Long
            synchronized(this) {
                ensureOpen()
                box = c.myBox ?: return rejected
                if (state.contacts[c.name] !== c || (c.ik == null && c.pairSecret == null)) return rejected
                after = box.lastSeq
            }
            val client = clientFor(box.relay)
            val (recs, more) = client.fetch(box.boxId, box.readSeed, after)
            if (recs.isEmpty()) return rejected
            val upto = synchronized(this) {
                ensureOpen()
                if (state.contacts[c.name] !== c) return rejected
                for (r in recs) {
                    if (r.seq <= box.lastSeq) continue
                    if (c.ik == null) {
                        if (!completePairing(c, r.blob)) rejected++
                        box.lastSeq = r.seq
                        continue
                    }
                    try {
                        val e = env(c)
                        val p = decodeInner(session(c, e).decrypt(e, r.blob))
                        val id = b64(p.id)
                        val ts = minOf(p.ts, System.currentTimeMillis() / 1000)
                        if ((p.type == TYPE_GROUP_TEXT || p.type == TYPE_GROUP_CTL) && id !in c.seen) {
                            c.seen.addLast(id)
                            while (c.seen.size > 500) c.seen.removeFirst()
                            handleGroup(c.ik!!, p.type, p.id, ts, p.body)
                        } else if ((p.type == TYPE_TEXT || p.type == TYPE_ALERT || p.type == TYPE_RELAY_CHANGE) && id !in c.seen) {
                            c.seen.addLast(id)
                            while (c.seen.size > 500) c.seen.removeFirst()
                            val m = when (p.type) {
                                TYPE_ALERT -> {
                                    c.burned = true
                                    markGone(c.ik!!, Gone.ALERT)
                                    ChatMessage(p.id, false, ts, "", MessageStatus.ALERT)
                                }
                                TYPE_RELAY_CHANGE -> {
                                    c.burned = true
                                    markGone(c.ik!!, Gone.RELAY_CHANGE)
                                    ChatMessage(p.id, false, ts, "", MessageStatus.RELAY_CHANGE)
                                }
                                else -> ChatMessage(p.id, false, ts, p.body.toString(Charsets.UTF_8), MessageStatus.RECEIVED)
                            }
                            c.messages.add(m)
                            out.add(c to m)
                        }
                    } catch (ex: CryptoException) {
                        rejected++
                    }
                    box.lastSeq = r.seq
                }
                save()
                box.lastSeq
            }
            client.ack(box.boxId, box.readSeed, upto)
            if (!more || upto <= after) return rejected
        }
    }

    fun sendAlerts(timeoutMs: Long = 5_000, type: Byte = TYPE_ALERT): Int {
        require(type == TYPE_ALERT || type == TYPE_RELAY_CHANGE)
        val jobs = ArrayList<Pair<TheirBox, ByteArray>>()
        synchronized(this) {
            for (c in state.contacts.values) {
                val their = c.their ?: continue
                if (!c.ready || c.burned) continue
                runCatching { jobs.add(their to seal(c, type, randomBytes(16), now(), ByteArray(0))) }
            }
            if (jobs.isEmpty()) return 0
            runCatching { save() }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(jobs.size, 8)) { r ->
            Thread(r, "alerte").apply { isDaemon = true }
        }
        val ok = java.util.concurrent.atomic.AtomicInteger()
        val perRequest = maxOf(1_000L, timeoutMs - 500).toInt()
        for ((their, blob) in jobs) {
            pool.execute {
                runCatching { alertClientFor(their.relay, perRequest).deposit(their.writeId, blob) }.onSuccess { ok.incrementAndGet() }
            }
        }
        pool.shutdown()
        pool.awaitTermination(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        pool.shutdownNow()
        return ok.get()
    }

    @Synchronized
    fun resetSession(name: String) {
        contact(name).session = null
        save()
    }

    fun removeContact(name: String) {
        val box = synchronized(this) {
            val c = contact(name)
            state.contacts.remove(name)
            c.ik?.let { pairsChanged(it) }
            save()
            c.myBox
        }
        box?.let { runCatching { clientFor(it.relay).deleteBox(it.boxId, it.readSeed) } }
    }

    private fun now() = System.currentTimeMillis() / 1000

    private fun contactByIk(ik: ByteArray) = state.contacts.values.firstOrNull { it.ik?.contentEquals(ik) == true }

    private fun reachable(ik: ByteArray): Contact? = contactByIk(ik)?.takeIf { it.ready && !it.burned }

    @Synchronized
    fun contactNameOf(ik: ByteArray): String? = contactByIk(ik)?.name

    @Synchronized
    fun isReachable(ik: ByteArray): Boolean = reachable(ik) != null

    private fun seal(c: Contact, type: Byte, id: ByteArray, ts: Long, body: ByteArray): ByteArray {
        val e = env(c)
        return session(c, e).encrypt(e, encodeInner(Plain(type, id, ts, body)))
    }

    private fun group(key: String) = state.groups[key] ?: throw IllegalArgumentException("groupe $key inconnu")

    private fun checkGroupName(name: String): String {
        val n = name.trim()
        require(n.isNotEmpty() && n.length <= GROUP_NAME_MAX) { tr("nom de groupe invalide (1 à 32 caractères)", "invalid group name (1 to 32 characters)") }
        return n
    }

    private fun pickReady(names: Collection<String>): List<ByteArray> = names.toSet().map { n ->
        val c = contact(n)
        check(c.ready && !c.burned) { "contact $n non prêt" }
        c.ik!!
    }

    private fun insert(g: Group, m: GroupMessage) {
        val i = g.messages.indexOfFirst { it.ts > m.ts }
        if (i < 0) g.messages.add(m) else g.messages.add(i, m)
        groupChanges++
    }

    private fun addEvent(g: Group, ev: GroupEvent, author: ByteArray?, subjects: List<ByteArray> = emptyList(), text: String = "") =
        insert(g, GroupMessage(randomBytes(16), false, now(), author, text, MessageStatus.RECEIVED, ev, subjects))

    private fun active(g: Group, ik: ByteArray) = !ik.contentEquals(me) && !g.gone.containsKey(b64(ik))

    private fun recipients(g: Group): List<Contact> = g.members.filter { active(g, it) }.mapNotNull { reachable(it) }

    private fun enqueue(ik: ByteArray, type: Byte, body: ByteArray) {
        val c = reachable(ik) ?: return
        state.outbox.add(OutItem(ik, seal(c, type, randomBytes(16), now(), body), now()))
    }

    private fun ctl(g: Group, action: Byte, data: ByteArray) = GroupCodec.ctl(GroupCtl(g.id, action, g.version, data))

    private fun publishList(g: Group, to: Collection<ByteArray>, departure: Boolean = false) {
        val body = ctl(g, GROUP_ACT_LIST, GroupCodec.list(GroupList(g.name, g.members, departure, g.salt ?: ByteArray(GROUP_ID_LEN))))
        for (ik in to) if (active(g, ik)) enqueue(ik, TYPE_GROUP_CTL, body)
    }

    private fun sendAck(g: Group) {
        val missing = g.members.filter { !it.contentEquals(me) && reachable(it) == null }
        val body = ctl(g, GROUP_ACT_ACK, GroupCodec.ack(missing))
        for (ik in g.members) if (active(g, ik)) enqueue(ik, TYPE_GROUP_CTL, body)
    }

    @Synchronized
    fun createGroup(name: String, contactNames: Collection<String>): String {
        val n = checkGroupName(name)
        val picked = pickReady(contactNames)
        require(picked.size >= GROUP_MIN_PICK) { tr("choisir au moins 2 contacts", "choose at least 2 contacts") }
        require(picked.size < GROUP_MAX) { tr("groupe complet : 20 membres au plus", "group full: 20 members at most") }
        val salt = randomBytes(GROUP_ID_LEN)
        val g = Group(groupId(me, salt), n, me, salt)
        g.version = 1
        g.members = listOf(me) + picked
        state.groups[g.key] = g
        addEvent(g, GroupEvent.CREATED, me)
        publishList(g, g.members)
        save()
        return g.key
    }

    private fun creatorGroup(key: String): Group {
        val g = group(key)
        check(g.creator.contentEquals(me) && !g.removed && !g.frozen) { "groupe $key : action réservée au créateur" }
        return g
    }

    @Synchronized
    fun addMembers(key: String, contactNames: Collection<String>) {
        val g = creatorGroup(key)
        check(g.salt != null) { "groupe $key : ancien format" }
        val picked = pickReady(contactNames).filter { !g.isMember(it) }
        if (picked.isEmpty()) return
        require(g.members.size + picked.size <= GROUP_MAX) { tr("groupe complet : 20 membres au plus", "group full: 20 members at most") }
        g.version++
        g.members = g.members + picked
        picked.forEach { g.gone.remove(b64(it)) }
        addEvent(g, GroupEvent.MEMBERS_ADDED, me, picked)
        publishList(g, g.members)
        save()
    }

    @Synchronized
    fun removeMember(key: String, ik: ByteArray) {
        val g = creatorGroup(key)
        if (ik.contentEquals(me) || !g.isMember(ik) || g.members.size <= 2) return
        val old = g.members
        g.version++
        g.members = old.filter { !it.contentEquals(ik) }
        g.acks.remove(b64(ik))
        addEvent(g, GroupEvent.MEMBERS_REMOVED, me, listOf(ik))
        publishList(g, old)
        save()
    }

    @Synchronized
    fun renameGroup(key: String, name: String) {
        val g = creatorGroup(key)
        val n = checkGroupName(name)
        if (n == g.name) return
        g.version++
        g.name = n
        addEvent(g, GroupEvent.RENAMED, me, text = n)
        publishList(g, g.members)
        save()
    }

    @Synchronized
    fun leaveGroup(key: String) {
        val g = group(key)
        if (!g.removed) {
            val body = ctl(g, GROUP_ACT_LEAVE, ByteArray(0))
            for (c in recipients(g)) enqueue(c.ik!!, TYPE_GROUP_CTL, body)
        }
        state.groups.remove(key)
        save()
    }

    @Synchronized
    fun deleteGroup(key: String) {
        state.groups.remove(key)
        save()
    }

    @Synchronized
    fun missingPairs(key: String): List<Pair<ByteArray, ByteArray?>> {
        val g = group(key)
        if (g.removed) return emptyList()
        val out = ArrayList<Pair<ByteArray, ByteArray?>>()
        val live = g.members.filter { active(g, it) }
        for (x in live) if (reachable(x) == null) out.add(x to null)
        val seen = HashSet<String>()
        for (a in live) {
            val ack = g.acks[b64(a)] ?: continue
            for (b in ack.missing) {
                if (b.contentEquals(me) || !g.isMember(b) || !active(g, b)) continue
                val k = listOf(b64(a), b64(b)).sorted().joinToString("|")
                if (seen.add(k)) out.add(a to b)
            }
        }
        return out
    }

    private fun deliverGroup(msg: GroupMessage, jobs: List<Job>) {
        for (j in jobs.toMutableList().also { it.shuffle(RNG) }) {
            if (closed) break
            pause()
            val ok = runCatching {
                ensureOpen()
                clientFor(j.box.relay).deposit(j.box.writeId, j.blob)
            }.isSuccess
            if (ok) synchronized(this) {
                msg.retries.removeAll { it.ik.contentEquals(j.ik) }
                msg.sent++
                saveIfOpen()
            }
        }
        synchronized(this) {
            msg.status = if (msg.sent == 0) MessageStatus.FAILED else MessageStatus.SENT
            saveIfOpen()
        }
    }

    fun sendGroup(key: String, text: String): GroupMessage {
        val jobs = ArrayList<Job>()
        val msg: GroupMessage
        synchronized(this) {
            ensureOpen()
            val g = group(key)
            check(!g.removed) { tr("Vous ne faites plus partie de ce groupe.", "You are no longer in this group.") }
            val body = text.toByteArray(Charsets.UTF_8)
            require(body.size <= MAX_GROUP_TEXT) { tr("message trop long (${body.size} octets, max $MAX_GROUP_TEXT)", "message too long (${body.size} bytes, max $MAX_GROUP_TEXT)") }
            val rcpt = recipients(g)
            check(rcpt.isNotEmpty()) { tr("aucun membre joignable dans ce groupe", "no reachable member in this group") }
            val id = randomBytes(16)
            val ts = now()
            val inner = GroupCodec.text(GroupText(g.id, g.version, body))
            for (c in rcpt) jobs.add(Job(c.ik!!, c.their!!, seal(c, TYPE_GROUP_TEXT, id, ts, inner)))
            msg = GroupMessage(id, true, ts, me, text, MessageStatus.SENDING)
            msg.total = jobs.size
            jobs.forEach { msg.retries.add(Retry(it.ik, it.blob)) }
            g.seen.addLast(b64(id))
            insert(g, msg)
            save()
        }
        deliverGroup(msg, jobs)
        return msg
    }

    fun resendGroup(key: String, id: ByteArray) {
        val jobs: List<Job>
        val msg: GroupMessage
        synchronized(this) {
            ensureOpen()
            val g = group(key)
            msg = g.messages.firstOrNull { it.outgoing && it.id.contentEquals(id) } ?: return
            if (msg.retries.isEmpty() || msg.status == MessageStatus.SENDING) return
            jobs = msg.retries.mapNotNull { r -> reachable(r.ik)?.let { Job(r.ik, it.their!!, r.blob) } }
            msg.retries.removeAll { x -> jobs.none { it.ik.contentEquals(x.ik) } }
            msg.status = MessageStatus.SENDING
            save()
        }
        deliverGroup(msg, jobs)
    }

    fun flushOutbox(): Int {
        if (!flushing.compareAndSet(false, true)) return 0
        try {
            val jobs: List<Pair<OutItem, Job>>
            synchronized(this) {
                ensureOpen()
                val cutoff = now() - OUTBOX_SECONDS
                if (state.outbox.removeAll { it.created < cutoff || reachable(it.ik) == null }) save()
                jobs = state.outbox.map { it to Job(it.ik, reachable(it.ik)!!.their!!, it.blob) }
            }
            var ok = 0
            for ((item, j) in jobs.toMutableList().also { it.shuffle(RNG) }) {
                if (closed) break
                pause()
                val sent = runCatching {
                    ensureOpen()
                    clientFor(j.box.relay).deposit(j.box.writeId, j.blob)
                }.isSuccess
                if (sent) {
                    synchronized(this) { state.outbox.remove(item) }
                    ok++
                }
            }
            if (ok > 0) synchronized(this) { saveIfOpen() }
            return ok
        } finally {
            flushing.set(false)
        }
    }

    @Synchronized
    fun hasOutbox(): Boolean = state.outbox.isNotEmpty()

    private fun queue(from: ByteArray, type: Byte, id: ByteArray, ts: Long, body: ByteArray, received: Long = now()) {
        if (state.pendingGroup.any { it.id.contentEquals(id) && it.from.contentEquals(from) }) return
        state.pendingGroup.add(PendingGroup(from, type, id, ts, body, received))
        while (state.pendingGroup.size > GROUP_PENDING_MAX) state.pendingGroup.removeAt(0)
    }

    private fun replayPending(g: Group) {
        val items = state.pendingGroup.filter { it.body.size >= GROUP_ID_LEN && it.body.copyOfRange(0, GROUP_ID_LEN).contentEquals(g.id) }
        if (items.isEmpty()) return
        state.pendingGroup.removeAll(items)
        for (p in items) handleGroup(p.from, p.type, p.id, p.ts, p.body, p.received)
    }

    internal fun receiveGroupForTest(from: ByteArray, type: Byte, body: ByteArray, received: Long) = synchronized(this) {
        handleGroup(from, type, randomBytes(16), now(), body, received)
    }

    internal fun enqueueForTest(ik: ByteArray, type: Byte, body: ByteArray) = synchronized(this) {
        enqueue(ik, type, body)
        save()
    }

    private fun handleGroup(from: ByteArray, type: Byte, id: ByteArray, ts: Long, body: ByteArray, received: Long = now()) {
        if (type == TYPE_GROUP_TEXT) {
            val t = GroupCodec.text(body) ?: return
            val g = state.groups[b64(t.gid)]
            if (g == null || (!g.isMember(from) && t.version > g.version)) return queue(from, type, id, ts, body, received)
            if (g.removed || !g.isMember(from) || !g.isMember(me)) return
            val k = b64(id)
            if (k in g.seen) return
            g.seen.addLast(k)
            while (g.seen.size > 2000) g.seen.removeFirst()
            insert(g, GroupMessage(id, false, ts, from, t.text.toString(Charsets.UTF_8), MessageStatus.RECEIVED))
            return
        }
        val c = GroupCodec.ctl(body) ?: return
        val g = state.groups[b64(c.gid)]
        when (c.action) {
            GROUP_ACT_LIST -> GroupCodec.list(c.data)?.let { acceptList(g, c.gid, from, c.version, it) }
            GROUP_ACT_LEAVE -> {
                if (g == null) return queue(from, type, id, ts, body, received)
                memberLeft(g, from)
            }
            GROUP_ACT_ACK -> {
                if (g == null || (!g.isMember(from) && c.version > g.version)) return queue(from, type, id, ts, body, received)
                val missing = GroupCodec.ack(c.data) ?: return
                if (!g.isMember(from)) return
                val prev = g.acks[b64(from)]
                if (prev == null || c.version >= prev.version) {
                    g.acks[b64(from)] = GroupAck(c.version, missing)
                    groupChanges++
                }
            }
        }
    }

    private fun acceptList(g: Group?, gid: ByteArray, from: ByteArray, version: Int, l: GroupList) {
        if (l.members.none { it.contentEquals(from) }) return
        val meIn = l.members.any { it.contentEquals(me) }
        if (g == null) {
            if (!meIn || version < 1 || !groupId(from, l.salt).contentEquals(gid)) return
            val ng = Group(gid, l.name, from, l.salt)
            ng.version = version
            ng.members = l.members
            state.groups[ng.key] = ng
            addEvent(ng, GroupEvent.ADDED_ME, from, listOf(from))
            sendAck(ng)
            replayPending(ng)
            return
        }
        if (!from.contentEquals(g.creator) || version <= g.version || g.frozen) return
        val old = g.members
        g.version = version
        if (!meIn) {
            g.members = l.members
            if (!g.removed) {
                g.removed = true
                addEvent(g, GroupEvent.REMOVED_ME, from)
            }
            return
        }
        if (g.removed) {
            g.removed = false
            addEvent(g, GroupEvent.ADDED_ME, from, listOf(from))
        }
        val added = l.members.filter { n -> !n.contentEquals(me) && old.none { it.contentEquals(n) } }
        val removed = old.filter { o -> !o.contentEquals(me) && l.members.none { it.contentEquals(o) } }
        if (removed.isNotEmpty()) {
            if (l.departure) {
                for (r in removed) if (g.gone[b64(r)] != Gone.LEFT) {
                    g.gone[b64(r)] = Gone.LEFT
                    addEvent(g, GroupEvent.LEFT, r, listOf(r))
                }
            } else {
                addEvent(g, GroupEvent.MEMBERS_REMOVED, from, removed)
            }
            removed.forEach { g.acks.remove(b64(it)) }
        }
        if (added.isNotEmpty()) {
            added.forEach { g.gone.remove(b64(it)) }
            addEvent(g, GroupEvent.MEMBERS_ADDED, from, added)
        }
        if (l.name != g.name) {
            g.name = l.name
            addEvent(g, GroupEvent.RENAMED, from, text = l.name)
        }
        g.members = l.members
        sendAck(g)
        replayPending(g)
    }

    private fun freeze(g: Group) {
        if (g.frozen) return
        g.frozen = true
        addEvent(g, GroupEvent.FROZEN, null)
    }

    private fun memberLeft(g: Group, from: ByteArray) {
        if (!g.isMember(from) || g.gone.containsKey(b64(from))) return
        g.gone[b64(from)] = Gone.LEFT
        addEvent(g, GroupEvent.LEFT, from, listOf(from))
        if (from.contentEquals(g.creator)) {
            freeze(g)
        } else if (g.creator.contentEquals(me) && !g.frozen && !g.removed && g.members.size > 2) {
            g.version++
            g.members = g.members.filter { !it.contentEquals(from) }
            g.acks.remove(b64(from))
            publishList(g, g.members, departure = true)
        }
    }

    private fun markGone(ik: ByteArray, why: Gone) {
        for (g in state.groups.values) {
            if (!g.isMember(ik) || g.gone.containsKey(b64(ik))) continue
            g.gone[b64(ik)] = why
            addEvent(g, if (why == Gone.ALERT) GroupEvent.ALERT else GroupEvent.RELAY_CHANGE, ik, listOf(ik))
            if (ik.contentEquals(g.creator)) freeze(g)
        }
    }

    companion object {
        private val RNG = java.security.SecureRandom()

        fun createIdentity(relay: RelayRef, clientFor: (RelayRef) -> Relay = { RelayClient(it) }): AppState {
            clientFor(relay).check()
            return AppState.newIdentity(relay)
        }
    }
}
