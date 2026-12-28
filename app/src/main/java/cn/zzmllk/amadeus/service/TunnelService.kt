package cn.zzmllk.amadeus.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import cn.zzmllk.amadeus.MainActivity
import cn.zzmllk.amadeus.R
import cn.zzmllk.amadeus.data.ActiveServerConnection
import cn.zzmllk.amadeus.data.ActiveServerStore
import cn.zzmllk.amadeus.data.ProfileConsole
import cn.zzmllk.amadeus.data.CpaProfileStore
import cn.zzmllk.amadeus.data.CpaSecureKeyStore
import cn.zzmllk.amadeus.data.ConfigStore
import cn.zzmllk.amadeus.data.SecureKeyStore
import cn.zzmllk.amadeus.data.ServerService
import cn.zzmllk.amadeus.ssh.SshEngine
import cn.zzmllk.amadeus.ssh.connectionIdentity
import cn.zzmllk.amadeus.ssh.LocalSshForwarder
import cn.zzmllk.amadeus.ssh.tunnelHttpReady
import cn.zzmllk.amadeus.ssh.tunnelHttpStatus
import cn.zzmllk.amadeus.ssh.cpaConsoleResponseOk
import cn.zzmllk.amadeus.ssh.tunnelFailure
import com.jcraft.jsch.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal enum class ConsoleRoute(val action: String, val console: ProfileConsole? = null) {
    API("cn.zzmllk.amadeus.START_API"),
    ASTRBOT("cn.zzmllk.amadeus.START_ASTRBOT"),
    CPA("cn.zzmllk.amadeus.START_CPA", ProfileConsole.CPA),
    SEARXNG("cn.zzmllk.amadeus.START_SEARXNG", ProfileConsole.SEARXNG),
    SEARXNG_CONFIG("cn.zzmllk.amadeus.START_SEARXNG_CONFIG", ProfileConsole.SEARXNG_CONFIG);

    companion object {
        fun forProfile(console: ProfileConsole): ConsoleRoute = entries.single { it.console == console }

        fun resolve(action: String?, selected: Boolean, serverId: String?, profileId: String?): ConsoleRoute? {
            if (!selected || (serverId != null && serverId.isBlank())) return null
            val route = entries.firstOrNull { it.action == action } ?: return null
            return route.takeIf {
                if (it.console == null) profileId == null
                else !profileId.isNullOrBlank() && profileId == serverId
            }
        }
    }
}

data class TunnelState(
    val connecting: Boolean = false,
    val apiActive: Boolean = false,
    val astrBotActive: Boolean = false,
    val apiLocalPort: Int? = null,
    val astrBotLocalPort: Int? = null,
    val cpaActive: Boolean = false,
    val cpaLocalPort: Int? = null,
    val cpaProfileId: String? = null,
    val cpaLocalHost: String? = null,
    val profileConsole: ProfileConsole? = null,
    val activeServerId: String? = null,
    val activeServerName: String? = null,
    val activeServerLocalHost: String = "127.0.0.1",
    val message: String = "隧道未启动",
    val error: String? = null,
    val requestId: String = ""
) {
    internal fun finishedProfileRequest(id: String, profile: String, console: ProfileConsole): Boolean =
        requestId == id && !connecting &&
            (error != null || cpaProfileId == profile && cpaActive && profileConsole == console)
}

object TunnelRuntime {
    private val mutableState = MutableStateFlow(TunnelState())
    val state: StateFlow<TunnelState> = mutableState.asStateFlow()
    internal fun update(value: TunnelState) { mutableState.value = value }
}

class TunnelService : Service() {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val sessionLock = Any()
    @Volatile private var destroyed = false
    private lateinit var configStore: ConfigStore
    private lateinit var cpaProfileStore: CpaProfileStore
    private lateinit var cpaKeyStore: CpaSecureKeyStore
    private lateinit var keyStore: SecureKeyStore
    private lateinit var activeServerStore: ActiveServerStore
    private var session: Session? = null
    private var connectionSignature = ""
    private var sessionServerProfileId: String? = null
    private var sessionLocalHost = "127.0.0.1"
    private var apiForwardPort: Int? = null
    private var astrBotForwardPort: Int? = null
    private var cpaSession: Session? = null
    private var cpaConnectionSignature = ""
    private var cpaProfileId: String? = null
    private var cpaForwarder: LocalSshForwarder? = null
    private var activeProfileConsole: ProfileConsole? = null

    override fun onCreate() {
        super.onCreate()
        configStore = ConfigStore(this)
        cpaProfileStore = CpaProfileStore(this)
        cpaKeyStore = CpaSecureKeyStore(this)
        keyStore = SecureKeyStore(this)
        activeServerStore = ActiveServerStore(this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, notification("准备安全隧道……"))
        executor.scheduleWithFixedDelay({ refreshConnectionState() }, 5, 5, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP_CPA -> executor.execute { stopCpaTunnel() }
            ACTION_STOP_DEFAULT -> executor.execute { stopDefaultTunnels() }
            ACTION_STOP_ALL -> executor.execute { stopAll("隧道已停止") }
            else -> {
                val profileId = intent?.getStringExtra(EXTRA_CPA_PROFILE_ID)
                val serverId = intent?.getStringExtra(EXTRA_SERVER_PROFILE_ID)
                val route = ConsoleRoute.resolve(
                    intent?.action, intent?.getBooleanExtra(EXTRA_SERVER_PROFILE_SELECTED, false) == true,
                    serverId, profileId
                )
                if (route == null || intent == null) {
                    // A restored intent must never start another service by default.
                    // Do not interrupt a valid tunnel that is already running.
                    executor.execute { if (session == null && cpaSession == null) stopSelfResult(startId) }
                    return START_NOT_STICKY
                }
                val force = intent.getBooleanExtra(EXTRA_FORCE_RECONNECT, false)
                val requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
                executor.execute {
                    when (route) {
                        ConsoleRoute.API -> startTunnel(Target.API, force, requestId, serverId)
                        ConsoleRoute.ASTRBOT -> startTunnel(Target.ASTRBOT, force, requestId, serverId)
                        ConsoleRoute.CPA, ConsoleRoute.SEARXNG, ConsoleRoute.SEARXNG_CONFIG ->
                            startProfileTunnel(checkNotNull(route.console), checkNotNull(profileId), requestId, serverId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        synchronized(sessionLock) {
            destroyed = true
            disconnectSession()
            disconnectCpaSession()
            TunnelRuntime.update(TunnelState())
        }
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun startTunnel(target: Target, forceReconnect: Boolean, requestId: String, profileId: String?) {
        if (destroyed) return
        val previous = TunnelRuntime.state.value
        val selected = requestServer(previous, profileId, requestId) ?: return
        val sameServer = sessionServerProfileId == profileId
        val restoreApi = target == Target.API || sameServer && (previous.apiActive || apiForwardPort != null)
        val restoreAstrBot = target == Target.ASTRBOT || sameServer && (previous.astrBotActive || astrBotForwardPort != null)
        publish(previous.copy(connecting = true, error = null, requestId = requestId, message = "正在建立 SSH 安全通道……"))
        var phase = "检查连接配置"
        try {
            val service = when (target) {
                Target.API -> ServerService.API
                Target.ASTRBOT -> ServerService.ASTRBOT
            }
            check(selected.supports(service)) { "当前服务器未配置${service.displayName}。" }
            val config = selected.config
            check(selected.hasKey) { "尚未为当前服务器配置 SSH 私钥。" }
            check(config.hasTrustedHost) { "尚未信任服务器主机密钥，请先在设置中测试连接。" }
            val signature = connectionIdentity(config, selected.keyRevision)
            phase = "检查已有通道"
            val reuse = !forceReconnect && session?.isConnected == true && signature == connectionSignature &&
                sameServer && (apiForwardPort == null || selected.supports(ServerService.API)) &&
                (astrBotForwardPort == null || selected.supports(ServerService.ASTRBOT)) &&
                activePagesReady(sessionLocalHost)
            if (!reuse) {
                disconnectSession()
                phase = "读取手机中的 SSH 私钥"
                val privateKey = activeServerStore.readKey(selected)
                phase = "SSH 身份验证与主机校验"
                val created = try { SshEngine.connect(config, privateKey) } finally { privateKey.fill(0) }
                synchronized(sessionLock) {
                    if (destroyed) { created.disconnect(); return }
                    session = created
                    connectionSignature = signature
                    sessionServerProfileId = profileId
                    sessionLocalHost = selected.localHost
                }
            }
            val connected = session ?: error("SSH 会话未建立。")
            phase = "建立本地转发"
            if (restoreApi && selected.supports(ServerService.API) && apiForwardPort == null) {
                connected.setPortForwardingL(selected.localHost, config.apiLocalPort, "127.0.0.1", 8317)
                apiForwardPort = config.apiLocalPort
            }
            if (restoreAstrBot && selected.supports(ServerService.ASTRBOT) && astrBotForwardPort == null) {
                connected.setPortForwardingL(selected.localHost, config.astrBotLocalPort, "127.0.0.1", 6185)
                astrBotForwardPort = config.astrBotLocalPort
            }
            phase = "检查目标页面"
            check(waitForActivePages(selected.localHost)) { "目标页面未响应。" }
            val state = TunnelState(
                requestId = requestId,
                connecting = false,
                apiActive = apiForwardPort != null,
                astrBotActive = astrBotForwardPort != null,
                apiLocalPort = apiForwardPort,
                astrBotLocalPort = astrBotForwardPort,
                profileConsole = activeProfileConsole,
                cpaActive = cpaForwarder?.isOpen == true,
                cpaLocalPort = cpaForwarder?.localPort,
                cpaProfileId = cpaProfileId,
                cpaLocalHost = cpaForwarder?.localHost ?: cpaProfileId?.let(cpaProfileStore::find)?.localHost,
                activeServerId = profileId,
                activeServerName = selected.name,
                activeServerLocalHost = selected.localHost,
                message = listOfNotNull(
                    "API".takeIf { apiForwardPort != null },
                    "AstrBot".takeIf { astrBotForwardPort != null }
                ).joinToString("、") + " 通道运行中"
            )
            publish(state)
        } catch (error: Exception) {
            disconnectSession()
            if (destroyed) return
            val message = when (error.message) {
                "尚未为当前服务器配置 SSH 私钥。", "尚未信任服务器主机密钥，请先在设置中测试连接。" -> error.message!!
                "目标页面未响应。" -> "SSH 已连接，但目标页面未响应；请检查服务器服务或网络后重新打开。"
                else -> tunnelFailure(error, phase)
            }
            publish(previous.copy(
                connecting = false,
                apiActive = false,
                astrBotActive = false,
                apiLocalPort = null,
                astrBotLocalPort = null,
                error = message,
                message = "连接失败：$message",
                requestId = requestId
            ))
        }
    }

    private fun startProfileTunnel(console: ProfileConsole, profileId: String, requestId: String, serverProfileId: String?) {
        if (destroyed) return
        val previous = TunnelRuntime.state.value
        val selected = requestServer(previous, serverProfileId, requestId) ?: return
        publish(previous.copy(connecting = true, error = null, requestId = requestId, message = "正在建立 ${console.title}的 SSH 转发……"))
        var phase = "检查服务器档案"
        try {
            val profile = cpaProfileStore.find(profileId) ?: error("所选服务器档案不存在。")
            check(selected.profileId == profileId && selected.supports(console.service)) { "当前服务器未配置此入口，请在设置中切换服务器。" }
            check(selected.hasKey) { "尚未为此服务器配置 SSH 私钥。" }
            check(profile.hasTrustedHost) { "请先测试此档案并确认服务器主机指纹。" }
            check(profile.localHostOctet != null) { "服务器档案回环地址尚未分配，请编辑并保存档案后重试。" }
            val signature = connectionIdentity(selected.config, selected.keyRevision)
            val existingForwarder = cpaForwarder
            phase = "检查${console.title}"
            var status = if (
                activeProfileConsole == console && cpaProfileId == profile.id && cpaSession?.isConnected == true &&
                cpaConnectionSignature == signature && existingForwarder?.isOpen == true
            ) {
                probeProfileConsole(console, existingForwarder)
            } else null
            if (!profileConsoleResponseOk(console, status)) {
                disconnectCpaSession()
                phase = "读取手机中的 SSH 私钥"
                val privateKey = activeServerStore.readKey(selected)
                phase = "SSH 身份验证与主机校验"
                val created = try { SshEngine.connect(selected.config, privateKey) }
                finally { privateKey.fill(0) }
                if (destroyed) { created.disconnect(); return }
                cpaSession = created
                cpaConnectionSignature = signature
                cpaProfileId = profile.id
                activeProfileConsole = console
                phase = "建立本机回环转发"
                cpaForwarder = LocalSshForwarder(created, "127.0.0.1", console.remotePort, selected.localHost)
                phase = "检查${console.title}"
                status = probeProfileConsole(console, checkNotNull(cpaForwarder))
                if (status == null && selected.localHost != "127.0.0.1" && created.isConnected) {
                    cpaForwarder?.close()
                    val fallback = LocalSshForwarder(created, "127.0.0.1", console.remotePort)
                    cpaForwarder = fallback
                    status = probeProfileConsole(console, fallback)
                }
            }
            val forwarder = checkNotNull(cpaForwarder) { "本机回环转发未建立。" }
            check(profileConsoleResponseOk(console, status)) {
                if (status == null) "SSH 已认证，但回环网页探测未收到 HTTP 响应。"
                else "网页返回 HTTP $status，通道未就绪。"
            }
            check(activeServerStore.current() == selected) { "当前服务器或私钥已变化，请重新打开网页。" }
            publish(previous.copy(
                requestId = requestId,
                error = null,
                connecting = false,
                cpaActive = true,
                cpaLocalPort = forwarder.localPort,
                cpaProfileId = profile.id,
                cpaLocalHost = forwarder.localHost,
                profileConsole = console,
                activeServerId = selected.profileId,
                activeServerName = selected.name,
                activeServerLocalHost = selected.localHost,
                message = "${console.title}已就绪：${profile.name}"
            ))
        } catch (error: Exception) {
            disconnectCpaSession()
            if (destroyed) return
            val message = when (error.message) {
                "尚未为此服务器配置 SSH 私钥。", "请先测试此档案并确认服务器主机指纹。",
                "所选服务器档案不存在。" -> error.message!!
                else -> error.message?.takeIf { it.startsWith("网页返回 HTTP ") || it.startsWith("SSH 已认证，但回环网页探测") }
                    ?: tunnelFailure(error, phase)
            }
            publish(previous.copy(
                connecting = false,
                error = message,
                cpaActive = false,
                cpaLocalPort = null,
                cpaProfileId = profileId,
                cpaLocalHost = cpaForwarder?.localHost ?: selected.localHost,
                profileConsole = console,
                activeServerId = selected.profileId,
                activeServerName = selected.name,
                activeServerLocalHost = selected.localHost,
                message = "${console.title}连接失败：$message",
                requestId = requestId
            ))
        }
    }

    // A queued request can outlive its selection. Reject it before touching the live session.
    private fun requestServer(previous: TunnelState, profileId: String?, requestId: String): ActiveServerConnection? {
        val selected = try { activeServerStore.current() } catch (_: Exception) { null }
        if (selected != null && selected.profileId == profileId) return selected
        val reason = "当前服务器已切换或档案不可用，请重新打开页面。"
        publish(previous.copy(connecting = false, requestId = requestId, error = reason, message = reason))
        return null
    }

    private fun stopCpaTunnel() {
        disconnectCpaSession()
        val previous = TunnelRuntime.state.value
        publish(previous.copy(
            connecting = false,
            cpaActive = false,
            cpaLocalPort = null,
            cpaProfileId = null,
            cpaLocalHost = null,
            profileConsole = null,
            error = null,
            message = "服务器网页通道已停止"
        ))
        if (!previous.apiActive && !previous.astrBotActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopDefaultTunnels() {
        disconnectSession()
        val previous = TunnelRuntime.state.value
        publish(previous.copy(
            connecting = false,
            apiActive = false,
            astrBotActive = false,
            apiLocalPort = null,
            astrBotLocalPort = null,
            error = null,
            message = "默认 SSH 通道已停止"
        ))
        if (!previous.cpaActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun probeProfileConsole(console: ProfileConsole, forwarder: LocalSshForwarder): Int? =
        tunnelHttpStatus(
            forwarder.localPort,
            console.probePath,
            PROFILE_PROBE_TIMEOUT_MS,
            forwarder.localHost,
            requestFirstByte = console == ProfileConsole.CPA
        )

    private fun profileConsoleResponseOk(console: ProfileConsole, status: Int?): Boolean =
        cpaConsoleResponseOk(status, requestedFirstByte = console == ProfileConsole.CPA)

    private fun stopAll(message: String) {
        disconnectSession()
        disconnectCpaSession()
        publish(TunnelState(message = message))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun disconnectSession() = synchronized(sessionLock) {
        try { session?.disconnect() } catch (_: Exception) { }
        session = null
        connectionSignature = ""
        sessionServerProfileId = null
        sessionLocalHost = "127.0.0.1"
        apiForwardPort = null
        astrBotForwardPort = null
    }

    private fun disconnectCpaSession() {
        try { cpaForwarder?.close() } catch (_: Exception) { }
        cpaForwarder = null
        try { cpaSession?.disconnect() } catch (_: Exception) { }
        cpaSession = null
        cpaConnectionSignature = ""
        cpaProfileId = null
        activeProfileConsole = null
    }

    private fun refreshConnectionState() {
        if (destroyed || session == null && cpaSession == null) return
        try {
            val active = activeServerStore.current()
            val sessionTarget = activeServerStore.forProfile(sessionServerProfileId)
            val normalHealthy = session == null || sessionServerProfileId == active.profileId && session?.isConnected == true &&
                connectionSignature == connectionIdentity(sessionTarget.config, sessionTarget.keyRevision) &&
                activePagesReady(sessionLocalHost)
            val cpaProfile = cpaProfileId?.let(cpaProfileStore::find)
            val cpaTarget = cpaProfile?.let { activeServerStore.forProfile(it.id) }
            val console = activeProfileConsole
            val cpaHealthy = cpaSession == null || cpaTarget != null && console != null &&
                active.profileId == cpaTarget.profileId && cpaTarget.supports(console.service) && cpaSession?.isConnected == true &&
                cpaConnectionSignature == connectionIdentity(cpaTarget.config, cpaTarget.keyRevision) &&
                cpaForwarder?.takeIf { it.isOpen }?.let {
                    profileConsoleResponseOk(console, probeProfileConsole(console, it))
                } == true
            if (normalHealthy && cpaHealthy) return
            if (!normalHealthy) disconnectSession()
            if (!cpaHealthy) disconnectCpaSession()
        } catch (_: Exception) {
            disconnectSession()
            disconnectCpaSession()
        }
        val previous = TunnelRuntime.state.value
        val message = "通道已断开、页面未响应或连接设置已变化，请重新打开通道。"
        publish(previous.copy(
            apiActive = session?.isConnected == true && apiForwardPort != null,
            astrBotActive = session?.isConnected == true && astrBotForwardPort != null,
            apiLocalPort = apiForwardPort,
            astrBotLocalPort = astrBotForwardPort,
            cpaActive = cpaSession?.isConnected == true && cpaForwarder?.isOpen == true,
            cpaLocalPort = cpaForwarder?.localPort,
            cpaLocalHost = cpaForwarder?.localHost ?: cpaProfileId?.let { runCatching { activeServerStore.forProfile(it).localHost }.getOrNull() },
            cpaProfileId = cpaProfileId,
            profileConsole = activeProfileConsole,
            activeServerId = sessionServerProfileId,
            activeServerName = sessionServerProfileId?.let(cpaProfileStore::find)?.name ?: "阿里云",
            activeServerLocalHost = sessionLocalHost,
            error = message,
            message = message
        ))
    }

    private fun activePagesReady(localHost: String = "127.0.0.1"): Boolean =
        (apiForwardPort?.let { tunnelHttpReady(it, "/", loopbackHost = localHost) } ?: true) &&
            (astrBotForwardPort?.let { tunnelHttpReady(it, "/", loopbackHost = localHost) } ?: true)

    private fun waitForActivePages(localHost: String): Boolean {
        repeat(3) { attempt ->
            if (activePagesReady(localHost)) return true
            if (attempt < 2) Thread.sleep(750)
        }
        return false
    }

    private fun publish(state: TunnelState) = synchronized(sessionLock) {
        if (!destroyed) {
            TunnelRuntime.update(state)
            updateNotification(state.message)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.tunnel_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.tunnel_channel_description) }
        )
    }

    private fun notification(content: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, TunnelService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.amadeus_logo)
            .setContentTitle("服务器控制台安全通道")
            .setContentText(content)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(content))
    }

    private enum class Target { API, ASTRBOT }

    companion object {
        const val ACTION_STOP_CPA = "cn.zzmllk.amadeus.STOP_CPA"
        const val ACTION_STOP_DEFAULT = "cn.zzmllk.amadeus.STOP_DEFAULT"
        const val ACTION_STOP_ALL = "cn.zzmllk.amadeus.STOP_ALL"
        const val EXTRA_FORCE_RECONNECT = "force_reconnect"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_CPA_PROFILE_ID = "cpa_profile_id"
        const val EXTRA_SERVER_PROFILE_SELECTED = "server_profile_selected"
        const val EXTRA_SERVER_PROFILE_ID = "server_profile_id"
        private const val PROFILE_PROBE_TIMEOUT_MS = 6_000
        private const val CHANNEL_ID = "amadeus_tunnels"
        private const val NOTIFICATION_ID = 8317
    }
}
