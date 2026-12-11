package dev.hermeskotlin.core.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionUsageTest {
    private fun parse(wire: String) = parseSubscriptions(Json.parseToJsonElement(wire).jsonObject)

    @Test
    fun anyProviderWithUsableWindowsAppearsAndWindowlessProvidersDoNot() {
        val usage = parse("""{"providers":[
            {"slug":"new-quota-provider","name":"Acme Quotas","is_user_defined":true,"models":[],"usage":{"windows":[{"label":"Daily","used_percent":20}]}},
            {"slug":"slug-fallback","name":" ","usage":{"windows":[{"label":"Weekly","used_percent":30}]}},
            {"slug":"openai-codex","name":"Codex","usage":{"windows":[]}},
            {"slug":"anthropic","name":"Claude"},
            {"slug":"empty-pool","usage":{"accounts":[],"windows":[{"label":"Ignored aggregate","used_percent":20}]}},
            {"slug":"stale-pool","usage":{"accounts":[{"id":"stale","state":"unknown","windows":[{"label":"Old","used_percent":20}]}]}}
        ]}""")
        assertEquals(listOf("new-quota-provider", "slug-fallback"), usage.map { it.provider })
        assertEquals(listOf("Acme Quotas", "slug-fallback"), usage.map { it.name })
        assertEquals(listOf(20.0, 30.0), usage.map { it.windows.single().usedPercent })
    }

    @Test
    fun stockModelOptionsReportsBothProvidersWithoutRequiringPickableModels() {
        val usage = parse("""{"provider":"openai-codex","model":"codex","providers":[
            {"slug":"openai-codex","name":"OpenAI Codex","models":["codex"],"authenticated":true,
             "usage":{"windows":[{"label":"Session","used_percent":25,"resets_at":"2099-01-01T00:00:00Z","scope":"account"}]}},
            {"slug":"anthropic","name":"Anthropic","models":[],"authenticated":true,
             "usage":{"windows":[{"label":"Current week","used_percent":60,"resets_at":null,"scope":"account"}]}}
        ]}""")
        assertEquals(listOf("openai-codex", "anthropic"), usage.map { it.provider })
        assertEquals(75.0, usage.first().windows.single().remainingPercent)
        assertEquals(60.0, usage.last().windows.single().usedPercent)
        assertEquals(kotlin.time.Instant.parse("2099-01-01T00:00:00Z").toEpochMilliseconds(), usage.first().windows.single().resetsAtMillis)
    }

    @Test
    fun missingOrMalformedWindowsNeverInventAnAllowance() {
        val absent = parse("""{"providers":[{"slug":"openai-codex","models":["codex"]}]}""")
        assertTrue(absent.isEmpty())
        val malformed = parse("""{"providers":[{"slug":"anthropic","usage":{"windows":[
            {"label":"invalid","used_percent":"25"},
            {"label":"overflow","used_percent":1e999},{"label":{},"used_percent":30},null
        ]}}]}""")
        assertTrue(malformed.isEmpty())
    }

    @Test
    fun finiteOutOfRangePercentagesAreClamped() {
        val usage = parse("""{"providers":[{"slug":"openai-codex","usage":{"windows":[
            {"label":"Weekly","used_percent":100.6},{"label":"Session","used_percent":-0.01}
        ]}}]}""")
        assertEquals(listOf(100.0, 0.0), usage.single().windows.map { it.usedPercent })
    }

    @Test
    fun slugCollisionKeepsOnlyUnambiguousUsage() {
        val catalogOnly = """{"slug":"openai-codex","name":"Custom","is_user_defined":true}"""
        val quota = """{"slug":"openai-codex","name":"Codex","usage":{"windows":[{"label":"Weekly","used_percent":40}]}}"""
        assertEquals("Codex", parse("""{"providers":[$catalogOnly,$quota]}""").single().name)
        assertEquals("Codex", parse("""{"providers":[$quota,$catalogOnly]}""").single().name)
        assertTrue(parse("""{"providers":[$quota,${quota.replace("40", "60")}]}""").isEmpty())
    }

    @Test
    fun pooledAccountsStaySeparateAndUnknownOrUnavailableRowsHaveNoGauges() {
        val usage = parse("""{"providers":[{"slug":"openai-codex","usage":{"windows":[{"label":"bogus aggregate","used_percent":1}],"accounts":[
            {"id":"one","label":"Work","state":"ready","windows":[{"label":"Weekly","used_percent":20}]},
            {"id":"two","label":"Personal","state":"limited","resets_at":"2099-01-02T00:00:00+00:00","windows":[{"label":"Weekly","used_percent":40,"resets_at":"2099-01-01T00:00:00Z"}]},
            {"id":"stale","label":"","state":"unknown","windows":[{"label":"stale","used_percent":3}]},
            {"id":"dead","label":"","state":"unavailable","windows":[]}
        ]}}]}""").first()
        assertTrue(usage.windows.isEmpty())
        val accounts = usage.accounts!!
        assertEquals(listOf("Work", "Personal", "", ""), accounts.map { it.label })
        assertEquals(listOf(20.0, 40.0), accounts.take(2).map { it.windows.single().usedPercent })
        assertEquals(listOf(false, true, false, false), accounts.map { it.limited })
        assertEquals(kotlin.time.Instant.parse("2099-01-02T00:00:00Z").toEpochMilliseconds(), accounts[1].resetsAtMillis)
        assertTrue(accounts.drop(2).all { it.windows.isEmpty() })
    }
}
