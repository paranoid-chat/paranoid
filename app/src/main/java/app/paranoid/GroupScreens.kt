package app.paranoid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.paranoid.core.MessageStatus
import app.paranoid.core.tr

internal val GroupIcon: ImageVector by lazy {
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            pathData = addPathNodes(
                "M16 11c1.66 0 2.99-1.34 2.99-3S17.66 5 16 5c-1.66 0-3 1.34-3 3s1.34 3 3 3zm-8 0c1.66 0 2.99-1.34 2.99-3S9.66 5 8 5C6.34 5 5 6.34 5 8s1.34 3 3 3zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5c0-2.33-4.67-3.5-7-3.5zm8 0c-.29 0-.62.02-.97.05 1.16.84 1.97 1.97 1.97 3.45V19h6v-2.5c0-2.33-4.67-3.5-7-3.5z",
            ),
            fill = SolidColor(Color.Black),
        )
        .build()
}

@Composable
private fun ContactPicker(ui: Ui, exclude: Set<String>, max: Int, picked: Set<String>, onChange: (Set<String>) -> Unit) {
    val ready = ui.contacts.filter { it.ready && !it.burned && it.name !in exclude }.sortedBy { it.name.lowercase() }
    ready.forEach { c ->
        val on = c.name in picked
        val enabled = on || picked.size < max
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(if (on) picked - c.name else picked + c.name) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = on, onCheckedChange = null, enabled = enabled)
            Text(c.name, Modifier.padding(start = 8.dp))
        }
    }
    Text("${picked.size} / $max", style = MaterialTheme.typography.labelMedium)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewGroupScreen(ui: Ui, vm: MainViewModel) {
    var name by remember { mutableStateOf(vm.draft("newgroup")) }
    var picked by remember { mutableStateOf(setOf<String>()) }
    val anyReady = ui.contacts.any { it.ready && !it.burned }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Nouveau groupe", "New group")) },
                navigationIcon = { IconButton(onClick = { vm.goContacts() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Retour", "Back")) } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!anyReady) {
                Text(tr("Aucun contact prêt. Un groupe se crée avec des contacts dont l'appairage est terminé.", "No ready contacts. A group is created with contacts whose pairing is complete."))
            } else {
            OutlinedTextField(name, { name = it; vm.setDraft("newgroup", it) }, label = { Text(tr("Nom du groupe (visible par les membres)", "Group name (visible to members)")) },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Text(tr("Membres : contacts dont l'appairage est terminé. 19 au plus.", "Members: contacts whose pairing is complete. 19 at most."))
            Text(tr("Tous les membres doivent être contacts entre eux pour recevoir les messages de chacun.", "All members must be contacts with each other to receive everyone's messages."),
                style = MaterialTheme.typography.bodySmall)
            ContactPicker(ui, emptySet(), vm.groupMax - 1, picked) { picked = it }
            Button(
                onClick = { vm.createGroup(name, picked.toList()) },
                enabled = !ui.busy && name.isNotBlank() && picked.size >= 2,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (ui.busy) tr("Envoi de la liste…", "Sending the list…") else tr("Créer le groupe", "Create the group")) }
            }
        }
    }
    Messages(ui, vm)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddGroupMembersScreen(key: String, ui: Ui, vm: MainViewModel) {
    val g = ui.group ?: return
    var picked by remember { mutableStateOf(setOf<String>()) }
    val memberNames = g.members.map { it.label }.toSet()
    val room = vm.groupMax - g.memberCount
    val candidates = ui.contacts.any { it.ready && !it.burned && it.name !in memberNames }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Ajouter des membres", "Add members")) },
                navigationIcon = { IconButton(onClick = { vm.openGroup(key) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Retour", "Back")) } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!candidates || room <= 0) {
                Text(tr("Aucun autre contact prêt.", "No other ready contacts."))
            } else {
            Text(tr("Les nouveaux membres ne voient pas les messages précédents.", "New members do not see earlier messages."))
            ContactPicker(ui, memberNames, room, picked) { picked = it }
            Button(
                onClick = { vm.addGroupMembers(key, picked.toList()) },
                enabled = !ui.busy && picked.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(tr("Ajouter", "Add")) }
            }
        }
    }
    Messages(ui, vm)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupChatScreen(key: String, ui: Ui, vm: MainViewModel) {
    val g = ui.group ?: return
    var text by remember(key) { mutableStateOf(vm.draft("g:$key")) }
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var removeIk by remember { mutableStateOf<MemberRow?>(null) }
    var newName by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(g.messages.size) { if (g.messages.isNotEmpty()) list.animateScrollToItem(g.messages.size - 1) }
    val canManage = g.iAmCreator && !g.frozen && !g.removed

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(g.name)
                        Text(tr("${g.memberCount} membres", "${g.memberCount} members"), style = MaterialTheme.typography.labelSmall)
                    }
                },
                navigationIcon = { IconButton(onClick = { vm.goContacts() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Retour", "Back")) } },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Options") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(tr("Membres", "Members")) }, onClick = { menu = false; vm.goGroupMembers(key) })
                        if (canManage) {
                            if (g.canAdd) DropdownMenuItem(text = { Text(tr("Ajouter des membres", "Add members")) }, onClick = { menu = false; vm.goAddGroupMembers(key) })
                            if (g.memberCount > 2) {
                                DropdownMenuItem(text = { Text(tr("Retirer un membre", "Remove a member")) }, onClick = { menu = false; confirm = "pick" })
                            }
                            DropdownMenuItem(text = { Text(tr("Renommer le groupe", "Rename the group")) }, onClick = { menu = false; newName = g.name; confirm = "rename" })
                        }
                        if (g.removed) {
                            DropdownMenuItem(text = { Text(tr("Supprimer le groupe", "Delete the group")) }, onClick = { menu = false; confirm = "delete" })
                        } else {
                            DropdownMenuItem(text = { Text(tr("Quitter le groupe", "Leave the group")) }, onClick = { menu = false; confirm = "leave" })
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (g.removed) {
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Column(
                        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(tr("Vous ne faites plus partie de ce groupe.", "You are no longer in this group."), color = MaterialTheme.colorScheme.onErrorContainer)
                        Button(onClick = { confirm = "delete" }, modifier = Modifier.fillMaxWidth()) { Text(tr("Supprimer le groupe", "Delete the group")) }
                    }
                }
            } else {
                Surface(tonalElevation = 3.dp) {
                    Row(
                        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val bytes = text.toByteArray().size
                        val counter: (@Composable () -> Unit)? =
                            if (bytes > vm.maxGroupText - 300) {
                                { Text(tr("$bytes / ${vm.maxGroupText} octets", "$bytes / ${vm.maxGroupText} bytes")) }
                            } else {
                                null
                            }
                        OutlinedTextField(
                            text, { text = it; vm.setDraft("g:$key", it) }, modifier = Modifier.weight(1f), maxLines = 5,
                            placeholder = { Text("Message") },
                            isError = bytes > vm.maxGroupText,
                            supportingText = counter,
                        )
                        IconButton(
                            onClick = { vm.sendGroup(key, text); text = ""; vm.setDraft("g:$key", "") },
                            enabled = text.isNotBlank() && bytes <= vm.maxGroupText,
                        ) { Icon(Icons.AutoMirrored.Filled.Send, tr("Envoyer", "Send")) }
                    }
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            ConnectionBanner(ui)
            if (g.warnings.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        g.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onTertiaryContainer) }
                    }
                }
            }
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), state = list) {
                items(g.messages, key = { it.key }) { m -> GroupBubble(m) { vm.resendGroup(key, m.id) } }
            }
        }
    }

    when (confirm) {
        "pick" -> AlertDialog(
            onDismissRequest = { confirm = null },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("Annuler", "Cancel")) } },
            title = { Text(tr("Retirer un membre", "Remove a member")) },
            text = {
                Column {
                    g.members.filter { it.state != MemberState.ME }.forEach { mb ->
                        TextButton(onClick = { removeIk = mb; confirm = "remove" }, modifier = Modifier.fillMaxWidth()) { Text(mb.label) }
                    }
                }
            },
        )
        "remove" -> removeIk?.let { mb ->
            AlertDialog(
                onDismissRequest = { confirm = null },
                confirmButton = { TextButton(onClick = { confirm = null; vm.removeGroupMember(key, mb.ik) }) { Text(tr("Retirer", "Remove")) } },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("Annuler", "Cancel")) } },
                text = { Text(tr("Retirer ${mb.label} du groupe ?", "Remove ${mb.label} from the group?")) },
            )
        }
        "rename" -> AlertDialog(
            onDismissRequest = { confirm = null },
            confirmButton = { TextButton(onClick = { confirm = null; vm.renameGroup(key, newName) }, enabled = newName.isNotBlank()) { Text(tr("Renommer", "Rename")) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("Annuler", "Cancel")) } },
            text = {
                OutlinedTextField(newName, { newName = it }, label = { Text(tr("Nom du groupe", "Group name")) }, singleLine = true)
            },
        )
        "leave" -> AlertDialog(
            onDismissRequest = { confirm = null },
            confirmButton = { TextButton(onClick = { confirm = null; vm.leaveGroup(key) }) { Text(tr("Quitter", "Leave")) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("Annuler", "Cancel")) } },
            text = { Text(tr("Quitter le groupe ? Il sera effacé de ce téléphone, avec son historique.", "Leave the group? It will be erased from this phone, with its history.")) },
        )
        "delete" -> AlertDialog(
            onDismissRequest = { confirm = null },
            confirmButton = { TextButton(onClick = { confirm = null; vm.deleteGroup(key) }) { Text(tr("Supprimer", "Delete")) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("Annuler", "Cancel")) } },
            text = { Text(tr("Supprimer le groupe et son historique de ce téléphone ?", "Delete the group and its history from this phone?")) },
        )
    }
    Messages(ui, vm)
}

@Composable
private fun GroupBubble(m: GroupMessageRow, onResend: () -> Unit) {
    if (m.event) {
        Text(
            m.text + "  " + fmt(m.ts),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        )
        return
    }
    val mine = m.outgoing
    var resendMenu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(vertical = 3.dp), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        DropdownMenu(expanded = resendMenu, onDismissRequest = { resendMenu = false }) {
            DropdownMenuItem(text = { Text(tr("Renvoyer aux membres manquants", "Resend to missing members")) }, onClick = { resendMenu = false; onResend() })
        }
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.widthIn(max = 300.dp).then(if (m.canResend) Modifier.clickable { resendMenu = true } else Modifier),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                m.author?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                Text(m.text)
                val status = when {
                    m.status == MessageStatus.SENDING -> tr(" · envoi…", " · sending…")
                    m.status == MessageStatus.FAILED -> tr(" · échec", " · failed")
                    mine && m.sent < m.total -> tr(" · envoyé à ${m.sent} sur ${m.total}", " · sent to ${m.sent} of ${m.total}")
                    else -> ""
                }
                Text(fmt(m.ts) + status, style = MaterialTheme.typography.labelSmall,
                    color = if (m.status == MessageStatus.FAILED || (mine && m.sent < m.total && m.status != MessageStatus.SENDING)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupMembersScreen(key: String, ui: Ui, vm: MainViewModel) {
    val g = ui.group ?: return
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Membres (${g.memberCount})", "Members (${g.memberCount})")) },
                navigationIcon = { IconButton(onClick = { vm.openGroup(key) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Retour", "Back")) } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            g.members.forEach { mb ->
                val title = mb.label + if (mb.creator) tr(" · créateur", " · creator") else ""
                val status = when (mb.state) {
                    MemberState.ME -> null
                    MemberState.OK -> "✓"
                    MemberState.NO_ACK -> tr("pas encore de confirmation (application peut-être trop ancienne)", "no confirmation yet (app may be too old)")
                    MemberState.NOT_CONTACT -> tr("n'est pas votre contact : vous ne recevez pas ses messages", "not your contact: you do not receive their messages")
                    MemberState.ALERT -> tr("a utilisé son code de destruction", "used their destruction code")
                    MemberState.RELAY_CHANGE -> tr("a changé de relais", "changed relay")
                    MemberState.LEFT -> tr("a quitté le groupe", "left the group")
                }
                val support: (@Composable () -> Unit)? = if (status == null) {
                    null
                } else {
                    {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(status)
                                if (mb.state == MemberState.NOT_CONTACT) {
                                    Text(
                                        tr("Pour recevoir ses messages, échanger vos QR. Son empreinte commence par ${mb.fpStart} : la comparer avec lui.",
                                            "To receive their messages, exchange your QR codes. Their fingerprint starts with ${mb.fpStart}: compare it with them."),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    OutlinedButton(onClick = { vm.goAdd() }) { Text(tr("Appairer", "Pair")) }
                                }
                            }
                    }
                }
                ListItem(headlineContent = { Text(title) }, supportingContent = support)
                HorizontalDivider()
            }
            Text(
                tr("Pour recevoir les messages d'un membre, il faut être contacts : l'ajouter depuis l'écran principal.", "To receive a member's messages, you must be contacts: add them from the main screen."),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    Messages(ui, vm)
}
