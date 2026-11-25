package com.newendian.retichat.service

import com.newendian.retichat.bridge.LxmfFields
import com.newendian.retichat.bridge.MiniJson
import com.newendian.retichat.service.DistroCodec.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The 2026-09-29 bug: a photo sent from the Pixel to a distro address arrived
 * as its caption only. lxmf_rust's distro unwrap now hands on the message's
 * LXMF fields map (DistroMessage::to_json key "fields": the map's msgpack as
 * the sender packed it, standard padded base64, or null), and this app must
 * decode it as it decodes a direct message's fields, so the attachment is
 * saved and shown like any other.
 *
 * The JSON below is real `unwrap_blob(...).to_json()` output: LXMF-rust
 * 06c40e1 unwrapping blobs a sender built for a distro identity, with 0x05
 * [["pixel-photo-1.jpg", photo]], 0x06 ["jpg", photo] and a 0x0C ticket.
 * org.json is only a stub in JVM tests, so the object is read with MiniJson,
 * whose values are what RfedDistroClient reads with `o.opt("fields")` (a
 * JSON null is Kotlin null here and JSONObject.NULL there; both are "no map").
 */
class DistroAttachmentsTest {
    private val photo = byteArrayOf(
        0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10,
        'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
        0xfb.toByte(), 0xfc.toByte(), 0xfd.toByte(), 0xfe.toByte(), 0xff.toByte(), 0x3e, 0x3f,
    )

    private val captioned = """{"source_hash":"a47157bd61e038c5a7d32104377877c5","timestamp":1790000000.5,"title":"","content":"pixel-photo-1","is_delivery_notification":false,"ticket":"[1790600000, [9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9]]","distro_transfer_key":null,"sent_to":null,"sent_by":null,"display_name_state":0,"display_name":null,"signature_validated":false,"unverified_reason":1,"fields":"gwWRkrFwaXhlbC1waG90by0xLmpwZ8QS/9j/4AAQSkZJRgD7/P3+/z4/BpKjanBnxBL/2P/gABBKRklGAPv8/f7/Pj8MkstB2q6Y0AAAAMQQCQkJCQkJCQkJCQkJCQkJCQ=="}"""
    private val captionlessWithTicket = """{"source_hash":"a47157bd61e038c5a7d32104377877c5","timestamp":1790000000.5,"title":"","content":"","is_delivery_notification":false,"ticket":"[1790600000, [9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9]]","distro_transfer_key":null,"sent_to":null,"sent_by":null,"display_name_state":0,"display_name":null,"signature_validated":false,"unverified_reason":1,"fields":"gwWRkrFwaXhlbC1waG90by0xLmpwZ8QS/9j/4AAQSkZJRgD7/P3+/z4/BpKjanBnxBL/2P/gABBKRklGAPv8/f7/Pj8MkstB2q6Y0AAAAMQQCQkJCQkJCQkJCQkJCQkJCQ=="}"""
    private val emptyMap = """{"source_hash":"a47157bd61e038c5a7d32104377877c5","timestamp":1790000000.5,"title":"","content":"hi","is_delivery_notification":false,"ticket":null,"distro_transfer_key":null,"sent_to":null,"sent_by":null,"display_name_state":0,"display_name":null,"signature_validated":false,"unverified_reason":1,"fields":"gA=="}"""
    private val noMap = """{"source_hash":"a47157bd61e038c5a7d32104377877c5","timestamp":1790000000.5,"title":"","content":"no map","is_delivery_notification":false,"ticket":null,"distro_transfer_key":null,"sent_to":null,"sent_by":null,"display_name_state":0,"display_name":null,"signature_validated":false,"unverified_reason":1,"fields":null}"""
    /**
     * Real unwrap output too, for a map any stranger can send, valid msgpack
     * that rmpv and LXMF-rust 06c40e1 accept, with the text
     * "hello, keep this text":
     * {0x01: ext(0, dd 7f ff ff ff), 0x02: 3, 0x04: 5}. Read without stepping
     * over the ext, its data is an array32 header of 2^31-1 elements; the
     * allocation threw OutOfMemoryError out of handleBlob after the copy was
     * marked seen, so the text was lost for good and a /rfed/pull page
     * stopped there (review of d455ba9, 2026-09-29).
     */
    private val hostileExt = """{"source_hash":"d8939c64bc3b5589e5119035addb7486","timestamp":1790000000.5,"title":"","content":"hello, keep this text","is_delivery_notification":false,"ticket":null,"distro_transfer_key":null,"sent_to":null,"sent_by":null,"display_name_state":0,"display_name":null,"signature_validated":false,"unverified_reason":1,"fields":"gwHHBQDdf////wIDBAU="}"""

    @Suppress("UNCHECKED_CAST")
    private fun obj(json: String) = MiniJson.parse(json) as Map<String, Any?>

    /** RfedDistroClient.handleBlob's read: `o.opt("fields")` → fieldsBytes → the repository's LxmfFields.receive. */
    private fun fieldsOf(json: String): LxmfFields = read(DistroCodec.fieldsBytes(obj(json)["fields"]))

    /** [LxmfFields.receive]'s fields, as the repository takes them when nothing is refused. */
    private fun read(
        raw: ByteArray?,
        decoder: (ByteArray?) -> LxmfFields = { LxmfFields.read(it) },
        onFailure: (Throwable) -> Unit = {},
    ): LxmfFields = (LxmfFields.receive(raw, decoder, onFailure) as LxmfFields.Received.Read).fields

    @Test
    fun aPhotoSentToTheDistroKeepsItsAttachment() {
        val fields = fieldsOf(captioned)
        val attachments = fields.getFileAttachments()
        assertEquals(1, attachments.size)
        assertEquals("pixel-photo-1.jpg", attachments[0].first)
        assertArrayEquals(photo, attachments[0].second)
        // The whole map, not just 0x05: every field the sender sent.
        assertEquals(3, fields.size)
        assertTrue(fields.has(LxmfFields.FIELD_IMAGE))
        assertTrue(fields.has(LxmfFields.FIELD_TICKET))
    }

    @Test
    fun theFieldsAreTheSendersMsgpackByteForByte() {
        val raw = DistroCodec.fieldsBytes(obj(captioned)["fields"])
        assertNotNull(raw)
        // fixmap(3), 0x05: [[str "pixel-photo-1.jpg", bin(18)]] ...
        assertEquals("83059192b1", raw!!.copyOf(5).toHex())
        assertTrue(raw.toHex().contains(photo.toHex()))
    }

    @Test
    fun aCaptionlessPhotoWithATicketIsAMessageWithItsAttachment() {
        val o = obj(captionlessWithTicket)
        // LXMF-rust 06c40e1: an attachment makes it a message, not a delivery notification.
        assertEquals(false, o["is_delivery_notification"])
        assertEquals("", o["content"])
        assertEquals(listOf("pixel-photo-1.jpg"), fieldsOf(captionlessWithTicket).getFileAttachments().map { it.first })
    }

    @Test
    fun anEmptyMapIsAMapWithNoAttachments() {
        assertArrayEquals(byteArrayOf(0x80.toByte()), DistroCodec.fieldsBytes(obj(emptyMap)["fields"]))
        val fields = fieldsOf(emptyMap)
        assertEquals(0, fields.size)
        assertTrue(fields.getFileAttachments().isEmpty())
    }

    @Test
    fun noFieldsMapMeansNoAttachments() {
        // The key is always there; null when the payload had no map.
        assertTrue(obj(noMap).containsKey("fields"))
        assertNull(DistroCodec.fieldsBytes(obj(noMap)["fields"]))
        assertTrue(fieldsOf(noMap).getFileAttachments().isEmpty())
        // An older core without the key.
        assertNull(DistroCodec.fieldsBytes(obj(noMap.replace(""","fields":null""", ""))["fields"]))
        // org.json's JSONObject.NULL (and any other non-string) is no map either.
        assertNull(DistroCodec.fieldsBytes(Any()))
        assertNull(DistroCodec.fieldsBytes(5L))
    }

    @Test
    fun malformedFieldsCostTheAttachmentsNeverTheMessage() {
        val b64 = obj(captioned)["fields"] as String
        val hex = java.util.Base64.getDecoder().decode(b64).toHex()
        for (bad in listOf(
            "not base64!",
            "gA=",                       // bad padding
            "g",                         // a lone sextet
            b64.dropLast(3),             // truncated
            b64.replace('/', '_').replace('+', '-'), // URL-safe alphabet is not the contract
            "null",                      // what optString would have made of a JSON null
            hex,                         // hex, not base64
        )) {
            // Never throws: RfedDistroClient still hands the message on.
            val raw = DistroCodec.fieldsBytes(bad)
            assertTrue("'${bad.take(24)}' must give no attachments", read(raw).getFileAttachments().isEmpty())
        }
        // Not base64 at all is null, which the client logs as unreadable.
        assertNull(DistroCodec.fieldsBytes("not base64!"))
        assertNull(DistroCodec.fieldsBytes("gA="))
    }

    @Test
    fun aHostileMsgpackMapCostsNothingAndTheTextIsKept() {
        val o = obj(hostileExt)
        assertEquals("hello, keep this text", o["content"])
        val raw = DistroCodec.fieldsBytes(o["fields"])!!
        assertEquals("8301c70500dd7fffffff02030405", raw.toHex())
        // The decoder returns: nothing is left for the backstop to catch ...
        val fields = try {
            LxmfFields.decode(raw)
        } catch (t: Throwable) {
            throw AssertionError("decode threw ${t::class.java.name}", t)
        }
        // ... and reads in step past the ext: all three keys, the ext as no value.
        assertEquals(3, fields.size)
        assertTrue(fields.has(0x01))
        assertEquals(3L, fields.getInt(0x02))
        assertEquals(5L, fields.getInt(0x04))
        assertTrue(fields.getFileAttachments().isEmpty())
        // The repository's path gives the same.
        assertEquals(3, fieldsOf(hostileExt).size)
    }

    @Test
    fun anErrorFromTheDecoderIsNoFieldsNeverALostMessage() {
        // The backstop behind the reader's checks: an Error is not an Exception,
        // and whatever escapes here escapes handleBlob after markDistroSeen.
        val raw = DistroCodec.fieldsBytes(obj(captioned)["fields"])
        for (error in listOf<Throwable>(
            OutOfMemoryError("Requested array size exceeds VM limit"),
            StackOverflowError(),
            IllegalStateException("malformed"),
        )) {
            var reported: Throwable? = null
            val fields = read(raw, decoder = { throw error }, onFailure = { reported = it })
            assertEquals(error.toString(), 0, fields.size)
            assertTrue(fields.getFileAttachments().isEmpty())
            // Said, not swallowed: the repository logs it.
            assertEquals(error, reported)
        }
        // With the real decoder it is read, and nothing is reported.
        var reported: Throwable? = null
        assertEquals(1, read(raw, onFailure = { reported = it }).getFileAttachments().size)
        assertNull(reported)
    }

    // ---- Wiring that needs the native library, Room and a Context to run,
    // ---- checked in the source (as SendOrderingContractTest does).

    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/$path").readText()

    private val client = src("service/RfedDistroClient.kt")
    private val repo = src("data/repository/ChatRepository.kt")

    /** Members start at four spaces: a KDoc, a comment, or a declaration. */
    private val nextMember = Regex("\n    (/\\*\\*|//|private |internal |fun |suspend fun |val |var |@)")

    private fun body(source: String, decl: String): String {
        val start = source.indexOf(decl)
        assertTrue("$decl not found", start >= 0)
        val end = nextMember.find(source, start + decl.length)?.range?.first ?: source.length
        return source.substring(start, end)
    }

    @Test
    fun handleBlobReadsTheFieldsAndHandsThemOn() {
        val handle = body(client, "suspend fun handleUnwrapped(")
        assertTrue(handle.contains("""val fieldsValue = o.opt("fields")"""))
        assertTrue(handle.contains("val fieldsRaw = DistroCodec.fieldsBytes(fieldsValue)"))
        // optString would turn a JSON null into the string "null".
        assertFalse(handle.contains("""optString("fields""""))
        // Unreadable fields cost the attachments, not the message: no early return on them.
        assertFalse(Regex("fieldsRaw\\s*(\\?:|!!)").containsMatchIn(handle))
        // With the unwrap's hash, kept beside the derived id (REACTIONS-DESIGN.md §5.1).
        assertTrue(handle.contains("onDistroMessageReceived(srcHash, title, content, timestamp, fieldsRaw, nameField, unverifiedReason, groupKeys.hash)"))
        // GROUPS-DISTRO-DESIGN.md §6.1, §18.2 item 5: a group message (and a group sync) is routed
        // to the group branch first, with its fields (a post's attachments), and never reaches the
        // direct-message path below.
        val route = handle.indexOf("DistroGroupSync.route(groupKeys.groupSync, groupKeys.hasGroupId, groupKeys.groupId)")
        assertTrue(route >= 0)
        assertTrue(route < handle.indexOf("onDistroMessageReceived("))
        assertTrue(handle.contains("handleGroupMessage(context, blob, groupKeys, route.groupId, srcHex, content, timestamp, fieldsRaw, nameField, unverifiedReason)"))
        val group = body(client, "private suspend fun handleGroupMessage(")
        assertTrue(group.contains("blob, groupKeys, groupId, srcHex, content, timestamp, fieldsRaw, nameField, unverifiedReason,"))
        // The sent-copy path keeps its rule, text only, no attachment; its fields are read only for
        // M's hash (key 12) and a reaction's 0x40 (REACTIONS-DESIGN.md §5.2).
        assertTrue(handle.contains("app.repository.onDistroSentCopy(copy.recipientHex, title, content, timestamp, fieldsRaw)"))
    }

    @Test
    fun onDistroMessageReceivedDecodesTheFieldsForTheDirectMessagePath() {
        val received = body(repo, "fun onDistroMessageReceived(")
        // Required, no default: a caller can not forget the fields again.
        assertTrue(Regex("timestamp: Double,\\s*fieldsRaw: ByteArray\\?,\\s*nameField").containsMatchIn(received))
        // Through the backstop: an Error from the decoder costs the attachments, not the message.
        assertTrue(received.contains("val fields = when (val received = LxmfFields.receive(fieldsRaw, onFailure = {"))
        assertTrue(received.contains("handleDirectMessage(msgId, srcHash, srcHex, content, timestamp, fields, lxmfHash)"))
        assertFalse(received.contains("ByteArray(0)"))
        assertFalse(received.contains("LxmfFields.EMPTY"))
        // ... where the attachments are saved, as for any direct message.
        assertTrue(body(repo, "private suspend fun handleDirectMessage(").contains("saveInboundAttachments(msgId, fields)"))
        // The direct path decodes the same sender-controlled map through the
        // same backstop, and nothing in the repository calls the bare decoder.
        assertTrue(body(repo, "fun onMessageReceived(").contains("val received = LxmfFields.receive(fieldsRaw, onFailure = {"))
        assertFalse(repo.contains("LxmfFields.decode("))
        // The sent copy stays text only: its fields give M's hash and a reaction, never an attachment.
        assertTrue(repo.contains("fun onDistroSentCopy(recipientHex: String, title: String, content: String, timestamp: Double, fieldsRaw: ByteArray? = null)"))
        assertFalse(body(repo, "fun onDistroSentCopy(").contains("saveInboundAttachments("))
    }

    @Test
    fun everyDistroArrivalGoesThroughHandleBlob() {
        // Live: /lxmf/delivery on rfed.link (PropagationStream), and a fan-out that
        // reaches the channel path; deferred: /distro/pull, which a hello's run pulls
        // when its answer says the Distros wait (RFed-spec-next RFed.md §3.2, §5.4),
        // at a start and on a wake alike.
        assertTrue(src("service/PropagationStream.kt").contains("RfedDistroClient.handleBlob(app, blob)"))
        assertTrue(src("service/RfedChannelClient.kt").contains("RfedDistroClient.handleBlob(appContext, inner)"))
        assertTrue(body(client, "suspend fun pullOutcome(").contains("handleBlob(context, blob)"))
        assertTrue(src("service/RfedHello.kt").contains("val pulled = RfedDistroClient.pull(app, node)"))
        assertTrue(src("service/WakeWorker.kt").contains("RfedBackup.collect(app, named, \"wake \$id\")"))
        // And handleBlob is the one caller of onDistroMessageReceived.
        val callers = File("src/main/kotlin").walk().filter { it.extension == "kt" }
            .sumOf { Regex("\\.onDistroMessageReceived\\(").findAll(it.readText()).count() }
        assertEquals(1, callers)
    }
}
