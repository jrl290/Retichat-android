package com.newendian.retichat.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FCM token and rfed.notify registrations (2026-09-26): never lost to an
 * ACTIVE edge that came while a send was running, and owed until proved.
 *
 * Since RFed's standard, version 3 (Android 18caf3b), neither goes on a held
 * link of its own (HeldLinkRegistrations has no caller now): the relays at the
 * home node are brought in step by the hello on each new link (RFed-spec-next
 * RFed.md §3.2, §6.2), and the token goes to the push bridge's `rfed.push`,
 * after its old-form removal is proved (§6.4, §11.4). Checked in the source,
 * as the other contract tests here are: the classes need the JNI and org.json.
 */
class HeldLinkRegistrationsTest {

    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/service/$path").readText()

    private fun between(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from not found", start >= 0)
        val end = text.indexOf(to, start + from.length)
        assertTrue("$to not found after $from", end > start)
        return text.substring(start, end)
    }

    private fun ordered(text: String, vararg needles: String): Boolean {
        var from = 0
        for (needle in needles) {
            val at = text.indexOf(needle, from)
            if (at < 0) return false
            from = at + needle.length
        }
        return true
    }

    @Test
    fun aRelayIsOwedUntilTheHomeNodesHelloListsIt() {
        // The hello lists the relays the node holds for this device; the device
        // registers each it has that is not listed, and removes each listed that
        // it no longer has. One not answered [true] goes again at the next hello:
        // each new link brings one, and no timer sends it.
        // Home and the backup hold the same relays (RFed-spec-next RFed.md
        // §6.2, §7.1): the lists of both are this device's own (RfedBackup.ownLists).
        val hello = src("RfedHello.kt")
        assertTrue(hello.contains("val own = if (role.holdsLists) {\n            RfedBackup.ownLists(app)"))
        assertTrue(src("RfedBackup.kt").contains(".put(\"relays\", RfedNotifyRegistrar.relays(app))"))
        assertTrue(hello.contains("RfedNotifyRegistrar.atHello(app, node, first.registerRelays, first.unregisterRelays)"))
        val registrar = src("RfedNotifyRegistrar.kt")
        val register = between(registrar, "private suspend fun registerRelay(", "private suspend fun send(")
        assertTrue(
            "once a run, and owed again when not answered true",
            ordered(register, "if (!relaysSent.add(key)) return true", "send(app, node, \"/notify/register\", data)", "if (!ok) relaysSent.remove(key)"),
        )
        assertTrue(
            "a node that forgot this device is owed its relays again",
            between(registrar, "fun forgotten(node: String) {", "\n    }").contains("relaysSent.removeAll {"),
        )
        assertTrue("a run's sends are forgotten when its stack stops", between(registrar, "fun onStackStopped() {", "\n    }").contains("relaysSent.clear()"))
        assertTrue("the answer is app-links' reading (§3.3)", between(registrar, "private suspend fun send(", "    /**").contains("RfedProtocol.accepted(path, answer)"))
        // The relay through the bridge goes at once when the bridge has taken the token, unless the hello lists it.
        val token = between(registrar, "fun tokenRegistered(context: Context, bridge: ByteArray) {", "private fun listed(")
        assertTrue(ordered(token, "if (listed(hello, wake, bridge.toHex())) return", "scope.launch { registerRelay(app, node, bridge) }"))
        assertFalse(register.contains("delay("))
    }

    @Test
    fun theTokenGoesToTheBridgeOnceARunAfterItsOldFormRemovalIsDoneWith() {
        // §6.4: /register [token, env] at the bridge's rfed.push, on a link identified with
        // the alias. §11.4: today's removal first, with Reticulum's proof asked for; the new
        // form waits for that proof, and an unproved removal goes once more at the next start,
        // never twice in one run and never a third time (James, 2026-11-24: "Yes, at next start").
        // Not proved at the second start either, the token goes in the new form all the same
        // (James, 2026-11-24: "Yes, register anyway").
        val registrar = src("FcmTokenRegistrar.kt")
        val body = between(registrar, "suspend fun registerIfNeeded(", "    private fun takeAskedAgain(")
        assertTrue(
            "once a run; one asked for while a step is under way goes after it",
            ordered(
                body, "val done = UserPreferences.isRfedOldTokenRemovalDone(context)", "registered == key -> false",
                "inFlight -> { askedAgain = subscriberHash; false }", "!done && removalSentThisRun -> false",
            ),
        )
        assertTrue(ordered(
            body,
            "if (!done) {",
            "RfedProtocol.oldTokenRemoval(bridge, apple = false, device = subscriberHash) { proved ->",
            "UserPreferences.setRfedOldTokenRemoved(context, true)",
            "scope.launch { registerIfNeeded(context, subscriberHash) }",
            "} else if (UserPreferences.getRfedOldTokenRemovalSends(context) < 2) {",
            "takeAskedAgain(context)",
            "} else {",
            "scope.launch { registerIfNeeded(context, subscriberHash) }",
            "removalSentThisRun = true",
            "return",
            "RfedProtocol.bridgeToken(bridge, alias, token, null) { reply ->",
            "registered = key",
            "RfedNotifyRegistrar.tokenRegistered(context, bridge)",
        ))
        assertTrue(
            "done with: proved, or sent at two starts with no proof",
            src("UserPreferences.kt").contains("isRfedOldTokenRemoved(context) || getRfedOldTokenRemovalSends(context) >= 2"),
        )
        assertTrue(
            "the relay through the bridge follows the same rule",
            between(src("RfedNotifyRegistrar.kt"), "private fun wantedBridge(", "\n    }").contains("UserPreferences.isRfedOldTokenRemovalDone(context)"),
        )
        // Nothing went (no path to the bridge yet): it goes on the bridge's path event, not on a timer.
        assertTrue(between(registrar, "private fun waitForBridge(", "    /**").contains("ConnectionStateManager.setEssentialDestinationReadyHandler(bridge) {"))
        assertFalse(body.contains("delay("))
        assertTrue("the next stack registers again", between(registrar, "fun onStackStopped() {", "\n    }").contains("registered = null"))
    }

    /** The stream needs the router and APP_LINKs, which register sets up. */
    @Test
    fun thePropagationStreamStartsAfterConnectionStateRegisters() {
        val source = src("StackRuntime.kt")
        val register = source.indexOf("ConnectionStateManager.register(app, routerHandle)")
        val start = source.indexOf("PropagationStream.start(app, routerHandle, identityHandle, selfDestHash)")
        assertTrue(register >= 0 && start > register)
        assertTrue(source.contains("PropagationStream.stop()"))
    }
}
