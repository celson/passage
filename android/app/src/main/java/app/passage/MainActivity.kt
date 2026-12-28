package app.passage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.withResumed
import app.passage.core.security.BiometricAuthManager
import app.passage.core.security.BiometricResult
import app.passage.core.security.EditorDraftStore
import app.passage.core.security.VaultKeyInvalidatedException
import app.passage.core.security.VaultLock
import app.passage.feature.sync.ui.RemoteCredentials
import app.passage.navigation.AppNavHost
import app.passage.ui.LockScreen
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * Owns the ViewModels of one unlocked session. Survives rotation like any ViewModel, and is
 * emptied when the vault locks so decrypted secrets do not stay in memory behind the lock screen.
 */
class UnlockedSession : ViewModel(), ViewModelStoreOwner {
    override var viewModelStore = ViewModelStore()
        private set

    fun end() {
        viewModelStore.clear()
        viewModelStore = ViewModelStore()
    }

    override fun onCleared() {
        viewModelStore.clear()
    }
}

class MainActivity : FragmentActivity() {

    private val vaultLock by lazy { VaultLock.getInstance(this) }
    private val biometricAuth by lazy { BiometricAuthManager(this) }
    private val remoteCredentials: RemoteCredentials by inject()
    private val session: UnlockedSession by viewModels()

    private val handler = Handler(Looper.getMainLooper())
    // Checks the deadline instead of locking outright: a callback left by an old instance of this
    // activity must not lock a new one that is in the foreground
    private val autoLock = Runnable { vaultLock.lockIfExpired() }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            vaultLock.onScreenOff()
        }
    }

    /** True while the composition holds unlocked content. */
    private var secretsComposed = false

    private var lockMessage by mutableStateOf<String?>(null)
    private var keyInvalidated by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EditorDraftStore(VaultLock.keysDir(this), vaultLock).purgeExpired()

        // Protect against screenshots, screen recordings and task switcher preview leaks
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Not in composition and not gated on STARTED: Compose pauses while the activity is
        // stopped, which is exactly when the vault locks itself
        lifecycleScope.launch {
            vaultLock.state.collect { state ->
                if (state == VaultLock.State.UNLOCKED) {
                    // Tried again on the next unlock, and before any sync, if it fails
                    launch { runCatching { remoteCredentials.migrate() } }
                } else {
                    session.end()
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) disposeUnlockedUi()
                }
            }
        }

        setContent {
            val colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            val lockState by vaultLock.state.collectAsState()

            MaterialTheme(colorScheme = colorScheme) {
                if (lockState == VaultLock.State.UNLOCKED) {
                    SideEffect { secretsComposed = true }
                    CompositionLocalProvider(LocalViewModelStoreOwner provides session) {
                        AppNavHost()
                    }
                } else {
                    SideEffect { secretsComposed = false }
                    LockScreen(
                        firstUse = !vaultLock.isInitialized,
                        message = lockMessage,
                        keyInvalidated = keyInvalidated,
                        onUnlock = ::requestUnlock,
                        onReset = ::resetVaultKey
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(autoLock)
        vaultLock.onForeground()
        // Drop the old UI before it can be drawn again
        if (vaultLock.state.value == VaultLock.State.LOCKED) disposeUnlockedUi()
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        vaultLock.autoLockTimer.onBackground()
        // The margin keeps the callback from firing a millisecond before the deadline
        handler.postDelayed(autoLock, VaultLock.AUTO_LOCK_DELAY_MS + AUTO_LOCK_MARGIN_MS)
        // The screen may have locked the vault while the activity was still started
        if (vaultLock.state.value == VaultLock.State.LOCKED) disposeUnlockedUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(screenOffReceiver)
        if (isFinishing) {
            handler.removeCallbacks(autoLock)
            vaultLock.lock()
        }
    }

    /**
     * Throws away the unlocked UI, with everything it remembers, without waiting for a frame.
     * It is composed again, from the lock screen, when the activity becomes visible.
     */
    private fun disposeUnlockedUi() {
        if (!secretsComposed) return
        secretsComposed = false
        val content = findViewById<ViewGroup>(android.R.id.content)
        (content.getChildAt(0) as? ComposeView)?.disposeComposition()
    }

    private fun requestUnlock() {
        lifecycleScope.launch {
            // The lock screen may be composed while the activity is not visible yet
            lifecycle.withResumed {}

            val cipher = try {
                vaultLock.prepareCipher()
            } catch (e: VaultKeyInvalidatedException) {
                keyInvalidated = true
                lockMessage = "A biometria ou o bloqueio de tela do aparelho mudou e a chave do cofre foi invalidada. " +
                    "Redefina o cofre e importe sua chave age novamente."
                return@launch
            } catch (e: Exception) {
                lockMessage = UNAVAILABLE_MESSAGE
                return@launch
            }

            when (val result = biometricAuth.authenticate(this@MainActivity, cipher)) {
                is BiometricResult.Success ->
                    runCatching { vaultLock.unlock(result.cipher) }
                        .onSuccess { lockMessage = null }
                        .onFailure { lockMessage = "Não foi possível abrir o cofre. Tente novamente." }
                is BiometricResult.Error -> lockMessage = result.errString
                BiometricResult.Unavailable -> lockMessage = UNAVAILABLE_MESSAGE
            }
        }
    }

    private fun resetVaultKey() {
        vaultLock.reset()
        keyInvalidated = false
        lockMessage = null
    }

    private companion object {
        const val AUTO_LOCK_MARGIN_MS = 500L

        const val UNAVAILABLE_MESSAGE =
            "O Passage exige bloqueio de tela seguro. Configure biometria (ou PIN, padrão ou senha no Android 11+) " +
                "nas configurações do aparelho."
    }
}
