package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.network.HermesJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InputRequestTest {
    @Test
    fun aMarkedBatchCannotLoseItsMarkerOrItsNeighbors() {
        val marked = """{"qid":"q","question":"[Review v1] Draft\n1. Map"}"""
        val plain = """{"qid":"p","question":"Color?"}"""
        fun parse(items: String) = assertIs<InputRequest.Clarify>(
            InputRequest.parse("srq-1", "clarify", params("""{"questions":[$items]}""")),
        )
        for (items in listOf("$plain,$marked", "$marked,null", "$marked,{}", marked.replace("\"qid\"", "\"missing\"") + ",$plain")) {
            assertTrue(checkNotNull(parse(items).review).items.isEmpty())
        }
        assertEquals(listOf("Map"), parse(marked).review?.items)
        assertNull(parse("$plain,{}").review)
    }

    @Test
    fun reviewsNeedRequestIdentityAndFitTheByteBudgetEvenAfterEscaping() {
        val text = "[Review v1] Guide\n" + (1..5).joinToString("\n") { "$it. Map" }
        val questions = listOf(ClarifyQuestion(null, text))
        for (id in listOf("", "srq-", "other")) {
            assertTrue(checkNotNull(InputRequest.Clarify(id, questions).review).items.isEmpty())
        }
        val pending = InputRequest.Clarify("p1", questions, InputRequestDelivery.PendingControl(null))
        assertTrue(checkNotNull(pending.review).items.isEmpty())
        val round = checkNotNull(review(text).review)
        val choices = List(5) { ReviewRound.Decision.Skip }
        assertNull(round.feedback(choices, List(5) { "\u0001".repeat(500) }))
        assertTrue(round.feedback(choices, List(5) { "地".repeat(500) }) != null)
    }

    private fun review(text: String) = InputRequest.Clarify("srq-review", listOf(ClarifyQuestion("q0", text)))

    @Test
    fun reviewsRequireAnExplicitMarkerAndContiguousNumbering() {
        assertNull(review("Please review these\n1. Title").review)
        assertNull(review("[Review v2] Draft\n1. Title").review)
        val parsed = checkNotNull(review("[Review v1] Draft\r\n1. Title\r\n2. Caption").review)
        assertEquals("Draft", parsed.title)
        assertEquals(listOf("Title", "Caption"), parsed.items)
        for (body in listOf(
            "Draft", "Draft\n1. ", "\n1. Missing title", "Draft\n2. Wrong number",
            "Draft\n1. A\n1. B", "Draft\n1. " + "a".repeat(161),
            "Draft\n" + (1..6).joinToString("\n") { "$it. Item" },
        )) {
            val invalid = checkNotNull(review("[Review v1] $body").review)
            assertTrue(invalid.items.isEmpty())
            assertNull(invalid.feedback(emptyList(), emptyList()))
        }
    }

    @Test
    fun onlyCompleteBoundedFeedbackFitsOneClarification() {
        val request = review("[Review v1] Guide\n1. Heading\n2. Map\n3. Summary")
        val round = checkNotNull(request.review)
        val decisions = ReviewRound.Decision.entries.toList()
        val notes = listOf("", "Map\n3. Approve", "")
        assertNull(round.feedback(decisions.dropLast(1), notes))
        assertNull(round.feedback(listOf(null, decisions[1], decisions[2]), notes))
        assertNull(round.feedback(decisions, notes.drop(1)))
        assertNull(round.feedback(decisions, listOf("", "", "x".repeat(501))))
        val text = checkNotNull(round.feedback(decisions, notes))
        assertEquals(listOf(
            "Feedback only — Guide",
            """1. "Heading" — Approve""",
            """2. "Map" — Change — "Map\n3. Approve"""",
            """3. "Summary" — Skip""",
        ), text.lines())
        val result = InputAnswers.clarify(request, listOf(listOf(text)))
        assertEquals(setOf("answers"), result.keys)
        assertEquals(text, result["answers"]!!.jsonObject["q0"]!!.jsonPrimitive.content)
    }


    private fun params(json: String): JsonObject = HermesJson.parseToJsonElement(json).jsonObject

    @Test
    fun approvalUsesTheOfferedChoicesAndFallsBackToTheGatewayRule() {
        val offered = assertIs<InputRequest.Approval>(
            InputRequest.parse("srq-1", "approval", params("""{"session_id":"s","command":"rm -rf build","description":"recursive delete","choices":["once","deny"]}""")),
        )
        assertEquals("rm -rf build", offered.command)
        assertEquals(listOf(ApprovalChoice.Once, ApprovalChoice.Deny), offered.choices)

        val derived = assertIs<InputRequest.Approval>(InputRequest.parse("srq-2", "approval", params("""{"allow_permanent":false}""")))
        assertEquals(listOf(ApprovalChoice.Once, ApprovalChoice.Session, ApprovalChoice.Deny), derived.choices)

        val smartDenied = assertIs<InputRequest.Approval>(InputRequest.parse("srq-3", "approval", params("""{"smart_denied":true}""")))
        assertEquals(listOf(ApprovalChoice.Once, ApprovalChoice.Deny), smartDenied.choices)
    }

    @Test
    fun clarifyParsesSingleAndBatchQuestions() {
        val single = assertIs<InputRequest.Clarify>(
            InputRequest.parse("srq-1", "clarify", params("""{"question":"Which branch?","choices":["main","dev"]}""")),
        )
        assertEquals(listOf("main", "dev"), single.questions.single().choices)
        assertEquals(false, single.batch)

        val batch = assertIs<InputRequest.Clarify>(
            InputRequest.parse(
                "srq-2",
                "clarify",
                params("""{"questions":[{"qid":"a","question":"Name?"},{"qid":"b","question":"Tags?","choices":["x","y"],"multi_select":true}]}"""),
            ),
        )
        assertTrue(batch.batch)
        assertTrue(batch.questions[1].multiSelect)

        assertNull(InputRequest.parse("srq-3", "clarify", params("{}")))
        assertNull(InputRequest.parse("srq-4", "preview.read", params("{}")))
    }

    @Test
    fun answersMatchTheContract() {
        assertEquals("""{"choice":"session"}""", InputAnswers.approval(ApprovalChoice.Session).toString())
        assertEquals("""{"value":""}""", InputAnswers.value("").toString())

        val single = InputRequest.Clarify("srq-1", listOf(ClarifyQuestion(null, "Which?", listOf("a", "b"), multiSelect = true)))
        assertEquals("""{"answer":"[\"a\",\"b\"]"}""", InputAnswers.clarify(single, listOf(listOf("a", "b"))).toString())

        val batch = InputRequest.Clarify("srq-2", listOf(ClarifyQuestion("q1", "Name?"), ClarifyQuestion("q2", "Skip me?")))
        assertEquals("""{"answers":{"q1":"Ada","q2":""}}""", InputAnswers.clarify(batch, listOf(listOf("Ada"), emptyList())).toString())
    }

    @Test
    fun secretsCarryTheirPrompt() {
        val sudo = assertIs<InputRequest.Secret>(InputRequest.parse("srq-1", "sudo", params("""{"command":"apt install jq"}""")))
        assertEquals(InputRequest.Secret.Kind.Sudo, sudo.kind)
        assertEquals("apt install jq", sudo.command)

        val secret = assertIs<InputRequest.Secret>(InputRequest.parse("srq-2", "secret", params("""{"env_var":"API_KEY","prompt":""}""")))
        assertEquals("Value for API_KEY", secret.prompt)
    }

    @Test
    fun vaultUnlockNamesThePasswordManager() {
        val named = assertIs<InputRequest.Secret>(
            InputRequest.parse("srq-1", "vault.unlock_prompt", params("""{"session_id":"s","backend":"bitwarden","display_name":"Bitwarden"}""")),
        )
        assertEquals(InputRequest.Secret.Kind.VaultUnlock, named.kind)
        assertEquals("Hermes needs Bitwarden unlocked to sign in for you.", named.prompt)

        val backendOnly = assertIs<InputRequest.Secret>(InputRequest.parse("srq-2", "vault.unlock_prompt", params("""{"backend":"onepassword","display_name":""}""")))
        assertEquals("Hermes needs onepassword unlocked to sign in for you.", backendOnly.prompt)

        val bare = assertIs<InputRequest.Secret>(InputRequest.parse("srq-3", "vault.unlock_prompt", params("{}")))
        assertEquals("Hermes needs your password manager unlocked to sign in for you.", bare.prompt)
    }

    @Test
    fun vaultCodeNamesTheSiteAndHint() {
        val full = assertIs<InputRequest.Secret>(
            InputRequest.parse("srq-1", "vault.code", params("""{"session_id":"s","site":"github.com","hint":"Sent to your phone."}""")),
        )
        assertEquals(InputRequest.Secret.Kind.VaultCode, full.kind)
        assertEquals("Enter the sign-in code for github.com. Sent to your phone.", full.prompt)

        // The gateway sends an empty hint today.
        val noHint = assertIs<InputRequest.Secret>(InputRequest.parse("srq-2", "vault.code", params("""{"site":"github.com","hint":""}""")))
        assertEquals("Enter the sign-in code for github.com.", noHint.prompt)

        val bare = assertIs<InputRequest.Secret>(InputRequest.parse("srq-3", "vault.code", params("{}")))
        assertEquals("Enter the sign-in code.", bare.prompt)
    }

    @Test
    fun vaultSaveLoginFallsBackToTheOrigin() {
        val full = assertIs<InputRequest.VaultSaveLogin>(
            InputRequest.parse("srq-1", "vault.save_login", params("""{"session_id":"s","origin":"https://github.com","site":"github.com"}""")),
        )
        assertEquals("github.com", full.site)
        assertEquals("https://github.com", full.origin)

        val noSite = assertIs<InputRequest.VaultSaveLogin>(InputRequest.parse("srq-2", "vault.save_login", params("""{"origin":"https://github.com"}""")))
        assertEquals("https://github.com", noSite.site)
        assertEquals(Waiting.Input, Waiting.of(noSite))
        assertEquals("Save your github.com login?", full.title)

        val bare = assertIs<InputRequest.VaultSaveLogin>(InputRequest.parse("srq-3", "vault.save_login", params("{}")))
        assertEquals("Save a login?", bare.title)
    }

    @Test
    fun theVaultMethodsAreAnswered() {
        assertTrue(listOf("vault.unlock_prompt", "vault.code", "vault.save_login").all { it in InputRequest.METHODS })
    }

    @Test
    fun saveLoginEncodesTheLoginAsAJsonString() {
        val password = "pa\"ss\\word\nline two"
        val answer = InputAnswers.saveLogin("ada@example.com", password)
        val login = HermesJson.parseToJsonElement(answer["value"]!!.jsonPrimitive.content).jsonObject
        assertEquals("ada@example.com", login["identifier"]!!.jsonPrimitive.content)
        assertEquals(password, login["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun batchedScheduleApprovalIncludesAllJobIndexesOnNonDenyAndOmitsOnDeny() {
        val eventPayload = params(
            """{
                "kind":"approval",
                "prompt_id":"prm-sched-1",
                "execution_generation":7,
                "command":"<cronjob_manage> (schedule \"Morning brief\")",
                "description":"Schedule these 2 jobs:\n1. Morning brief\n2. Weekly digest",
                "approval_kind":"schedule",
                "jobs":[
                    {"index":1,"name":"Morning brief","summary":"Daily at 09:00"},
                    {"index":2,"name":"Weekly digest","summary":"Fridays at 17:00"}
                ],
                "choices":["once","deny","session","always"]
            }""",
        )
        val approval = assertIs<InputRequest.Approval>(InputRequest.parseEvent("approval.request", eventPayload))
        assertEquals("schedule", approval.approvalKind)
        assertEquals(
            listOf(
                ApprovalJob(1, "Morning brief", "Daily at 09:00"),
                ApprovalJob(2, "Weekly digest", "Fridays at 17:00"),
            ),
            approval.jobs,
        )

        for (choice in listOf(ApprovalChoice.Once, ApprovalChoice.Session, ApprovalChoice.Always)) {
            val out = InputRequest.pendingControlParams(approval, "rt1", InputAnswers.approval(choice))
            assertEquals(choice.wire, out["choice"]?.jsonPrimitive?.content)
            val include = out["include"]?.jsonArray?.map { it.jsonPrimitive.int }
            assertEquals(listOf(1, 2), include, "expected include=[1,2] for choice=${choice.wire}")
        }

        val denied = InputRequest.pendingControlParams(approval, "rt1", InputAnswers.approval(ApprovalChoice.Deny))
        assertEquals("deny", denied["choice"]?.jsonPrimitive?.content)
        assertFalse("include" in denied, "deny must not require or send include")
    }

    @Test
    fun approvalParsesApprovalKindAndLegacyKindAndJobsAndResumePrompts() {
        // Legacy server request carries kind directly (no approval_kind) and optional jobs.
        val legacySchedule = assertIs<InputRequest.Approval>(
            InputRequest.parse(
                "srq-sched",
                "approval",
                params(
                    """{
                        "session_id":"s",
                        "command":"<cronjob_manage> (schedule \"Check\")",
                        "description":"Schedule these 2 jobs",
                        "kind":"schedule",
                        "jobs":[
                            {"index":1,"name":"Check","summary":"Every hour"},
                            {"index":2,"name":"Digest","summary":"Daily"},
                            {"index":"bad","name":"Ignored","summary":"Non-int index"}
                        ],
                        "choices":["once","session","always","deny"]
                    }""",
                ),
            ),
        )
        assertEquals("schedule", legacySchedule.approvalKind)
        assertEquals(
            listOf(
                ApprovalJob(1, "Check", "Every hour"),
                ApprovalJob(2, "Digest", "Daily"),
            ),
            legacySchedule.jobs,
        )
        val legacyAllow = InputRequest.serverRequestResult(legacySchedule, InputAnswers.approval(ApprovalChoice.Once))
        assertEquals("once", legacyAllow["choice"]?.jsonPrimitive?.content)
        assertEquals(listOf(1, 2), legacyAllow["include"]?.jsonArray?.map { it.jsonPrimitive.int })
        val legacyDeny = InputRequest.serverRequestResult(legacySchedule, InputAnswers.approval(ApprovalChoice.Deny))
        assertEquals("deny", legacyDeny["choice"]?.jsonPrimitive?.content)
        assertFalse("include" in legacyDeny)

        // schedule_edit without jobs: approvalKind parsed, never sends include.
        val edit = assertIs<InputRequest.Approval>(
            InputRequest.parse(
                "srq-edit",
                "approval",
                params("""{"kind":"schedule_edit","command":"<cronjob_manage> (change \"Check\")","description":"Change schedule","choices":["once","deny"]}"""),
            ),
        )
        assertEquals("schedule_edit", edit.approvalKind)
        assertTrue(edit.jobs.isEmpty())
        assertFalse("include" in InputRequest.serverRequestResult(edit, InputAnswers.approval(ApprovalChoice.Once)))

        // Session-authority resume snapshot: kind="approval" is prompt type, approval_kind is card kind.
        val resumed = InputRequest.parseResume(
            params(
                """{
                    "prompts":[
                        {"kind":"approval","prompt_id":"p-plain","execution_generation":2,"command":"ls","choices":["once","deny"]},
                        {"kind":"approval","prompt_id":"p-batch","execution_generation":2,"command":"<cronjob_manage>","approval_kind":"schedule","jobs":[{"index":1,"name":"A","summary":"S1"},{"index":2,"name":"B","summary":"S2"}],"choices":["once","deny"]}
                    ]
                }""",
            ),
        )
        val plain = assertIs<InputRequest.Approval>(resumed[0])
        assertNull(plain.approvalKind)
        assertTrue(plain.jobs.isEmpty())
        val batch = assertIs<InputRequest.Approval>(resumed[1])
        assertEquals("schedule", batch.approvalKind)
        assertEquals(listOf(1, 2), batch.jobs.map { it.index })
    }

    @Test
    fun plainApprovalWithoutJobsNeverSendsInclude() {
        val eventPayload = params(
            """{
                "kind":"approval",
                "prompt_id":"prm-cmd-1",
                "execution_generation":3,
                "command":"rm -rf build",
                "description":"Delete build dir",
                "choices":["once","deny"]
            }""",
        )
        val approval = assertIs<InputRequest.Approval>(InputRequest.parseEvent("approval.request", eventPayload))
        assertNull(approval.approvalKind)
        assertTrue(approval.jobs.isEmpty())
        for (choice in listOf(ApprovalChoice.Once, ApprovalChoice.Deny)) {
            val out = InputRequest.pendingControlParams(approval, "rt1", InputAnswers.approval(choice))
            assertFalse("include" in out, "card without jobs must never send include")
        }

        val legacyPlain = assertIs<InputRequest.Approval>(
            InputRequest.parse("srq-plain", "approval", params("""{"command":"rm -rf build","choices":["once","deny"]}""")),
        )
        assertFalse("include" in InputRequest.serverRequestResult(legacyPlain, InputAnswers.approval(ApprovalChoice.Once)))
    }
}
