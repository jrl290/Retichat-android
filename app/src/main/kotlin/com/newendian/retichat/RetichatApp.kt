package com.newendian.retichat

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.db.RetichatDatabase
import com.newendian.retichat.data.repository.ChatRepository
import com.newendian.retichat.service.MessageNotificationHelper
import com.newendian.retichat.service.ConnectionStateManager
import com.newendian.retichat.service.DistroManager
import com.newendian.retichat.service.ForegroundHold
import com.newendian.retichat.service.NetworkMonitor
import com.newendian.retichat.service.PropagationSync
import com.newendian.retichat.service.RfedChannelClient
import com.newendian.retichat.service.RfedCollect
import com.newendian.retichat.service.RfedDistroClient
import com.newendian.retichat.service.RfedLink
import com.newendian.retichat.service.StackRuntime
import com.newendian.retichat.service.UserPreferences
import com.newendian.retichat.service.logEscapedExceptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** Observable state of the Reticulum stack (set by [com.newendian.retichat.service.StackRuntime]). */
data class ServiceState(
    val isInitialized: Boolean = false,
    val identityHashHex: String = "",
    val interfaceCount: Int = 0,
    val error: String? = null,
    /** Other Reticulum devices the AutoInterface found on the local network. */
    val autoInterfacePeers: Int = 0,
)

class RetichatApp : Application() {

    companion object {
        private const val TAG = "RetichatApp"

        /** Foreground propagation poll interval (matches iOS 300 s). */
        private const val POLL_INTERVAL_MS = 300_000L

        /**
         * The poll's cadence while RFed wakes this device over a slow route
         * (RfedLink.holdsNoLink): the longest a message whose wake was lost
         * on the radio waits, as on the T-Deck and iOS. Wakes sync at once.
         */
        private const val WOKEN_POLL_INTERVAL_MS = 6 * 60 * 60 * 1000L

        @Volatile var isInForeground: Boolean = false
            private set

        @Volatile var activeChatId: String? = null

        /**
         * Process-wide application instance, available without a Context,
         * so services need not keep a leaking Activity reference.
         */
        @Volatile var appInstance: RetichatApp? = null
            private set
    }

    // The repository and the channel client handle received messages, posts
    // and blobs in its launches: what escapes one is logged, never the
    // process's end (service/RemoteInput.kt).
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    val database: RetichatDatabase by lazy { RetichatDatabase.getInstance(this) }

    val repository: ChatRepository by lazy {
        ChatRepository(
            appContext = this,
            chatDao = database.chatDao(),
            messageDao = database.messageDao(),
            contactDao = database.contactDao(),
            groupStatusDao = database.groupStatusDao(),
            attachmentDir = File(filesDir, "attachments").also { it.mkdirs() },
            scope = applicationScope,
        )
    }

    val rfedChannelClient: RfedChannelClient by lazy {
        RfedChannelClient(
            appContext = this,
            channelDao = database.channelDao(),
            contactDao = database.contactDao(),
            scope = applicationScope,
        )
    }

    override fun onCreate() {
        super.onCreate()
        appInstance = this

        MessageNotificationHelper.createChannel(this)
        NetworkMonitor.register(this)

        // The app holds the stack while it is on screen; this also starts it
        // on first launch. Not per activity: a rotation stops one and starts
        // another, and ProcessLifecycleOwner reports neither.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            ForegroundHold(
                acquire = { StackRuntime.acquireFromCallback(this) },
                release = StackRuntime::release,
            )
        )

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0

            override fun onActivityStarted(a: Activity) {
                startedActivities++
                if (!isInForeground) {
                    isInForeground = true
                    foregroundPropagationPullIssued = false
                    RetichatBridge.setKeepaliveInterval(0.0)
                    Log.d(TAG, "App foreground — keepalive=default")
                    val stackReady = StackRuntime.isReady &&
                        StackRuntime.identityHandle != 0L &&
                        StackRuntime.routerHandle != 0L
                    if (stackReady) {
                        onStackReadyWhileForeground()
                    } else {
                        Log.d(TAG, "App foreground — awaiting stack readiness for propagation pull")
                    }
                    // Re-open active conversation links and refresh rfed path tracking.
                    ConnectionStateManager.onAppForeground()
                    ConnectionStateManager.openRfedNodeLink()
                }
            }
            override fun onActivityStopped(a: Activity) {
                startedActivities--
                if (startedActivities <= 0) {
                    startedActivities = 0
                    isInForeground = false
                    foregroundPropagationPullIssued = false
                    RetichatBridge.setKeepaliveInterval(300.0)
                    Log.d(TAG, "App background — keepalive=300s")
                    stopForegroundPropagationPolling()
                    // Stop foreground rfed path tracking; it will be refreshed
                    // on the next foreground or network-reconnect event.
                    ConnectionStateManager.closeRfedNodeLink()
                }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    // ---- Foreground LXMF propagation polling ----
    //
    // Mirrors iOS `ChatRepository.startPropagationPolling()` — when the app
    // is in the foreground, fire one immediate poll as soon as the stack is
    // ready, then continue every 300 s thereafter. Job is cancelled when the
    // app backgrounds.
    private var foregroundPollJob: Job? = null
    @Volatile private var foregroundPropagationPullIssued = false

    /**
     * The stack-ready-in-foreground event: one LXMF propagation pull, and, when
     * a distro is held, one pull of the distro queue (DISTRO-SYNC-PROOF-DESIGN.md
     * §7, Android "Pulling"). The distro sync proof (RFed SPEC §17.13) means a
     * sibling's sent copy or channel change wakes no device: an app opened
     * while its propagation stream was down fetches them here. An event, not a
     * timer: the 5-minute poll below pulls only the propagation node. The two
     * pulls are independent, so neither waits for the other.
     */
    private fun triggerForegroundPropagationPull() {
        if (DistroManager.hasDistro) {
            applicationScope.launch {
                runCatching { RfedDistroClient.pull(this@RetichatApp) }
                    .onFailure { Log.w(TAG, "foreground distro pull failed", it) }
            }
        }
        applicationScope.launch {
            runCatching { PropagationSync.runOnce(this@RetichatApp) }
                .onFailure { Log.w(TAG, "foreground propagation pull failed", it) }
        }
    }

    internal fun onStackReadyWhileForeground() {
        if (!isInForeground || foregroundPropagationPullIssued) return

        foregroundPropagationPullIssued = true
        Log.d(TAG, "Stack ready in foreground — triggering propagation pull")
        triggerForegroundPropagationPull()
        restartForegroundPropagationPolling(POLL_INTERVAL_MS)
    }

    private fun startForegroundPropagationPolling(initialDelayMs: Long) {
        if (foregroundPollJob?.isActive == true) return
        foregroundPollJob = applicationScope.launch {
            delay(initialDelayMs)
            var lastPollMs = 0L
            while (isActive) {
                val node = com.newendian.retichat.service.RfedBackup.nodeInUse(this@RetichatApp)
                val interval = if (RfedLink.holdsNoLink(node)) WOKEN_POLL_INTERVAL_MS else 0L
                val now = SystemClock.elapsedRealtime()
                if (lastPollMs == 0L || now - lastPollMs >= interval) {
                    lastPollMs = now
                    // Over a slow route the check collects all RFed holds, in
                    // order: distro, propagation, the channels with push on.
                    if (interval > 0L) {
                        RfedCollect.request(this@RetichatApp, "the 6-hour check")
                    } else {
                        runCatching { PropagationSync.runOnce(this@RetichatApp) }
                            .onFailure { Log.w(TAG, "foreground propagation poll failed", it) }
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
        Log.d(
            TAG,
            "Foreground propagation poll started (initialDelay=${initialDelayMs}ms interval=${POLL_INTERVAL_MS}ms)",
        )
    }

    private fun restartForegroundPropagationPolling(initialDelayMs: Long) {
        stopForegroundPropagationPolling()
        startForegroundPropagationPolling(initialDelayMs)
    }

    private fun stopForegroundPropagationPolling() {
        foregroundPollJob?.cancel()
        foregroundPollJob = null
        Log.d(TAG, "Foreground propagation poll stopped")
    }

    private val _serviceState = MutableStateFlow(ServiceState())
    val serviceState: StateFlow<ServiceState> = _serviceState.asStateFlow()

    fun updateServiceState(
        isInitialized: Boolean = false,
        identityHashHex: String = "",
        interfaceCount: Int = 0,
        error: String? = null,
    ) {
        _serviceState.value = ServiceState(isInitialized, identityHashHex, interfaceCount, error)
    }

    /** The interfaces and AutoInterface peers online now (RetichatBridge.onlineInterfaceCountRegister), the rest kept. */
    fun updateInterfaceCount(count: Int, autoPeers: Int) {
        _serviceState.update { it.copy(interfaceCount = count, autoInterfacePeers = autoPeers) }
    }
}
