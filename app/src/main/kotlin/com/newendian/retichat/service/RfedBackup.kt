package com.newendian.retichat.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Backup (RFed-spec-next `RFed.md` §7): besides its home node the device
 * registers with a second node, its backup node, and it is the app that turns
 * to the backup when it finds home down. No node watches another. The design
 * is the plan's §7, "How each client does it" (app-links
 * APPS-NEW-PROTOCOL-PLAN.md): each step follows an event, none a timer, and a
 * step that fails waits for the next event (DESIGN_PRINCIPLES §1, §3).
 *
 * - The backup node: with "Automatic backup node" on (the default), the node
 *   home names; with it off, the user's choice in Settings; never home; none
 *   while backup is off ([BackupRules.backupOf]). James, 2026-11-25: "Have
 *   the phone query the RFed node for a backup node. It gets set on the phone
 *   automatically. User gets a setting that enables automatic backup node".
 *   A phone drops the announces it did not ask for, so it cannot pick the
 *   nearest node that offers backup itself. With none named, it asks home
 *   (`/backup`, RFed.md §7.2, item 25) at the first hello home answers after
 *   a start, and after Settings change home or the backup ([askHome]), and
 *   takes the node once Reticulum holds its announce, a path response
 *   included ([take]). The node named is kept until the user changes home or
 *   the backup settings, or it answers `no_backup`; after a `nil` home is
 *   asked again at the next start.
 * - In step ([inStep]): after the run that follows a hello at home, and after
 *   any change to the device's own registrations, when the lists differ from
 *   what was last brought to the backup or that hello is a day old: a silent
 *   hello at the backup, the same differences as after a home hello, nothing
 *   pulled, and the link closed. One run at a time.
 * - Over ([over]): at a start or a wake the app links home, as before. When
 *   that link cannot be made (it never comes up, or closes before the hello
 *   is answered) and a backup is known, the backup is linked with an active
 *   hello and `since`, the seconds since the device last heard from home, and
 *   recorded as activated. A refused hello at home is an answer, not a home
 *   that is down.
 * - While activated the backup is the node in use ([nodeInUse]): posts,
 *   Distro Sync, registrations, LXMF and wakes naming it go there. Home is
 *   linked again at each start, each wake and each announce of it.
 * - Back ([back]): at the first hello home answers while the backup is
 *   activated, a silent hello at the backup, what it lists as waiting pulled,
 *   the link closed, and the backup recorded as silent.
 * - Giving up a node ([giveUp]): another home or backup chosen, backup
 *   switched off, or `no_backup`: a hello there as it was, what waits pulled,
 *   then `/forget` (§3.6), also when the hello was refused.
 *
 * What a run does at each node is [RfedHello]'s, by the node's role here
 * ([roleAt]); the hello each link says is [RfedLink]'s, by [helloAt]. The
 * iOS app and the web have the same.
 */
object RfedBackup {

    private const val TAG = "RfedBackup"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    /**
     * What Settings shows (plan §7, "Settings"): the backup node while it is
     * the node in use, and the node home named, once taken.
     */
    data class State(val inUse: String? = null, val automatic: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** The link address (hex) home named, while its announce is awaited ([take]); null otherwise. */
    private val named = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** One `/backup` request at a time ([askHome]). */
    private val asking = AtomicBoolean(false)

    /** Home answered a hello since this start: only the first asks home ([askHome]). */
    private val homeAnswered = AtomicBoolean(false)

    /** The nodes that answered `no_backup` in this run: not taken again in it, whoever names them. */
    private val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile private var listening = false

    /** Home answered a hello while the backup is activated: home is the node in use again, and [back] is under way or due. */
    @Volatile private var homeBack = false

    /** The switch over under way: the backup it activates, and that hello's `since`. */
    private class Over(val node: String, val since: Long?)

    @Volatile private var over: Over? = null
    private val overLock = Any()

    /** A wake named the backup: its hello there is active (plan §7, "Wakes"). */
    @Volatile private var wokenBy: String? = null

    /** The nodes being given up, each with the hello it is said there. */
    private val givingUp = ConcurrentHashMap<String, BackupRules.Hello>()

    /**
     * Home's attempts at a start or a wake, counted from the moment they are
     * asked for, before anything else of the start can link a node: while any
     * is under way home is the node in use, and nothing links the backup nor
     * says an active hello there (RFed.md §7.3, "app, started or woken": home
     * first, the backup only when home cannot be linked). On the M5's
     * emulator, 2026-11-25, a start with the backup activated opened the
     * backup's link with an active hello beside home's attempt (the channels'
     * links went to the node in use), and when home answered the silent hello
     * of the way back raced it there: the active one landed last.
     */
    private val homeTries = java.util.concurrent.atomic.AtomicInteger(0)

    /** One home attempt at a time, in the order asked. */
    private val homeTurn = kotlinx.coroutines.sync.Mutex()

    private fun homeFirst(): Boolean = homeTries.get() > 0

    /**
     * A start that a wake causes (WakeWorker) leaves its home attempt to that
     * wake, which links home, or the node it names, first (RFed.md §7.3: "app,
     * started or woken: link to home, or to the node the wake names"). On the
     * M5's emulator, 2026-11-25, the start's home attempt went first with home
     * down, the wake's collection at the backup waited its turn behind it, and
     * the worker's 25 s ran out before it collected.
     */
    private val handoff = WakeHandoff()

    /** One in-step run at a time; a change during one asks for one more after it. */
    private val inStepTurns = RfedCollect.Turns()
    private val overRunning = AtomicBoolean(false)
    private val backRunning = AtomicBoolean(false)

    /** When home was last written down as heard from, ms: written at most once a second. */
    @Volatile private var homeHeardWritten = 0L

    // ── Which node ──

    /** The home node: the one chosen in Settings, else the default. */
    fun home(context: Context): String = RfedLink.normal(UserPreferences.getEffectiveRfedNodeIdentityHash(context))

    /** The backup node, or null: none known yet, or backup off. */
    fun backup(context: Context): String? = UserPreferences.getRfedBackupNode(context)

    private fun activated(context: Context): Boolean = UserPreferences.isRfedBackupActivated(context)

    /** The node in use (plan §7): the backup while it is activated, else home; home while home's attempt at a start or a wake is under way. */
    fun nodeInUse(context: Context): String =
        BackupRules.inUseOf(home(context), backup(context), activated(context), homeBack, homeFirst())

    /** The node that serves what this device keeps at [nodeHex]: a channel joined at home is served by the node in use. */
    fun serving(context: Context, nodeHex: String): String {
        val node = RfedLink.normal(nodeHex)
        return if (node == home(context)) nodeInUse(context) else node
    }

    /** Whether [nodeHex] holds this device's lists, its Distro and its relays among them: home and the backup (§7.1). */
    fun holdsLists(context: Context, nodeHex: String): Boolean {
        val node = RfedLink.normal(nodeHex)
        return node == home(context) || node == backup(context)
    }

    /** The link addresses of home and the backup: the nodes whose wakes this device acts on (§6.3; plan §7, "Wakes"). */
    fun wakeNodes(context: Context): List<ByteArray> =
        listOfNotNull(home(context), backup(context)).mapNotNull { RfedLink.destHash(it) }

    /** The node a wake names by its link address [link] (§6.3): home or the backup, else null, and the wake is not acted on. */
    fun nodeNamed(context: Context, link: ByteArray): String? =
        listOfNotNull(home(context), backup(context)).firstOrNull { RfedLink.destHash(it)?.contentEquals(link) == true }

    /** What a hello at [nodeHex] starts (RfedHello's run), by the hello the node took ([said], null: not known). */
    internal fun roleAt(context: Context, nodeHex: String, said: BackupRules.Hello? = null): BackupRules.Role {
        val node = RfedLink.normal(nodeHex)
        return BackupRules.roleOf(node, home(context), backup(context), activated(context), homeBack, givingUp.containsKey(node), said)
    }

    /** The hello the next link to [nodeHex] says (RfedLink.ensure), or says again. */
    internal fun helloAt(context: Context, nodeHex: String): BackupRules.Hello {
        val node = RfedLink.normal(nodeHex)
        val switching = over?.takeIf { it.node == node }
        return BackupRules.helloOf(
            node = node,
            backup = backup(context),
            activated = activated(context),
            homeBack = homeBack,
            givingUp = givingUp[node],
            over = switching != null,
            overSince = switching?.since,
            woken = wokenBy == node,
            homeFirst = homeFirst(),
        )
    }

    // ── The lists ──

    /** This device's lists as home holds them (§3.2, lists 1 to 3), the same at the backup (plan §7: "Home and backup hold the same relays"). */
    suspend fun ownLists(app: RetichatApp): JSONObject = JSONObject()
        .put("channels", app.rfedChannelClient.registrations(home(app)))
        .put("distros", JSONArray().apply { DistroManager.deliveryHashHex?.let { put(it.lowercase()) } })
        .put("relays", RfedNotifyRegistrar.relays(app))

    /** What this device may still want from a node it leaves: every channel it has, and its Distro (plan §7, "Back", "Giving up a node"). */
    suspend fun everything(app: RetichatApp): JSONObject = JSONObject()
        .put("channels", app.rfedChannelClient.allRegistrations())
        .put("distros", JSONArray().apply { DistroManager.deliveryHashHex?.let { put(it.lowercase()) } })
        .put("relays", JSONArray())

    /** [lists], as [ownLists] gives them, in [BackupRules.lists]' one form. */
    fun listsOf(lists: JSONObject): String {
        fun rows(key: String) = lists.optJSONArray(key) ?: JSONArray()
        val channels = rows("channels").let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.optString(0) to it.optBoolean(1) } }
        }
        val distros = rows("distros").let { a -> (0 until a.length()).map { a.optString(it) } }
        val relays = rows("relays").let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.optString(0) to (if (it.isNull(1)) null else it.optString(1)) } }
        }
        return BackupRules.lists(channels, distros, relays)
    }

    // ── A start, a wake (plan §7, "Over") ──

    /**
     * The start (StackRuntime's bootstrap): home is linked, as before, and
     * when that link cannot be made the backup takes over ([over]), or, when
     * it is activated already, is linked as the node in use. Home first:
     * home's attempt is counted here, before the start's other links (the
     * channels', the carrier's) can go to the backup. A start that a wake
     * causes leaves that attempt to the wake ([wakeComing]), which links
     * home, or the node it names, first. Over a slow route home is not linked
     * just to be pushed to (RfedLink.holdsNoLink): the next wake links.
     * Listens, once a process, for the nodes' announces: home's, while the
     * backup serves, and that of the node home names.
     */
    fun atStart(app: RetichatApp) {
        listen(app)
        if (RfedLink.holdsNoLink(home(app))) {
            publishState(app)
            return
        }
        homeTries.incrementAndGet()
        publishState(app)
        val stops = StackRuntime.stops
        if (!handoff.start(stops)) {
            Log.i(TAG, "a wake started the stack: it links home, or the node it names, first")
            return
        }
        scope.launch { linkHome(app, "at this start", stops) }
    }

    /** WakeWorker is about to handle a wake: a start it causes leaves its home attempt to it ([atStart]). */
    fun wakeComing() {
        handoff.wakeComing()
    }

    /**
     * WakeWorker is done with its wake. A start it caused whose home attempt
     * no collection took (the wake named a node this device does not use, or
     * the worker's budget ran out first) makes that attempt now.
     */
    fun wakeGone(app: RetichatApp) {
        val stops = handoff.wakeGone() ?: return
        scope.launch { linkHome(app, "at this start", stops) }
    }

    /**
     * A wake, or a collection (RfedCollect, WakeWorker): the node the wake
     * names, home or the backup ([nodeNamed]; null when it names none or did
     * not open). §7.3, "app, started or woken: link to home, or to the node
     * the wake names". One naming the backup is collected there at once and
     * first, with an active hello, whatever home attempt is under way; home is
     * linked again after that collection, as at each wake, and its answer
     * brings the device back. Any other links home first, and the backup only
     * when home cannot be linked. A start the wake caused puts no home attempt
     * ahead of it ([atStart]). Returns once the collection has ended.
     */
    suspend fun collect(app: RetichatApp, named: String?, why: String) {
        // The home attempt of a start this wake caused is this collection's to make.
        val startCounted = handoff.collecting()
        val backup = backup(app)
        if (named != null && named == backup) {
            if (startCounted) {
                homeTries.decrementAndGet()
                publishState(app)
            }
            Log.i(TAG, "$why names the backup ${backup.take(8)}: collected there first, with an active hello, then home linked again")
            synchronized(overLock) { wokenBy = backup }
            // The hello that activates it goes on a link of its own, so that
            // it is the last the backup gets (see [over]).
            if (!activated(app)) RfedLink.close(backup)
            try {
                RfedHello.say(app, backup)
            } finally {
                wokenBy = null
            }
            // Home is linked again at each wake (plan §7), after the wake's collection.
            scope.launch { RfedHello.say(app, home(app)) }
            return
        }
        if (!startCounted) homeTries.incrementAndGet()
        linkHome(app, why, StackRuntime.stops)
    }

    /**
     * Home's hello at a start or a wake, its attempt counted by the caller
     * ([homeTries]); when its link cannot be made, then and only then the
     * backup: the node in use while activated, else the switch over.
     */
    private suspend fun linkHome(app: RetichatApp, why: String, stops: Long) {
        var counted = true
        try {
            homeTurn.withLock {
                val home = home(app)
                val said = try {
                    RfedHello.say(app, home)
                } finally {
                    // Home's attempt has ended: the backup may be linked from now on.
                    counted = false
                    homeTries.decrementAndGet()
                    publishState(app)
                }
                val outcome = when (said) {
                    is RfedHello.Said.Ran -> BackupRules.Outcome.ACCEPTED
                    is RfedHello.Said.Refused -> BackupRules.Outcome.REFUSED
                    RfedHello.Said.NotMade -> BackupRules.Outcome.NOT_MADE
                    // Not tried (an old version, no identity): nothing to judge.
                    RfedHello.Said.Unusable -> return@withLock
                }
                // A stop under it (Settings' restart) decides nothing for the next stack.
                if (StackRuntime.stops != stops) return@withLock
                // Another attempt at home waits its turn: it links home again and decides.
                if (homeFirst()) return@withLock
                // A refused hello is an answer, not a home that is down.
                val backup = backup(app)
                when (BackupRules.afterHome(outcome, activated(app), backup != null)) {
                    BackupRules.AfterHome.NOTHING -> Unit
                    BackupRules.AfterHome.BACKUP_IN_USE -> {
                        Log.i(TAG, "home ${home.take(8)} cannot be linked ($why): the backup ${backup?.take(8)} is the node in use")
                        backup?.let { RfedHello.say(app, it) }
                    }
                    BackupRules.AfterHome.OVER -> over(app, why)
                }
            }
        } finally {
            if (counted) {
                homeTries.decrementAndGet()
                publishState(app)
            }
        }
    }

    /**
     * Home is down as the app sees it: the backup is linked with an active
     * hello and `since`, the seconds since the device last heard from home
     * (§7.2: the node queues what arrived for the device in that time), and
     * the whole run follows its hello there. The hello goes on a link of its
     * own: a link to the backup that is up (an in-step run's, its silent hello
     * maybe on its way) is closed first, so the active hello is the last the
     * backup gets. Recorded as activated once the backup took that active
     * hello ([onHello]). One at a time.
     */
    private suspend fun over(app: RetichatApp, why: String) {
        if (!UserPreferences.isRfedBackupOn(app) || activated(app)) return
        val backup = backup(app) ?: run {
            Log.i(TAG, "home ${home(app).take(8)} cannot be linked ($why), and no backup node is known")
            return
        }
        if (!overRunning.compareAndSet(false, true)) return
        try {
            val since = BackupRules.since(System.currentTimeMillis(), UserPreferences.getRfedHomeHeardAt(app))
            Log.i(TAG, "home ${home(app).take(8)} cannot be linked ($why): the backup ${backup.take(8)} " +
                "is activated, since ${since ?: "nil"} s")
            synchronized(overLock) { over = Over(backup, since) }
            RfedLink.close(backup)
            when (val said = RfedHello.say(app, backup)) {
                is RfedHello.Said.Ran -> Log.i(TAG, "the backup ${backup.take(8)} is the node in use")
                is RfedHello.Said.Refused -> Log.w(TAG, "the backup ${backup.take(8)} refused the hello: ${said.reason}")
                else -> Log.w(TAG, "the backup ${backup.take(8)} cannot be linked either: the next start or wake links home again")
            }
            // Not activated: nothing re-opens the backup's link with a silent
            // hello meanwhile; the next start or wake decides again.
            if (!activated(app)) RfedLink.close(backup)
        } finally {
            over = null
            overRunning.set(false)
        }
    }

    // ── What the hellos say ──

    /**
     * Each answer to a hello, on a thread of the stack's, before anything
     * waits on it or runs (RfedLink): home answering is hearing from home, and
     * brings the device back while the backup is activated; the backup's
     * acceptance of the active hello that activates it is recorded ([said]:
     * the hello the node answered). A `no_backup` is acted on by whoever said
     * that hello, once its link has closed ([refusedBackup]).
     */
    internal fun onHello(app: RetichatApp, nodeHex: String, answer: JSONObject, said: BackupRules.Hello) {
        val node = RfedLink.normal(nodeHex)
        val ok = answer.optBoolean("ok")
        val reason = if (ok) null else answer.optString("reason", "unreadable")
        if (node == home(app)) {
            // A refused hello is an answer too: home is up (plan §7, "Over").
            if (reason != "no answer") heard(app, node)
            if (ok && homeAnswered.compareAndSet(false, true)) askHome(app, node)
            if (ok && activated(app)) {
                wokenBy = null
                if (!homeBack) {
                    homeBack = true
                    Log.i(TAG, "home ${node.take(8)} answered its hello while the backup was activated: back home")
                    publishState(app)
                }
                scope.launch { back(app) }
            }
            return
        }
        if (node != backup(app)) return
        if (ok && said.active && !activated(app) && (over?.node == node || wokenBy == node)) {
            UserPreferences.setRfedBackupActivated(app, true)
            // `since` goes with the hello that activates it, and with no other.
            over = null
            wokenBy = null
            homeBack = false
            Log.i(TAG, "the backup ${node.take(8)} is activated: it is the node in use")
            publishState(app)
        }
    }

    /** An answer or a push on [nodeHex]'s link: for home, when the device last heard from it (the `since` of §7.3). */
    fun heard(context: Context, nodeHex: String) {
        if (RfedLink.normal(nodeHex) != home(context)) return
        val now = System.currentTimeMillis()
        if (now - homeHeardWritten < 1000L) return
        homeHeardWritten = now
        UserPreferences.setRfedHomeHeardAt(context, now)
    }

    /**
     * Back home (plan §7, "Back"): a silent hello at the backup, what that
     * answer lists as waiting pulled (RfedHello, [BackupRules.Role.BACK]), the
     * link closed, and the backup recorded as silent. Saying the silent hello
     * first leaves nothing queued at the backup.
     *
     * The silent hello goes on a link of its own: the backup's link, with any
     * hello on its way on it (the active one of the node in use among them),
     * is closed first. From home's answer on every hello said at the backup is
     * silent (BackupRules.helloOf), so once this one is taken no other hello
     * to the backup is on its way after it. The backup is recorded silent
     * only then, by this hello's own outcome: one line in the log, whatever
     * came of it. A backup that cannot be linked stays activated there until
     * home's next hello.
     */
    private suspend fun back(app: RetichatApp) {
        if (!backRunning.compareAndSet(false, true)) return
        try {
            val backup = backup(app)
            if (backup == null) {
                UserPreferences.setRfedBackupActivated(app, false)
                homeBack = false
                publishState(app)
                return
            }
            RfedLink.close(backup)
            Log.i(TAG, "back home: the backup ${backup.take(8)}'s link closed; a silent hello there on a link of its own, then what waits there")
            when (val said = RfedHello.say(app, backup)) {
                is RfedHello.Said.Ran -> if (BackupRules.wentBack(said.said)) {
                    RfedLink.close(backup)
                    UserPreferences.setRfedBackupActivated(app, false)
                    homeBack = false
                    Log.i(TAG, "back home: the backup ${backup.take(8)} took the silent hello and what waited there is pulled; it is silent again")
                    publishState(app)
                } else {
                    Log.w(TAG, "back home: the backup ${backup.take(8)} took an active hello; it stays activated there until home's next hello")
                }
                is RfedHello.Said.Refused -> {
                    Log.w(TAG, "back home: the backup ${backup.take(8)} refused the silent hello: ${said.reason}")
                    if (said.reason == "no_backup") refusedBackup(app, backup)
                }
                else -> Log.w(TAG, "back home: the backup ${backup.take(8)} cannot be linked; it stays activated there until home's next hello")
            }
        } finally {
            backRunning.set(false)
        }
    }

    /**
     * The backup answered `no_backup` to a silent hello (§7.1): it takes no
     * backup registrations. It is not kept as the backup (§7.3: "kept until
     * the user changes it, or it answers no_backup"), not chosen again in this
     * run, and given up: a refused hello changes nothing there, so a
     * registration that was active stays active and is pulled before
     * `/forget`; one that was silent has `/forget` said in place of a hello.
     * Another backup is chosen when one is next wanted. Called once the
     * refused hello's link has closed (RfedHello.say).
     */
    private suspend fun refusedBackup(app: RetichatApp, node: String) {
        refused.add(node)
        val wasActive = activated(app)
        Log.i(TAG, "the backup ${node.take(8)} answered no_backup: it is given up")
        if (!UserPreferences.isRfedBackupAutomatic(app) && UserPreferences.getRfedBackupNodeIdentityHash(app) == node) {
            UserPreferences.setRfedBackupNodeIdentityHash(app, "")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, "Your backup RFed node takes no backups: choose another, or switch on Automatic backup node",
                    Toast.LENGTH_LONG).show()
            }
        }
        if (UserPreferences.getRfedBackupAuto(app) == node) UserPreferences.setRfedBackupAuto(app, "")
        if (wasActive) {
            UserPreferences.setRfedBackupActivated(app, false)
            homeBack = false
        }
        publishState(app)
        giveUp(app, node, BackupRules.Hello(active = wasActive), refused = !wasActive, why = "no_backup")
        inStep(app, "the backup node was given up")
    }

    // ── In step (plan §7, "In step") ──

    /** A change to this device's own registrations: a channel joined or left, a wake flag, the Distro, a relay. */
    fun registrationsChanged(app: RetichatApp, why: String) {
        if (StackRuntime.isReady) inStep(app, why)
    }

    /**
     * The Distro's announce changed (its app_data, §5.2): the backup is handed
     * the new one at its next in-step run, which is due now (what was brought
     * there, and when it was last handed the announce, are forgotten).
     */
    fun distroAnnounceChanged(app: RetichatApp) {
        val backup = backup(app) ?: return
        if (activated(app)) return
        UserPreferences.setDistroAnnouncedAt(app, backup, 0L)
        UserPreferences.setRfedBackupBrought(app, null)
        registrationsChanged(app, "the Distro's announce changed")
    }

    /** Bring the backup in step when it is due; one run at a time, and a change during one asks for one more. */
    fun inStep(app: RetichatApp, why: String) {
        if (!inStepTurns.ask(linkOpened = false)) return
        scope.launch {
            try {
                do {
                    try {
                        inStepOnce(app, why)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "in step ($why) ended on an error: $e", e)
                    }
                } while (inStepTurns.next())
            } catch (e: CancellationException) {
                inStepTurns.stopped()
                throw e
            }
        }
    }

    /**
     * Link to the backup with a silent hello, send the same differences as
     * after a hello at home, pull nothing, close the link (RfedHello,
     * [BackupRules.Role.IN_STEP], then [inStepRan]). While the backup is
     * activated it is the node in use: every change goes to it, and its own
     * hellos bring it in step.
     */
    private suspend fun inStepOnce(app: RetichatApp, why: String) {
        if (!StackRuntime.isReady || !UserPreferences.isRfedBackupOn(app) || activated(app)) return
        val backup = backup(app) ?: return
        val lists = listsOf(ownLists(app))
        if (!BackupRules.inStepDue(backup, lists, UserPreferences.getRfedBackupBrought(app), System.currentTimeMillis())) return
        Log.i(TAG, "in step ($why): a silent hello at the backup ${backup.take(8)}, then the differences")
        when (val said = RfedHello.say(app, backup)) {
            is RfedHello.Said.Ran -> Unit
            is RfedHello.Said.Refused -> {
                Log.w(TAG, "in step: the backup ${backup.take(8)} refused the silent hello: ${said.reason}")
                if (said.reason == "no_backup") refusedBackup(app, backup)
            }
            else -> {
                Log.w(TAG, "in step: the backup ${backup.take(8)} cannot be linked; the next change or hello at home brings it in step")
                // Nothing re-opens it meanwhile: the next event does.
                if (!activated(app) && over == null) RfedLink.close(backup)
            }
        }
    }

    /**
     * The end of the run at the backup kept in step, whichever hello started
     * it: what it holds written down ([brought]), and its link closed (plan
     * §7, "In step"), unless the backup is being activated meanwhile.
     */
    fun inStepRan(app: RetichatApp, nodeHex: String, lists: String, ok: Boolean) {
        val node = RfedLink.normal(nodeHex)
        brought(app, node, lists, ok)
        // Under the lock the switch over is begun under: a link it is about to say its hello on is not closed.
        synchronized(overLock) {
            if (!activated(app) && over?.node != node && wokenBy != node && !givingUp.containsKey(node)) RfedLink.close(node)
        }
    }

    /**
     * The end of the run at the backup, in step or in use: what it holds now
     * ([lists], that hello's time), written down when every difference was
     * accepted. Otherwise the next change or hello at home tries again.
     */
    fun brought(context: Context, nodeHex: String, lists: String, ok: Boolean) {
        val node = RfedLink.normal(nodeHex)
        if (!ok) {
            Log.i(TAG, "${node.take(8)}: not every difference was accepted; the backup is brought in step at the next change or hello at home")
            return
        }
        UserPreferences.setRfedBackupBrought(context, BackupRules.Brought(node, System.currentTimeMillis(), lists))
    }

    // ── The node home names (James, 2026-11-25) ──

    /**
     * Ask [homeHex] which node to use as the backup (`/backup`), when backup
     * and "Automatic backup node" are on and no node is named: at the first
     * hello home answers after a start ([onHello]), and after Settings change
     * ([applied]). One request at a time; after one that names none or fails,
     * home is asked again at the next start. The answer names a link address:
     * the node is taken once Reticulum holds its announce ([take]), at once
     * or with the path response asked for.
     */
    private fun askHome(app: RetichatApp, homeHex: String) {
        if (!UserPreferences.isRfedBackupOn(app) || !UserPreferences.isRfedBackupAutomatic(app)) return
        if (UserPreferences.getRfedBackupAuto(app).isNotEmpty()) return
        if (!asking.compareAndSet(false, true)) return
        scope.launch {
            try {
                val home = RfedLink.normal(homeHex)
                val data = RfedProtocol.request(mapOf("path" to "/backup")) ?: return@launch
                val answer = RfedProtocol.read("/backup", RfedLink.request(app, home, "/backup", data))
                if (!answer.optBoolean("ok")) {
                    Log.w(TAG, "home ${home.take(8)} named no backup node: ${answer.optString("reason", "unreadable")}; asked again at the next start")
                    return@launch
                }
                val link = if (answer.isNull("link")) null else answer.optString("link").lowercase()
                if (link == null || link == RfedLink.destHash(home)?.let(RfedProtocol::hex)) {
                    Log.i(TAG, "home ${home.take(8)} knows no node to name as the backup; asked again at the next start")
                    return@launch
                }
                named.set(link)
                val held = RfedProtocol.backupNamed(link)
                if (held != null) take(app, held)
                else Log.i(TAG, "home ${home.take(8)} named the backup node at ${link.take(8)}: its announce is asked for")
            } finally {
                asking.set(false)
            }
        }
    }

    /**
     * What Reticulum holds of the node home named, its announce or path
     * response ({"node", "link", "name", "version", "backup", "usable",
     * "hops"}): taken as the backup when it is of this standard, takes
     * backups, is not home and did not answer `no_backup` in this run. Then
     * it is brought in step.
     */
    private fun take(app: RetichatApp, heard: JSONObject) {
        val link = heard.optString("link").lowercase()
        // compareAndSet compares by identity: it is given the very string held,
        // once its text is the same (on the M5's emulator, 2026-11-25, an equal
        // string read from the announce never matched, and B was never taken).
        val awaited = named.get()
        if (link.isEmpty() || awaited != link || !named.compareAndSet(awaited, null)) return
        val node = heard.optString("node").lowercase().takeIf { it.length == 32 } ?: return
        val why = when {
            !heard.optBoolean("usable") -> "it is not of this standard (version ${heard.opt("version")})"
            !heard.optBoolean("backup") -> "its announce says it takes no backups"
            node == home(app) -> "it is home"
            node in refused -> "it answered no_backup in this run"
            else -> null
        }
        if (why != null) {
            Log.w(TAG, "the node home named, ${node.take(8)}, is not taken: $why")
            return
        }
        UserPreferences.setRfedBackupAuto(app, node)
        // Brought in step at once, whatever was brought there before (it may have forgotten this device).
        UserPreferences.setRfedBackupBrought(app, null)
        val hops = if (heard.isNull("hops")) "no path held" else "${heard.optInt("hops")} hop(s)"
        Log.i(TAG, "the backup node home named: ${node.take(8)} (${heard.optString("name")}), $hops")
        publishState(app)
        inStep(app, "home named the backup node")
    }

    /** Each node's rfed.link announce heard (app-links rfed_app::on_node_heard), once a process. */
    private fun listen(app: RetichatApp) {
        if (listening) return
        listening = true
        if (!RfedProtocol.onNodeHeard { json -> onNodeHeard(app, json) }) {
            listening = false
            Log.w(TAG, "the nodes' announces are not heard: ${com.newendian.retichat.bridge.RetichatBridge.lastError()}")
        }
    }

    /**
     * A node's announce: home's, while the backup is activated, links home
     * again (plan §7: "each time it hears the home node's announce"), and its
     * hello's answer brings the device back; that of the node home named
     * (its path response) is taken ([take]).
     */
    private fun onNodeHeard(app: RetichatApp, json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        val node = o.optString("node").lowercase().takeIf { it.length == 32 } ?: return
        val home = home(app)
        if (node == home && activated(app) && StackRuntime.isReady) scope.launch { RfedLink.ensure(app, home) }
        if (named.get() == o.optString("link").lowercase()) take(app, o)
    }

    // ── Giving up a node (plan §7, "Giving up a node") ──

    /**
     * Give [nodeHex] up: a hello there as it was ([hello]), what waits pulled,
     * then `/forget` (RfedHello, [BackupRules.Role.GIVING_UP]). A refused hello
     * ([refused]: already refused) has `/forget` said in its place on a link
     * of its own (§3.1 rule 5, §3.6). A node that cannot be linked keeps
     * nothing for long: what the device has there ends by itself (§10).
     */
    internal suspend fun giveUp(app: RetichatApp, nodeHex: String, hello: BackupRules.Hello, refused: Boolean = false, why: String) {
        val node = RfedLink.normal(nodeHex)
        if (node == home(app) || node == backup(app)) return
        if (givingUp.putIfAbsent(node, hello) != null) return
        try {
            Log.i(TAG, "${node.take(8)} given up ($why): ${if (refused) "/forget" else "a hello as it was there, what waits pulled, then /forget"}")
            val said = if (refused) RfedHello.Said.Refused("no_backup") else RfedHello.say(app, node)
            when (said) {
                is RfedHello.Said.Ran -> Unit
                is RfedHello.Said.Refused -> {
                    givingUp[node] = BackupRules.Hello.NONE
                    forget(app, node)
                }
                else -> Log.i(TAG, "${node.take(8)} cannot be linked: what this device has there ends by itself (§10)")
            }
        } finally {
            givingUp.remove(node)
            RfedLink.drop(node)
        }
    }

    /** `/forget` at [nodeHex] (§3.6): everything this device has registered there ends. */
    suspend fun forget(app: RetichatApp, nodeHex: String): Boolean {
        val node = RfedLink.normal(nodeHex)
        val data = RfedProtocol.request(mapOf("path" to "/forget")) ?: return false
        val answer = RfedLink.request(app, node, "/forget", data)
        val (ok, reason) = RfedProtocol.accepted("/forget", answer)
        Log.i(TAG, "/forget at ${node.take(8)}: ${if (ok) "forgotten" else "not answered true (${reason ?: "no answer"})"}")
        if (ok) RfedNotifyRegistrar.forgotten(node)
        return ok
    }

    // ── Settings (plan §7, "Settings") ──

    /** What Apply may change: home, the backup, the switch, and whether the backup was activated. */
    data class Snapshot(val home: String, val backup: String?, val on: Boolean, val activated: Boolean)

    fun snapshot(context: Context): Snapshot =
        Snapshot(home(context), backup(context), UserPreferences.isRfedBackupOn(context), activated(context))

    /**
     * Settings' Apply changed home or the backup ([before]: as they were),
     * after the restart there is one: a home given up and a backup given up
     * are each linked with their hello as it was, what waits pulled, then
     * `/forget`; the backup now chosen is brought in step, and with
     * "Automatic backup node" on home is asked for one ([askHome]): Settings
     * dropped the node named when home or the backup settings changed.
     */
    suspend fun applied(app: RetichatApp, before: Snapshot) {
        named.set(null)
        val home = home(app)
        val backup = backup(app)
        val gone = before.backup?.takeIf { it != backup && it != home }
        if (gone != null && before.activated) {
            UserPreferences.setRfedBackupActivated(app, false)
            homeBack = false
        }
        publishState(app)
        if (before.home != home && before.home != backup) {
            giveUp(app, before.home, BackupRules.Hello.ACTIVE, why = "another home node chosen")
        }
        if (gone != null) {
            giveUp(app, gone, BackupRules.Hello(active = before.activated),
                why = if (!UserPreferences.isRfedBackupOn(app)) "backup switched off" else "another backup node chosen")
        }
        inStep(app, "Settings changed")
        askHome(app, home)
    }

    // ── The stack ──

    /** The stack stopped: what this run was doing ends with it; what is kept stays. */
    fun onStackStopped() {
        homeBack = false
        homeAnswered.set(false)
        over = null
        wokenBy = null
        named.set(null)
        // A fetch owed by this stack's hello: the next stack's hello lists LXMF again.
        RfedPropagationCarrier.dropOwedFetch()
    }

    /** What Settings shows, read now (its card, when it opens). */
    fun showState(context: Context) = publishState(context)

    /** The node in use as last published; a change drops the LXMF fetch owed at the node before. */
    @Volatile private var lastInUse: String? = null

    /**
     * Said at each change of the node in use (activated, back home, a backup
     * given up, Settings, the start), and when Settings opens: what Settings
     * shows, and, when the node in use changed, the LXMF fetch owed at the
     * one before is dropped (RfedPropagationCarrier.oweFetch).
     */
    private fun publishState(context: Context) {
        watchAnnounces(context)
        val backup = backup(context)
        val now = nodeInUse(context)
        val before = lastInUse
        lastInUse = now
        if (before != null && before != now) RfedPropagationCarrier.dropOwedFetch()
        val inUse = backup?.takeIf { now == it }
        _state.value = State(inUse = inUse, automatic = UserPreferences.getRfedBackupAuto(context).ifEmpty { null })
    }

    /**
     * Home's rfed.link announce, and the backup's, pass the app's drop of
     * announces (UserPreferences drop_announces; Transport's watchlist):
     * home's is the event on which the app links home again while the backup
     * serves ([onNodeHeard]; plan §7, "each time it hears the home node's
     * announce"). Without it a phone that drops announces never hears that
     * home is back, and stays on the backup until its next start or wake, as
     * the M5's emulator showed. Called at each start and each change of the
     * backup's state; watching an address twice changes nothing. The iOS app
     * has the same (RfedBackup.watchAnnounces).
     */
    private fun watchAnnounces(context: Context) {
        for (node in listOfNotNull(home(context), backup(context))) {
            val link = RfedLink.destHash(node) ?: continue
            runCatching { RetichatBridge.watchAnnounce(link) }
        }
    }
}

/**
 * The rules [RfedBackup] goes by, with no Android and no JNI, so that
 * RfedBackupTest can check them (RFed-spec-next `RFed.md` §7; the plan's §7,
 * "How each client does it").
 */
internal object BackupRules {

    /** What was brought to the backup is brought again once that hello is a day old (plan §7, "In step"). */
    const val DAY_MS = 24 * 3600 * 1000L

    private fun hex32(text: String): String? =
        text.trim().lowercase().takeIf { it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    /**
     * The backup node: with "Automatic backup node" on ([automatic]), the node
     * home named; with it off, the user's choice; never home; none while
     * backup is off (§7.3).
     */
    fun backupOf(on: Boolean, automatic: Boolean, chosen: String, named: String, home: String): String? {
        if (!on) return null
        val h = home.trim().lowercase()
        return hex32(if (automatic) named else chosen)?.takeIf { it != h }
    }

    /**
     * The node in use (plan §7): the backup while it is activated and home has
     * not answered since, else home; home while home's attempt at a start or a
     * wake is under way ([homeFirst]: §7.3, home first).
     */
    fun inUseOf(home: String, backup: String?, activated: Boolean, homeBack: Boolean, homeFirst: Boolean = false): String =
        if (backup != null && activated && !homeBack && !homeFirst) backup else home

    /**
     * The `since` of the hello that activates the backup (§3.2, §7.3): the
     * seconds since the device last heard from home, rounded up so that
     * nothing that arrived since is left out; null when it never has (§7.2:
     * nil queues nothing).
     */
    fun since(nowMs: Long, homeHeardAtMs: Long): Long? =
        if (homeHeardAtMs <= 0L) null else maxOf(0L, (nowMs - homeHeardAtMs + 999L) / 1000L)

    /** What came of a hello (§3.2), as RfedHello.say tells it. */
    enum class Outcome {
        /** Answered `[true, ...]`. */
        ACCEPTED,

        /** Answered `[false, reason]`: an answer, so the node is up (plan §7, "Over"). */
        REFUSED,

        /** No answer: the link never came up, or closed before the hello was answered. */
        NOT_MADE,
    }

    /** [answered]: the node's answer came (app-links tells a link that ended first as the reason "no answer"). */
    fun outcomeOf(answered: Boolean, ok: Boolean, reason: String?): Outcome = when {
        !answered || (!ok && reason == "no answer") -> Outcome.NOT_MADE
        ok -> Outcome.ACCEPTED
        else -> Outcome.REFUSED
    }

    /** What follows home's hello at a start or a wake (plan §7, "Over"). */
    enum class AfterHome {
        /** Home answered, accepted or refused: home is up. */
        NOTHING,

        /** Home cannot be linked and the backup is activated: the backup, the node in use, is linked. */
        BACKUP_IN_USE,

        /** Home cannot be linked: the switch over, when a backup is known. */
        OVER,
    }

    fun afterHome(outcome: Outcome, activated: Boolean, backupKnown: Boolean): AfterHome = when {
        outcome != Outcome.NOT_MADE -> AfterHome.NOTHING
        activated && backupKnown -> AfterHome.BACKUP_IN_USE
        else -> AfterHome.OVER
    }

    /** What a hello at a node starts (RfedHello's run); [holdsLists]: the node holds this device's lists (§7.1). */
    enum class Role(val said: String, val holdsLists: Boolean) {
        /** Home: the whole run (§3.2). */
        HOME(" (home)", true),

        /** The backup while it is activated, the node in use: the whole run. */
        IN_USE(" (the backup, in use)", true),

        /** The backup kept in step: the differences, nothing pulled. */
        IN_STEP(" (the backup, in step)", true),

        /** The backup on the way back home, a silent hello taken: what waits pulled. */
        BACK(" (the backup, back home)", true),

        /** The backup on the way back home, an active hello taken (said before home answered): nothing; the silent hello follows it. */
        SUPERSEDED(" (the backup, back home)", false),

        /** A node given up: what waits pulled, then /forget. */
        GIVING_UP(" (given up)", false),

        /** Any other node, a channel's own: its channels there, as before. */
        OTHER("", false),
    }

    /** [said]: the hello the node took, active or silent (null: not known). */
    fun roleOf(
        node: String,
        home: String,
        backup: String?,
        activated: Boolean,
        homeBack: Boolean,
        givingUp: Boolean,
        said: Hello? = null,
    ): Role = when {
        givingUp -> Role.GIVING_UP
        node == home -> Role.HOME
        node == backup -> when {
            !activated -> Role.IN_STEP
            homeBack -> if (said?.active == true) Role.SUPERSEDED else Role.BACK
            else -> Role.IN_USE
        }
        else -> Role.OTHER
    }

    /** The way back is recorded only on the silent hello the backup took ([said]), never on an active one (plan §7, "Back"). */
    fun wentBack(said: Hello): Boolean = !said.active && !said.none

    /**
     * The hello a link to a node says after its identify (§3.1, §3.2):
     * [active] or silent, and [since] only with the hello that activates the
     * backup; [none] for no hello at all, on a link that says `/forget` in its
     * place once the node refused the hello (§3.1 rule 5).
     */
    data class Hello(val active: Boolean, val since: Long? = null, val none: Boolean = false) {
        companion object {
            val ACTIVE = Hello(true)
            val SILENT = Hello(false)
            val NONE = Hello(active = false, none = true)
        }
    }

    /**
     * [givingUp]: the hello said at a node being given up; [over]: the switch
     * over to this node is under way, its hello carrying [overSince];
     * [woken]: a wake named this node; [homeFirst]: home's attempt at a start
     * or a wake is under way, and no active hello goes to the backup meanwhile.
     */
    fun helloOf(
        node: String,
        backup: String?,
        activated: Boolean,
        homeBack: Boolean,
        givingUp: Hello?,
        over: Boolean,
        overSince: Long?,
        woken: Boolean,
        homeFirst: Boolean = false,
    ): Hello = when {
        givingUp != null -> givingUp
        // Home and every other node serve the device (§7.1).
        node != backup -> Hello.ACTIVE
        over -> Hello(true, overSince)
        // From home's answer on, only silent hellos go to the backup.
        homeBack -> Hello.SILENT
        woken -> Hello.ACTIVE
        homeFirst -> Hello.SILENT
        else -> Hello(activated)
    }

    /**
     * The lists a node holds for this device, in one form whatever their
     * order: the channels with their wake flags, the Distros, the relays
     * (§3.2, lists 1 to 3).
     */
    fun lists(channels: List<Pair<String, Boolean>>, distros: List<String>, relays: List<Pair<String, String?>>): String =
        (channels.map { "c ${it.first.lowercase()} ${it.second}" } +
            distros.map { "d ${it.lowercase()}" } +
            relays.map { "r ${it.first.lowercase()} ${it.second?.lowercase() ?: "-"}" })
            .sorted().joinToString(";")

    /** What was last brought to the backup: the node, that hello's time, the lists (plan §7, "Kept across restarts"). */
    data class Brought(val node: String, val atMs: Long, val lists: String) {
        fun written(): String = "$node|$atMs|$lists"

        companion object {
            fun read(text: String?): Brought? {
                val parts = text?.split("|", limit = 3) ?: return null
                if (parts.size != 3) return null
                return Brought(parts[0], parts[1].toLongOrNull() ?: return null, parts[2])
            }
        }
    }

    /** Whether the backup is due to be brought in step: nothing brought there yet, the lists differ, or that hello is a day old or more. */
    fun inStepDue(backup: String, lists: String, brought: Brought?, nowMs: Long): Boolean =
        brought == null || brought.node != backup || brought.lists != lists || nowMs - brought.atMs >= DAY_MS
}

/**
 * A start that a wake causes, and that wake (RfedBackup, WakeWorker): the
 * start leaves its home attempt to the wake, whose collection links home or
 * the node it names first (RFed.md §7.3); a wake that collects nothing hands
 * the attempt back when it is done. Pure, for RfedBackupTest.
 */
internal class WakeHandoff {
    private var wakes = 0
    private var startLeft: Long? = null

    /** A wake is about to be handled. */
    @Synchronized
    fun wakeComing() {
        wakes++
    }

    /** A start, by the stack's stop count [stops]: true when it links home itself, false when it is left to the wake coming. */
    @Synchronized
    fun start(stops: Long): Boolean {
        if (wakes == 0) return true
        startLeft = stops
        return false
    }

    /** A wake collects: true when it takes over the home attempt of a start left to it (counted already). */
    @Synchronized
    fun collecting(): Boolean {
        val left = startLeft != null
        startLeft = null
        return left
    }

    /** A wake is done: the start left to it that no collection took, to link home now (its stop count), or null. */
    @Synchronized
    fun wakeGone(): Long? {
        if (wakes > 0) wakes--
        if (wakes > 0) return null
        return startLeft.also { startLeft = null }
    }
}
