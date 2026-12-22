package app.paranoid

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.paranoid.core.AppState
import app.paranoid.core.ClosedException
import app.paranoid.core.Contact
import app.paranoid.core.GROUP_MAX
import app.paranoid.core.Gone
import app.paranoid.core.Group
import app.paranoid.core.GroupEvent
import app.paranoid.core.GroupMessage
import app.paranoid.core.MAX_GROUP_TEXT
import app.paranoid.core.LockBox
import app.paranoid.core.MAX_TEXT
import app.paranoid.core.MessageStatus
import app.paranoid.core.Messenger
import app.paranoid.core.RelayDirectory
import app.paranoid.core.RelayRef
import app.paranoid.core.TYPE_RELAY_CHANGE
import app.paranoid.core.formatFingerprint
import app.paranoid.core.b64
import app.paranoid.core.randomBytes
import app.paranoid.core.parseFingerprint
import app.paranoid.core.safetyNumber
import app.paranoid.core.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Loading : Screen
    data object Setup : Screen
    data class SetCodes(val migrating: Boolean) : Screen
    data object ChangeCodes : Screen
    data object ChangeRelay : Screen
    data object Learn : Screen
    data object Settings : Screen
    data object MyInfo : Screen
    data object NewGroup : Screen
    data class GroupChat(val key: String) : Screen
    data class GroupMembers(val key: String) : Screen
    data class AddGroupMembers(val key: String) : Screen
    data object Locked : Screen
    data object Contacts : Screen
    data object AddContact : Screen
    data class Chat(val name: String) : Screen
    data class Fatal(val message: String) : Screen
}

data class ContactRow(
    val name: String,
    val ready: Boolean,
    val safety: String?,
    val lastText: String?,
    val lastTs: Long,
    val burned: Boolean,
)

data class MessageRow(
    val key: String,
    val outgoing: Boolean,
    val text: String,
    val ts: Long,
    val status: MessageStatus,
    val id: String = "",
    val canResend: Boolean = false,
)

data class GroupRow(val key: String, val name: String, val subtitle: String, val lastTs: Long)

data class GroupMessageRow(
    val key: String,
    val id: String,
    val outgoing: Boolean,
    val author: String?,
    val text: String,
    val ts: Long,
    val status: MessageStatus,
    val sent: Int,
    val total: Int,
    val canResend: Boolean,
    val event: Boolean,
)

enum class MemberState { ME, OK, NO_ACK, NOT_CONTACT, ALERT, RELAY_CHANGE, LEFT }

data class MemberRow(val ik: String, val label: String, val creator: Boolean, val state: MemberState, val fpStart: String)

data class GroupUi(
    val key: String,
    val name: String,
    val memberCount: Int,
    val iAmCreator: Boolean,
    val removed: Boolean,
    val frozen: Boolean,
    val canAdd: Boolean,
    val messages: List<GroupMessageRow>,
    val warnings: List<String>,
    val members: List<MemberRow>,
)

private const val AUTO_LOCK_MS = 60_000L

const val NO_RELAY_URL = "https://relay.invalid"

data class RelayRow(val name: String, val url: String, val fp: String, val version: String, val lastSeen: Long, val online: Boolean)

data class AddFlow(val name: String = "", val invite: String? = null)

data class Ui(
    val screen: Screen = Screen.Loading,
    val mySafety: String = "",
    val relayUrl: String = "",
    val relayFp: String = "",
    val historySeconds: Long = 0,
    val contacts: List<ContactRow> = emptyList(),
    val groups: List<GroupRow> = emptyList(),
    val group: GroupUi? = null,
    val chat: List<MessageRow> = emptyList(),
    val add: AddFlow = AddFlow(),
    val busy: Boolean = false,
    val error: String? = null,
    val info: String? = null,
    val connectionError: String? = null,
    val directory: List<RelayRow>? = null,
    val probedUrl: String? = null,
    val probedFp: String? = null,
    val noRelay: Boolean = false,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = StateStore(app)

    @Volatile
    private var messenger: Messenger? = null
    private val uiLock = Any()
    private val drafts = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var backgroundAt = 0L

    private var pending: AppState? = null
    private var duressJob: Job? = null
    private var autoLockJob: Job? = null

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui

    val maxText = MAX_TEXT
    val maxGroupText = MAX_GROUP_TEXT
    val groupMax = GROUP_MAX
    val minCode = LockBox.MIN_CODE_LENGTH

    fun draft(key: String): String = drafts[key] ?: ""

    fun setDraft(key: String, text: String) {
        if (text.isEmpty()) drafts.remove(key) else drafts[key] = text
    }

    private fun update(m: Messenger, change: (Ui) -> Ui) = synchronized(uiLock) {
        if (messenger === m) _ui.update(change)
    }

    private fun closeSession(next: Ui) {
        messenger?.close()
        drafts.clear()
        synchronized(uiLock) {
            messenger = null
            _ui.value = next
        }
    }

    private fun persist(s: AppState) {
        store.save(s)
        refresh()
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (store.status()) {
                    StateStore.Status.EMPTY -> _ui.update { it.copy(screen = Screen.Setup) }
                    StateStore.Status.LOCKED -> _ui.update { it.copy(screen = Screen.Locked) }
                    StateStore.Status.LEGACY -> {
                        pending = store.openLegacy()
                        _ui.update { it.copy(screen = Screen.SetCodes(migrating = true)) }
                    }
                }
            } catch (e: Exception) {
                _ui.update { it.copy(screen = Screen.Fatal(e.message ?: e.toString())) }
            }
        }
    }

    private fun rows(c: Contact) = ContactRow(
        name = c.name,
        ready = c.ready,
        safety = c.ik?.let { safetyNumber(it) },
        lastText = c.messages.lastOrNull()?.text,
        lastTs = c.messages.lastOrNull()?.ts ?: 0,
        burned = c.burned,
    )

    private fun label(m: Messenger, ik: ByteArray): String = when {
        ik.contentEquals(m.state.ik) -> tr("Vous", "You")
        else -> m.contactNameOf(ik) ?: safetyNumber(ik).take(9).let { tr("Membre non appairé ($it)", "Unpaired member ($it)") }
    }

    private fun eventText(m: Messenger, g: Group, e: GroupMessage): String {
        val x = e.author?.let { label(m, it) } ?: ""
        val list = e.subjects.joinToString(", ") { label(m, it) }
        val s0 = e.subjects.firstOrNull()?.let { label(m, it) } ?: x
        return when (e.event!!) {
            GroupEvent.CREATED -> tr("Groupe créé", "Group created")
            GroupEvent.ADDED_ME -> tr("$x vous a ajouté au groupe", "$x added you to the group")
            GroupEvent.MEMBERS_ADDED -> tr("Membres ajoutés : $list", "Members added: $list")
            GroupEvent.MEMBERS_REMOVED -> tr("Membres retirés : $list", "Members removed: $list")
            GroupEvent.LEFT -> tr("$s0 a quitté le groupe", "$s0 left the group")
            GroupEvent.RENAMED -> tr("Groupe renommé : ${e.text}", "Group renamed: ${e.text}")
            GroupEvent.REMOVED_ME -> tr("Vous avez été retiré du groupe", "You were removed from the group")
            GroupEvent.ALERT -> tr("$s0 a utilisé son code de destruction", "$s0 used their destruction code")
            GroupEvent.RELAY_CHANGE -> tr("$s0 a changé de relais", "$s0 changed relay")
            GroupEvent.FROZEN -> tr("La liste des membres ne peut plus changer.", "The member list can no longer change.")
        }
    }

    private fun groupRow(m: Messenger, g: Group): GroupRow {
        val me = m.state.ik
        val last = g.messages.lastOrNull { it.event == null }
        val sub = when {
            g.removed -> tr("Vous avez été retiré du groupe", "You were removed from the group")
            last != null && last.outgoing -> tr("Vous : ${last.text}", "You: ${last.text}")
            last != null -> label(m, last.author!!).let { tr("$it : ${last.text}", "$it: ${last.text}") }
            g.frozen -> tr("Liste des membres figée", "Member list frozen")
            g.creator.contentEquals(me) -> tr("Groupe créé", "Group created")
            else -> label(m, g.creator).let { tr("$it vous a ajouté", "$it added you") }
        }
        return GroupRow(g.key, g.name, sub, g.messages.lastOrNull()?.ts ?: 0)
    }

    private fun groupUi(m: Messenger, g: Group): GroupUi {
        val me = m.state.ik
        val messages = g.messages.map {
            GroupMessageRow(
                key = b64(it.id) + it.outgoing + (it.event?.ordinal ?: -1),
                id = b64(it.id),
                outgoing = it.outgoing,
                author = if (it.event == null && !it.outgoing) it.author?.let { a -> label(m, a) } else null,
                text = if (it.event != null) eventText(m, g, it) else it.text,
                ts = it.ts,
                status = it.status,
                sent = it.sent,
                total = it.total,
                canResend = it.outgoing && it.retries.isNotEmpty() && it.status != MessageStatus.SENDING,
                event = it.event != null,
            )
        }
        val warnings = runCatching { m.missingPairs(g.key) }.getOrDefault(emptyList()).map { (a, b) ->
            if (b == null) {
                label(m, a).let { tr("$it et vous n'êtes pas contacts : vous ne recevrez pas les messages l'un de l'autre.", "$it and you are not contacts: you will not receive each other's messages.") }
            } else {
                val x = label(m, a)
                val y = label(m, b)
                tr("$x et $y ne sont pas contacts : ils ne recevront pas les messages l'un de l'autre.", "$x and $y are not contacts: they will not receive each other's messages.")
            }
        }
        val members = g.members.map { ik ->
            val k = b64(ik)
            val state = when {
                ik.contentEquals(me) -> MemberState.ME
                g.gone[k] == Gone.ALERT -> MemberState.ALERT
                g.gone[k] == Gone.RELAY_CHANGE -> MemberState.RELAY_CHANGE
                g.gone[k] == Gone.LEFT -> MemberState.LEFT
                !m.isReachable(ik) -> MemberState.NOT_CONTACT
                g.acks.containsKey(k) || ik.contentEquals(g.creator) -> MemberState.OK
                else -> MemberState.NO_ACK
            }
            MemberRow(k, label(m, ik), ik.contentEquals(g.creator), state, safetyNumber(ik).take(9))
        }
        return GroupUi(g.key, g.name, g.members.size, g.creator.contentEquals(me), g.removed, g.frozen, g.salt != null, messages, warnings, members)
    }

    private fun groupKey(s: Screen): String? = when (s) {
        is Screen.GroupChat -> s.key
        is Screen.GroupMembers -> s.key
        is Screen.AddGroupMembers -> s.key
        else -> null
    }

    private fun refresh(screen: Screen? = null) {
        val m = messenger ?: return
        synchronized(m) {
            if (messenger !== m) return
            val contacts = m.state.contacts.values.map(::rows).sortedByDescending { it.lastTs }
            val groups = m.state.groups.values.map { groupRow(m, it) }.sortedByDescending { it.lastTs }
            update(m) { cur ->
                var target = screen ?: cur.screen
                val gk = groupKey(target)
                val g = gk?.let { m.state.groups[it] }
                if (gk != null && g == null) target = Screen.Contacts
                val chat = (target as? Screen.Chat)?.let { s ->
                    m.state.contacts[s.name]?.messages?.map {
                        MessageRow(
                            b64(it.id) + it.outgoing, it.outgoing, it.text, it.ts, it.status, b64(it.id),
                            it.outgoing && it.status == MessageStatus.FAILED && it.retries.isNotEmpty(),
                        )
                    }
                } ?: emptyList()
                cur.copy(
                    screen = target, mySafety = m.safetyNumber,
                    relayUrl = if (m.state.relay.url == NO_RELAY_URL) "" else m.state.relay.url,
                    relayFp = if (m.state.relay.url == NO_RELAY_URL) "" else formatFingerprint(m.state.relay.fp),
                    noRelay = m.state.relay.url == NO_RELAY_URL, historySeconds = m.state.historySeconds,
                    contacts = contacts, chat = chat, groups = groups, group = g?.let { groupUi(m, it) },
                )
            }
        }
    }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null) }
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: ClosedException) {
            } catch (e: Exception) {
                _ui.update { it.copy(error = e.message ?: e.toString()) }
                withContext(Dispatchers.IO) { refresh() }
            } finally {
                _ui.update { it.copy(busy = false) }
            }
        }
    }

    fun goContacts() = viewModelScope.launch(Dispatchers.IO) {
        _ui.update { it.copy(add = AddFlow(), error = null, info = null) }
        refresh(Screen.Contacts)
    }

    fun goAdd() {
        drafts.remove("addname")
        drafts.remove("pasted")
        _ui.update { it.copy(screen = Screen.AddContact, add = AddFlow(), error = null, info = null) }
    }

    fun addBack() {
        val a = _ui.value.add
        val c = messenger?.state?.contacts?.get(a.name)
        if (a.invite != null && c?.ready != true) {
            _ui.update { it.copy(add = AddFlow(a.name, null), error = null, info = null) }
        } else {
            goContacts()
        }
    }

    fun openChat(name: String) = viewModelScope.launch(Dispatchers.IO) {
        val c = messenger?.state?.contacts?.get(name)
        if (c != null && !c.ready && !c.burned) {
            _ui.update { it.copy(screen = Screen.AddContact, add = AddFlow(name, null), error = null, info = null) }
            createInvite(name)
        } else {
            refresh(Screen.Chat(name))
        }
    }

    fun dismissMessages() = _ui.update { it.copy(error = null, info = null) }

    fun setup(url: String, fp: String) = action {
        duressJob?.join()
        val relay = RelayRef(url.trim().trimEnd('/'), parseFingerprint(fp))
        require(relay.url.startsWith("https://")) { tr("l'adresse du relais doit commencer par https://", "the relay address must start with https://") }
        pending = Messenger.createIdentity(relay)
        store.beginNew()
        _ui.update { it.copy(screen = Screen.SetCodes(migrating = false)) }
    }

    fun checkUnlockCode(unlock: String, unlockAgain: String, new: Boolean): Boolean {
        val err = when {
            unlock != unlockAgain ->
                if (new) tr("les deux saisies du nouveau code de déverrouillage diffèrent", "the two entries of the new unlock code differ")
                else tr("les deux saisies du code de déverrouillage diffèrent", "the two entries of the unlock code differ")
            unlock.length < minCode ->
                tr("le code de déverrouillage doit faire au moins $minCode caractères", "the unlock code must be at least $minCode characters long")
            else -> null
        }
        _ui.update { it.copy(error = err, info = null) }
        return err == null
    }

    fun setCodes(unlock: String, unlockAgain: String, duress: String, duressAgain: String) = action {
        require(unlock == unlockAgain) { tr("les deux saisies du code de déverrouillage diffèrent", "the two entries of the unlock code differ") }
        require(duress == duressAgain) { tr("les deux saisies du code de destruction diffèrent", "the two entries of the destruction code differ") }
        LockBox.validateCodes(unlock, duress)
        val s = pending ?: error(tr("aucune identité en attente", "no pending identity"))
        store.setCodes(s, unlock, duress)
        pending = null
        messenger = Messenger(s, ::persist)
        refresh(Screen.Contacts)
    }

    fun unlock(code: String) = action {
        when (val r = store.unlock(code)) {
            StateStore.UnlockResult.Unlocked -> {
                messenger = Messenger(store.load(), ::persist).also {
                    it.recover()
                    it.purgeHistory()
                }
                refresh(Screen.Contacts)
            }
            StateStore.UnlockResult.Duress -> redButton(code)
            is StateStore.UnlockResult.Wrong ->
                error(if (r.waitSeconds > 0) tr("Code incorrect. Prochain essai dans ${r.waitSeconds} s.", "Wrong code. Next attempt in ${r.waitSeconds} s.") else tr("Code incorrect.", "Wrong code."))
            is StateStore.UnlockResult.Throttled -> error(tr("Trop d'essais. Nouvel essai possible dans ${r.waitSeconds} s.", "Too many attempts. Try again in ${r.waitSeconds} s."))
        }
    }

    private fun redButton(code: String) {
        messenger?.close()
        val old = runCatching { store.load() }.getOrNull()
        var fresh = AppState.newIdentity(old?.relay ?: RelayRef(NO_RELAY_URL, ByteArray(32)))
        closeSession(if (old != null) {
            Ui(screen = Screen.Contacts, mySafety = safetyNumber(fresh.ik), relayUrl = fresh.relay.url, relayFp = formatFingerprint(fresh.relay.fp))
        } else {
            Ui(screen = Screen.Contacts, mySafety = safetyNumber(fresh.ik), noRelay = true)
        })
        duressJob = viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            store.wipe()
            if (old == null) {
                runCatching { RelayDirectory.fetch(10_000).firstOrNull { it.online } }.getOrNull()?.let { r ->
                    fresh = AppState(fresh.identitySeed, fresh.x25519Priv, RelayRef(r.url, r.fp))
                    _ui.update { it.copy(relayUrl = r.url, relayFp = formatFingerprint(r.fp), noRelay = false) }
                }
            }
            runCatching {
                store.beginNew()
                store.setCodes(fresh, code, b64(randomBytes(24)))
                messenger = Messenger(fresh, ::persist)
            }
            if (old != null) runCatching { Messenger(old, persist = {}).sendAlerts(5_000) }
            old?.identitySeed?.fill(0)
            old?.x25519Priv?.fill(0)
        }
    }

    fun goChangeCodes() = _ui.update { it.copy(screen = Screen.ChangeCodes, error = null, info = null) }

    fun changeCodes(current: String, unlock: String, unlockAgain: String, duress: String, duressAgain: String) = action {
        require(unlock == unlockAgain) { tr("les deux saisies du nouveau code de déverrouillage diffèrent", "the two entries of the new unlock code differ") }
        require(duress == duressAgain) { tr("les deux saisies du nouveau code de destruction diffèrent", "the two entries of the new destruction code differ") }
        LockBox.validateCodes(unlock, duress)
        when (val r = store.changeCodes(current, unlock, duress)) {
            StateStore.UnlockResult.Unlocked -> {
                _ui.update { it.copy(info = tr("Codes modifiés.", "Codes changed.")) }
                refresh(Screen.Contacts)
            }
            StateStore.UnlockResult.Duress -> redButton(current)
            is StateStore.UnlockResult.Wrong ->
                error(if (r.waitSeconds > 0) tr("Code actuel incorrect. Prochain essai dans ${r.waitSeconds} s.", "Wrong current code. Next attempt in ${r.waitSeconds} s.") else tr("Code actuel incorrect.", "Wrong current code."))
            is StateStore.UnlockResult.Throttled -> error(tr("Trop d'essais. Nouvel essai possible dans ${r.waitSeconds} s.", "Too many attempts. Try again in ${r.waitSeconds} s."))
        }
    }

    fun goMyInfo() = _ui.update { it.copy(screen = Screen.MyInfo, error = null, info = null) }

    fun goSettings() = _ui.update { it.copy(screen = Screen.Settings, error = null, info = null) }

    fun countOlderThan(seconds: Long): Int = messenger?.countOlderThan(seconds) ?: 0

    fun setHistory(seconds: Long) = action {
        val m = messenger ?: return@action
        val n = m.setHistory(seconds)
        _ui.update { it.copy(info = if (n > 0) tr("$n message(s) effacé(s) de ce téléphone.", "$n message(s) erased from this phone.") else null) }
        refresh()
    }

    fun goChangeRelay() = _ui.update { it.copy(screen = Screen.ChangeRelay, error = null, info = null, directory = null, probedUrl = null, probedFp = null) }


    fun loadDirectory() = action {
        val list = RelayDirectory.fetch().map {
            RelayRow(it.name, it.url, formatFingerprint(it.fp), it.version, it.lastSeen, it.online)
        }
        _ui.update { it.copy(directory = list) }
    }

    fun probeRelay(url: String) = action {
        val u = url.trim().trimEnd('/')
        val fp = formatFingerprint(RelayDirectory.probeFingerprint(u))
        _ui.update { it.copy(probedUrl = u, probedFp = fp) }
    }

    fun keyProtection(): String = runCatching { store.keyProtection() }.getOrDefault(tr("Inconnue", "Unknown"))

    fun goLearn() = _ui.update { it.copy(screen = Screen.Learn, error = null, info = null) }

    fun changeRelay(current: String, url: String, fp: String) = action {
        val relay = RelayRef(url.trim().trimEnd('/'), parseFingerprint(fp))
        require(relay.url.startsWith("https://")) { tr("l'adresse du relais doit commencer par https://", "the relay address must start with https://") }
        when (val r = store.unlock(current)) {
            StateStore.UnlockResult.Unlocked -> Unit
            StateStore.UnlockResult.Duress -> return@action redButton(current)
            is StateStore.UnlockResult.Wrong ->
                error(if (r.waitSeconds > 0) tr("Code actuel incorrect. Prochain essai dans ${r.waitSeconds} s.", "Wrong current code. Next attempt in ${r.waitSeconds} s.") else tr("Code actuel incorrect.", "Wrong current code."))
            is StateStore.UnlockResult.Throttled -> error(tr("Trop d'essais. Nouvel essai possible dans ${r.waitSeconds} s.", "Too many attempts. Try again in ${r.waitSeconds} s."))
        }
        val fresh = Messenger.createIdentity(relay)
        val m = messenger ?: error(tr("application verrouillée", "app locked"))
        runCatching { m.sendAlerts(5_000, TYPE_RELAY_CHANGE) }
        m.close()
        store.wipe()
        m.state.identitySeed.fill(0)
        m.state.x25519Priv.fill(0)
        pending = fresh
        store.beginNew()
        closeSession(Ui(screen = Screen.SetCodes(migrating = false), info = tr("Relais changé. Choisir les codes de la nouvelle identité.", "Relay changed. Choose the codes of the new identity.")))
    }

    fun lock() {
        autoLockJob?.cancel()
        if (messenger == null) return
        closeSession(Ui(screen = Screen.Locked))
        store.lock()
    }

    fun onAppBackground() {
        backgroundAt = SystemClock.elapsedRealtime()
        if (messenger == null) return
        autoLockJob?.cancel()
        autoLockJob = viewModelScope.launch {
            delay(AUTO_LOCK_MS)
            lock()
        }
    }

    fun onAppForeground() {
        autoLockJob?.cancel()
        if (messenger == null) return
        if (backgroundAt > 0 && SystemClock.elapsedRealtime() - backgroundAt >= AUTO_LOCK_MS) lock() else pollNow()
    }

    fun createInvite(name: String) = action {
        val m = messenger ?: return@action
        val invite = m.invite(name)
        update(m) { it.copy(add = AddFlow(name.trim(), invite)) }
        refresh()
    }

    fun addScanned(name: String, invite: String) = action {
        val m = messenger ?: return@action
        m.state.contacts[name.trim()]?.let { if (it.ik == null) m.removeContact(it.name) }
        val c = m.join(name, invite)
        val sn = safetyNumber(c.ik!!)
        update(m) {
            it.copy(
                add = AddFlow(),
                info = tr("Appairage envoyé à ${c.name}.\n\nSon empreinte : $sn\n\nComparez-la de vive voix avec celle que ${c.name} voit comme « Mon empreinte ».", "Pairing sent to ${c.name}.\n\nTheir fingerprint: $sn\n\nCompare it out loud with what ${c.name} sees as “My fingerprint”."),
            )
        }
        refresh(Screen.Chat(c.name))
    }

    fun send(name: String, text: String) {
        if (text.isBlank()) return
        val m = messenger ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                m.send(name, text)
            } catch (e: Exception) {
                update(m) { it.copy(error = tr("Échec de l'envoi : ${e.message}", "Sending failed: ${e.message}")) }
            }
            refresh()
        }
    }

    fun resend(name: String, id: String) {
        val m = messenger ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { m.resend(name, unb64(id)) }
            refresh()
        }
    }

    private fun unb64(s: String): ByteArray = java.util.Base64.getUrlDecoder().decode(s)

    private fun flush() {
        val m = messenger ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { m.flushOutbox() }
            refresh()
        }
    }

    fun goNewGroup() {
        drafts.remove("newgroup")
        _ui.update { it.copy(screen = Screen.NewGroup, error = null, info = null) }
    }

    fun createGroup(name: String, picks: List<String>) = action {
        val m = messenger ?: return@action
        val key = m.createGroup(name, picks)
        refresh(Screen.GroupChat(key))
        flush()
    }

    fun openGroup(key: String) = viewModelScope.launch(Dispatchers.IO) {
        _ui.update { it.copy(error = null, info = null) }
        refresh(Screen.GroupChat(key))
    }

    fun goGroupMembers(key: String) = viewModelScope.launch(Dispatchers.IO) { refresh(Screen.GroupMembers(key)) }

    fun goAddGroupMembers(key: String) = viewModelScope.launch(Dispatchers.IO) { refresh(Screen.AddGroupMembers(key)) }

    fun addGroupMembers(key: String, picks: List<String>) = action {
        messenger?.addMembers(key, picks)
        refresh(Screen.GroupChat(key))
        flush()
    }

    fun removeGroupMember(key: String, ik: String) = action {
        messenger?.removeMember(key, unb64(ik))
        refresh()
        flush()
    }

    fun renameGroup(key: String, name: String) = action {
        messenger?.renameGroup(key, name)
        refresh()
        flush()
    }

    fun leaveGroup(key: String) = action {
        messenger?.leaveGroup(key)
        refresh(Screen.Contacts)
        flush()
    }

    fun deleteGroup(key: String) = action {
        messenger?.deleteGroup(key)
        refresh(Screen.Contacts)
    }

    fun sendGroup(key: String, text: String) {
        if (text.isBlank()) return
        val m = messenger ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                m.sendGroup(key, text)
            } catch (e: Exception) {
                update(m) { it.copy(error = tr("Échec de l'envoi : ${e.message}", "Sending failed: ${e.message}")) }
            }
            refresh()
        }
    }

    fun resendGroup(key: String, id: String) {
        val m = messenger ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { m.resendGroup(key, unb64(id)) }
            refresh()
        }
    }

    fun resetSession(name: String) = action {
        messenger?.resetSession(name)
        _ui.update { it.copy(info = tr("Session réinitialisée. $name doit faire de même de son côté.", "Session reset. $name must do the same on their side.")) }
        refresh()
    }

    fun removeContact(name: String) = action {
        messenger?.removeContact(name)
        refresh(Screen.Contacts)
    }

    fun wipeAll() = viewModelScope.launch(Dispatchers.IO) {
        closeSession(Ui(screen = Screen.Setup))
        store.wipe()
        pending = null
    }

    suspend fun pollLoop() {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val ok = withContext(Dispatchers.IO) { pollOnce() }
            delay(if (ok) 5_000 else 15_000)
        }
    }

    fun pollNow() {
        viewModelScope.launch(Dispatchers.IO) { pollOnce() }
    }

    private fun pollOnce(): Boolean {
        val m = messenger ?: return true
        return try {
            val r = m.poll()
            update(m) { it.copy(connectionError = r.errors.firstOrNull()) }
            if (r.received.isNotEmpty() || r.errors.isNotEmpty() || r.rejected > 0 || r.groupChanges > 0) refresh()
            if (m.hasOutbox()) flush()
            r.errors.isEmpty()
        } catch (e: ClosedException) {
            true
        } catch (e: Exception) {
            update(m) { it.copy(connectionError = e.message) }
            false
        }
    }
}
