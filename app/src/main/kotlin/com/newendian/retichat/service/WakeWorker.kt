package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Short-lived stack-spin triggered by an inbound FCM push (or by the user
 * tapping a message-list refresh action).
 *
 * Lifecycle:
 *   1. [StackRuntime.acquire] — bring the Reticulum stack up if not already.
 *      A cold start produces no up-edge announce: what reaches the network
 *      is the first announce at start (the app's own, or the publish
 *      daemon's first refresh sweep), which starts the 30-min period per
 *      interface; later up-edges inside that period stay quiet.
 *   2. Open the push's wake with the alias, and act only on one that names
 *      this device's home or backup node; then that node's hello says what
 *      waits, and RfedHello pulls it: the Distro queue, LXMF, the channels
 *      (RfedBackup.collect: home cannot be linked, the backup).
 *   4. [StackRuntime.release] — exactly once, on every path. The stack
 *      stays up (D7): a wake finishing never stops it.
 *
 * Total budget ~25 s so we stay inside the system's expedited-work window.
 * No getForegroundInfo: minSdk is 31, and WorkManager 2.9.1 asks for it only
 * below 31 (WorkForegroundRunnable); from 31 an expedited job is a JobInfo
 * with setExpedited(true).
 */
class WakeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "WakeWorker"
        private const val BUDGET_MS = 25_000L

        /** One wake runs at a time; see [enqueue]. */
        internal const val UNIQUE_WORK_NAME = "retichat.wake"

        /** The push's wake, base64 (RFed-spec-next RFed.md §6.4: the bridge's `wake`). */
        internal const val KEY_WAKE = "wake"

        /**
         * Enqueue an expedited one-shot wake. Safe to call from FCM or UI.
         * Unique with KEEP: a push while a wake is pending or running adds
         * nothing, so two workers never catch up at once.
         *
         * What KEEP drops, until C4's owedAgain: a push for a message the
         * running wake has already passed waits for the next trigger; and
         * while a wake waits as a regular job (the expedited quota was
         * spent, so WorkManager scheduled it unexpedited, and Doze or the
         * standby bucket can defer it), later pushes get no expedited run
         * of their own.
         */
        fun enqueue(context: Context, wake: String? = null) {
            val req = OneTimeWorkRequestBuilder<WakeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .apply { if (wake != null) setInputData(androidx.work.Data.Builder().putString(KEY_WAKE, wake).build()) }
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, req)
        }

        /**
         * One wake: hold the stack for [catchUp], within [budgetMs]. Returns
         * false when the budget ran out. The hold's one release is
         * [holdingStack]'s finally, which runs when the budget cancels
         * [catchUp]; until 2026-09-25 the budget branch released as well,
         * giving back a hold another holder (the app on screen) owned.
         */
        internal suspend fun wake(
            budgetMs: Long,
            acquire: suspend () -> Boolean,
            release: () -> Unit,
            catchUp: suspend (ready: Boolean) -> Unit,
        ): Boolean = withTimeoutOrNull(budgetMs) {
            holdingStack(acquire, release, catchUp)
            true
        } ?: false
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as? RetichatApp ?: return Result.success()
        Log.i(TAG, "wake $id: start")
        // A start this wake causes leaves its home attempt to the wake's
        // collection, which goes first to the node the wake names (RFed.md
        // §7.3): told before the stack is acquired.
        RfedBackup.wakeComing()
        try {
            val inBudget = wake(
                BUDGET_MS,
                acquire = { StackRuntime.acquire(applicationContext) },
                release = StackRuntime::release,
            ) { ok ->
                if (!ok) {
                    Log.w(TAG, "StackRuntime.acquire failed — bailing out")
                    return@wake
                }

                // RFed-spec-next RFed.md §6.3, §6.4: the push carries the wake,
                // encrypted to this device's alias; opened, it names the node,
                // the message and, for a channel's post, the channel. A device
                // acts on no wake that names no node of its own: its home node
                // or its backup node (§7.3).
                var named: String? = null
                inputData.getString(KEY_WAKE)?.let { wake64 ->
                    val encrypted = runCatching { android.util.Base64.decode(wake64, android.util.Base64.DEFAULT) }.getOrNull()
                    val alias = RfedNotifyRegistrar.aliasHandle
                    val homes = RfedBackup.wakeNodes(applicationContext)
                    val opened = if (encrypted != null && alias != 0L) RfedProtocol.openWake(alias, encrypted, homes) else null
                    val wake = opened?.toString()?.let { MeshWake.parse(it) }
                    named = wake?.let { RfedBackup.nodeNamed(applicationContext, it.node) }
                    when {
                        wake == null -> Log.i(TAG, "wake $id: the push's wake did not open with the alias; collecting all the same")
                        named == null -> {
                            Log.i(TAG, "wake $id: the wake names a node this device does not use: not acted on")
                            return@wake
                        }
                        else -> Log.i(TAG, "wake $id: from ${named?.take(8)}" +
                            (wake.channel?.let { " for channel ${it.joinToString("") { b -> "%02x".format(b) }.take(8)}" } ?: ""))
                    }
                }

                // The hello at the node the wake names, home or the backup,
                // says what waits, and RfedHello pulls it in James's order
                // (2026-11-05: "distro and propagation should be first"): the
                // Distro queue, LXMF, then the channels. Home is linked again
                // at each wake, and when it cannot be, the backup (§7.3).
                RfedBackup.collect(app, named, "wake $id")
            }
            if (!inBudget) Log.w(TAG, "WakeWorker exceeded ${BUDGET_MS}ms budget")
        } finally {
            // Also when WorkManager stops the worker or the catch-up throws,
            // so every start in the log has its end. A start's home attempt
            // that no collection took goes now (RfedBackup.wakeGone).
            RfedBackup.wakeGone(app)
            Log.i(TAG, "wake $id: end")
        }
        return Result.success()
    }

    /**
     * One-shot propagation poll — delegates to [PropagationSync] so the
     * foreground 5-min timer and the FCM/expedited-worker path share the
     * same logic.
     */
    private suspend fun runPropagationOnce(app: RetichatApp) {
        PropagationSync.runOnce(applicationContext)
    }
}
