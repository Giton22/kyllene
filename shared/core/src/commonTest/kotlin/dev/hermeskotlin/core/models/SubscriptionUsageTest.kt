package dev.hermeskotlin.core.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionUsageTest {
    private fun parse(wire: String) = ModelCatalog.parse(Json.parseToJsonElement(wire).jsonObject).subscriptions

    @Test
    fun anyProviderWithUsableWindowsAppearsAndWindowlessProvidersDoNot() {
        val usage = parse("""{"providers":[
            {"slug":"new-quota-provider","name":"Acme Quotas","is_user_defined":true,"models":[],"usage":{"windows":[{"label":"Daily","used_percent":20}]}},
            {"slug":"slug-fallback","name":" ","usage":{"windows":[{"label":"Weekly","used_percent":30}]}},
            {"slug":"openai-codex","name":"Codex","usage":{"windows":[]}},
            {"slug":"anthropic","name":"Claude"},
            {"slug":"broken","usage":{"windows":[{"label":"Bad","used_percent":"20"}]}},
            {"slug":"expired","usage":{"windows":[{"label":"Old","used_percent":20,"resets_at":"2000-01-01T00:00:00Z"}]}},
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
        assertTrue(usage.first().windows.single().localReset()!!.contains("2098") || usage.first().windows.single().localReset()!!.contains("2099"))
    }

    @Test
    fun missingStaleOrMalformedWindowsNeverInventAnAllowance() {
        val absent = parse("""{"providers":[{"slug":"openai-codex","models":["codex"]}]}""")
        assertTrue(absent.isEmpty())
        val malformed = parse("""{"providers":[{"slug":"anthropic","usage":{"windows":[
            {"label":"expired","used_percent":10,"resets_at":"2000-01-01T00:00:00Z"},
            {"label":"invalid","used_percent":"25"},{"label":"negative","used_percent":-1},
            {"label":"too much","used_percent":101},{"label":{},"used_percent":30},null
        ]}}]}""")
        assertTrue(malformed.isEmpty())
    }

    @Test
    fun pooledAccountsStaySeparateAndUnknownOrUnavailableRowsHaveNoGauges() {
        val usage = parse("""{"providers":[{"slug":"openai-codex","usage":{"windows":[{"label":"bogus aggregate","used_percent":1}],"accounts":[
            {"id":"one","label":"Work","state":"ready","windows":[{"label":"Weekly","used_percent":20}]},
            {"id":"two","label":"Personal","state":"limited","windows":[{"label":"Weekly","used_percent":100}]},
            {"id":"stale","label":"","state":"unknown","windows":[{"label":"stale","used_percent":3}]},
            {"id":"dead","label":"","state":"unavailable","windows":[]}
        ]}}]}""").first()
        assertTrue(usage.windows.isEmpty())
        val accounts = usage.accounts!!
        assertEquals(listOf("Work", "Personal", "", ""), accounts.map { it.label })
        assertEquals(listOf(20.0, 100.0), accounts.take(2).map { it.windows.single().usedPercent })
        assertTrue(accounts.drop(2).all { it.windows.isEmpty() })
    }
}
