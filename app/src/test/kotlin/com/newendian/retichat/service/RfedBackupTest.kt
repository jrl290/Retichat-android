package com.newendian.retichat.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Backup (RFed-spec-next RFed.md §7; app-links APPS-NEW-PROTOCOL-PLAN.md §7,
 * "How each client does it"): the backup node home names, the in-step run
 * at a silent hello, the switch over when home cannot be linked, the way back,
 * the wakes that name the backup, a node given up, and what is kept. The rules
 * are checked as they are ([BackupRules]); what needs the
 * stack and the JNI is checked in the source, as the other RFed tests do.
 */
class RfedBackupTest {

    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/$path").readText()

    private fun ordered(text: String, vararg needles: String): Boolean {
        var from = 0
        for (needle in needles) {
            val at = text.indexOf(needle, from)
            if (at < 0) return false
            from = at + needle.length
        }
        return true
    }

    /** From [marker] up to the next member at the same depth (or the end). */
    private fun member(text: String, marker: String): String {
        val start = text.indexOf(marker)
        if (start < 0) return ""
        val rest = text.substring(start + marker.length)
        val ends = listOf("\n    fun ", "\n    private fun ", "\n    private suspend fun ", "\n    suspend fun ",
            "\n    internal fun ", "\n    internal suspend fun ", "\n    /**", "\n    // ──", "\n}\n")
            .map { rest.indexOf(it) }.filter { it >= 0 }
        return rest.substring(0, ends.minOrNull() ?: rest.length)
    }

    private val home = "11".repeat(16)
    private val a = "aa".repeat(16)
    private val b = "bb".repeat(16)
    private val c = "cc".repeat(16)
    private val d = "dd".repeat(16)

    private val backup = src("service/RfedBackup.kt")
    private val hello = src("service/RfedHello.kt")
    private val link = src("service/RfedLink.kt")

    // ── The choice of the backup ──

    @Test
    fun theBackupIsTheNodeHomeNamedWhenAutomaticElseTheUsersChoiceNeverHomeAndNoneWhileOff() {
        assertEquals("automatic: the node home named", b,
            BackupRules.backupOf(on = true, automatic = true, chosen = a, named = b, home = home))
        assertEquals("automatic off: the user's choice", a,
            BackupRules.backupOf(on = true, automatic = false, chosen = a, named = b, home = home))
        assertNull("automatic and none named yet: none, whatever the field holds",
            BackupRules.backupOf(on = true, automatic = true, chosen = a, named = "", home = home))
        assertNull("automatic off and the field empty: none",
            BackupRules.backupOf(on = true, automatic = false, chosen = "", named = b, home = home))
        assertEquals("written in capitals, the same node", a,
            BackupRules.backupOf(on = true, automatic = false, chosen = a.uppercase(), named = "", home = home))
        assertNull("none while backup is off", BackupRules.backupOf(on = false, automatic = true, chosen = a, named = b, home = home))
        assertNull("never home", BackupRules.backupOf(on = true, automatic = true, chosen = "", named = home, home = home))
        assertNull("never home", BackupRules.backupOf(on = true, automatic = false, chosen = home, named = b, home = home))
        assertNull("not 32 hex", BackupRules.backupOf(on = true, automatic = true, chosen = "", named = "zz".repeat(16), home = home))
        // UserPreferences takes it from these rules and nothing else; automatic is on by default.
        val prefs = src("service/UserPreferences.kt")
        assertTrue(prefs.contains("fun getRfedBackupNode(context: Context): String? = BackupRules.backupOf("))
        assertTrue(prefs.contains("prefs(context).getBoolean(\"rfed_backup_automatic\", true)"))
    }

    @Test
    fun homeIsAskedForTheBackupAfterAHelloItAnswersWhileNoneIsNamed() {
        // James, 2026-11-25: "Have the phone query the RFed node for a backup node."
        val ask = member(backup, "private fun askHome(")
        assertTrue(ordered(
            ask,
            "if (!UserPreferences.isRfedBackupOn(app) || !UserPreferences.isRfedBackupAutomatic(app)) return",
            "if (UserPreferences.getRfedBackupAuto(app).isNotEmpty()) return",
            "if (!asking.compareAndSet(false, true)) return",
            "RfedProtocol.request(mapOf(\"path\" to \"/backup\"))",
            "RfedLink.request(app, home, \"/backup\", data)",
            "named.set(link)",
            "val held = RfedProtocol.backupNamed(link)",
            "if (held != null) take(app, held)",
            "asking.set(false)",
        ))
        // RFed.md §7.3 (item 25): at the first hello home answers after a start, and after Settings change.
        assertTrue(member(backup, "internal fun onHello(").contains("if (ok && homeAnswered.compareAndSet(false, true)) askHome(app, node)"))
        assertTrue(member(backup, "fun onStackStopped(").contains("homeAnswered.set(false)"))
        assertTrue(ordered(member(backup, "suspend fun applied("), "named.set(null)", "askHome(app, home)"))
        // app-links' backup_named, through the JNI.
        assertTrue(src("service/RfedProtocol.kt").contains("json(RetichatBridge.nativeRfedBackupNamed(link))"))
        assertTrue(src("bridge/RetichatBridge.kt").contains("external fun nativeRfedBackupNamed(link: ByteArray): String?"))
        val jni = File("../rust/retichat-jni/src/rfed.rs").readText()
        assertTrue(ordered(jni, "fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedBackupNamed(",
            "rfed_app::backup_named(&link).to_string()"))
    }

    @Test
    fun theNodeNamedIsTakenWhenItIsOfThisStandardTakesBackupsAndDidNotRefuse() {
        val take = member(backup, "private fun take(")
        assertTrue(ordered(
            take,
            // compareAndSet compares by identity: the string held is the one given it.
            "val awaited = named.get()",
            "if (link.isEmpty() || awaited != link || !named.compareAndSet(awaited, null)) return",
            "!heard.optBoolean(\"usable\") ->",
            "!heard.optBoolean(\"backup\") ->",
            "node == home(app) ->",
            "node in refused ->",
            "UserPreferences.setRfedBackupAuto(app, node)",
            "UserPreferences.setRfedBackupBrought(app, null)",
            "inStep(app, \"home named the backup node\")",
        ))
        // Its path response comes through app-links' on_node_heard, bound like on_propagation_heard.
        assertTrue(member(backup, "private fun onNodeHeard(").contains("if (named.get() == o.optString(\"link\").lowercase()) take(app, o)"))
        assertTrue(member(backup, "private fun listen(").contains("RfedProtocol.onNodeHeard { json -> onNodeHeard(app, json) }"))
        assertTrue(src("service/RfedProtocol.kt").contains("RetichatBridge.nativeRfedOnNodeHeard(RfedJsonCallback { heard(it) }) == 0"))
        assertTrue(src("bridge/RetichatBridge.kt").contains("external fun nativeRfedOnNodeHeard(callback: RfedJsonCallback): Int"))
        val jni = File("../rust/retichat-jni/src/rfed.rs").readText()
        assertTrue(ordered(jni, "fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOnNodeHeard(",
            "json_callback(&env, &callback)", "rfed_app::on_node_heard(heard);"))
        // Kept until the user changes home or the backup: Settings drops it, and home is asked again.
        val store = File("src/main/kotlin/com/newendian/retichat/ui/settings/SettingsStore.kt").readText()
        assertTrue(store.contains("if (plan.rfedNode || plan.backup) UserPreferences.setRfedBackupAuto(app, \"\")"))
    }

    @Test
    fun aNodeThatAnswersNoBackupIsGivenUpAndNotTakenAgainInThisRun() {
        // §7.3: "kept until the user changes it, or it answers no_backup": the
        // user's choice (automatic off) and the node named are both cleared,
        // the user told, and the node given up.
        val refused = member(backup, "private suspend fun refusedBackup(")
        assertTrue(ordered(
            refused,
            "refused.add(node)",
            "if (!UserPreferences.isRfedBackupAutomatic(app) && UserPreferences.getRfedBackupNodeIdentityHash(app) == node) {",
            "UserPreferences.setRfedBackupNodeIdentityHash(app, \"\")",
            "Toast.makeText(",
            "if (UserPreferences.getRfedBackupAuto(app) == node) UserPreferences.setRfedBackupAuto(app, \"\")",
            "giveUp(app, node, BackupRules.Hello(active = wasActive), refused = !wasActive, why = \"no_backup\")",
            "inStep(app, \"the backup node was given up\")",
        ))
        // It answers no_backup to a silent hello: in step, and on the way back.
        assertTrue(member(backup, "private suspend fun inStepOnce(").contains("if (said.reason == \"no_backup\") refusedBackup(app, backup)"))
        assertTrue(member(backup, "private suspend fun back(").contains("if (said.reason == \"no_backup\") refusedBackup(app, backup)"))
    }

    // ── In step ──

    @Test
    fun theBackupIsBroughtInStepWhenItsListsDifferOrThatHelloIsADayOld() {
        val lists = BackupRules.lists(listOf(a to true, b to false), listOf(c), listOf(d to null, d to a))
        assertEquals("the order of the lists does not matter",
            lists, BackupRules.lists(listOf(b to false, a to true), listOf(c), listOf(d to a, d to null)))
        val now = 10 * BackupRules.DAY_MS
        val brought = BackupRules.Brought(b, now - 1000, lists)
        assertTrue("nothing brought yet", BackupRules.inStepDue(b, lists, null, now))
        assertFalse("the same lists, brought less than a day ago", BackupRules.inStepDue(b, lists, brought, now))
        assertTrue("a wake flag changed", BackupRules.inStepDue(b, BackupRules.lists(listOf(a to false, b to false), listOf(c), listOf(d to null, d to a)), brought, now))
        assertTrue("a channel left", BackupRules.inStepDue(b, BackupRules.lists(listOf(a to true), listOf(c), listOf(d to null, d to a)), brought, now))
        assertTrue("the Distro removed", BackupRules.inStepDue(b, BackupRules.lists(listOf(a to true, b to false), emptyList(), listOf(d to null, d to a)), brought, now))
        assertTrue("a relay taken off", BackupRules.inStepDue(b, BackupRules.lists(listOf(a to true, b to false), listOf(c), listOf(d to null)), brought, now))
        assertTrue("another backup node", BackupRules.inStepDue(c, lists, brought, now))
        assertTrue("that hello a day old", BackupRules.inStepDue(b, lists, brought.copy(atMs = now - BackupRules.DAY_MS), now))
        // Kept across restarts, read back as written.
        assertEquals(brought, BackupRules.Brought.read(brought.written()))
        assertNull(BackupRules.Brought.read("garbled"))
        assertNull(BackupRules.Brought.read(null))
    }

    @Test
    fun theInStepRunSaysASilentHelloSendsTheDifferencesPullsNothingAndClosesTheLink() {
        // A silent hello at the backup until it is activated (§7.1).
        assertEquals(BackupRules.Hello.SILENT, BackupRules.helloOf(b, b, activated = false, homeBack = false, givingUp = null, over = false, overSince = null, woken = false))
        assertEquals(BackupRules.Role.IN_STEP, BackupRules.roleOf(b, home, b, activated = false, homeBack = false, givingUp = false))
        // Home and every other node are served: an active hello.
        assertEquals(BackupRules.Hello.ACTIVE, BackupRules.helloOf(home, b, activated = false, homeBack = false, givingUp = null, over = false, overSince = null, woken = false))
        assertEquals(BackupRules.Hello.ACTIVE, BackupRules.helloOf(c, b, activated = false, homeBack = false, givingUp = null, over = false, overSince = null, woken = false))
        // Every link the app opens says the hello the backup's state calls for.
        assertTrue(member(link, "private fun applyHello(").contains("val wanted = RfedBackup.helloAt(app, node)"))

        val once = member(backup, "private suspend fun inStepOnce(")
        assertTrue(
            "not while activated (the backup is the node in use then); only when due; the hello, then the link closed",
            ordered(once, "activated(app)) return", "val backup = backup(app) ?: return", "val lists = listsOf(ownLists(app))",
                "if (!BackupRules.inStepDue(backup, lists, UserPreferences.getRfedBackupBrought(app), System.currentTimeMillis())) return",
                "RfedHello.say(app, backup)", "RfedLink.close(backup)"),
        )
        // The run at the backup in step: the same differences as at home, with
        // this device's own lists (home and backup hold the same), and nothing pulled.
        val run = member(hello, "private suspend fun run(")
        assertTrue(run.contains("val pulls = role != BackupRules.Role.IN_STEP"))
        assertTrue(ordered(run,
            "RfedDistroClient.atHello(app, node, listedDistros(hello), first.unregisterDistros)",
            "if (pulls && first.pullDistros) {",
            "RfedNotifyRegistrar.atHello(app, node, first.registerRelays, first.unregisterRelays)",
            "if (pulls && first.fetchLxmf && node == RfedBackup.nodeInUse(app)) {",
            "app.rfedChannelClient.unsubscribeListed(channel, node)",
            "app.rfedChannelClient.subscribeListed(channel, node)",
            "if (pulls) {",
            "app.rfedChannelClient.pullListed(channel, node)",
            "BackupRules.Role.IN_STEP -> RfedBackup.inStepRan(app, node, now.lists, ok)",
            "BackupRules.Role.IN_USE -> RfedBackup.brought(app, node, now.lists, ok)",
        ))
        // Whichever hello started it, the run in step ends with what it
        // brought written down and the link closed, unless the backup is
        // being activated meanwhile.
        assertTrue(ordered(member(backup, "fun inStepRan("), "brought(app, node, lists, ok)",
            "if (!activated(app) && over?.node != node && wokenBy != node && !givingUp.containsKey(node)) RfedLink.close(node)"))
        assertTrue(member(hello, "private suspend fun after(").contains("RfedBackup.ownLists(app)"))
        assertTrue(BackupRules.Role.IN_STEP.holdsLists)
        // What it brought is written down only when every request was accepted.
        assertTrue(ordered(member(backup, "fun brought("), "if (!ok) {", "return", "UserPreferences.setRfedBackupBrought(context, BackupRules.Brought(node, System.currentTimeMillis(), lists))"))
        // The Distro and the relays go to the backup as to home (§7.1).
        assertTrue(src("service/RfedDistroClient.kt").contains("if (!RfedBackup.holdsLists(context, at)) return true"))
    }

    @Test
    fun oneInStepRunAtATimeAndAChangeDuringOneAsksForOneMore() {
        // The in-step run takes its turns as a collection does (RfedCollect.Turns).
        val turns = RfedCollect.Turns()
        assertTrue("the first change runs", turns.ask(linkOpened = false))
        assertFalse("changes during it are covered by one more run", turns.ask(linkOpened = false))
        assertFalse(turns.ask(linkOpened = false))
        assertTrue("one more", turns.next())
        assertFalse("and then it ends", turns.next())
        assertTrue(turns.ask(linkOpened = false))
        val inStep = member(backup, "fun inStep(app: RetichatApp, why: String) {")
        assertTrue(ordered(inStep, "if (!inStepTurns.ask(linkOpened = false)) return", "inStepOnce(app, why)", "} while (inStepTurns.next())", "inStepTurns.stopped()"))
        // After the run that follows a hello at home, and after a change to the device's own registrations.
        assertTrue(member(hello, "private suspend fun run(").contains("BackupRules.Role.HOME -> RfedBackup.inStep(app, \"after the run that follows a hello at home\")"))
        val channels = src("service/RfedChannelClient.kt")
        for (why in listOf("a channel joined", "a channel left", "a channel joined on another device", "a channel's wake flag")) {
            assertTrue(why, channels.contains("RfedBackup.registrationsChanged(app, \"$why\")"))
        }
        assertTrue(src("service/RfedDistroClient.kt").contains("RfedBackup.registrationsChanged(it, \"the Distro registered\")"))
        assertTrue(src("service/DistroManager.kt").contains("RfedBackup.registrationsChanged(it, \"the Distro forgotten\")"))
        val registrar = src("service/RfedNotifyRegistrar.kt")
        assertTrue(registrar.contains("RfedBackup.registrationsChanged(app, \"a relay through the bridge\")"))
        assertTrue(registrar.contains("RfedBackup.registrationsChanged(app, \"a relay with no bridge\")"))
    }

    // ── Over ──

    @Test
    fun sinceIsTheSecondsSinceTheDeviceLastHeardFromHome() {
        assertNull("never heard from home: nil, which queues nothing (§7.2)", BackupRules.since(5_000L, 0L))
        assertEquals(0L, BackupRules.since(5_000L, 5_000L))
        assertEquals(90L, BackupRules.since(100_000L, 10_000L))
        assertEquals("rounded up, so nothing that arrived since is left out", 91L, BackupRules.since(100_001L, 10_000L))
        // The hello that activates the backup carries it, and no other (§3.2).
        assertEquals(BackupRules.Hello(true, 90L), BackupRules.helloOf(b, b, activated = false, homeBack = false, givingUp = null, over = true, overSince = 90L, woken = false))
        assertEquals(BackupRules.Hello(true, null), BackupRules.helloOf(b, b, activated = true, homeBack = false, givingUp = null, over = false, overSince = null, woken = false))
        val over = member(backup, "private suspend fun over(")
        assertTrue(ordered(over,
            "val backup = backup(app) ?: run {",
            "val since = BackupRules.since(System.currentTimeMillis(), UserPreferences.getRfedHomeHeardAt(app))",
            "over = Over(backup, since)",
            "RfedHello.say(app, backup)",
            "over = null",
        ))
        // When the device last heard from home: an answer on its link there, a push, a hello's answer.
        assertTrue(member(link, "suspend fun request(").contains("if (answer != null) RfedBackup.heard(app, nodeHex)"))
        assertTrue(member(link, "private fun onPush(").contains("RfedBackup.heard(app, node)"))
        assertTrue(member(backup, "fun onHello(").contains("if (reason != \"no answer\") heard(app, node)"))
        assertTrue(member(backup, "fun heard(").contains("UserPreferences.setRfedHomeHeardAt(context, now)"))
    }

    @Test
    fun homeIsDownOnlyWhenItsLinkCannotBeMadeARefusedHelloIsAnAnswer() {
        assertEquals(BackupRules.Outcome.ACCEPTED, BackupRules.outcomeOf(answered = true, ok = true, reason = null))
        assertEquals(BackupRules.Outcome.REFUSED, BackupRules.outcomeOf(answered = true, ok = false, reason = "is_distro"))
        assertEquals(BackupRules.Outcome.REFUSED, BackupRules.outcomeOf(answered = true, ok = false, reason = "invalid"))
        assertEquals("closed before the hello was answered", BackupRules.Outcome.NOT_MADE, BackupRules.outcomeOf(answered = true, ok = false, reason = "no answer"))
        assertEquals("never came up", BackupRules.Outcome.NOT_MADE, BackupRules.outcomeOf(answered = false, ok = false, reason = null))

        // A refused hello at home is an answer, not a home that is down.
        for (outcome in listOf(BackupRules.Outcome.ACCEPTED, BackupRules.Outcome.REFUSED)) {
            assertEquals(BackupRules.AfterHome.NOTHING, BackupRules.afterHome(outcome, activated = false, backupKnown = true))
            assertEquals(BackupRules.AfterHome.NOTHING, BackupRules.afterHome(outcome, activated = true, backupKnown = true))
        }
        assertEquals(BackupRules.AfterHome.OVER, BackupRules.afterHome(BackupRules.Outcome.NOT_MADE, activated = false, backupKnown = true))
        assertEquals("the switch over makes the automatic choice when none is kept",
            BackupRules.AfterHome.OVER, BackupRules.afterHome(BackupRules.Outcome.NOT_MADE, activated = false, backupKnown = false))
        assertEquals("activated: the backup, the node in use, is linked",
            BackupRules.AfterHome.BACKUP_IN_USE, BackupRules.afterHome(BackupRules.Outcome.NOT_MADE, activated = true, backupKnown = true))

        // say() tells what came of the hello by the link's own events: the
        // answer, or the link's end before it (DESIGN_PRINCIPLES §1: no clock).
        val say = member(hello, "suspend fun say(")
        assertTrue(ordered(say, "BackupRules.outcomeOf(answered = answer != null", "BackupRules.Outcome.NOT_MADE -> Said.NotMade",
            "wait.ended.await()", "wait.ran.await()"))
        assertFalse(say.contains("delay(") || say.contains("withTimeout"))
        assertTrue(ordered(member(link, "private fun linkEnded("), "val ends = ConnectionStateManager.appLinkEndCount(dest)",
            "it.endsBefore < ends", "wait.answer.complete(null)"))
        // At a start and at a wake home is linked as before; a stop under it decides nothing.
        val home = member(backup, "private suspend fun linkHome(")
        assertTrue(ordered(home, "RfedHello.say(app, home)", "RfedHello.Said.Unusable -> return", "if (StackRuntime.stops != stops) return",
            "BackupRules.afterHome(outcome, activated(app), backup != null)", "BackupRules.AfterHome.OVER -> over(app, why)"))
        assertTrue(ordered(member(backup, "fun atStart("), "listen(app)", "if (RfedLink.holdsNoLink(home(app))) {", "linkHome(app, \"at this start\", stops)"))
        assertTrue(src("service/StackRuntime.kt").contains("RfedBackup.atStart(app)"))
    }

    @Test
    fun aStartOrAWakeLinksHomeFirstAndTheBackupOnlyWhenHomeCannotBeLinked() {
        // The M5's emulator, 2026-11-25: a start with the backup activated
        // opened the backup's link with an active hello beside home's attempt
        // (the channels' links went to the node in use); home answered, the way
        // back's silent hello raced that active one, and the active one landed
        // last. RFed.md §7.3, "app, started or woken": home first, the backup
        // only when the link to home cannot be made.
        assertEquals("home's attempt under way: home is the node in use",
            home, BackupRules.inUseOf(home, b, activated = true, homeBack = false, homeFirst = true))
        assertEquals("home could not be linked: the backup", b, BackupRules.inUseOf(home, b, activated = true, homeBack = false, homeFirst = false))
        assertEquals("and no active hello goes to the backup meanwhile", BackupRules.Hello.SILENT,
            BackupRules.helloOf(b, b, activated = true, homeBack = false, givingUp = null, over = false, overSince = null, woken = false, homeFirst = true))
        assertEquals("after it, the backup in use is said its active hello", BackupRules.Hello.ACTIVE,
            BackupRules.helloOf(b, b, activated = true, homeBack = false, givingUp = null, over = false, overSince = null, woken = false, homeFirst = false))
        assertEquals("a wake naming the backup links it, with its active hello", BackupRules.Hello.ACTIVE,
            BackupRules.helloOf(b, b, activated = true, homeBack = false, givingUp = null, over = false, overSince = null, woken = true, homeFirst = true))
        assertTrue(member(backup, "fun nodeInUse(").contains("BackupRules.inUseOf(home(context), backup(context), activated(context), homeBack, homeFirst())"))
        assertTrue(member(backup, "internal fun helloAt(").contains("homeFirst = homeFirst(),"))

        // Counted when asked for, before anything else of the start can link
        // a node (the channels' links, the carrier), and before a wake's.
        assertTrue(ordered(member(backup, "fun atStart("), "homeTries.incrementAndGet()", "scope.launch { linkHome(app, \"at this start\", stops) }"))
        val stack = member(src("service/StackRuntime.kt"), "private suspend fun bootstrap(")
        assertTrue(ordered(stack, "RfedBackup.atStart(app)", "app.rfedChannelClient.scheduleResubscribeOnRfedChannelActive("))
        assertTrue(ordered(member(backup, "suspend fun collect("), "RfedHello.say(app, backup)",
            "if (!startCounted) homeTries.incrementAndGet()", "linkHome(app, why, StackRuntime.stops)"))
        // One attempt at a time; home's attempt ends before the backup is linked,
        // and a later attempt waiting its turn decides instead.
        val linkHome = member(backup, "private suspend fun linkHome(")
        assertTrue(ordered(linkHome, "homeTurn.withLock {", "RfedHello.say(app, home)", "homeTries.decrementAndGet()",
            "if (homeFirst()) return@withLock", "BackupRules.AfterHome.BACKUP_IN_USE -> {", "backup?.let { RfedHello.say(app, it) }",
            "BackupRules.AfterHome.OVER -> over(app, why)", "} finally {", "if (counted) {", "homeTries.decrementAndGet()"))
    }

    @Test
    fun whileActivatedTheBackupIsTheNodeInUse() {
        assertEquals(b, BackupRules.inUseOf(home, b, activated = true, homeBack = false))
        assertEquals(home, BackupRules.inUseOf(home, b, activated = false, homeBack = false))
        assertEquals("home answered: home again", home, BackupRules.inUseOf(home, b, activated = true, homeBack = true))
        assertEquals(home, BackupRules.inUseOf(home, null, activated = true, homeBack = false))
        assertEquals(BackupRules.Role.IN_USE, BackupRules.roleOf(b, home, b, activated = true, homeBack = false, givingUp = false))
        // Its acceptance of the hello that activates it is what records it.
        assertTrue(ordered(member(backup, "fun onHello("),
            "if (ok && said.active && !activated(app) && (over?.node == node || wokenBy == node)) {",
            "UserPreferences.setRfedBackupActivated(app, true)", "over = null"))
        // Posts, Distro Sync, registrations, LXMF (the carrier and /get) go to the node in use.
        assertTrue(src("service/RfedChannelClient.kt").contains("RfedBackup.serving(appContext, identityHashHex).takeIf { RfedLink.destHash(it) != null }"))
        assertTrue(src("service/RfedDistroClient.kt").contains("RfedBackup.nodeInUse(context).takeIf { RfedLink.destHash(it) != null }"))
        assertTrue(src("service/DistroOutboxRuntime.kt").contains("return RfedBackup.nodeInUse(context).takeIf { it.length == 32 }"))
        assertTrue(src("service/RfedPropagationCarrier.kt").contains("if (node != RfedBackup.nodeInUse(app)) return null"))
        assertTrue(src("service/PropagationSync.kt").contains("val rfedNode = RfedBackup.nodeInUse(context)"))
        assertTrue(src("data/repository/ChatRepository.kt").contains("val rfedId = com.newendian.retichat.service.RfedBackup.nodeInUse(appContext)"))
        assertTrue(src("service/RfedNotifyRegistrar.kt").substringAfter("fun tokenRegistered(").contains("val node = RfedBackup.nodeInUse(context)"))
        // Home is linked again at each announce of it.
        assertTrue(member(backup, "private fun onNodeHeard(").contains("if (node == home && activated(app) && StackRuntime.isReady) scope.launch { RfedLink.ensure(app, home) }"))
    }

    @Test
    fun lxmfHeldAtTheNodeInUseIsFetchedOnceTheCarrierIsSetThere() {
        // The M5's emulator, 2026-11-25: at the switch over the run after the
        // backup's activating hello fetched LXMF before the carrier was set for
        // the backup (its lxmf.propagation announce came 0.9 s later); the
        // router tried a link of its own to the backup's lxmf.propagation,
        // failed (0xF1), and nothing fetched again. Now the fetch is owed, and
        // the carrier's being set at that node runs it, once.
        val owed = OwedFetch()
        assertFalse("nothing owed, nothing goes", owed.carrierSet(b))
        owed.owe(b)
        assertEquals(b, owed.owedAt())
        assertTrue("the carrier set at that node: the fetch goes", owed.carrierSet(b))
        assertFalse("once", owed.carrierSet(b))
        assertNull(owed.owedAt())
        owed.owe(b)
        owed.owe(b)
        assertTrue("owed twice, it is still one", owed.carrierSet(b))
        assertFalse(owed.carrierSet(b))
        owed.owe(home)
        owed.owe(b)
        assertTrue("the last owed is the one", owed.carrierSet(b))
        // The node in use changed: the carrier set at another node drops it...
        owed.owe(b)
        assertFalse(owed.carrierSet(home))
        assertNull(owed.owedAt())
        assertFalse(owed.carrierSet(b))
        // ...and the change itself clears it (RfedBackup.publishState, the stack's stop).
        owed.owe(b)
        owed.clear()
        assertFalse(owed.carrierSet(b))

        // The run fetches at once only through a carrier set at the node in
        // use (or from a node set in Settings, which needs none); else it owes.
        val run = member(hello, "private suspend fun run(")
        assertTrue(ordered(run,
            "if (pulls && first.fetchLxmf && node == RfedBackup.nodeInUse(app)) {",
            "if (PropagationSync.hasOverride(app) || RfedPropagationCarrier.sync(app, node) != null) {",
            "PropagationSync.runOnce(app)",
            "} else {",
            "RfedPropagationCarrier.oweFetch(app, node)",
        ))
        // The carrier's being set there, on the event of the node's
        // lxmf.propagation announce, runs it: no timer, no second try.
        val carrier = src("service/RfedPropagationCarrier.kt")
        assertTrue(ordered(member(carrier, "fun sync("), "if (node != RfedBackup.nodeInUse(app)) return null",
            "carriedNode = if (carried != null) node else null", "if (carried != null) runOwed(app, node)"))
        assertTrue(ordered(member(carrier, "fun oweFetch("), "owed.owe(node)", "if (carried != null && carriedNode == node) runOwed(app, node)"))
        assertTrue(ordered(member(carrier, "private fun runOwed("), "if (!owed.carrierSet(node)) return", "scope.launch { PropagationSync.runOnce(app) }"))
        assertTrue(carrier.contains("RfedProtocol.onPropagationHeard { node -> sync(app, node) }"))
        assertFalse(carrier.contains("delay(") || carrier.contains("withTimeout"))
        // Dropped when the node in use changes, and at the stack's stop.
        assertTrue(ordered(member(backup, "private fun publishState("), "val now = nodeInUse(context)",
            "if (before != null && before != now) RfedPropagationCarrier.dropOwedFetch()"))
        assertTrue(member(backup, "fun onStackStopped(").contains("RfedPropagationCarrier.dropOwedFetch()"))
    }

    // ── Back ──

    @Test
    fun backHomeASilentHelloAtTheBackupThenWhatWaitsPulledThenTheLinkClosed() {
        assertEquals(BackupRules.Hello.SILENT, BackupRules.helloOf(b, b, activated = true, homeBack = true, givingUp = null, over = false, overSince = null, woken = false))
        assertEquals(BackupRules.Role.BACK, BackupRules.roleOf(b, home, b, activated = true, homeBack = true, givingUp = false))
        // The first hello home answers while activated starts it.
        assertTrue(ordered(member(backup, "fun onHello("), "if (ok && activated(app)) {", "homeBack = true", "scope.launch { back(app) }"))
        val back = member(backup, "private suspend fun back(")
        assertTrue(ordered(back, "if (!backRunning.compareAndSet(false, true)) return", "RfedLink.close(backup)", "RfedHello.say(app, backup)",
            "is RfedHello.Said.Ran -> if (BackupRules.wentBack(said.said)) {", "RfedLink.close(backup)",
            "UserPreferences.setRfedBackupActivated(app, false)", "homeBack = false"))
        // At the backup on the way back: only what waits, pulled there; nothing else is said.
        val run = member(hello, "private suspend fun run(")
        assertTrue(ordered(run, "if (role == BackupRules.Role.BACK || role == BackupRules.Role.GIVING_UP) {", "pullWhatWaits(app, node, role, hello)", "return"))
        val waits = member(hello, "private suspend fun pullWhatWaits(")
        assertTrue(ordered(waits, "RfedProtocol.afterHello(RfedBackup.everything(app), hello)",
            "if (waits.pullDistros) RfedDistroClient.pull(app, node)",
            "for (channel in waits.pullChannels) app.rfedChannelClient.pullListed(channel, node)",
            "if (role == BackupRules.Role.GIVING_UP) RfedBackup.forget(app, node)"))
    }

    @Test
    fun theWayBackRecordsSilentOnlyOnTheSilentHelloItsOwnLinkTook() {
        // The M5's emulator, 2026-11-25: a run started by the active hello's
        // answer recorded the backup silent ("is silent again") while the way
        // back's own silent hello ended unanswered ("cannot be linked"), and
        // the backup kept the device active. Now each answer says which hello
        // it answers; the way back closes the backup's link first, says the
        // silent hello on a link of its own, and records silent only on that
        // hello's acceptance.
        assertEquals("an active hello taken after home answered: nothing is done for it",
            BackupRules.Role.SUPERSEDED, BackupRules.roleOf(b, home, b, activated = true, homeBack = true, givingUp = false, said = BackupRules.Hello.ACTIVE))
        assertEquals(BackupRules.Role.BACK, BackupRules.roleOf(b, home, b, activated = true, homeBack = true, givingUp = false, said = BackupRules.Hello.SILENT))
        assertTrue(BackupRules.wentBack(BackupRules.Hello.SILENT))
        assertFalse(BackupRules.wentBack(BackupRules.Hello.ACTIVE))
        assertFalse(BackupRules.wentBack(BackupRules.Hello(true, 94L)))
        assertFalse(BackupRules.wentBack(BackupRules.Hello.NONE))
        assertEquals("from home's answer on, every hello at the backup is silent, a wake's too", BackupRules.Hello.SILENT,
            BackupRules.helloOf(b, b, activated = true, homeBack = true, givingUp = null, over = false, overSince = null, woken = true, homeFirst = true))

        // Each answer carries the hello it answers: each hello set at app-links has its own callback.
        assertTrue(member(link, "private fun applyHello(").contains("{ json -> heardHello(app, node, json, wanted) }"))
        assertTrue(ordered(member(link, "private fun heardHello("), "RfedBackup.onHello(app, node, answer, said)",
            "it.answer.complete(Heard(answer, said))", "scope.launch { helloAnswered(app, node, answer, waits, said) }"))
        assertTrue(member(link, "private suspend fun helloAnswered(").contains("RfedHello.take(app, node, answer, waits.map { it.ran }, said)"))
        assertTrue(member(hello, "internal suspend fun say(").contains("Said.Ran(heard!!.said)"))
        val run = member(hello, "private suspend fun run(")
        assertTrue(ordered(run, "val role = RfedBackup.roleAt(app, node, said)", "if (role == BackupRules.Role.SUPERSEDED) {", "return"))
        // Only the way back's own outcome records it: one line, whatever came of it.
        val back = member(backup, "private suspend fun back(")
        assertTrue(ordered(back,
            "RfedLink.close(backup)",
            "when (val said = RfedHello.say(app, backup)) {",
            "is RfedHello.Said.Ran -> if (BackupRules.wentBack(said.said)) {",
            "UserPreferences.setRfedBackupActivated(app, false)",
            "it is silent again",
            "} else {",
            "it stays activated there until home's next hello",
            "is RfedHello.Said.Refused -> {",
            "else -> Log.w(TAG, \"back home: the backup \${backup.take(8)} cannot be linked;",
        ))
        assertFalse("the run at the backup records nothing of the way back", hello.contains("wentBack") || backup.contains("fun wentBack(app"))
        // Activated only by an active hello the backup took; the switch over says it on a link of its own too.
        assertTrue(member(backup, "internal fun onHello(").contains("if (ok && said.active && !activated(app) && (over?.node == node || wokenBy == node)) {"))
        assertTrue(ordered(member(backup, "private suspend fun over("), "synchronized(overLock) { over = Over(backup, since) }",
            "RfedLink.close(backup)", "RfedHello.say(app, backup)"))
    }

    // ── Wakes ──

    @Test
    fun aWakeNamingTheBackupLinksThereWithAnActiveHelloThenHome() {
        assertEquals(BackupRules.Hello.ACTIVE, BackupRules.helloOf(b, b, activated = false, homeBack = false, givingUp = null, over = false, overSince = null, woken = true))
        assertEquals("on the way back, the silent hello", BackupRules.Hello.SILENT,
            BackupRules.helloOf(b, b, activated = true, homeBack = true, givingUp = null, over = false, overSince = null, woken = true))
        val collect = member(backup, "suspend fun collect(")
        assertTrue(ordered(collect, "if (named != null && named == backup) {", "synchronized(overLock) { wokenBy = backup }", "if (!activated(app)) RfedLink.close(backup)",
            "RfedHello.say(app, backup)", "wokenBy = null", "RfedHello.say(app, home(app))", "return",
            "linkHome(app, why, StackRuntime.stops)"))
        // The wakes acted on are those that name home or the backup (§6.3).
        assertTrue(member(backup, "fun wakeNodes(").contains("listOfNotNull(home(context), backup(context)).mapNotNull { RfedLink.destHash(it) }"))
        assertTrue(member(backup, "fun nodeNamed(").contains("listOfNotNull(home(context), backup(context)).firstOrNull { RfedLink.destHash(it)?.contentEquals(link) == true }"))
        val worker = src("service/WakeWorker.kt")
        assertTrue(ordered(worker, "val homes = RfedBackup.wakeNodes(applicationContext)", "named = wake?.let { RfedBackup.nodeNamed(applicationContext, it.node) }",
            "RfedBackup.collect(app, named, \"wake \$id\")"))
        val stack = src("service/StackRuntime.kt")
        assertTrue(ordered(member(stack, "private fun onMeshWake("), "val named = wake?.let { RfedBackup.nodeNamed(app, it.node) }",
            "named == null ->", "RfedCollect.request(app, \"a wake for message \$message\", node = named)"))
        assertTrue(src("service/RfedCollect.kt").contains("RfedBackup.collect(app, named.getAndSet(null), why)"))
        assertTrue(src("service/RfedNotifyRegistrar.kt").contains("val home = RfedBackup.wakeNodes(app)"))
    }

    @Test
    fun aWakeNamingTheBackupCollectsThereFirstAndAStartItCausedWaitsForIt() {
        // The M5's emulator, 2026-11-25: the app stopped with the backup
        // activated and home down; the backup woke it through the bridge. The
        // start the wake caused made its home attempt first, the wake's
        // collection at the backup waited its turn behind it, and the worker's
        // 25 s ran out before it collected. RFed.md §7.3: "app, started or
        // woken: link to home, or to the node the wake names".
        val handoff = WakeHandoff()
        assertTrue("no wake: a start links home itself", handoff.start(1L))
        handoff.wakeComing()
        assertFalse("a wake coming: the start leaves its home attempt to it", handoff.start(2L))
        assertTrue("the wake's collection takes it over", handoff.collecting())
        assertFalse("once", handoff.collecting())
        assertNull("taken: nothing is handed back", handoff.wakeGone())
        // A wake that collects nothing (it names another node, or its budget
        // ran out first) hands the attempt back when it is done.
        handoff.wakeComing()
        assertFalse(handoff.start(3L))
        assertEquals(3L, handoff.wakeGone())
        assertNull(handoff.wakeGone())
        // With no start left to it, a wake takes nothing and hands back nothing.
        handoff.wakeComing()
        assertFalse(handoff.collecting())
        assertNull(handoff.wakeGone())
        // Two wakes at once: handed back when the last is done.
        handoff.wakeComing()
        handoff.wakeComing()
        assertFalse(handoff.start(4L))
        assertNull(handoff.wakeGone())
        assertEquals(4L, handoff.wakeGone())

        // The worker tells it before it acquires the stack, and when it is done.
        val worker = src("service/WakeWorker.kt").substringAfter("override suspend fun doWork(): Result {")
        assertTrue(ordered(worker, "RfedBackup.wakeComing()", "acquire = { StackRuntime.acquire(applicationContext) },",
            "RfedBackup.collect(app, named, \"wake \$id\")", "} finally {", "RfedBackup.wakeGone(app)", "Log.i(TAG, \"wake \$id: end\")"))
        // A start the wake caused counts home first (nothing links the backup
        // before the wake is opened) but makes no home attempt of its own.
        assertTrue(ordered(member(backup, "fun atStart("), "homeTries.incrementAndGet()", "if (!handoff.start(stops)) {", "return",
            "scope.launch { linkHome(app, \"at this start\", stops) }"))
        // A wake naming the backup: collected there at once and first, waiting
        // behind no home attempt; home linked again after that collection.
        val collect = member(backup, "suspend fun collect(")
        assertTrue(ordered(collect,
            "val startCounted = handoff.collecting()",
            "if (named != null && named == backup) {",
            "if (startCounted) {", "homeTries.decrementAndGet()",
            "RfedHello.say(app, backup)",
            "scope.launch { RfedHello.say(app, home(app)) }",
            "return",
            "if (!startCounted) homeTries.incrementAndGet()",
            "linkHome(app, why, StackRuntime.stops)",
        ))
        assertFalse("the wake's collection waits behind no home attempt", collect.substringBefore("linkHome(app, why").contains("homeTurn"))
        // A start no collection took makes its home attempt when the wake is done.
        assertTrue(ordered(member(backup, "fun wakeGone("), "val stops = handoff.wakeGone() ?: return",
            "scope.launch { linkHome(app, \"at this start\", stops) }"))
    }

    // ── Giving up a node ──

    @Test
    fun aNodeGivenUpIsSaidItsHelloAsItWasThenWhatWaitsIsPulledThenForget() {
        // Being given up comes first, home or backup as it was.
        assertEquals(BackupRules.Role.GIVING_UP, BackupRules.roleOf(home, home, b, activated = false, homeBack = false, givingUp = true))
        assertEquals(BackupRules.Role.GIVING_UP, BackupRules.roleOf(b, home, b, activated = true, homeBack = false, givingUp = true))
        assertFalse(BackupRules.Role.GIVING_UP.holdsLists)
        assertEquals("the hello as it was there", BackupRules.Hello.SILENT,
            BackupRules.helloOf(b, b, activated = true, homeBack = false, givingUp = BackupRules.Hello.SILENT, over = false, overSince = null, woken = false))
        assertTrue("no hello at all on a link that says /forget in its place (§3.1 rule 5)", BackupRules.Hello.NONE.none)

        val giveUp = member(backup, "internal suspend fun giveUp(")
        assertTrue(ordered(giveUp,
            "if (node == home(app) || node == backup(app)) return",
            "if (givingUp.putIfAbsent(node, hello) != null) return",
            "val said = if (refused) RfedHello.Said.Refused(\"no_backup\") else RfedHello.say(app, node)",
            // The run pulled what waited and said /forget.
            "RfedHello.Said.Ran -> Unit",
            // Also when the hello was refused: /forget in its place.
            "is RfedHello.Said.Refused -> {", "givingUp[node] = BackupRules.Hello.NONE", "forget(app, node)",
            "} finally {", "givingUp.remove(node)", "RfedLink.drop(node)",
        ))
        assertTrue(ordered(member(backup, "suspend fun forget("), "RfedProtocol.request(mapOf(\"path\" to \"/forget\"))",
            "RfedLink.request(app, node, \"/forget\", data)", "if (ok) RfedNotifyRegistrar.forgotten(node)"))
        // A refused hello's link is closed before /forget opens the next (RfedHello.say waits for the close).
        assertTrue(member(link, "private fun applyHello(").contains("RfedProtocol.clearHello(dest)"))
        assertTrue(src("service/RfedProtocol.kt").contains("fun clearHello(nodeLink: ByteArray): Boolean = RetichatBridge.nativeRfedClearHello(nodeLink) == 0"))

        // Another home chosen, another backup chosen, backup switched off: given up, after the restart there is one.
        val applied = member(backup, "suspend fun applied(")
        assertTrue(ordered(applied,
            "giveUp(app, before.home, BackupRules.Hello.ACTIVE, why = \"another home node chosen\")",
            "giveUp(app, gone, BackupRules.Hello(active = before.activated),",
            "inStep(app, \"Settings changed\")"))
        val store = File("src/main/kotlin/com/newendian/retichat/ui/settings/SettingsStore.kt").readText()
        assertTrue(ordered(store, "if (plan.rfedNode || plan.backup) backupBefore = RfedBackup.snapshot(app)",
            "app.rfedChannelClient.moveChannels(offOldNode = it.home, why = \"on the home node given up\")",
            "StackRuntime.restart(app)", "RfedBackup.applied(app, before)"))
        // Today's /forget without the pull is gone.
        assertFalse(src("service/RfedNotifyRegistrar.kt").contains("fun deregisterFrom("))
    }

    // ── Kept across restarts ──

    @Test
    fun whatTheBackupNeedsIsKeptAcrossRestarts() {
        val prefs = src("service/UserPreferences.kt")
        for (kept in listOf(
            "getBoolean(\"rfed_backup_on\", true)",
            "getString(\"rfed_backup_node\", \"\")",
            "getString(\"rfed_backup_auto\", \"\")",
            "getBoolean(\"rfed_backup_activated\", false)",
            "getLong(\"rfed_home_heard_at\", 0L)",
            "getString(\"rfed_backup_brought\", null)",
        )) {
            assertTrue(kept, prefs.contains(kept))
        }
        // The stack's stop ends this run's steps; what is kept stays.
        val stop = member(backup, "fun onStackStopped(")
        assertFalse(stop.contains("UserPreferences.set"))
        assertTrue(src("service/StackRuntime.kt").contains("RfedLink.reset()\n        RfedBackup.onStackStopped()"))
    }

    @Test
    fun homesAndTheBackupsLinkAnnouncesPassTheDropOfAnnounces() {
        // The M5's emulator, 2026-11-25: home's rfed.link announce was dropped with the
        // rest (drop_announces), so with home back the app stayed on the backup until its
        // next start or wake. Home's announce is the event that links home again (plan §7).
        val backup = src("service/RfedBackup.kt")
        assertTrue(member(backup, "private fun publishState(").contains("watchAnnounces(context)"))
        val watch = member(backup, "private fun watchAnnounces(")
        assertTrue(watch.contains("home(context)") && watch.contains("backup(context)"))
        assertTrue(watch.contains("RfedLink.destHash(node)") && watch.contains("RetichatBridge.watchAnnounce(link)"))
        // And home's announce, heard while the backup is activated, links home.
        val heard = member(backup, "private fun onNodeHeard(")
        assertTrue(heard.contains("node == home && activated(app)") && heard.contains("RfedLink.ensure(app, home)"))
    }
}
