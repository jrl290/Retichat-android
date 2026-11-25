package com.newendian.retichat.service

import android.util.Log
import com.newendian.retichat.RetichatApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * What RFed holds for this device, collected as the home node's hello lists
 * it (RFed-spec-next RFed.md §3.2), in one order (James, 2026-11-05: "distro
 * and propagation should be first"): the Distro queue, then LXMF, then the
 * channels; over a slow route only those with push on, the ones RFed wakes
 * this device for, and the others wait until they are opened ([RfedHello]).
 *
 * It is how a device that holds no link to RFed ([RfedLink.holdsNoLink])
 * collects: on a wake from RFed over the mesh (MeshWake) or by FCM, and at the
 * 6-hour check. A link the device opens for its requests says the hello
 * itself. The collection is one run on rfed.link ([RfedLink.holding]): the
 * link opens once for it and closes when it ends.
 *
 * One collection at a time. A link that opens while one runs was opened by
 * it, and is covered by it; a wake while one runs may name a message stored
 * after its pulls passed, so the collection runs once more when it ends.
 *
 * A wake names its node, home or the backup (§7.3): the collection goes there
 * ([RfedBackup.collect]), and when home cannot be linked, to the backup.
 */
object RfedCollect {
    private const val TAG = "RfedCollect"

    private val turns = Turns()

    /** The node the last wake named, for the collection that covers it (RfedBackup.nodeNamed). */
    private val named = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** Collect, unless a collection runs. [why] is for the log; [linkOpened]: asked by a link opening; [node]: the node a wake named. */
    fun request(app: RetichatApp, why: String, linkOpened: Boolean = false, node: String? = null) {
        if (node != null) named.set(node)
        if (!turns.ask(linkOpened)) return
        app.applicationScope.launch(Dispatchers.IO) {
            var reason = why
            try {
                do {
                    try {
                        collect(app, reason)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "collection failed", e)
                    }
                    reason = "a wake came while collecting"
                } while (turns.next())
            } catch (e: CancellationException) {
                turns.stopped()
                throw e
            }
        }
    }

    /** One collection at a time; a wake while one runs has it run once more. */
    internal class Turns {
        private var running = false
        private var again = false

        /** True: the caller collects. False: the running collection covers it, or runs again for it. */
        @Synchronized
        fun ask(linkOpened: Boolean): Boolean {
            if (running) {
                if (!linkOpened) again = true
                return false
            }
            running = true
            return true
        }

        /** Whether to collect again; when not, the collection has ended. */
        @Synchronized
        fun next(): Boolean {
            if (again) {
                again = false
                return true
            }
            running = false
            return false
        }

        /** The collection was cancelled. */
        @Synchronized
        fun stopped() {
            running = false
            again = false
        }
    }

    /**
     * The hello on the home node's link, or the backup's when a wake named it
     * (§7.3), said again or on a link opened for it: its answer lists what
     * waits, and [RfedHello] pulls it in James's order (RFed-spec-next RFed.md
     * §3.2). Returns when that run has ended.
     */
    private suspend fun collect(app: RetichatApp, why: String) {
        Log.i(TAG, "collecting ($why): the hello says what waits")
        RfedBackup.collect(app, named.getAndSet(null), why)
    }
}
