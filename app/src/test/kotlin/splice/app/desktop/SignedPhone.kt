package splice.app.desktop

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import splice.app.provider.AntigravityJoin
import splice.desktop.steer.ActiveDesktopInput
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.desktop.steer.SteerDelivery
import splice.desktop.steer.SteerIntent
import splice.desktop.steer.SteerSubmission
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** The two identities of one Desktop project and the bridge's real wire signatures. */
internal class SignedPhone(dir: Path, gemini: AntigravityJoin) {
    val text = "  The design is broken\nSee the attached screenshot in /tmp/photo.png  "
    private val target = "local_b648b302-5ac6-4dd4-9861-54745e908033"
    private val session = "desktop-chat"
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val state = dir.resolve("receipts.json")
    private val steer: DesktopSteer

    init {
        val paths = SignedSteerPaths(dir, dir.resolve("xdg"))
        val folder = paths.desktopProfiles().first().resolve("local-agent-mode-sessions/a/b")
        Files.createDirectories(folder)
        Files.writeString(folder.resolve("$target.json"), """{"sessionId":"$target","cliSessionId":"$session"}""")
        val pem = Base64.getEncoder().encodeToString(keys.public.encoded)
        Files.writeString(paths.keyPaths().first(), "-----BEGIN PUBLIC KEY-----\n$pem\n-----END PUBLIC KEY-----\n")
        steer = DesktopSteer(
            state,
            SignedSteerVerifier(paths.keyPaths()),
            paths,
            waitForModMs = 0,
            pollSilenceUnknownMs = 0,
            gateway = ActiveDesktopInput { key ->
                gemini().filterIsInstance<ActiveDesktopInput>().single().forSession(key)
            },
        )
    }

    fun hand(priority: String, id: String = "photo") {
        val answer = submit(id, priority)
        assertTrue(
            answer is SteerSubmission.Handed && answer.gateway ||
                answer is SteerSubmission.Duplicate && answer.gateway,
            answer.toString(),
        )
    }

    fun unconfirmed() {
        assertEquals(SteerDelivery.UNKNOWN, steer.status("photo")?.delivery)
    }

    fun missed() {
        assertEquals(SteerDelivery.MISSED, steer.status("photo")?.delivery)
    }

    fun entered() {
        val receipt = requireNotNull(steer.status("photo"))
        assertTrue(receipt.gateway)
        assertEquals(SteerDelivery.ENTERED, receipt.delivery)
        assertTrue("design" !in Files.readString(state))
    }

    fun rejectTampering() {
        assertEquals(SteerSubmission.InvalidSignature, submit("photo", "now", signed = "next"))
        assertEquals(SteerSubmission.InvalidSignature, submit("photo", "now", signedFor = "other"))
        runBlocking {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { steer.takeNext(session) }
            try {
                val wrong = submit("wrong", "now", targetSession = "other")
                assertEquals(SteerSubmission.NotActive("wrong", target), wrong)
                assertTrue(steer.isListening(session))
            } finally {
                steer.markIdle(session)
            }
            assertEquals(null, waiter.await())
        }
        assertEquals(null, steer.status("photo"))
    }

    fun cannotBeSettledByMod() {
        assertEquals(false, steer.recordReceipt("photo", SteerDelivery.ENTERED))
        assertEquals(SteerDelivery.HANDED, steer.status("photo")?.delivery)
    }

    fun withdraw(id: String) {
        val reply = submit(id, "withdraw")
        assertEquals(SteerDelivery.MISSED, (reply as SteerSubmission.Duplicate).delivery)
    }

    private fun submit(
        id: String,
        priority: String,
        signed: String = priority,
        targetSession: String = session,
        signedFor: String = targetSession,
    ): SteerSubmission = runBlocking {
        val signature = sign("splice-cowork/v1", target, id, text)
        val force = sign("splice-cowork/v2", target, signedFor, id, text, signed)
        steer.submit(target, id, text, signature, SteerIntent(targetSession, priority, force))
    }

    private fun sign(vararg parts: String): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(JsonArray(parts.map { JsonPrimitive(it) }).toString().encodeToByteArray())
        return Base64.getEncoder().encodeToString(signer.sign())
    }
}
