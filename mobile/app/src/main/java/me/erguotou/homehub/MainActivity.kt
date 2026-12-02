package me.erguotou.homehub

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.work.WorkInfo
import androidx.work.WorkManager
import me.erguotou.homehub.data.HttpClientFactory
import me.erguotou.homehub.data.NetworkGate
import me.erguotou.homehub.data.Prefs
import me.erguotou.homehub.security.AppLock
import me.erguotou.homehub.security.GatePolicy
import me.erguotou.homehub.ui.HomeHubRoot
import me.erguotou.homehub.ui.screens.setup.SetupScreen
import me.erguotou.homehub.ui.theme.HomeHubTheme
import me.erguotou.homehub.wireguard.TunnelManager
import me.erguotou.homehub.work.UploadWorker

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs

    /** Set when the app leaves the foreground, cleared when it comes back. */
    private var backgroundedAt = 0L

    /**
     * 上传完成后请求系统删除本地副本。系统弹确认框并由系统执行删除——
     * 我们不需要（也拿不到）对 ACTION_GET_CONTENT URI 的删除授权。
     */
    private val deleteLocalLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, "已删除本地副本", Toast.LENGTH_SHORT).show()
        }
    }

    /** 已经处理过删除确认的 work id，避免配置变化/重新进入时重复弹框。 */
    private val handledDeleteWorks = mutableSetOf<String>()

    /** VPN permission is requested once; the result re-triggers connect(). */
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) connectTunnel()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* upload notifications are best effort */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = Prefs(this)

        // Deliberately terse: the previous message logged the server address,
        // the WireGuard endpoint and key lengths, which leaks the internal
        // topology to anything that can read logcat.
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "HomeHubGate",
                "server=${prefs.isServerConfigured()} wg=${prefs.isWireGuardConfigured()}"
            )
        }

        val canAuthenticate = AppLock.canAuthenticate(this)
        val unavailableReason = AppLock.unavailableReason(this)

        // A lock that can never be satisfied traps the user on the lock screen
        // forever (device lost its fingerprint / lock screen). Turn it off
        // instead of showing a prompt that always fails.
        if (prefs.biometricLock && !canAuthenticate) {
            prefs.biometricLock = false
        }
        // An enabled gate therefore implies an available authenticator, so it
        // can open straight into the prompt rather than drawing 已锁定 first.
        AppLock.ensureInitialized(gateEnabled = prefs.biometricLock)

        requestNotificationPermission()
        connectTunnelIfNeeded()

        observeUploadDeletions()
        observeForegroundRelock()

        setContent {
            HomeHubTheme {
                val gate by AppLock.state.collectAsStateWithLifecycle()
                // Only the server address is required to enter the app; the
                // WireGuard tunnel is optional (LAN access works without it)
                // and can be configured later from 设置 → 编辑配置.
                var showSetup by remember { mutableStateOf(!prefs.isServerConfigured()) }

                // The prompt is driven by the state instead of being fired
                // once, so both the retry button and the 设置 toggle come back
                // through here.
                LaunchedEffect(gate) {
                    if (gate == AppLock.State.AUTHENTICATING) {
                        authenticate(
                            onSuccess = { AppLock.unlock() },
                            onDismissed = { AppLock.requireAuthentication() }
                        )
                    }
                }

                // 门禁是盖在内容上的一层，而不是把 HomeHubRoot 从 composition
                // 里摘掉。原来锁屏超时重新验证后，导航栈、正打开的播放器和
                // 播放位置一起没了——解锁回来只剩主页。盖一层就能原样回来。
                Box(modifier = Modifier.fillMaxSize()) {
                    if (showSetup) {
                        SetupScreen(onFinished = { showSetup = false })
                    } else {
                        HomeHubRoot(onConnectTunnel = { connectTunnel() })
                    }

                    if (!showSetup && gate != AppLock.State.UNLOCKED) {
                        // 不透明背景 + 吃掉触摸：底下的播放器不能露出来，
                        // 也不能被隔着锁屏点到。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .pointerInput(Unit) { detectTapGestures { } },
                            contentAlignment = Alignment.Center
                        ) {
                            // Behind the prompt: wordless, so 已锁定 never flashes.
                            when (gate) {
                                AppLock.State.AUTHENTICATING -> AuthenticatingGate()
                                AppLock.State.LOCKED -> LockScreen(
                                    message = unavailableReason ?: "验证指纹、面容或锁屏密码以进入 HomeHub",
                                    canAuthenticate = canAuthenticate,
                                    onAuthenticate = { AppLock.lock() },
                                    onDisable = {
                                        prefs.biometricLock = false
                                        AppLock.unlock()
                                    }
                                )
                                AppLock.State.UNLOCKED -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 上传 Worker 成功后会把待删的 MediaStore URI 放进输出。这里观察已完成的上传，
     * 用系统的删除确认框让用户决定——只有用户点了「删除」，系统才会真正删掉文件。
     */
    private fun observeUploadDeletions() {
        WorkManager.getInstance(this)
            .getWorkInfosByTagLiveData(UploadWorker.TAG_UPLOAD)
            .observe(this) { infos ->
                infos.forEach { info ->
                    if (info.state != WorkInfo.State.SUCCEEDED) return@forEach
                    val targets = info.outputData.getStringArray(UploadWorker.KEY_PENDING_DELETE)
                    if (targets.isNullOrEmpty()) return@forEach
                    if (!handledDeleteWorks.add(info.id.toString())) return@forEach

                    val uris = targets.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                    if (uris.isEmpty()) return@forEach
                    try {
                        // 系统弹确认框、系统执行删除；我们只需要提供 MediaStore URI。
                        val request = MediaStore.createDeleteRequest(contentResolver, uris)
                        deleteLocalLauncher.launch(
                            IntentSenderRequest.Builder(request.intentSender).build()
                        )
                    } catch (e: Exception) {
                        // 文件可能已被用户删掉，或 URI 失效——不该让上传结果把 App 带崩。
                        android.util.Log.w("HomeHubDelete", "无法发起删除确认", e)
                    }
                }
            }
    }

    /**
     * Re-lock once the app has been in the background for longer than the
     * grace window. All the deciding happens in [GatePolicy] so the rule can
     * be tested without a fingerprint; this only feeds it the clock and the
     * lifecycle callbacks.
     */
    private fun observeForegroundRelock() {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val since = backgroundedAt
                backgroundedAt = 0L
                if (GatePolicy.shouldRelockOnReturn(
                        backgroundedAt = since,
                        lastUnlockAt = AppLock.lastUnlockAt(),
                        now = SystemClock.elapsedRealtime(),
                        gateEnabled = prefs.biometricLock,
                        alreadyLocked = AppLock.locked
                    )
                ) {
                    AppLock.lock()
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                if (prefs.biometricLock) backgroundedAt = SystemClock.elapsedRealtime()
            }
        })
    }

    /**
     * 只有在 WG 已配置、且服务器当前直连不通时才拨隧道。同网段（或已在公网
     * 可达）时跳过拨号——否则会把本机所有流量无谓地拐进 WG，且一旦服务端
     * 地址本就是 LAN IP，拨号反而可能让原本能通的直连变不通。
     *
     * 探测放在 IO 线程（3s 超时），不阻塞 onCreate；只有确认要拨时才切回
     * 主线程走权限流程，避免在非主线程 launch ActivityResult。
     */
    private fun connectTunnelIfNeeded() {
        if (!prefs.isWireGuardConfigured()) return
        // 门禁一旦放行就常开：Activity 重建（旋转/解锁）时不要再武装一次，
        // 否则隧道早已可用却被重新拦住。
        if (NetworkGate.ready.value) return
        // 同步武装门闩：setContent 之后各 ViewModel 的 init 才发首屏请求，
        // 必须在那之前就把它们拦住，否则又会用旧 socket 抢跑（这正是
        // 「自动加载卡住、手动刷新却秒开」的时差来源）。
        NetworkGate.arm()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (HttpClientFactory.probeReachable(prefs)) {
                    // 直连已通，不拨隧道，立刻放行
                    NetworkGate.open()
                    return@launch
                }
                withContext(Dispatchers.Main) { connectTunnel() }
                // 隧道 UP 只代表接口建立、握手未必完成。轮询健康接口直到真正
                // 可达再开门，首屏请求发出的时刻就和手动刷新一样，无缝衔接。
                HttpClientFactory.waitUntilReachable(prefs)
            } finally {
                // 可达、超时或异常都要开门：让请求正常发出/报错，
                // 绝不能把首屏永久卡在门口。
                NetworkGate.open()
            }
        }
    }

    private fun connectTunnel() {
        val intent = TunnelManager.prepareIntent(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
            return
        }
        TunnelManager.connect(this, prefs)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    /**
     * Biometric gate (PRD M5). Falls back to the device credential.
     *
     * Dismissing the prompt (system back / 取消) hands control back to the
     * retry screen. A rejected finger does *not* arrive here — that is
     * [BiometricPrompt.AuthenticationCallback.onAuthenticationFailed], and the
     * prompt stays up so the user can simply try again.
     */
    private fun authenticate(onSuccess: () -> Unit, onDismissed: () -> Unit) {
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onDismissed()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("HomeHub")
            .setSubtitle("验证身份以进入")
            .setAllowedAuthenticators(AppLock.authenticators())
            .build()
        prompt.authenticate(info)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }
}

/**
 * What sits behind the system prompt.
 *
 * Deliberately wordless: the prompt already tells the user what to do, and
 * drawing 已锁定 here would flash a lock screen in front of it — and then take
 * it away again the moment the finger lands, which reads as a glitch.
 */
@Composable
private fun AuthenticatingGate() {
    Scaffold { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Box(modifier = Modifier.size(92.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }
        }
    }
}

/**
 * Full-screen lock. Occupies the whole window so no content is visible behind
 * it, and always gives the user a way forward: retry, or switch the feature
 * off when the device cannot satisfy the prompt at all.
 */
@Composable
private fun LockScreen(
    message: String,
    canAuthenticate: Boolean,
    onAuthenticate: () -> Unit,
    onDisable: () -> Unit
) {
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Box(modifier = Modifier.size(92.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(20.dp))
            Text("已锁定", style = MaterialTheme.typography.titleLarge)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(24.dp))
            if (canAuthenticate) {
                Button(onClick = onAuthenticate, modifier = Modifier.fillMaxWidth()) {
                    Text("验证身份")
                }
            } else {
                OutlinedButton(onClick = onDisable, modifier = Modifier.fillMaxWidth()) {
                    Text("关闭生物识别门禁")
                }
            }
        }
    }
}

/** Small helper so screens can observe the tunnel without owning it. */
@androidx.compose.runtime.Composable
fun rememberTunnelConnected(): Boolean {
    val state by TunnelManager.state.collectAsStateWithLifecycle()
    return state == com.wireguard.android.backend.Tunnel.State.UP
}
