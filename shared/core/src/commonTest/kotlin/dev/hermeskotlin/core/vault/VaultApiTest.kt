package dev.hermeskotlin.core.vault

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultApiTest {

    // Shaped like VaultItemMeta.to_dict plus `backend`, as methods_vault.py lists them: optional fields left out.
    private val list = """{"items":[
        {"id":"a1","kind":"login","label":"Example","origin":"https://example.com","created_at":"2026-11-02T10:00:00+00:00","identifier":"sam@example.com","identifier_type":"email","has_otp":true,"backend":"local"},
        {"id":"op:9","kind":"login","label":"Shop","origin":"https://shop.example.org","created_at":"","identifier":"sam","identifier_type":"username","backend":"onepassword"},
        {"id":"c1","kind":"payment","label":"Card","origin":null,"created_at":"2026-11-02T10:00:00+00:00","backend":"local"},
        {"id":"b2","kind":"login","label":"","origin":"https://mail.example.net","created_at":"2026-11-02T10:00:00+00:00"},
        {"kind":"login","label":"no id","origin":"https://example.com"}
    ]}"""

    @Test
    fun theListKeepsLoginsWithWhereTheyLive() {
        val logins = VaultApi.parseLogins(HermesJson.parseToJsonElement(list))

        assertEquals(listOf("a1", "op:9", "b2"), logins.map { it.id })
        val first = logins[0]
        assertEquals("sam@example.com", first.identifier)
        assertEquals(LoginIdentifier.Email, first.identifierType)
        assertTrue(first.hasOtp)
        assertTrue(first.removable)
        // A password manager's login is shown, not removed from here.
        assertFalse(logins[1].removable)
        assertFalse(logins[1].hasOtp)
        // A gateway that doesn't say where a login lives means its own vault; a blank name falls back to the host.
        assertTrue(logins[2].removable)
        assertEquals("mail.example.net", logins[2].label)
        assertNull(logins[2].identifier)
        assertEquals(emptyList(), VaultApi.parseLogins(HermesJson.parseToJsonElement("""{"items":null}""")))
    }

    @Test
    fun callsCarryTheProfileAndTheLoginAsTheGatewayReadsIt() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { call ->
            when (call.method) {
                "vault.list" -> list
                "vault.add" -> """{"id":"n1"}"""
                "vault.remove" -> """{"removed":true}"""
                else -> "{}"
            }
        }
        val api = VaultApi(fake.start())

        assertEquals(3, api.logins(FakeGateway.URL, "work").size)
        assertEquals("work", fake.sent("vault.list").single().params()["profile"]?.jsonPrimitive?.content)

        val id = api.addLogin(FakeGateway.URL, "work", "Example", "https://example.com", LoginIdentifier.Phone, "+10000000000", "pa\"ss word", "JBSWY3DPEHPK3PXP")
        assertEquals("n1", id)
        val add = fake.sent("vault.add").single().params()
        assertEquals("login", add["kind"]?.jsonPrimitive?.content)
        assertEquals("Example", add["label"]?.jsonPrimitive?.content)
        assertEquals("https://example.com", add["origin"]?.jsonPrimitive?.content)
        assertEquals("work", add["profile"]?.jsonPrimitive?.content)
        val secret = add["secret"]!!.jsonObject
        assertEquals("phone", secret["identifier_type"]?.jsonPrimitive?.content)
        assertEquals("+10000000000", secret["identifier"]?.jsonPrimitive?.content)
        assertEquals("pa\"ss word", secret["password"]?.jsonPrimitive?.content)
        assertEquals("JBSWY3DPEHPK3PXP", secret["otp_secret"]?.jsonPrimitive?.content)

        // No 2FA key: none sent; the launch profile: no profile.
        api.addLogin(FakeGateway.URL, null, "Example", "https://example.com", LoginIdentifier.Email, "sam@example.com", "x", null)
        val bare = fake.sent("vault.add").last().params()
        assertFalse("otp_secret" in bare["secret"]!!.jsonObject)
        assertFalse("profile" in bare)

        assertTrue(api.remove(FakeGateway.URL, "work", "a1"))
        val remove = fake.sent("vault.remove").single().params()
        assertEquals("a1", remove["id"]?.jsonPrimitive?.content)
        assertEquals("work", remove["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun aRefusalComesBackAsTheGatewaysWords() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { call -> call.error(VaultApi.VAULT_ERROR, "authenticator key must be a base32 secret or an otpauth:// URI") }
        val api = VaultApi(fake.start())

        val e = assertFailsWith<RpcException> {
            api.addLogin(FakeGateway.URL, null, "Example", "https://example.com", LoginIdentifier.Email, "sam@example.com", "x", "not a key")
        }
        assertEquals(VaultApi.VAULT_ERROR, e.code)
        assertTrue(e.message.contains("base32"))
    }

    @Test
    fun aLoginIsNeverSentToAnotherGateway() = runTest {
        val fake = FakeGateway(backgroundScope)
        val api = VaultApi(fake.start())
        val other = GatewayUrl.parse("https://other.example.ts.net")

        assertFailsWith<RpcException> {
            api.addLogin(other, null, "Example", "https://example.com", LoginIdentifier.Email, "sam@example.com", "x", null)
        }
        assertFailsWith<RpcException> { api.logins(other, null) }
        assertTrue(fake.sent("vault.add").isEmpty())
        assertTrue(fake.sent("vault.list").isEmpty())
    }

    @Test
    fun aRemoveOfALoginAlreadyGoneSaysSo() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { """{"removed":false}""" }
        assertFalse(VaultApi(fake.start()).remove(FakeGateway.URL, null, "gone"))
    }

    @Test
    fun whatIsTypedBecomesTheOriginTheVaultKeys() {
        assertEquals("https://example.com", VaultApi.origin("example.com"))
        assertEquals("https://example.com", VaultApi.origin("  Example.COM/login?next=/a#top "))
        assertEquals("https://example.com", VaultApi.origin("https://example.com:443/"))
        assertEquals("http://intranet.local:8080", VaultApi.origin("http://intranet.local:8080/sign-in"))
        assertEquals("http://intranet.local", VaultApi.origin("HTTP://intranet.local:80"))
        assertEquals("https://example.com", VaultApi.origin("https://user@example.com"))
        assertEquals("https://[::1]:8443", VaultApi.origin("https://[::1]:8443/x"))
        assertEquals("https://example.com", VaultApi.origin("example.com/login?next=https://app.example.com"))
        assertNull(VaultApi.origin(""))
        assertNull(VaultApi.origin("   "))
        assertNull(VaultApi.origin("ftp://example.com"))
        assertNull(VaultApi.origin("not a site"))
        assertNull(VaultApi.origin("https://"))
        assertNull(VaultApi.origin("[]"))
        assertNull(VaultApi.origin("[not-ipv6]"))
        assertNull(VaultApi.origin("[::1]8080"))
        assertNull(VaultApi.origin("[::1]:"))
        assertNull(VaultApi.origin("example.com:99999"))
        assertNull(VaultApi.origin("https://exa_mple.com"))
        assertEquals("example.com", VaultApi.host("https://example.com"))
        assertEquals("intranet.local", VaultApi.host("http://intranet.local:8080"))
        assertEquals("example.com", VaultApi.site("https://example.com"))
        assertEquals("intranet.local:8080", VaultApi.site("http://intranet.local:8080"))
        assertEquals("[::1]:8443", VaultApi.site("https://[::1]:8443"))
    }

    private fun JsonObject.params() = this["params"]!!.jsonObject
}
