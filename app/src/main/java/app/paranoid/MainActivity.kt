package app.paranoid

import android.os.Bundle
import app.paranoid.core.Lang
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        vm.onAppForeground()
    }

    override fun onStop() {
        super.onStop()
        vm.onAppBackground()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lang.english = storedEnglish(this) ?: (resources.configuration.locales[0].language != "fr")
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { vm.pollLoop() }
        }

        setContent {
            ParanoidTheme { NoPersonalizedLearning {
                val ui by vm.ui.collectAsStateWithLifecycle()
                BackHandler(enabled = ui.screen is Screen.AddContact) { vm.addBack() }
                BackHandler(enabled = ui.screen is Screen.Chat || ui.screen is Screen.ChangeCodes ||
                    ui.screen is Screen.ChangeRelay || ui.screen is Screen.Learn || ui.screen is Screen.Settings || ui.screen is Screen.MyInfo ||
                    ui.screen is Screen.NewGroup || ui.screen is Screen.GroupChat) {
                    vm.goContacts()
                }
                BackHandler(enabled = ui.screen is Screen.GroupMembers || ui.screen is Screen.AddGroupMembers) {
                    when (val s = ui.screen) {
                        is Screen.GroupMembers -> vm.openGroup(s.key)
                        is Screen.AddGroupMembers -> vm.openGroup(s.key)
                        else -> Unit
                    }
                }
                when (val s = ui.screen) {
                    Screen.Loading -> LoadingScreen()
                    Screen.Setup -> SetupScreen(ui, vm)
                    is Screen.SetCodes -> SetCodesScreen(s.migrating, ui, vm)
                    Screen.Locked -> LockScreen(ui, vm)
                    Screen.ChangeCodes -> ChangeCodesScreen(ui, vm)
                    Screen.ChangeRelay -> ChangeRelayScreen(ui, vm)
                    Screen.Learn -> LearnScreen(ui, vm)
                    Screen.Settings -> SettingsScreen(ui, vm)
                    Screen.MyInfo -> MyInfoScreen(ui, vm)
                    Screen.Contacts -> ContactsScreen(ui, vm)
                    Screen.AddContact -> AddContactScreen(ui, vm)
                    is Screen.Chat -> ChatScreen(s.name, ui, vm)
                    Screen.NewGroup -> NewGroupScreen(ui, vm)
                    is Screen.GroupChat -> GroupChatScreen(s.key, ui, vm)
                    is Screen.GroupMembers -> GroupMembersScreen(s.key, ui, vm)
                    is Screen.AddGroupMembers -> AddGroupMembersScreen(s.key, ui, vm)
                    is Screen.Fatal -> FatalScreen(s.message, vm)
                }
            } }
        }
    }
}

val ParanoidRed = Color(0xFFC62828)

@Composable
fun ParanoidTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFFFF8A80), onPrimary = Color(0xFF5F0000), primaryContainer = Color(0xFF8E0000), onPrimaryContainer = Color(0xFFFFDAD6))
    } else {
        lightColorScheme(primary = ParanoidRed, onPrimary = Color.White, primaryContainer = Color(0xFFFFDAD6), onPrimaryContainer = Color(0xFF410002))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
