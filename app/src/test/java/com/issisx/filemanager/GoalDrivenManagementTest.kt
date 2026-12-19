package com.issisx.filemanager

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * End-to-end regression tests for goal-driven file management:
 * - Saved Claude tier (cheapest by default) persists, and the confirm-before-send line names Haiku, Sonnet, or Opus, the dollar rate, and the estimate
 * - Local-first cross-directory discovery & duplicate detection at $0
 * - Reusable file intelligence persistence & automatic invalidation on file mutation
 * - Multi-batch Claude analysis & cross-batch consolidation + strict safety validation
 * - Safe plan execution (move, rename, delete, Drive handoff) & restart recovery
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [GoalDrivenManagementTest.TestEnvironmentShadow::class])
class GoalDrivenManagementTest {

    @org.robolectric.annotation.Implements(android.os.Environment::class)
    class TestEnvironmentShadow : org.robolectric.shadows.ShadowEnvironment() {
        companion object {
            @JvmStatic
            @org.robolectric.annotation.Implementation
            fun isExternalStorageManager(): Boolean = true
        }
    }

    private lateinit var context: Context
    private lateinit var rootDir: File
    private lateinit var dbName: String
    private lateinit var store: GoalPlanStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        rootDir = Files.createTempDirectory("goal-mgr-test-").toFile().canonicalFile
        dbName = "goal-test-${UUID.randomUUID()}.db"
        store = GoalPlanStore(context, dbName)
        context.getSharedPreferences("anthropic_key", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @After
    fun tearDown() {
        FileActions.digestHookForTest = null
        store.close()
        context.deleteDatabase(dbName)
        rootDir.deleteRecursively()
        context.getSharedPreferences("anthropic_key", Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun writeFile(relPath: String, content: String): Recovery.Item {
        val f = File(rootDir, relPath)
        f.parentFile?.mkdirs()
        f.writeText(content)
        return Recovery.Item(f, relPath, f.length(), f.lastModified())
    }

    private fun fakeClaudeEnvelope(summary: String, proposals: List<JSONObject>, inTok: Int = 600, outTok: Int = 250): String {
        val inner = JSONObject()
            .put("summary", summary)
            .put("proposals", JSONArray(proposals))
            .toString()
        return JSONObject()
            .put("stop_reason", "end_turn")
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", inner)))
            .put("usage", JSONObject().put("input_tokens", inTok).put("output_tokens", outTok))
            .toString()
    }

    @Test
    fun claudeModelSelectionDefaultsToHaikuPersistsAndShowsClearCostScaling() {
        val keys = ApiKeyStore(context)
        assertEquals(Haiku.ClaudeModel.HAIKU, keys.selectedModel())

        keys.saveModel(Haiku.ClaudeModel.SONNET)
        assertEquals(Haiku.ClaudeModel.SONNET, ApiKeyStore(context).selectedModel())

        keys.saveModel(Haiku.ClaudeModel.OPUS)
        assertEquals(Haiku.ClaudeModel.OPUS, ApiKeyStore(context).selectedModel())

        // Clearing API key must preserve the user's selected model preference.
        keys.clear()
        assertEquals(Haiku.ClaudeModel.OPUS, ApiKeyStore(context).selectedModel())

        val lowest = Haiku.estimateCost(Haiku.ClaudeModel.HAIKU, 12_000, 1_000)
        val middle = Haiku.estimateCost(Haiku.ClaudeModel.SONNET, 12_000, 1_000)
        val highest = Haiku.estimateCost(Haiku.ClaudeModel.OPUS, 12_000, 1_000)
        assertTrue("The default tier must cost less than the middle tier", lowest.estimatedUsd < middle.estimatedUsd)
        assertTrue("The middle tier must cost less than the highest tier", middle.estimatedUsd < highest.estimatedUsd)
        assertPaidCostLine(lowest, "lowest price", "$0.10/M in · $0.50/M out")
        assertPaidCostLine(middle, "20× the price", "$2.00/M in · $10.00/M out")
        assertPaidCostLine(highest, "40× the price", "$4.00/M in · $20.00/M out")

        val persisted = ApiKeyStore(context).selectedModel()
        val req = Haiku.prepareGoalPlan(
            goal = "Organize taxes",
            candidates = listOf(Haiku.Candidate("Download/w2.txt", "W2 form", 100L, 1000L)),
            model = persisted
        )
        assertEquals(persisted.id, JSONObject(req.payload).getString("model"))
        assertEquals(Haiku.ClaudeModel.OPUS.id, JSONObject(req.payload).getString("model"))
    }

    /** Cost text shown in the confirm dialog before a paid Claude request is sent. */
    private fun assertPaidCostLine(estimate: Haiku.CostEstimate, multiplier: String, rate: String) {
        val line = estimate.summaryLine()
        val name = estimate.model.shortName
        assertTrue("Paid confirmation must name $name before send: $line", line.contains(name))
        assertTrue("Paid confirmation must show $multiplier before send: $line", line.contains("($multiplier)"))
        assertTrue("Paid confirmation must show the dollar rate $rate before send: $line", line.contains(rate))
        assertTrue(
            "Paid confirmation must show ${estimate.formattedUsd()} before send: $line",
            line.contains(estimate.formattedUsd())
        )
        assertTrue("Paid confirmation must show a real charge: $line", estimate.estimatedUsd > 0.0)
        for (other in listOf("Haiku", "Sonnet", "Opus")) {
            if (other == name) continue
            assertFalse("Paid confirmation for $name must not name $other: $line", line.contains(other))
        }
    }

    @Test
    fun localFirstGoalPlanIdentifiesCrossDirectoryFilesAndExactDuplicatesAtZeroCost() {
        writeFile("Download/tax_w2_2026.txt", "IRS W2 Wage and Tax Statement for 2026")
        writeFile("Documents/office_receipt_2026.txt", "Tax deductible office supplies receipt 2026")
        writeFile("Pictures/office_receipt_copy.txt", "Tax deductible office supplies receipt 2026")
        writeFile("Download/old_app.apk", "fake-apk-binary-payload-for-test")

        val snap = Recovery.scan(rootDir)
        val plan = GoalPlanner.buildLocalPlan(
            goalText = "Organize tax documents into Documents/Taxes 2026 and find duplicate copies",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.HAIKU
        )

        assertFalse("Local-first plan must not use Claude API", plan.usedAi)
        assertTrue("Usage summary should show $0 local processing", plan.aiUsageSummary.contains("$0"))
        assertTrue("Plan should span multiple directories", plan.distinctDirectories >= 2)
        assertEquals(4, plan.totalCatalogFiles)

        val moveActions = plan.actions.filter { it.actionType == GoalPlanStore.ActionType.MOVE }
        assertTrue("Expected MOVE actions to Documents/Taxes 2026", moveActions.any { it.targetDir == "Documents/Taxes 2026" })
        assertTrue(
            "Expected tax W2 in Download to be planned for Documents/Taxes 2026",
            moveActions.any { it.sourcePath == "Download/tax_w2_2026.txt" && it.targetDir == "Documents/Taxes 2026" }
        )
        assertTrue("Evidence must be present on every action", plan.actions.all { it.evidence.isNotBlank() })
        assertTrue("Uncertainty must be present on every action", plan.actions.all { it.uncertainty.isNotBlank() })

        val duplicateDeletes = plan.actions.filter { it.actionType == GoalPlanStore.ActionType.DELETE && it.topic == "Duplicate copies" }
        assertEquals("Expected 1 exact duplicate deletion candidate", 1, duplicateDeletes.size)
        assertTrue("Duplicate evidence must cite SHA-256 match", duplicateDeletes.first().evidence.contains("SHA-256"))
    }

    @Test
    fun quotedDestinationsAndCategoryListsPreserveRequestedSubjects() {
        val tax = writeFile("Download/tax_statement.txt", "annual tax statement")
        val invoice = writeFile("Documents/invoice.txt", "client invoice")
        val receipt = writeFile("Notes/receipt.txt", "office receipt")
        val unrelated = writeFile("Download/unrelated.txt", "a personal note")
        val named = writeFile("Download/Backup Copies/source.kt", "project source")
        val snap = Recovery.scan(rootDir)

        val quoted = """Organize tax documents into "Documents/Taxes 2026" """
        val plan = GoalPlanner.buildLocalPlan(quoted, "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        assertTrue(GoalPlanner.parseIntent(quoted).namedSubjects.isEmpty())
        assertEquals(setOf(tax.path), plan.actions.map { it.sourcePath }.toSet())
        assertEquals("Documents/Taxes 2026", plan.actions.single().targetDir)
        assertEquals(GoalPlanStore.ActionType.MOVE, plan.actions.single().actionType)
        val batch = GoalPlanner.prepareNextAiBatch(plan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET, batchSize = 1)
        assertEquals(tax.path, batch.batchItems.single().path)

        val list = GoalPlanner.buildLocalPlan("Organize tax, invoice, and receipt documents across folders",
            "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        assertEquals(setOf(tax.path, invoice.path, receipt.path), list.actions.map { it.sourcePath }.toSet())
        assertFalse(list.actions.any { it.sourcePath == unrelated.path })

        val namedGoal = """Organize "Backup Copies" into "Documents/Project Archive" """
        val namedPlan = GoalPlanner.buildLocalPlan(namedGoal, "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        assertEquals(listOf("Backup Copies"), GoalPlanner.parseIntent(namedGoal).namedSubjects)
        assertEquals(listOf(named.path), namedPlan.actions.map { it.sourcePath })
        assertEquals(GoalPlanStore.ActionType.MOVE, namedPlan.actions.single().actionType)
        assertEquals("Documents/Project Archive", namedPlan.actions.single().targetDir)
        assertFalse(GoalPlanner.matchesNamedSubject(GoalPlanner.parseIntent(namedGoal), "Backup", "Copies"))
    }

    @Test
    fun keywordGoalStillFindsFilesMatchedOnlyByTheirText() {
        // The planner skips files whose path holds no keyword before running the matcher, unless they
        // have text to match: a note that names the keyword only inside must still be found.
        val byText = writeFile("Documents/Misc/notes_17.txt", "Quarterly invoice from the print shop")
        val byName = writeFile("Download/Receipt_44.pdf", "%PDF-1.4 synthetic")
        val neither = writeFile("Documents/Misc/notes_18.txt", "Grocery list and a recipe")
        val snap = Recovery.scan(rootDir)
        val plan = GoalPlanner.buildLocalPlan("Organize tax, invoice, and receipt documents across folders",
            "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        val found = plan.actions.map { it.sourcePath }.toSet()
        assertTrue("Matched by its text: $found", byText.path in found)
        assertTrue("Matched by its name: $found", byName.path in found)
        assertFalse("Matches neither: $found", neither.path in found)
    }

    @Test
    fun asciiContainsIgnoringCaseAgreesWithKotlin() {
        val alphabet = "aAbBiIkKsStTxX01_/ .\u0130\u0131\u017F\u212A\u00E9\u00C9"
        val words = "abikstx01"
        val random = java.util.Random(19)
        repeat(20_000) {
            val text = String(CharArray(random.nextInt(18)) { alphabet[random.nextInt(alphabet.length)] })
            val needle = String(CharArray(1 + random.nextInt(3)) { words[random.nextInt(words.length)] })
            assertEquals("'$text' / '$needle'", text.contains(needle, ignoreCase = true), GoalPlanner.containsAsciiIgnoreCase(text, needle))
        }
    }

    @Test
    fun projectScopeAndExclusionsSurviveLocalAiAndSavedPlanExecution() {
        val source = writeFile("Download/Financial-Watchdog/source.kt", "project source")
        val backup = writeFile("Download/Financial-Watchdog/backup.zip", "backup archive")
        val namedFolder = writeFile("Download/Financial-Watchdog/Keep This/notes.txt", "keep notes")
        val other = writeFile("Download/OtherProject/private.txt", "unrelated private")
        val snap = Recovery.scan(rootDir)
        val goals = listOf(
            """Gather my old "Financial Watchdog" project files and get rid of them. No other projects.""",
            "Gather my old Financial Watchdog project files and get rid of them. No other projects.",
            """Delete files from 'Financial Watchdog' except backups without touching "Keep This"."""
        )
        for ((idx, goal) in goals.withIndex()) {
            val model = Haiku.ClaudeModel.entries[idx]
            val plan = GoalPlanner.buildLocalPlan(goal, "", rootDir, snap, null, store, model)
            val expected = if (idx == 2) setOf(source.path) else setOf(source.path, backup.path, namedFolder.path)
            assertEquals(expected, plan.actions.map { it.sourcePath }.toSet())
            val batch = GoalPlanner.prepareNextAiBatch(plan.id, rootDir, snap, null, store, model)
            assertEquals(expected, batch.request.candidates.map { it.path }.toSet())
            assertFalse(batch.request.payload.contains("OtherProject"))
            if (idx == 2) {
                assertFalse(batch.request.payload.contains("backup.zip"))
                assertFalse(batch.request.payload.contains("Keep This/notes.txt"))
                val action = plan.actions.single()
                store.updateAction(action.copy(included = true, userEdited = true))
                for ((n, item) in listOf(backup, namedFolder, other).withIndex()) {
                    store.updateAction(action.copy(id = "old-outside-$n", ordinal = n + 1,
                        sourcePath = item.path, sourceBytes = item.bytes, sourceModified = item.modified, included = true))
                }
                val result = GoalPlanExecutor.executeApproved(rootDir, plan.id, store)
                assertEquals(1, result.deleted)
                assertEquals(3, result.failed)
                assertFalse(source.file.exists())
                assertTrue(backup.file.exists() && namedFolder.file.exists() && other.file.exists())
            }
        }
    }

    @Test
    fun namedProjectRemovalNeverBecomesGlobalCleanup() {
        val source = writeFile("Download/Financial-Watchdog/src/main.kt", "unique project source")
        val archive = writeFile("Documents/FinancialWatchdog.zip", "project backup")
        val other = writeFile("Download/HealthPlatform/app.apk", "same binary")
        val otherCopy = writeFile("Documents/Brave/app.apk", "same binary")
        val unrelated = writeFile("Download/random_project.txt", "unrelated project")
        val snap = Recovery.scan(rootDir)
        val goal = """Gather up my old "financial Watchdog" project files and get rid of them. No other projects."""
        // Warm unrelated cached categories first.
        GoalPlanner.buildLocalPlan("Organize project files", "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        for (model in Haiku.ClaudeModel.entries) {
            val plan = GoalPlanner.buildLocalPlan(goal, "", rootDir, snap, null, store, model)
            assertEquals(setOf(source.path, archive.path), plan.actions.map { it.sourcePath }.toSet())
            assertTrue(plan.actions.all { it.actionType == GoalPlanStore.ActionType.DELETE && !it.included })
            assertFalse(plan.usedAi)
            val batch = GoalPlanner.prepareNextAiBatch(plan.id, rootDir, snap, null, store, model)
            assertEquals(setOf(source.path, archive.path), batch.batchItems.map { it.path }.toSet())
        }
        val noMatches = GoalPlanner.buildLocalPlan("""Gather "missing project name" and delete it. No other projects.""",
            "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        assertTrue(noMatches.actions.isEmpty())

        val plan = GoalPlanner.buildLocalPlan(goal, "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        val first = plan.actions.first { it.sourcePath == source.path }
        store.updateAction(first.copy(included = true, userEdited = true))
        // Simulate a bad action saved by the previous planner.
        store.updateAction(first.copy(id = "legacy-unrelated", ordinal = 9, sourcePath = other.path,
            sourceBytes = other.bytes, sourceModified = other.modified, included = true))
        val result = GoalPlanExecutor.executeApproved(rootDir, plan.id, store)
        assertEquals(1, result.deleted)
        assertEquals(1, result.failed)
        assertFalse(source.file.exists())
        assertTrue(archive.file.exists() && other.file.exists() && otherCopy.file.exists() && unrelated.file.exists())
    }

    @Test
    fun reusableIntelligencePersistsAcrossGoalsAndInvalidatesWhenFileChanges() {
        val w2 = writeFile("Download/tax_w2_2026.txt", "IRS W2 2026 income tax statement")
        val note = writeFile("Notes/quarterly_taxes.txt", "Quarterly estimated tax payment summary")

        val snap1 = Recovery.scan(rootDir)
        val plan1 = GoalPlanner.buildLocalPlan(
            goalText = "Organize tax files",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap1,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.HAIKU
        )
        assertTrue("First plan should persist reusable intelligence", store.intelCount() >= 2)
        assertEquals(0, plan1.reusedIntelFiles)

        // Second goal reuses stored intelligence for unchanged files.
        val plan2 = GoalPlanner.buildLocalPlan(
            goalText = "Review tax documents for archival",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap1,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.HAIKU
        )
        assertTrue("Second plan should reuse persisted file intelligence", plan2.reusedIntelFiles >= 2)

        // Mutate w2 on disk -> exact (path, bytes, modified) lookup must invalidate stale intel.
        w2.file.writeText("Completely updated content with different length for invalidation check")
        w2.file.setLastModified(w2.modified + 10_000L)
        val updatedW2 = Recovery.Item(w2.file, w2.path, w2.file.length(), w2.file.lastModified())

        val intelMap = store.getIntelForItems(listOf(updatedW2, note))
        assertNull("Modified file must not match stale intelligence", intelMap[updatedW2.path])
        assertNotNull("Unchanged file must still hit cached intelligence", intelMap[note.path])
    }

    @Test
    fun claudeReplyNamingOnlySomeFilesIsKeptAndTheRestAreNotSentAgain() {
        // Made-up project name. On the phone, Claude named 1 of 60 files and the whole paid reply was thrown away.
        val files = (1..9).map { writeFile("Download/zephyr_part_$it.txt", "Zephyr project notes part $it") }
        val snap = Recovery.scan(rootDir)
        val localPlan = GoalPlanner.buildLocalPlan(
            goalText = "Find my old Zephyr project files and delete them",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.SONNET
        )
        val localByPath = localPlan.actions.associateBy { it.sourcePath }

        val batch1 = GoalPlanner.prepareNextAiBatch(localPlan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET, batchSize = 3)
        assertEquals(3, batch1.batchItems.size)
        val partial = object : Haiku.Transport {
            override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> = 200 to fakeClaudeEnvelope(
                summary = "Only one file is clearly part of the project.",
                proposals = listOf(
                    JSONObject()
                        .put("title", "Zephyr project")
                        .put("action", "DELETE")
                        .put("targetDir", "")
                        .put("newName", "")
                        .put("topic", "Zephyr")
                        .put("projectTag", "zephyr")
                        .put("evidence", "Inside-file text names the project.")
                        .put("uncertainty", "Check before deleting.")
                        .put("confidence", "HIGH")
                        .put("refs", JSONArray(listOf(1)))
                )
            )
        }
        val response = Haiku.executeGoalPlan(batch1.request, "sk-ant-test", partial)
        assertEquals(1, response.coveredFiles)
        val after = GoalPlanner.applyAiBatch(batch1, response, store)

        assertTrue("Coverage says how many Claude named: ${after.coverageSummary}", after.coverageSummary.contains("Claude named 1 of 3"))
        // Silence is not a verdict: files Claude left out keep their earlier local plan exactly.
        batch1.batchItems.drop(1).forEach { item ->
            val before = localByPath[item.path]
            val now = after.actions.firstOrNull { it.sourcePath == item.path }
            if (before == null) {
                assertNull("No action invented for a file Claude did not name", now)
            } else {
                assertNotNull(now)
                assertEquals(before.actionType, now!!.actionType)
                assertEquals(before.included, now.included)
                assertEquals("Not labelled as a Claude finding", 0, now.sourceBatch)
            }
        }
        // A named DELETE is never pre-checked.
        assertFalse(after.actions.first { it.sourcePath == batch1.batchItems[0].path }.included)

        // The next paid batch sends only files Claude has not seen yet.
        val batch2 = GoalPlanner.prepareNextAiBatch(localPlan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET, batchSize = 3)
        val firstPaths = batch1.batchItems.map { it.path }.toSet()
        assertTrue("Batch 2 must not resend batch 1 files", batch2.batchItems.none { it.path in firstPaths })
        assertEquals(3, batch2.batchItems.size)

        // Saving batch 2 rewrites the plan row; what Claude already saw must survive that (3rd batch and later).
        val silent = object : Haiku.Transport {
            override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> =
                200 to fakeClaudeEnvelope(summary = "Nothing clearly belongs to the project.", proposals = emptyList())
        }
        GoalPlanner.applyAiBatch(batch2, Haiku.executeGoalPlan(batch2.request, "sk-ant-test", silent), store)
        val batch3 = GoalPlanner.prepareNextAiBatch(localPlan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET, batchSize = 3)
        val seen = firstPaths + batch2.batchItems.map { it.path }
        assertTrue("Batch 3 must not resend batch 1 or 2 files: ${batch3.batchItems.map { it.path }}", batch3.batchItems.none { it.path in seen })
        assertEquals(files.size - 6, batch3.batchItems.size)
        assertEquals(6, store.claudeCheckedPaths(localPlan.id).size)
    }

    @Test
    fun multiBatchClaudeRefinementConsolidatesBatchesPreservesUserEditsAndBlocksUnsafeTargets() {
        val f1 = writeFile("Download/q1_invoice.txt", "Client Acme Q1 invoice 2026")
        val f2 = writeFile("Documents/q2_invoice.txt", "Client Acme Q2 invoice 2026")
        val f3 = writeFile("Download/q3_invoice.txt", "Client Acme Q3 invoice 2026")
        val f4 = writeFile("Pictures/q4_invoice.txt", "Client Acme Q4 invoice 2026")
        val f5 = writeFile("Download/random_notes.txt", "Unrelated scratchpad")

        val snap = Recovery.scan(rootDir)
        val localPlan = GoalPlanner.buildLocalPlan(
            goalText = "Consolidate Client Acme invoices into Documents/Acme 2026",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.SONNET
        )

        // User unchecks f1 before AI refinement -> consolidation must preserve user's exclusion.
        val f1Action = localPlan.actions.first { it.sourcePath == f1.path }
        store.updateAction(f1Action.copy(included = false))

        val capturedPayloads = ArrayList<String>()
        val fakeTransport = object : Haiku.Transport {
            var call = 0
            override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                capturedPayloads.add(payload)
                call++
                val body = if (call == 1) {
                    fakeClaudeEnvelope(
                        summary = "Batch 1 grouped Acme invoices and blocked unsafe path.",
                        proposals = listOf(
                            JSONObject()
                                .put("title", "Client Acme Invoices")
                                .put("action", "MOVE")
                                .put("targetDir", "Documents/Acme 2026")
                                .put("newName", "")
                                .put("topic", "Client Acme")
                                .put("projectTag", "acme-2026")
                                .put("evidence", "Inside-file text references Client Acme invoices.")
                                .put("uncertainty", "Confirm no accounting tool links original path.")
                                .put("confidence", "HIGH")
                                .put("refs", JSONArray(listOf(1, 2))),
                            JSONObject()
                                .put("title", "Unsafe target test")
                                .put("action", "MOVE")
                                .put("targetDir", "../Android/data/escape")
                                .put("newName", "")
                                .put("topic", "Other")
                                .put("projectTag", "other")
                                .put("evidence", "Metadata heuristic.")
                                .put("uncertainty", "Needs manual check.")
                                .put("confidence", "LOW")
                                .put("refs", JSONArray(listOf(3)))
                        )
                    )
                } else {
                    fakeClaudeEnvelope(
                        summary = "Batch 2 consolidated remaining files into Client Acme.",
                        proposals = listOf(
                            JSONObject()
                                .put("title", "Client Acme Invoices")
                                .put("action", "MOVE")
                                .put("targetDir", "Documents/Acme 2026")
                                .put("newName", "")
                                .put("topic", "Client Acme")
                                .put("projectTag", "acme-2026")
                                .put("evidence", "Inside-file text references Client Acme Q4 invoice.")
                                .put("uncertainty", "Verify receipt image legibility.")
                                .put("confidence", "HIGH")
                                .put("refs", JSONArray(listOf(1))),
                            JSONObject()
                                .put("title", "Keep for review")
                                .put("action", "REVIEW_ONLY")
                                .put("targetDir", "")
                                .put("newName", "")
                                .put("topic", "Scratchpad")
                                .put("projectTag", "scratch")
                                .put("evidence", "Unrelated personal note.")
                                .put("uncertainty", "Not part of Acme goal.")
                                .put("confidence", "MEDIUM")
                                .put("refs", JSONArray(listOf(2)))
                        )
                    )
                }
                return 200 to body
            }
        }

        // Batch 1 (3 files)
        val batch1 = GoalPlanner.prepareNextAiBatch(
            planId = localPlan.id,
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            model = Haiku.ClaudeModel.SONNET,
            batchSize = 3
        )
        assertEquals(1, batch1.batchIndex)
        assertEquals(3, batch1.batchItems.size)
        val resp1 = Haiku.executeGoalPlan(batch1.request, "sk-ant-test", fakeTransport)
        val afterB1 = GoalPlanner.applyAiBatch(batch1, resp1, store)
        assertTrue(afterB1.usedAi)
        assertEquals(1, afterB1.batchesCompleted)
        // Unsafe ../Android/data target must be sanitized/downgraded to REVIEW_ONLY!
        val unsafeItem = batch1.batchItems[2]
        assertEquals(
            GoalPlanStore.ActionType.REVIEW_ONLY,
            afterB1.actions.first { it.sourcePath == unsafeItem.path }.actionType
        )
        // User's exclusion on f1 must be preserved across batch consolidation!
        assertFalse(
            "User-unchecked action must remain excluded after Claude consolidation",
            afterB1.actions.first { it.sourcePath == f1.path }.included
        )

        // Batch 2 (remaining 2 files) -> must receive priorBatchTopics from Batch 1!
        val batch2 = GoalPlanner.prepareNextAiBatch(
            planId = localPlan.id,
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            model = Haiku.ClaudeModel.SONNET,
            batchSize = 3
        )
        assertEquals(2, batch2.batchIndex)
        assertEquals(2, batch2.batchItems.size)
        assertTrue(
            "Batch 2 prompt must carry priorBatchTopics for cross-batch consolidation",
            batch2.request.payload.contains("Client Acme")
        )
        val resp2 = Haiku.executeGoalPlan(batch2.request, "sk-ant-test", fakeTransport)
        val consolidated = GoalPlanner.applyAiBatch(batch2, resp2, store)

        assertEquals(2, consolidated.batchesCompleted)
        assertEquals(5, consolidated.actions.map { it.sourcePath }.toSet().size)
        assertEquals(Haiku.ClaudeModel.SONNET.id, consolidated.modelId)
        assertTrue("Persisted intel must record Claude Sonnet model", store.getIntelForItems(listOf(f4))[f4.path]?.modelUsed == Haiku.ClaudeModel.SONNET.id)
        assertEquals(2, capturedPayloads.size)
        // Verify f2, f3, f5 all represented
        assertTrue(consolidated.actions.any { it.sourcePath == f2.path })
        assertTrue(consolidated.actions.any { it.sourcePath == f3.path })
        assertTrue(consolidated.actions.any { it.sourcePath == f5.path })
    }

    @Test
    fun executorEnforcesSafetyGuaranteesHandlesDriveHandoffAndResumesAcrossRestart() {
        val moveItem = writeFile("Download/tax_2026.txt", "tax document")
        val renameItem = writeFile("Documents/IMG_001.txt", "rename target")
        val deleteItem = writeFile("Download/dup_copy.txt", "duplicate content")
        val driveItem = writeFile("DCIM/big_clip.mp4", "video-bytes-for-drive")
        val changedItem = writeFile("Download/edited_after_plan.txt", "original")
        val collisionItem = writeFile("Download/collision.txt", "source collision")
        writeFile("Documents/Organized/collision.txt", "existing destination must never be overwritten")

        val planId = "plan-exec-test"
        val plan = GoalPlanStore.PlanRecord(
            id = planId,
            goalText = "Execute mixed actions safely",
            scopeFolder = "",
            modelId = Haiku.ClaudeModel.HAIKU.id,
            usedAi = false,
            status = GoalPlanStore.PlanStatus.READY,
            totalCatalogFiles = 6,
            candidateFiles = 6,
            analyzedFiles = 6,
            indexedFiles = 0,
            reusedIntelFiles = 0,
            batchCount = 1,
            batchesCompleted = 0,
            coverageSummary = "6 files",
            aiSummary = "Test plan",
            aiUsageSummary = "Local ($0)",
            actions = listOf(
                GoalPlanStore.PlanAction(
                    id = "a-move", planId = planId, ordinal = 0, title = "Move",
                    actionType = GoalPlanStore.ActionType.MOVE, targetDir = "Documents/Taxes 2026/Receipts", newName = "",
                    topic = "Taxes", projectTag = "taxes",
                    sourcePath = moveItem.path, sourceBytes = moveItem.bytes, sourceModified = moveItem.modified,
                    evidence = "Content match", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0
                ),
                GoalPlanStore.PlanAction(
                    id = "a-rename", planId = planId, ordinal = 1, title = "Rename",
                    actionType = GoalPlanStore.ActionType.RENAME, targetDir = "", newName = "Receipt_2026.txt",
                    topic = "Taxes", projectTag = "taxes",
                    sourcePath = renameItem.path, sourceBytes = renameItem.bytes, sourceModified = renameItem.modified,
                    evidence = "Clearer name", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.MEDIUM, sourceBatch = 0
                ),
                GoalPlanStore.PlanAction(
                    id = "a-delete", planId = planId, ordinal = 2, title = "Delete duplicate",
                    actionType = GoalPlanStore.ActionType.DELETE, targetDir = "", newName = "",
                    topic = "Duplicates", projectTag = "dup",
                    sourcePath = deleteItem.path, sourceBytes = deleteItem.bytes, sourceModified = deleteItem.modified,
                    evidence = "SHA-256 match", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0
                ),
                GoalPlanStore.PlanAction(
                    id = "a-drive", planId = planId, ordinal = 3, title = "Archive media",
                    actionType = GoalPlanStore.ActionType.OFFLOAD_DRIVE, targetDir = "Video Archive", newName = "",
                    topic = "Media", projectTag = "media",
                    sourcePath = driveItem.path, sourceBytes = driveItem.bytes, sourceModified = driveItem.modified,
                    evidence = "Large video", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.MEDIUM, sourceBatch = 0
                ),
                GoalPlanStore.PlanAction(
                    id = "a-changed", planId = planId, ordinal = 4, title = "Changed source",
                    actionType = GoalPlanStore.ActionType.DELETE, targetDir = "", newName = "",
                    topic = "Changed", projectTag = "chg",
                    sourcePath = changedItem.path, sourceBytes = changedItem.bytes, sourceModified = changedItem.modified,
                    evidence = "Heuristic", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.LOW, sourceBatch = 0
                ),
                GoalPlanStore.PlanAction(
                    id = "a-collision", planId = planId, ordinal = 5, title = "No overwrite",
                    actionType = GoalPlanStore.ActionType.MOVE, targetDir = "Documents/Organized", newName = "",
                    topic = "Collision", projectTag = "col",
                    sourcePath = collisionItem.path, sourceBytes = collisionItem.bytes, sourceModified = collisionItem.modified,
                    evidence = "Heuristic", uncertainty = "Verify", confidence = GoalPlanStore.Confidence.LOW, sourceBatch = 0
                )
            )
        )
        store.savePlan(plan)

        // Mutate changedItem AFTER planning to verify safety check blocks deleting a changed file!
        changedItem.file.writeText("user edited this file after planning!")
        changedItem.file.setLastModified(changedItem.modified + 5_000L)

        val report = GoalPlanExecutor.executeApproved(rootDir, planId, store)
        assertEquals(1, report.moved)
        assertEquals(1, report.renamed)
        assertEquals(1, report.deleted)
        assertEquals(1, report.pendingDriveHandoff)
        assertEquals(2, report.failed)
        assertEquals(GoalPlanStore.PlanStatus.FAILED, report.planStatus)

        assertTrue(File(rootDir, "Documents/Taxes 2026/Receipts/tax_2026.txt").isFile)
        assertFalse(moveItem.file.exists())
        assertTrue(File(rootDir, "Documents/Receipt_2026.txt").isFile)
        assertFalse(renameItem.file.exists())
        assertFalse(deleteItem.file.exists())
        // Drive offload MUST keep local file untouched AND stay PENDING until durable DriveTransferService handoff!
        assertTrue("Drive offload must not delete local copy", driveItem.file.exists())
        assertEquals(listOf(driveItem.path), report.driveItems.map { it.path })
        assertEquals(
            GoalPlanStore.ExecStatus.PENDING,
            store.getPlan(planId)!!.actions.first { it.id == "a-drive" }.execStatus
        )
        val ids = report.driveHandoffs.associate { it.item.path to it.actionId }
        val stillPending = GoalPlanExecutor.markDriveBatchQueued(planId, ids, emptyList(), store)!!
        assertEquals(GoalPlanStore.ExecStatus.PENDING, stillPending.actions.first { it.id == "a-drive" }.execStatus)
        val journalName = "goal-drive-${UUID.randomUUID()}.db"
        val afterQueued = try {
            OffloadJournal(context, journalName).use { journal ->
                val targets = report.driveItems.map {
                    DriveOffload.TransferTarget(it, "video-folder-id", "Video Archive", false)
                }
                val entries = journal.enqueueTargets(DriveOffload.Account("account-id", "owner@example.com"), targets)
                GoalPlanExecutor.markDriveBatchQueued(planId, ids, entries, store)!!
            }
        } finally {
            context.deleteDatabase(journalName)
        }
        val queuedDriveAction = afterQueued.actions.first { it.id == "a-drive" }
        assertEquals(GoalPlanStore.ExecStatus.QUEUED_DRIVE, queuedDriveAction.execStatus)
        assertEquals("Video Archive", queuedDriveAction.execResultPath)
        // Changed file MUST remain untouched!
        assertTrue("Changed file must never be deleted", changedItem.file.exists())
        // Existing file at destination MUST NOT be overwritten!
        assertEquals("existing destination must never be overwritten", File(rootDir, "Documents/Organized/collision.txt").readText())
        assertTrue("Source collision file must remain untouched", collisionItem.file.exists())

        // Now test restart recovery: simulate interrupted RUNNING state on a new plan, reopen DB, reconcile & resume.
        val r1 = writeFile("Download/part1.txt", "one")
        val r2 = writeFile("Download/part2.txt", "two")
        val r3 = writeFile("Download/part3.txt", "three")
        val resumePlanId = "plan-resume-test"
        store.savePlan(
            GoalPlanStore.PlanRecord(
                id = resumePlanId,
                goalText = "Resume across restart",
                scopeFolder = "",
                modelId = Haiku.ClaudeModel.HAIKU.id,
                usedAi = false,
                status = GoalPlanStore.PlanStatus.RUNNING,
                totalCatalogFiles = 3,
                candidateFiles = 3,
                analyzedFiles = 3,
                indexedFiles = 0,
                reusedIntelFiles = 0,
                batchCount = 1,
                batchesCompleted = 0,
                coverageSummary = "3 files",
                aiSummary = "Resume test",
                aiUsageSummary = "Local ($0)",
                actions = listOf(
                    GoalPlanStore.PlanAction(
                        id = "r1", planId = resumePlanId, ordinal = 0, title = "Move",
                        actionType = GoalPlanStore.ActionType.MOVE, targetDir = "Documents/Done", newName = "",
                        topic = "Done", projectTag = "done",
                        sourcePath = r1.path, sourceBytes = r1.bytes, sourceModified = r1.modified,
                        evidence = "Test", uncertainty = "Test", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0,
                        execStatus = GoalPlanStore.ExecStatus.DONE, execResultPath = "Documents/Done/part1.txt"
                    ),
                    GoalPlanStore.PlanAction(
                        id = "r2", planId = resumePlanId, ordinal = 1, title = "Move",
                        actionType = GoalPlanStore.ActionType.MOVE, targetDir = "Documents/Done", newName = "",
                        topic = "Done", projectTag = "done",
                        sourcePath = r2.path, sourceBytes = r2.bytes, sourceModified = r2.modified,
                        evidence = "Test", uncertainty = "Test", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0,
                        execStatus = GoalPlanStore.ExecStatus.RUNNING
                    ),
                    GoalPlanStore.PlanAction(
                        id = "r3", planId = resumePlanId, ordinal = 2, title = "Move",
                        actionType = GoalPlanStore.ActionType.MOVE, targetDir = "Documents/Done", newName = "",
                        topic = "Done", projectTag = "done",
                        sourcePath = r3.path, sourceBytes = r3.bytes, sourceModified = r3.modified,
                        evidence = "Test", uncertainty = "Test", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0,
                        execStatus = GoalPlanStore.ExecStatus.PENDING
                    )
                )
            )
        )

        // Close and reopen store (simulating full app restart)
        store.close()
        store = GoalPlanStore(context, dbName)
        store.reconcileInterrupted()

        val reconciled = store.getPlan(resumePlanId)!!
        assertEquals(GoalPlanStore.PlanStatus.PAUSED, reconciled.status)
        assertEquals(GoalPlanStore.ExecStatus.DONE, reconciled.actions[0].execStatus)
        assertEquals(GoalPlanStore.ExecStatus.PENDING, reconciled.actions[1].execStatus)
        assertEquals(GoalPlanStore.ExecStatus.PENDING, reconciled.actions[2].execStatus)

        val resumeReport = GoalPlanExecutor.executeApproved(rootDir, resumePlanId, store)
        assertEquals(1, resumeReport.skippedAlreadyDone)
        assertEquals(2, resumeReport.moved)
        assertEquals(0, resumeReport.failed)
        assertEquals(GoalPlanStore.PlanStatus.COMPLETED, resumeReport.planStatus)
        assertTrue(File(rootDir, "Documents/Done/part2.txt").isFile)
        assertTrue(File(rootDir, "Documents/Done/part3.txt").isFile)
    }

    @Test
    fun duplicateCleanupReservesKeeperApkAndRefusesDeleteIfKeeperIsMissingOrEdited() {
        val keeper = writeFile("Documents/app_v1.apk", "identical-apk-binary-bytes-12345")
        val dup = writeFile("Download/app_v1_copy.apk", "identical-apk-binary-bytes-12345")
        val unique = writeFile("Download/unrelated.apk", "unique-installer-bytes")

        val snap = Recovery.scan(rootDir)
        val plan = GoalPlanner.buildLocalPlan(
            goalText = "Find exact duplicate copies across folders",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.HAIKU
        )

        // Keeper APK must NOT receive a DELETE action even though it is an installation package!
        val deleteActions = plan.actions.filter { it.actionType == GoalPlanStore.ActionType.DELETE }
        assertEquals("Only the duplicate copy should be proposed for deletion", 1, deleteActions.size)
        assertFalse("Unrelated installer must not be proposed for any operation", plan.actions.any { it.sourcePath == unique.path })
        assertEquals(0, plan.batchCount)
        val dupAction = deleteActions.first()
        assertEquals(dup.path, dupAction.sourcePath)
        assertEquals(keeper.path, dupAction.keepPath)
        assertTrue("Duplicate keeper SHA-256 must be recorded", dupAction.keepSha256.isNotBlank())
        assertFalse("Keeper must never be scheduled for deletion", plan.actions.any { it.sourcePath == keeper.path && it.actionType == GoalPlanStore.ActionType.DELETE })

        // Coordinated natural-language clauses must not imply unrelated deletion permission.
        val phrasedPlan = GoalPlanner.buildLocalPlan(
            "Find duplicates and remove the extras", "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU
        )
        assertEquals(listOf(dup.path), phrasedPlan.actions.map { it.sourcePath })
        assertTrue(phrasedPlan.actions.single().included)
        val mixedPlan = GoalPlanner.buildLocalPlan(
            "Find duplicates and organize installers", "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU
        )
        assertFalse("Only SHA-256-backed duplicate deletions may be preselected",
            mixedPlan.actions.any { it.actionType == GoalPlanStore.ActionType.DELETE && it.included && it.keepSha256.isBlank() })

        // Case 1: Keeper is edited after planning -> executor MUST refuse to delete the duplicate!
        keeper.file.writeText("edited-different-bytes-now-unique")
        keeper.file.setLastModified(keeper.modified + 2_000L)
        val blockedEditReport = GoalPlanExecutor.executeApproved(rootDir, plan.id, store)
        assertEquals(0, blockedEditReport.deleted)
        assertEquals(1, blockedEditReport.failed)
        assertTrue("Duplicate must survive when keeper changed", dup.file.exists())
        val failedAfterEdit = store.getPlan(plan.id)!!.actions.first { it.id == dupAction.id }
        assertTrue("Error should explain last-copy protection: ${failedAfterEdit.execError}", failedAfterEdit.execError.contains("last copy"))

        // Case 2: Keeper is removed after planning -> executor MUST refuse to delete the last copy!
        keeper.file.delete()
        val blockedMissingReport = GoalPlanExecutor.executeApproved(rootDir, plan.id, store)
        assertEquals(0, blockedMissingReport.deleted)
        assertEquals(1, blockedMissingReport.failed)
        assertTrue("Duplicate must survive when keeper was deleted", dup.file.exists())

        // Case 3: Restore exact keeper bytes & timestamp -> deletion now safely removes only the duplicate!
        keeper.file.writeText("identical-apk-binary-bytes-12345")
        keeper.file.setLastModified(keeper.modified)
        val okReport = GoalPlanExecutor.executeApproved(rootDir, phrasedPlan.id, store)
        assertEquals(1, okReport.deleted)
        assertEquals(0, okReport.failed)
        assertFalse("Duplicate copy deleted once keeper verified intact", dup.file.exists())
        assertTrue("Retained keeper copy must remain intact", keeper.file.exists())
        assertTrue("Unrelated installer must remain intact", unique.file.exists())
        val noDuplicates = GoalPlanner.buildLocalPlan("Remove duplicate APKs to free space", "", rootDir, Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        assertTrue("No exact duplicates means no proposed actions", noDuplicates.actions.isEmpty())
    }

    @Test
    fun refinementPreservesUserEditedActionsAndRequiresFreshSelectionForDestructiveEscalation() {
        val editedFile = writeFile("Download/tax_a.txt", "IRS tax document A")
        val uneditedFile = writeFile("Download/tax_b.txt", "IRS tax document B")

        val snap = Recovery.scan(rootDir)
        val localPlan = GoalPlanner.buildLocalPlan(
            goalText = "Organize tax documents into Documents/Taxes 2026",
            scopeFolder = "",
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            selectedModel = Haiku.ClaudeModel.HAIKU
        )

        val a1 = localPlan.actions.first { it.sourcePath == editedFile.path }
        val a2 = localPlan.actions.first { it.sourcePath == uneditedFile.path }
        assertEquals(GoalPlanStore.ActionType.MOVE, a1.actionType)
        assertEquals(GoalPlanStore.ActionType.MOVE, a2.actionType)
        assertTrue(a1.included)
        assertTrue(a2.included)

        // User explicitly edits a1's destination (userEdited = true); leaves a2 untouched (userEdited = false).
        store.updateAction(a1.copy(targetDir = "Documents/Custom Vault", userEdited = true))

        val destructiveTransport = object : Haiku.Transport {
            override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                val body = fakeClaudeEnvelope(
                    summary = "Model proposes deleting both files.",
                    proposals = listOf(
                        JSONObject()
                            .put("title", "Delete suggested")
                            .put("action", "DELETE")
                            .put("targetDir", "")
                            .put("newName", "")
                            .put("topic", "Cleanup")
                            .put("projectTag", "cleanup")
                            .put("evidence", "Model guessed redundant.")
                            .put("uncertainty", "Verify before deleting.")
                            .put("confidence", "LOW")
                            .put("refs", JSONArray(listOf(1, 2)))
                    )
                )
                return 200 to body
            }
        }

        val batch = GoalPlanner.prepareNextAiBatch(
            planId = localPlan.id,
            storageRoot = rootDir,
            snapshot = snap,
            index = null,
            store = store,
            model = Haiku.ClaudeModel.HAIKU,
            batchSize = 10
        )
        val resp = Haiku.executeGoalPlan(batch.request, "sk-ant-test", destructiveTransport)
        val refined = GoalPlanner.applyAiBatch(batch, resp, store)

        val refinedA1 = refined.actions.first { it.sourcePath == editedFile.path }
        assertEquals("User-edited action type must be preserved", GoalPlanStore.ActionType.MOVE, refinedA1.actionType)
        assertEquals("User-edited targetDir must be preserved", "Documents/Custom Vault", refinedA1.targetDir)
        assertTrue("User-edited checked state must be preserved", refinedA1.included)
        assertTrue("userEdited flag must remain true", refinedA1.userEdited)

        val refinedA2 = refined.actions.first { it.sourcePath == uneditedFile.path }
        assertEquals(GoalPlanStore.ActionType.DELETE, refinedA2.actionType)
        assertFalse(
            "Escalating a checked MOVE to destructive DELETE must require fresh selection (included = false)",
            refinedA2.included
        )
    }

    @Test
    fun largeCollectionGoalPlanningCompletesFastWithIncompleteIndexAndRespectsInterrupt() {
        // Reproduce Screenshot 1 on a large realistic collection (1,500+ files, 2,400+ indexed chunks with BLOBs,
        // partial index coverage, and pending catalog directories).
        val targetPathMatched = writeFile(
            "Download/old-projects/financial_watchdog_v2/architecture_notes.md",
            "Financial Watchdog v2 architecture overview and alert rules"
        )
        val targetContentMatched = writeFile(
            "Download/misc_archives/quarterly_audit_2022.bin",
            "binary-placeholder"
        )
        val targetUnindexedPlainText = writeFile(
            "Download/scratch/legacy_notes_2021.txt",
            "Notes from the Financial Watchdog pilot deployment and retirement checklist"
        )
        val outsideScopeWatchdog = writeFile(
            "Documents/financial_watchdog_keep/spec.txt",
            "Financial Watchdog spec outside /Download scope must NOT be touched"
        )
        val unrelatedProject1 = writeFile(
            "Download/CryptoTracker/ledger_report.txt",
            "CryptoTracker 2025 bitcoin and ethereum portfolio ledger"
        )
        val unrelatedProject2 = writeFile(
            "Download/SmartThings/MultiPatch.apk",
            "apk-binary-data"
        )

        // Create 1,200 unrelated files under /Download and 300 outside /Download (1,500+ total).
        val fillerDownloadItems = ArrayList<Recovery.Item>(1200)
        for (i in 0 until 1200) {
            val dir = File(rootDir, "Download/bulk_${i % 25}").apply { mkdirs() }
            val f = File(dir, "item_$i.dat")
            f.writeBytes(byteArrayOf(1, 2, 3, (i and 0xFF).toByte()))
            fillerDownloadItems.add(Recovery.Item(f, "Download/bulk_${i % 25}/item_$i.dat", f.length(), f.lastModified()))
        }
        for (i in 0 until 300) {
            val dir = File(rootDir, "Pictures/album_${i % 10}").apply { mkdirs() }
            File(dir, "img_$i.jpg").writeBytes(byteArrayOf(9, 8, 7))
        }

        // Populate intelligence.db with 2,400+ chunks including 1,536-byte neural vector BLOBs (partial index:
        // only 800 of the 1,200+ Download files are indexed, plus 300 outside-scope files).
        val index = Index(context)
        try {
            val db = index.writableDatabase
            val sharedRootKey = "shared:${rootDir.canonicalFile.absolutePath}"
            val fakeVector = ByteArray(384 * 4) { 0x3F }
            db.beginTransactionNonExclusive()
            try {
                // Index the content-only target inside /Download
                val cvFile = android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", targetContentMatched.path)
                    put("name", targetContentMatched.file.name)
                    put("path", targetContentMatched.path)
                    put("mime", "application/octet-stream")
                    put("size", targetContentMatched.bytes)
                    put("modified", targetContentMatched.modified)
                    put("state", "indexed")
                    put("detail", "ok")
                    put("model", "test-model")
                }
                db.insert("files", null, cvFile)
                db.insert("chunks", null, android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", targetContentMatched.path)
                    put("part", "page 1")
                    put("body", "Financial Watchdog compliance monitoring alert pipeline summary")
                    put("vector", fakeVector)
                })

                // Index 800 filler Download files (2 chunks each = 1,600 chunks with BLOBs)
                for (i in 0 until 800) {
                    val item = fillerDownloadItems[i]
                    db.insert("files", null, android.content.ContentValues().apply {
                        put("root", sharedRootKey)
                        put("id", item.path)
                        put("name", item.file.name)
                        put("path", item.path)
                        put("mime", "application/octet-stream")
                        put("size", item.bytes)
                        put("modified", item.modified)
                        put("state", "indexed")
                        put("detail", "ok")
                        put("model", "test-model")
                    })
                    for (c in 0 until 2) {
                        db.insert("chunks", null, android.content.ContentValues().apply {
                            put("root", sharedRootKey)
                            put("id", item.path)
                            put("part", "chunk $c")
                            put("body", "Routine download cache payload batch $i part $c unrelated archive data")
                            put("vector", fakeVector)
                        })
                    }
                }

                // Index outside-scope Financial Watchdog file (must NOT leak into /Download scope)
                db.insert("files", null, android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", outsideScopeWatchdog.path)
                    put("name", outsideScopeWatchdog.file.name)
                    put("path", outsideScopeWatchdog.path)
                    put("mime", "text/plain")
                    put("size", outsideScopeWatchdog.bytes)
                    put("modified", outsideScopeWatchdog.modified)
                    put("state", "indexed")
                    put("detail", "ok")
                    put("model", "test-model")
                })
                db.insert("chunks", null, android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", outsideScopeWatchdog.path)
                    put("part", "body")
                    put("body", "Financial Watchdog architecture outside scope")
                    put("vector", fakeVector)
                })
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            // Scoped scan walks ONLY /Download (verifying Recovery.scan(root, startPath))
            val scopedSnap = Recovery.scan(rootDir, "Download")
            assertTrue("Scoped scan must walk only Download files", scopedSnap.items.all { it.path.startsWith("Download/") })
            assertTrue("Scoped scan should contain 1,200+ Download files", scopedSnap.items.size >= 1205)

            val startedMs = System.currentTimeMillis()
            val plan = GoalPlanner.buildLocalPlan(
                goalText = "Gather up my old \"financial Watchdog\" project files and get rid of them. No other projects.",
                scopeFolder = "Download",
                storageRoot = rootDir,
                snapshot = scopedSnap,
                index = index,
                store = store,
                selectedModel = Haiku.ClaudeModel.HAIKU,
                pendingCatalogDirs = 12L
            )
            val elapsedMs = System.currentTimeMillis() - startedMs
            assertTrue("Large-collection goal planning must complete rapidly (took ${elapsedMs}ms)", elapsedMs < 8_000L)

            val plannedPaths = plan.actions.map { it.sourcePath }.toSet()
            assertTrue("Must find path-matched Financial Watchdog file: $plannedPaths", targetPathMatched.path in plannedPaths)
            assertTrue("Must find content-indexed Financial Watchdog file: $plannedPaths", targetContentMatched.path in plannedPaths)
            assertTrue("Must find unindexed plain-text Financial Watchdog file via local fallback: $plannedPaths", targetUnindexedPlainText.path in plannedPaths)
            assertFalse("Must respect /Download scope boundary", outsideScopeWatchdog.path in plannedPaths)
            assertFalse("Must exclude unrelated CryptoTracker project", unrelatedProject1.path in plannedPaths)
            assertFalse("Must exclude unrelated SmartThings APK", unrelatedProject2.path in plannedPaths)
            assertTrue(
                "All heuristic DELETE actions must remain unchecked by default for safety",
                plan.actions.filter { it.actionType == GoalPlanStore.ActionType.DELETE }.all { !it.included }
            )
            assertTrue(
                "Coverage summary must report incomplete catalog & partial index clearly: ${plan.coverageSummary}",
                plan.coverageSummary.contains("folder scan still running (12 pending)") &&
                    plan.coverageSummary.contains("content index partial (801/1205 indexed)")
            )

            // Verify immediate interruptibility: pre-interrupted thread must throw InterruptedException, never stall or swallow it.
            var threwInterrupted = false
            val t = Thread {
                Thread.currentThread().interrupt()
                try {
                    GoalPlanner.buildLocalPlan(
                        goalText = "Gather up my old \"financial Watchdog\" project files and get rid of them. No other projects.",
                        scopeFolder = "Download",
                        storageRoot = rootDir,
                        snapshot = scopedSnap,
                        index = index,
                        store = store,
                        selectedModel = Haiku.ClaudeModel.HAIKU
                    )
                } catch (_: InterruptedException) {
                    threwInterrupted = true
                }
            }
            t.start()
            t.join(3_000L)
            assertFalse("Interrupted planning thread must exit promptly", t.isAlive)
            assertTrue("GoalPlanner.buildLocalPlan must propagate InterruptedException", threwInterrupted)
        } finally {
            index.dispose()
        }
    }

    @Test
    @Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
    fun safeBatchFolderOperationsAndCatalogSync() {
        val fA1 = writeFile("Download/BatchA/sub/a1.txt", "alpha-one")
        val fA2 = writeFile("Download/BatchA/a2.txt", "alpha-two")
        val fB1 = writeFile("Download/BatchB/b1.txt", "beta-one")
        val fProtected = writeFile("Android/data/com.other/keep.txt", "protected")
        val destDir = File(rootDir, "Download/MovedHere").apply { mkdirs() }
        assertTrue(destDir.isDirectory)

        // 1. Deduplication removes nested child folders and nested files already covered by parent folder.
        val (dedupedFolders, dedupedFiles) = FileActions.dedupeSelection(
            folders = listOf("Download/BatchA/sub", "Download/BatchA", "Download/BatchB"),
            items = listOf(fA1, fA2, fProtected)
        )
        assertEquals(listOf("Download/BatchA", "Download/BatchB"), dedupedFolders)
        assertEquals(listOf(fProtected.path), dedupedFiles.map { it.path })

        // 2. Inspect folder counts nested files and bytes accurately.
        val inspectedA = FileActions.inspectFolder(rootDir, "Download/BatchA")
        assertEquals(2, inspectedA.files.size)
        assertEquals(fA1.bytes + fA2.bytes, inspectedA.totalBytes)
        assertEquals(1, inspectedA.nestedFolders)

        // 3. Protected paths and self/descendant moves are rejected safely.
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            FileActions.deleteFolder(rootDir, "Android/data")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            FileActions.moveFolder(rootDir, "Download/BatchA", "Download/BatchA/sub")
        }

        // 4. Move folder + verify no-overwrite collision guard.
        val moveRes = FileActions.moveFolder(rootDir, "Download/BatchA", "Download/MovedHere")
        assertEquals("Download/MovedHere/BatchA", moveRes.destinationPath)
        assertFalse(File(rootDir, "Download/BatchA").exists())
        assertTrue(File(rootDir, "Download/MovedHere/BatchA/sub/a1.txt").isFile)

        // Recreate BatchA and verify moving into Download/MovedHere refuses to overwrite existing BatchA.
        writeFile("Download/BatchA/conflict.txt", "do-not-overwrite")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            FileActions.moveFolder(rootDir, "Download/BatchA", "Download/MovedHere")
        }
        assertTrue("Original moved folder must remain untouched", File(rootDir, "Download/MovedHere/BatchA/sub/a1.txt").isFile)

        // 5. Rename folder safely via StorageToolkit.renameFolder.
        val renamed = StorageToolkit.renameFolder(rootDir, "Download/MovedHere/BatchA", "BatchRenamed")
        assertEquals("Download/MovedHere/BatchRenamed", renamed)
        assertTrue(File(rootDir, "Download/MovedHere/BatchRenamed/sub/a1.txt").isFile)

        // 6. Delete folder removes regular files & subdirs cleanly, while skipping symlinks without following them.
        val outsideTarget = writeFile("Documents/symlink_target_keep.txt", "must-stay-intact")
        val linkPath = File(rootDir, "Download/BatchB/escape_link.txt").toPath()
        java.nio.file.Files.createSymbolicLink(linkPath, outsideTarget.file.toPath())
        val delWithLink = FileActions.deleteFolder(rootDir, "Download/BatchB")
        assertEquals("Regular file inside BatchB must be deleted", 1, delWithLink.deletedFiles)
        assertTrue("Symlink must be reported skipped", delWithLink.skipped.any { it.contains("Symbolic link") })
        assertTrue("Symlink target outside BatchB must NEVER be deleted", outsideTarget.file.isFile)
        assertFalse("Regular file inside BatchB is gone", fB1.file.exists())

        // Clean folder without symlinks is deleted completely.
        val cleanDel = FileActions.deleteFolder(rootDir, "Download/BatchA")
        assertEquals(1, cleanDel.deletedFiles)
        assertFalse(File(rootDir, "Download/BatchA").exists())

        // 7. Catalog & GoalPlanStore folder mutations stay consistent.
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        val envRoot = android.os.Environment.getExternalStorageDirectory().canonicalFile.apply { mkdirs() }
        val catSample = File(envRoot, "Download/BatchCatTest/sub/file.txt").apply {
            parentFile?.mkdirs()
            writeText("catalog-folder-test")
        }
        val catalogDb = "cat-test-${UUID.randomUUID()}.db"
        val catalog = FileCatalog(context, catalogDb)
        try {
            catalog.requestRefresh()
            catalog.populate({}, {})
            assertTrue(catalog.snapshot(Recovery.SearchScope("Download/BatchCatTest", true)).items.isNotEmpty())
            catalog.recordFolderMoved("Download/BatchCatTest", "Download/BatchMovedCat")
            assertTrue(catalog.snapshot(Recovery.SearchScope("Download/BatchCatTest", true)).items.isEmpty())
            assertTrue(catalog.snapshot(Recovery.SearchScope("Download/BatchMovedCat", true)).items.isNotEmpty())
            catalog.recordFolderDeleted("Download/BatchMovedCat")
            assertTrue(catalog.snapshot(Recovery.SearchScope("Download/BatchMovedCat", true)).items.isEmpty())
        } finally {
            catalog.close()
            context.deleteDatabase(catalogDb)
            catSample.parentFile?.parentFile?.deleteRecursively()
        }

        store.saveIntel(
            listOf(
                GoalPlanStore.FileIntel(
                    path = "Download/FolderX/doc.txt",
                    bytes = 10,
                    modified = 100,
                    category = "Documents",
                    topic = "Test",
                    projectTag = "proj",
                    summary = "sum",
                    excerpt = "exc",
                    evidenceSource = "test",
                    uncertainty = "",
                    confidence = GoalPlanStore.Confidence.HIGH,
                    modelUsed = "local",
                    updatedAt = 1L
                )
            )
        )
        store.recordFolderMutation("Download/FolderX", "Download/FolderY")
        val movedItem = Recovery.Item(File(rootDir, "Download/FolderY/doc.txt"), "Download/FolderY/doc.txt", 10, 100)
        assertEquals("proj", store.getIntelForItems(listOf(movedItem))[movedItem.path]?.projectTag)
        store.recordFolderMutation("Download/FolderY", null)
        assertTrue(store.getIntelForItems(listOf(movedItem)).isEmpty())
    }

    @Test
    fun folderDeletionValidatesConfirmedInventoryAndProtectsUnreviewedFiles() {
        val f1 = writeFile("Download/SafeFolder/doc1.txt", "reviewed-content-1")
        val f2 = writeFile("Download/SafeFolder/doc2.txt", "reviewed-content-2")
        val inspection = FileActions.inspectFolder(rootDir, "Download/SafeFolder", includeDigests = true)
        assertEquals(2, inspection.files.size)

        // A surprise file is added after inspection
        val surprise = writeFile("Download/SafeFolder/surprise.txt", "unreviewed-new-file")

        // Deleting with confirmed inventory must protect the unreviewed file
        val delRes = FileActions.deleteFolder(rootDir, "Download/SafeFolder", expectedFiles = inspection.files, expectedDigests = inspection.digests)
        assertEquals(2, delRes.deletedFiles)
        assertTrue(delRes.skipped.any { it.contains("File was added or unverified after review; skipped to protect data") })
        assertTrue("Unreviewed file must remain intact", surprise.file.isFile)
        assertFalse("Reviewed f1 was deleted", f1.file.exists())
        assertFalse("Reviewed f2 was deleted", f2.file.exists())
        assertTrue("Parent folder must remain intact when unreviewed children survive", File(rootDir, "Download/SafeFolder").isDirectory)

        // Now test modified file protection
        val fMod = writeFile("Download/SafeFolderMod/doc.txt", "initial-content")
        val inspMod = FileActions.inspectFolder(rootDir, "Download/SafeFolderMod", includeDigests = true)
        // Modify content & size after review
        File(rootDir, "Download/SafeFolderMod/doc.txt").writeText("modified-longer-content-after-review")
        val delMod = FileActions.deleteFolder(rootDir, "Download/SafeFolderMod", expectedFiles = inspMod.files, expectedDigests = inspMod.digests)
        assertEquals(0, delMod.deletedFiles)
        assertTrue(delMod.skipped.any { it.contains("File changed after review; skipped to protect data") })
        assertTrue("Modified file must remain intact", fMod.file.isFile)
        assertTrue("Folder must remain intact", File(rootDir, "Download/SafeFolderMod").isDirectory)

        // Test same-length replacement with restored timestamp (must survive)
        val fRep = writeFile("Download/SafeFolderRep/doc.txt", "reviewed-length-20")
        val origTimestamp = fRep.file.lastModified()
        val inspRep = FileActions.inspectFolder(rootDir, "Download/SafeFolderRep", includeDigests = true)
        assertEquals(1, inspRep.files.size)
        assertTrue("Inspection must compute digest", inspRep.digests.containsKey("Download/SafeFolderRep/doc.txt"))

        // Replace content with different same-length content and restore timestamp
        val repFile = File(rootDir, "Download/SafeFolderRep/doc.txt")
        repFile.writeText("replaced-length-20")
        repFile.setLastModified(origTimestamp)
        assertEquals("Same byte count", 18L, repFile.length())
        assertEquals("Same timestamp", origTimestamp, repFile.lastModified())

        // 1. Live second inspection must detect the digest change
        val liveRep = FileActions.inspectFolder(rootDir, "Download/SafeFolderRep", includeDigests = true)
        org.junit.Assert.assertNotEquals("Digests must differ despite same size & modified", inspRep.digests, liveRep.digests)

        // 2. Final check in deleteFolder with expectedDigests must reject deletion and protect the file
        val delRep = FileActions.deleteFolder(
            rootDir,
            "Download/SafeFolderRep",
            expectedFiles = inspRep.files,
            expectedDigests = inspRep.digests
        )
        assertEquals("Replacement must not be deleted", 0, delRep.deletedFiles)
        assertTrue(delRep.skipped.any { it.contains("File changed or unreadable after review; skipped to protect data") })
        assertTrue("Replacement file must survive on disk", repFile.isFile)
        assertEquals("replaced-length-20", repFile.readText())
        assertTrue("Folder must remain intact", File(rootDir, "Download/SafeFolderRep").isDirectory)
    }

    @Test
    fun unreadableOrMissingDigestProtectsFileFromFolderDeletion() {
        // 1. Unreadable file during digest inspection is excluded from confirmed files and survives deletion
        val good = writeFile("Download/UnreadableMix/good.txt", "readable-ok")
        val bad = writeFile("Download/UnreadableMix/bad.txt", "cannot-read-bytes")
        val realDigestOfGood = FileActions.digest(good.file)
        FileActions.digestHookForTest = { file ->
            if (file.name == "bad.txt") throw java.io.IOException("Permission denied")
            realDigestOfGood
        }
        try {
            val insp = FileActions.inspectFolder(rootDir, "Download/UnreadableMix", includeDigests = true)
            assertEquals(listOf(good.path), insp.files.map { it.path })
            assertEquals(good.bytes, insp.totalBytes)
            assertTrue("Digest map must omit unreadable file", insp.digests.containsKey(good.path) && !insp.digests.containsKey(bad.path))
            assertTrue("Skipped list must report unreadable file", insp.skipped.any { it.contains("bad.txt") })

            val res = FileActions.deleteFolder(rootDir, "Download/UnreadableMix", expectedFiles = insp.files, expectedDigests = insp.digests)
            assertEquals("Only verified readable file may be deleted", 1, res.deletedFiles)
            assertFalse("Verified file was deleted", good.file.exists())
            assertTrue("Unreadable file MUST remain intact on disk", bad.file.isFile)
            assertTrue("Parent folder MUST remain intact when unreadable file survives", File(rootDir, "Download/UnreadableMix").isDirectory)

            // Also verify folder with ONLY an unreadable file leaves the file and directory intact
            val onlyBad = writeFile("Download/OnlyUnreadable/bad.txt", "still-unreadable")
            val inspOnlyBad = FileActions.inspectFolder(rootDir, "Download/OnlyUnreadable", includeDigests = true)
            assertTrue(inspOnlyBad.files.isEmpty())
            assertTrue(inspOnlyBad.digests.isEmpty())
            assertTrue(inspOnlyBad.skipped.any { it.contains("bad.txt") })
            val resOnlyBad = FileActions.deleteFolder(rootDir, "Download/OnlyUnreadable", expectedFiles = inspOnlyBad.files, expectedDigests = inspOnlyBad.digests)
            assertEquals(0, resOnlyBad.deletedFiles)
            assertTrue("Unreadable file must survive on disk", onlyBad.file.isFile)
            assertTrue("Parent folder must survive on disk", File(rootDir, "Download/OnlyUnreadable").isDirectory)
        } finally {
            FileActions.digestHookForTest = null
        }

        // 2. Missing digest in expectedDigests refuses deletion even if expectedFiles includes the item
        val missingDigestFile = writeFile("Download/MissingDigestDir/secret.txt", "keep-me-safe")
        val manualInsp = FileActions.FolderInspection(
            path = "Download/MissingDigestDir",
            files = listOf(missingDigestFile),
            totalBytes = missingDigestFile.bytes,
            nestedFolders = 0,
            skipped = emptyList(),
            digests = emptyMap()
        )
        val resMissing = FileActions.deleteFolder(
            rootDir,
            "Download/MissingDigestDir",
            expectedFiles = manualInsp.files,
            expectedDigests = manualInsp.digests
        )
        assertEquals("File with missing digest must NOT be deleted", 0, resMissing.deletedFiles)
        assertTrue(resMissing.skipped.any { it.contains("Missing confirmation digest") })
        assertTrue("File must survive on disk", missingDigestFile.file.isFile)
        assertTrue("Folder must survive on disk", File(rootDir, "Download/MissingDigestDir").isDirectory)

        // 3. File becomes unreadable after review: deleteFolder refuses to remove its directory entry
        val laterBad = writeFile("Download/LaterUnreadable/doc.txt", "was-readable")
        val inspLater = FileActions.inspectFolder(rootDir, "Download/LaterUnreadable", includeDigests = true)
        assertEquals(1, inspLater.files.size)
        FileActions.digestHookForTest = { throw java.io.IOException("EACCES") }
        try {
            val resLater = FileActions.deleteFolder(
                rootDir,
                "Download/LaterUnreadable",
                expectedFiles = inspLater.files,
                expectedDigests = inspLater.digests
            )
            assertEquals("File that became unreadable must NOT be deleted", 0, resLater.deletedFiles)
            assertTrue(resLater.skipped.any { it.contains("File changed or unreadable after review") })
            assertTrue("File must remain intact on disk", laterBad.file.isFile)
            assertTrue("Folder must remain intact on disk", File(rootDir, "Download/LaterUnreadable").isDirectory)
        } finally {
            FileActions.digestHookForTest = null
        }
    }

    @Test
    fun metadataOnlyInspectionSkipsHashingForMoveAndUpload() {
        val vid1 = writeFile("Download/VideoFolder/clip1.mp4", "video-bytes-1")
        val vid2 = writeFile("Download/VideoFolder/sub/clip2.mp4", "video-bytes-22")
        var digestInvocations = 0
        FileActions.digestHookForTest = {
            digestInvocations++
            throw AssertionError("Metadata-only inspectFolder must never read or hash file bytes")
        }
        try {
            val info = FileActions.inspectFolder(rootDir, "Download/VideoFolder")
            assertEquals(0, digestInvocations)
            assertEquals(2, info.files.size)
            assertEquals(vid1.bytes + vid2.bytes, info.totalBytes)
            assertEquals(1, info.nestedFolders)
            assertTrue("Metadata-only inspection must not populate digests", info.digests.isEmpty())
        } finally {
            FileActions.digestHookForTest = null
        }
    }

    @Test
    fun partialFolderDeletionRetainsMetadataAndIntelligenceForSurvivingFiles() {
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        val envRoot = android.os.Environment.getExternalStorageDirectory().canonicalFile.apply { mkdirs() }
        val folder = File(envRoot, "Download/PartialBatch").apply { mkdirs() }
        val fDel = File(folder, "del.txt").apply { writeText("to-delete") }
        val fKeep = File(folder, "keep.txt").apply { writeText("to-keep") }

        val catalogDb = "cat-partial-${UUID.randomUUID()}.db"
        val catalog = FileCatalog(context, catalogDb)
        try {
            catalog.requestRefresh()
            catalog.populate({}, {})
            val itemDel = Recovery.Item(fDel, "Download/PartialBatch/del.txt", fDel.length(), fDel.lastModified())
            val itemKeep = Recovery.Item(fKeep, "Download/PartialBatch/keep.txt", fKeep.length(), fKeep.lastModified())

            store.saveIntel(
                listOf(
                    GoalPlanStore.FileIntel(
                        path = itemDel.path,
                        bytes = itemDel.bytes,
                        modified = itemDel.modified,
                        category = "Temp",
                        topic = "DeleteMe",
                        projectTag = "del",
                        summary = "del",
                        excerpt = "del",
                        evidenceSource = "test",
                        uncertainty = "",
                        confidence = GoalPlanStore.Confidence.HIGH,
                        modelUsed = "local",
                        updatedAt = 1L
                    ),
                    GoalPlanStore.FileIntel(
                        path = itemKeep.path,
                        bytes = itemKeep.bytes,
                        modified = itemKeep.modified,
                        category = "Keep",
                        topic = "KeepMe",
                        projectTag = "keep",
                        summary = "keep",
                        excerpt = "keep",
                        evidenceSource = "test",
                        uncertainty = "",
                        confidence = GoalPlanStore.Confidence.HIGH,
                        modelUsed = "local",
                        updatedAt = 1L
                    )
                )
            )

            // Simulate partial delete where del.txt is deleted, but keep.txt was skipped
            val insp = FileActions.FolderInspection(
                "Download/PartialBatch",
                listOf(itemDel),
                itemDel.bytes,
                0,
                emptyList(),
                digests = mapOf(itemDel.path to FileActions.digest(fDel))
            )
            val delRes = FileActions.deleteFolder(envRoot, "Download/PartialBatch", expectedFiles = insp.files, expectedDigests = insp.digests)
            assertEquals(1, delRes.deletedFiles)
            assertTrue("keep.txt must be skipped and survive", fKeep.isFile)
            assertFalse("del.txt was deleted", fDel.exists())
            assertTrue("Folder still exists on disk", folder.isDirectory)

            // Reconcile successful removals individually (not purging the whole folder)
            val folderDeleted = !folder.exists()
            assertFalse(folderDeleted)
            delRes.deletedChanges.forEach { change ->
                catalog.recordChange(change)
                store.recordFileMutation(change)
            }

            // Deleted file metadata is purged
            val delIntel = store.getIntelForItems(listOf(itemDel))
            assertTrue("Deleted file intel must be removed", delIntel.isEmpty())

            // Surviving file metadata and intelligence MUST remain intact
            val keepIntel = store.getIntelForItems(listOf(itemKeep))
            assertEquals("keep", keepIntel[itemKeep.path]?.projectTag)
            assertTrue(
                "Surviving file must remain in catalog",
                catalog.snapshot(Recovery.SearchScope("Download/PartialBatch", true)).items.any { it.path == itemKeep.path }
            )
        } finally {
            catalog.close()
            context.deleteDatabase(catalogDb)
            folder.deleteRecursively()
        }
    }

    @Test
    fun stoppedFolderDeletionPreservesAccumulatedChangesAndScans() {
        // 1. Pre-interrupted thread returns safe result without throwing
        writeFile("Download/StopBatch/file1.txt", "content-1")
        writeFile("Download/StopBatch/file2.txt", "content-2")

        Thread.currentThread().interrupt()
        try {
            val res = FileActions.deleteFolder(rootDir, "Download/StopBatch")
            assertTrue("Should report operation stopped", res.skipped.any { it.contains("Operation stopped") })
            assertTrue("Thread should remain interrupted", Thread.currentThread().isInterrupted)
            assertEquals("No files deleted when stopped before starting", 0, res.deletedFiles)
        } finally {
            Thread.interrupted() // Clear interrupt flag
        }

        // 2. Interrupted mid-operation preserves already deleted files in result
        val f1 = writeFile("Download/StopBatch2/fileA.txt", "content-A")
        val f2 = writeFile("Download/StopBatch2/fileB.txt", "content-B")
        try {
            val res = FileActions.deleteFolder(rootDir, "Download/StopBatch2") { count ->
                if (count == 1) Thread.currentThread().interrupt()
            }
            assertEquals(1, res.deletedFiles)
            assertEquals(1, res.deletedChanges.size)
            assertTrue("Should report operation stopped", res.skipped.any { it.contains("Operation stopped") })
            assertTrue("Thread must remain interrupted", Thread.currentThread().isInterrupted)
            assertFalse("First file was deleted", f1.file.exists())
            assertTrue("Second file survived", f2.file.exists())
            assertTrue("Parent directory must remain intact when children survive", File(rootDir, "Download/StopBatch2").isDirectory)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun sqlSearchPrefilterPreservesNonAsciiMatchesAndLargeTokenSets() {
        val fCyrillic = writeFile("Download/отчет_проект.txt", "ПРОЕКТ НАЛОГИ И ОТЧЕТЫ")
        val fMulti = writeFile("Download/multitoken.txt", "alpha beta gamma delta epsilon zeta eta theta iota kappa")

        val index = Index(context)
        try {
            val db = index.writableDatabase
            val sharedRootKey = "shared:${rootDir.canonicalFile.absolutePath}"
            db.beginTransactionNonExclusive()
            try {
                // 1. Cyrillic item
                val cvCyrillic = android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", fCyrillic.path)
                    put("name", fCyrillic.file.name)
                    put("path", fCyrillic.path)
                    put("mime", "text/plain")
                    put("size", fCyrillic.bytes)
                    put("modified", fCyrillic.modified)
                    put("state", "indexed")
                    put("detail", "ok")
                    put("model", "test-model")
                }
                db.insert("files", null, cvCyrillic)
                db.insert("chunks", null, android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", fCyrillic.path)
                    put("part", "page 1")
                    put("body", "ПРОЕКТ НАЛОГИ И ОТЧЕТЫ")
                })

                // 2. Item with 10 words
                val cvMulti = android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", fMulti.path)
                    put("name", fMulti.file.name)
                    put("path", fMulti.path)
                    put("mime", "text/plain")
                    put("size", fMulti.bytes)
                    put("modified", fMulti.modified)
                    put("state", "indexed")
                    put("detail", "ok")
                    put("model", "test-model")
                }
                db.insert("files", null, cvMulti)
                db.insert("chunks", null, android.content.ContentValues().apply {
                    put("root", sharedRootKey)
                    put("id", fMulti.path)
                    put("part", "page 1")
                    put("body", "alpha beta gamma delta epsilon zeta eta theta iota kappa")
                })
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            // Test 1: Lowercase Cyrillic query matches uppercase body (bypassing SQLite ASCII-only LIKE)
            val (hitsCyrillic, _) = index.sharedSearch(rootDir, "проект")
            assertTrue("Non-ASCII Cyrillic match must be found", hitsCyrillic.any { it.path == "Download/отчет_проект.txt" })

            val (hitsCyrillicUpper, _) = index.sharedSearch(rootDir, "ПРОЕКТ")
            assertTrue("Uppercase Cyrillic query must match", hitsCyrillicUpper.any { it.path == "Download/отчет_проект.txt" })

            // Test 2: Query with 10 tokens where only the 9th token matches
            val (hits10Token, _) = index.sharedSearch(rootDir, "apple banana cherry date elderberry fig grape honeydew iota kumquat")
            assertTrue("10-token query matching 9th token 'iota' must be found", hits10Token.any { it.path == "Download/multitoken.txt" })
        } finally {
            index.close()
            context.deleteDatabase("index.db")
        }
    }

    @Test
    fun capitalizedProjectNameIsTheSubjectNotTheWordsAroundIt() {
        // Cory's real goal found nothing: "many" and friends were glued into the project name.
        val intent = GoalPlanner.parseIntent("Find ONLY my many old Financial Watchdog project folders and get rid of them")
        assertEquals(listOf("Financial Watchdog"), intent.namedSubjects)
        fun item(path: String) = Recovery.Item(java.io.File("/tmp/$path"), path, 10, 1)
        assertTrue(GoalPlanner.permitsScope(intent, item("Documents/Financial Watchdog v2/report.pdf")))
        assertTrue(GoalPlanner.permitsScope(intent, item("Projects/FinancialWatchdog/notes.txt")))
        assertTrue(GoalPlanner.permitsScope(intent, item("Code/financial_watchdog_old/main.kt")))
        assertFalse(GoalPlanner.permitsScope(intent, item("Documents/Taxes/2024.pdf")))
        assertEquals(listOf("Falcon"), GoalPlanner.parseIntent("Gather Falcon Project files into Work").namedSubjects)
        // A file kind after the name is what to look for, not part of the name.
        assertEquals(listOf("Financial Watchdog"), GoalPlanner.parseIntent("Move ONLY my Financial Watchdog Documents to Drive").namedSubjects)
        assertTrue(GoalPlanner.permitsScope(GoalPlanner.parseIntent("Move ONLY my Financial Watchdog Documents to Drive"),
            item("Projects/Financial Watchdog/report.pdf")))
        assertFalse(GoalPlanner.parseIntent("Delete ONLY Old Photos project").namedSubjects.contains("Photos"))
    }

    @Test
    fun claudeProposalForAFileEditedMidRequestCannotTouchTheNewVersion() {
        val doc = writeFile("Download/tax_statement.txt", "annual tax statement")
        doc.file.setLastModified(1_765_000_000_789L)
        // Catalog row as Android's media index stores it: whole seconds.
        val catalogItem = Recovery.Item(doc.file, doc.path, doc.file.length(), 1_765_000_000_000L)
        val snap = Recovery.Snapshot(rootDir, listOf(catalogItem), 0, 0)
        val plan = GoalPlanner.buildLocalPlan("Organize tax documents into Documents/Taxes", "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        // Local actions guard with the real file, so applying them is not refused as "changed".
        assertEquals(1_765_000_000_789L, plan.actions.single().sourceModified)

        val batch = GoalPlanner.prepareNextAiBatch(plan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET, batchSize = 1)
        val prepared = batch.batchItems.single()
        assertEquals(1_765_000_000_789L, prepared.modified)
        // The file is replaced while Claude is answering.
        doc.file.writeText("a completely different document")
        doc.file.setLastModified(1_765_000_100_000L)
        val response = Haiku.GoalPlanResponse(
            proposals = listOf(Haiku.GoalProposal("Taxes", "MOVE", "Documents/Taxes", "", "Taxes", "taxes", "Tax statement.", "", "HIGH", listOf(1))),
            summary = "", usage = "", elapsedMs = 1, model = Haiku.ClaudeModel.SONNET, inputTokens = 1, outputTokens = 1
        )
        val applied = GoalPlanner.applyAiBatch(batch, response, store)
        val action = applied.actions.first { it.sourcePath == doc.path && it.sourceBatch >= 1 }
        // The action remembers the version Claude saw, so the executor refuses the new file.
        assertEquals(prepared.bytes, action.sourceBytes)
        assertEquals(prepared.modified, action.sourceModified)
        assertFalse(action.sourceBytes == doc.file.length() && action.sourceModified == doc.file.lastModified())
    }

    @Test
    fun savedAnalysisStillMatchesACatalogRowWithRoundedTime() {
        // Saved intel and actions keep the real time; MediaStore rows keep whole seconds.
        assertTrue(sameFileVersion(10, 1_700_000_123_456, 10, 1_700_000_123_000))
        assertTrue(sameFileVersion(10, 1_700_000_123_000, 10, 1_700_000_123_456))
        assertTrue(sameFileVersion(10, 5_000, 10, 5_000))
        assertFalse("A real edit a second later is a new version", sameFileVersion(10, 1_700_000_124_456, 10, 1_700_000_123_000))
        assertFalse("Two exact times that differ are different versions", sameFileVersion(10, 1_700_000_123_456, 10, 1_700_000_123_457))
        assertFalse("Different size is a different version", sameFileVersion(11, 1_700_000_123_456, 10, 1_700_000_123_000))
    }

    @Test
    fun savedTextIsReusedOnlyForTheFileAsItIsNow() {
        val dir = java.nio.file.Files.createTempDirectory("intel").toFile()
        try {
            val f = java.io.File(dir, "notes.txt").apply { writeText("phoenix budget"); setLastModified(1_765_000_000_789L) }
            // The catalog's MediaStore row: whole seconds, and it stays like this until the next scan.
            val catalogRow = Recovery.Item(f, "Download/notes.txt", f.length(), 1_765_000_000_000L)
            store.saveIntel(listOf(GoalPlanStore.FileIntel(
                path = "Download/notes.txt", bytes = f.length(), modified = f.lastModified(),
                topic = "Phoenix", projectTag = "Phoenix", category = "Documents", summary = "", excerpt = "phoenix budget",
                evidenceSource = "test", uncertainty = "", confidence = GoalPlanStore.Confidence.HIGH, modelUsed = "local"
            )))
            assertEquals("Unchanged file reuses its saved text", "phoenix budget",
                store.getIntelForItems(listOf(catalogRow))["Download/notes.txt"]?.excerpt)

            // Same length, same second, different contents: the old text must not vouch for it.
            f.writeText("grocery list!!"); f.setLastModified(1_765_000_000_456L)
            assertEquals(catalogRow.bytes, f.length())
            assertNull("Replacement must be re-read, not judged by the old text",
                store.getIntelForItems(listOf(catalogRow))["Download/notes.txt"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun planActionsGuardWithTheFileItselfNotTheCatalogsRoundedTime() {
        val dir = java.nio.file.Files.createTempDirectory("live").toFile()
        val f = java.io.File(dir, "a.txt").apply { writeText("hello"); setLastModified(1_765_000_000_789L) }
        // As FileCatalog stores a MediaStore row: whole seconds.
        val catalog = Recovery.Item(f, "a.txt", f.length(), 1_765_000_000_000L)
        assertEquals(f.length() to f.lastModified(), GoalPlanner.liveMeta(catalog))
        val gone = Recovery.Item(java.io.File(dir, "missing.txt"), "missing.txt", 9, 1_000L)
        assertEquals(9L to 1_000L, GoalPlanner.liveMeta(gone))
        dir.deleteRecursively()
    }

    @Test
    fun aLaterBatchMuchLargerThanTheFirstDoesNotFitTheApprovedLimit() {
        fun batch(excerpt: String) = Haiku.prepareGoalPlan(
            goal = "Find old Zephyr project files",
            candidates = (1..60).map { Haiku.Candidate("Documents/zephyr_$it.txt", excerpt, 100L, 1_000L) },
            model = Haiku.ClaudeModel.SONNET
        )
        val short = batch("short")
        val long = batch("x".repeat(500))
        assertTrue("The cap is above the estimate", short.worstCaseUsd > short.costEstimate.estimatedUsd)
        assertTrue("Long excerpts make a materially larger request", long.worstCaseUsd > short.worstCaseUsd * 1.2)
        val cap = short.worstCaseUsd * 2 // what the picker shows for two batches
        val typicalSpent = Haiku.actualUsd(Haiku.ClaudeModel.SONNET, short.costEstimate.estimatedInputTokens, short.costEstimate.estimatedOutputTokens)
        assertTrue("A same-size second batch fits", Haiku.fitsBudget(cap, typicalSpent, short.worstCaseUsd))
        // The first batch used its whole allowance; the larger second one could pass the shown limit, so it is not sent.
        assertFalse("A much larger second batch waits for a new approval", Haiku.fitsBudget(cap, short.worstCaseUsd, long.worstCaseUsd))
        assertFalse("Already at the limit: nothing more is sent", Haiku.fitsBudget(cap, cap, 0.0001))
    }

    @Test
    fun wordsAroundTheAskAreNotSearchedAsTheProjectName() {
        // "don't", "just" and "individual" used to be search words, so the content search pulled
        // nearly every saved text on a big phone and a rebuild took about a minute.
        val intent = GoalPlanner.parseIntent("Find all of my old Phoenix Ledger project folders, don't show all individual files, just the folders")
        assertEquals(setOf("phoenix", "ledger"), intent.keywords)
        assertEquals(listOf("Phoenix Ledger"), intent.namedSubjects)
    }

    @Test
    fun aProjectNameTypedWithUnderscoreOrCamelCaseStillFindsIndexedText() {
        // The saved-text search must split the name like the final matcher, or "Phoenix_Ledger"
        // demands that literal token and misses a document that says "Phoenix Ledger".
        val target = writeFile("Download/scans/scan_0412.bin", "binary-placeholder")
        val filler = (0 until 900).map { i ->
            val f = File(rootDir, "Download/bulk_${i % 20}/item_$i.dat").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, (i and 0xFF).toByte())) }
            Recovery.Item(f, "Download/bulk_${i % 20}/item_$i.dat", f.length(), f.lastModified())
        }
        val index = Index(context)
        try {
            val db = index.writableDatabase
            val rootKey = "shared:${rootDir.canonicalFile.absolutePath}"
            fun indexed(item: Recovery.Item, body: String) {
                db.insert("files", null, android.content.ContentValues().apply {
                    put("root", rootKey); put("id", item.path); put("name", item.file.name); put("path", item.path)
                    put("mime", "application/octet-stream"); put("size", item.bytes); put("modified", item.modified)
                    put("state", "indexed"); put("detail", "ok"); put("model", "test-model")
                })
                db.insert("chunks", null, android.content.ContentValues().apply {
                    put("root", rootKey); put("id", item.path); put("part", "page 1"); put("body", body)
                })
            }
            indexed(target, "Phoenix Ledger quarterly summary and closing notes")
            filler.forEach { indexed(it, "Routine cache payload ${it.file.name} unrelated archive data") }
            // Put the document last so the 800-file excerpt sample cannot reach it: only the search can.
            val scanned = Recovery.scan(rootDir)
            val snap = scanned.copy(items = scanned.items.sortedBy { it.path == target.path })
            for (goal in listOf("Find my \"Phoenix_Ledger\" files", "Find my \"PhoenixLedger\" files")) {
                val plan = GoalPlanner.buildLocalPlan(goal, "", rootDir, snap, index, store, Haiku.ClaudeModel.HAIKU)
                assertTrue("$goal: ${plan.actions.map { it.sourcePath }}", plan.actions.any { it.sourcePath == target.path })
            }
        } finally {
            index.close()
        }
    }

    @Test
    fun aGoalAskingForFoldersIsToldApartFromFilesAcrossFolders() {
        fun folders(goal: String) = GoalPlanner.parseIntent(goal).wantsFolders
        assertTrue(folders("Find all of my old Phoenix Ledger project folders, don't show all individual files, just the folders"))
        assertTrue(folders("Delete my old Phoenix Ledger folders"))
        assertTrue(folders("Show the Phoenix Ledger directories"))
        assertFalse(folders("Organize tax, invoice, and receipt documents across folders"))
        assertFalse(folders("Find exact duplicate copies across folders"))
        assertFalse(folders("Gather Phoenix Ledger files into the folders I use"))
        assertFalse(folders("Find Phoenix Ledger files in my folders"))
        assertFalse(folders("Find my old Phoenix Ledger project files"))
        // A named place is not a request for folders.
        assertFalse(folders("Find Phoenix Ledger files in the Work folder"))
        assertFalse(folders("Move my tax receipts to the Taxes folder"))
        assertFalse(folders("Delete old screenshots from my WhatsApp folder"))
        assertFalse(folders("Delete old screenshots from my WhatsApp folders"))
        assertFalse(folders("Find my old Phoenix Ledger project files in the Download folder"))
        assertFalse(folders("Delete screenshots in all my folders"))
        assertFalse(folders("Move tax receipts from all my folders into Taxes"))
        assertFalse(folders("Delete old receipts in all of my folders"))
        assertFalse(folders("Delete the photos in my Camera and Screenshots folders"))
        assertFalse(folders("Move my notes to the project folder"))
        assertTrue(folders("Delete the Phoenix Ledger project folder"))
        assertFalse(folders("Delete screenshots from my Camera, WhatsApp and Telegram folders"))
        assertFalse(folders("Delete old photos in my Camera, Screenshots, and Telegram folders"))
        assertTrue(folders("I want to see all my Phoenix Ledger project folders"))
        assertTrue(folders("I'd like to see my old Phoenix Ledger project folders"))
        assertTrue(folders("Delete my old Phoenix Ledger folders except backups"))
        // Typed on a phone: curly apostrophe.
        assertTrue(folders("Find my Phoenix Ledger project folders, don\u2019t show the files"))
        assertTrue(folders("Phoenix Ledger: just the folders please"))
    }

    @Test
    fun aParentFullOfOtherProjectsIsNeverOfferedWhole() {
        // Documents/Projects holds the project folder, one loose note about it, and many unrelated projects.
        (1..20).forEach { writeFile("Documents/Projects/Phoenix Ledger/part$it.txt", "p$it") }
        writeFile("Documents/Projects/notes/phoenix-ledger-todo.txt", "todo")
        (1..15).forEach { writeFile("Documents/Projects/notes/other$it.txt", "misc $it") }
        (1..60).forEach { writeFile("Documents/Projects/other${it % 6}/f$it.txt", "x$it") }
        val plan = GoalPlanner.buildLocalPlan("Find my old Phoenix Ledger project folders", "", rootDir,
            Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        assertEquals(listOf("Documents/Projects/Phoenix Ledger"), plan.actions.map { it.sourcePath })
        assertEquals(20, plan.actions.single().folderFiles)
        // The note's own folder is one match in one file: too thin to call it the project's, so it is loose.
        assertTrue(plan.aiSummary, plan.aiSummary.startsWith("1 more matching file sits loose"))
    }

    @Test
    fun aFolderHoldingFilesTheGoalExcludesIsHeldBack() {
        writeFile("Download/Phoenix Ledger/keep/backup.zip", "zip")
        writeFile("Download/Phoenix Ledger/notes.txt", "n")
        writeFile("Download/Phoenix Ledger/old/Phoenix Ledger v1/a.txt", "a")
        writeFile("Download/phoenix-ledger-v2/plan.txt", "v2")
        val plan = GoalPlanner.buildLocalPlan("Delete my old Phoenix Ledger folders except backups", "Download", rootDir,
            Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        // The folder with a backup inside is not offered whole; its clean matching subfolder and the other one are.
        assertEquals(setOf("Download/Phoenix Ledger/old/Phoenix Ledger v1", "Download/phoenix-ledger-v2"),
            plan.actions.map { it.sourcePath }.toSet())
        assertTrue(plan.aiSummary, plan.aiSummary.contains("held back"))
    }

    @Test
    fun aBackupThatArrivesAfterPlanningStillStopsTheWholeFolder() {
        writeFile("Download/Phoenix Ledger/notes.txt", "n")
        val goal = "Delete my old Phoenix Ledger folders except backups"
        val plan = GoalPlanner.buildLocalPlan(goal, "Download", rootDir, Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        assertEquals(listOf("Download/Phoenix Ledger"), plan.actions.map { it.sourcePath })
        // The backup syncs in after the plan was built, before Delete is tapped.
        writeFile("Download/Phoenix Ledger/backup.zip", "zip")
        // What the folder hand-off checks: the folder's live contents, against the plan's goal.
        val live = FileActions.inspectFolder(rootDir, "Download/Phoenix Ledger", includeDigests = true)
        assertEquals("Download/Phoenix Ledger/backup.zip", GoalPlanner.firstExcludedFile(plan.goalText, live.files)?.path)
        // Without exclusions in the goal, nothing is held back.
        assertNull(GoalPlanner.firstExcludedFile("Delete my old Phoenix Ledger folders", live.files))
    }

    @Test
    fun aFolderThatChangedAfterReviewIsNotMovedAsReviewed() {
        writeFile("Download/Phoenix Ledger/notes.txt", "n")
        val reviewed = FileActions.inspectFolder(rootDir, "Download/Phoenix Ledger")
        assertTrue(FileActions.sameInventory(reviewed, FileActions.inspectFolder(rootDir, "Download/Phoenix Ledger")))
        // A big file finishes syncing in while the Move dialog is open.
        writeFile("Download/Phoenix Ledger/clip.mp4", "video")
        assertFalse(FileActions.sameInventory(reviewed, FileActions.inspectFolder(rootDir, "Download/Phoenix Ledger")))
    }

    @Test
    fun aNamedFolderAndAContentFolderBesideItNeverOverlap() {
        writeFile("Download/archive/Phoenix Ledger/a.txt", "a")
        writeFile("Download/archive/misc/b.txt", "Phoenix Ledger budget")
        val plan = GoalPlanner.buildLocalPlan("Find my Phoenix Ledger project folders", "Download", rootDir,
            Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        val paths = plan.actions.map { it.sourcePath }
        assertFalse("$paths", "Download/archive" in paths)
        assertTrue("$paths", "Download/archive/Phoenix Ledger" in paths)
        assertTrue("No row inside another: $paths", paths.none { p -> paths.any { q -> q != p && p.startsWith("$q/") } })
    }

    @Test
    fun claudeBatchesAreNotStartedOnAFolderPlan() {
        writeFile("Download/Phoenix Ledger/a.txt", "a")
        val snap = Recovery.scan(rootDir)
        val plan = GoalPlanner.buildLocalPlan("Find my Phoenix Ledger project folders", "", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU)
        assertTrue(plan.isFolderPlan)
        val err = runCatching { GoalPlanner.prepareNextAiBatch(plan.id, rootDir, snap, null, store, Haiku.ClaudeModel.SONNET) }.exceptionOrNull()
        assertTrue("$err", err is IllegalArgumentException)
        assertFalse(store.getPlan(plan.id)!!.actions.first().copy(included = true).isActionable)
    }

    @Test
    fun folderGoalListsWholeProjectFoldersNotTheFilesInside() {
        // Folder named for the project, with a nested folder that is part of it.
        val a1 = writeFile("Download/Phoenix Ledger/README.md", "readme")
        val a2 = writeFile("Download/Phoenix Ledger/src/app.kt", "fun main() {}")
        val a3 = writeFile("Download/Phoenix Ledger/src/phoenix-ledger-old/notes.txt", "old notes")
        // Another spelling of the name.
        val b1 = writeFile("Download/phoenix-ledger-v2/plan.txt", "v2 plan")
        // A folder named differently whose files are about the project.
        val c1 = writeFile("Download/pl-app/one.txt", "Phoenix Ledger budget notes")
        val c2 = writeFile("Download/pl-app/two.txt", "More Phoenix Ledger alerts")
        writeFile("Download/pl-app/three.txt", "unrelated")
        // A matching file loose in Download, and unrelated or out-of-scope folders.
        writeFile("Download/Phoenix-Ledger-plan.md", "plan")
        writeFile("Download/Other/todo.txt", "groceries")
        writeFile("Documents/Phoenix Ledger/spec.txt", "Phoenix Ledger spec outside scope")
        val snap = Recovery.scan(rootDir)

        val plan = GoalPlanner.buildLocalPlan(
            "Find all of my old Phoenix Ledger project folders, don't show all individual files, just the folders",
            "Download", rootDir, snap, null, store, Haiku.ClaudeModel.HAIKU
        )
        assertTrue(plan.isFolderPlan)
        val byPath = plan.actions.associateBy { it.sourcePath }
        assertEquals(setOf("Download/Phoenix Ledger", "Download/phoenix-ledger-v2", "Download/pl-app"), byPath.keys)
        val a = byPath.getValue("Download/Phoenix Ledger")
        assertEquals(3, a.folderFiles)
        assertEquals(a1.bytes + a2.bytes + a3.bytes, a.sourceBytes)
        assertEquals(GoalPlanStore.Confidence.HIGH, a.confidence)
        assertEquals(b1.bytes, byPath.getValue("Download/phoenix-ledger-v2").sourceBytes)
        val c = byPath.getValue("Download/pl-app")
        assertEquals(3, c.folderFiles)
        assertEquals(GoalPlanStore.Confidence.MEDIUM, c.confidence)
        assertTrue(c.evidence, c.evidence.startsWith("2 of 3 files"))
        assertTrue(c1.bytes + c2.bytes < c.sourceBytes)
        // Nothing is picked for you, and no row runs through the file executor.
        assertTrue(plan.actions.all { !it.included && it.actionType == GoalPlanStore.ActionType.REVIEW_ONLY && !it.isActionable })
        assertTrue(plan.aiSummary, plan.aiSummary.startsWith("1 more matching file sits loose"))
        assertEquals(0, plan.batchCount)

        // Saved and read back as folders.
        val saved = store.getPlan(plan.id)!!
        assertTrue(saved.isFolderPlan)
        assertEquals(3, saved.actions.first { it.sourcePath == "Download/Phoenix Ledger" }.folderFiles)

        // Even when picked, the plan executor leaves folder rows alone; they go to the reviewed folder flow.
        saved.actions.forEach { store.updateAction(it.copy(included = true)) }
        val report = GoalPlanExecutor.executeApproved(rootDir, plan.id, store)
        assertEquals(0, report.moved + report.deleted + report.renamed + report.failed)
        assertTrue(File(rootDir, "Download/Phoenix Ledger/README.md").exists())
    }

    @Test
    fun movingOrDeletingAFoundFolderMarksItsRowDone() {
        writeFile("Download/Phoenix Ledger/a.txt", "a")
        writeFile("Download/phoenix-ledger-v2/b.txt", "b")
        val plan = GoalPlanner.buildLocalPlan("Delete my old Phoenix Ledger folders", "Download", rootDir,
            Recovery.scan(rootDir), null, store, Haiku.ClaudeModel.HAIKU)
        assertEquals(2, plan.actions.size)
        store.recordFolderMutation("Download/Phoenix Ledger", "Documents/Archive/Phoenix Ledger")
        store.recordFolderMutation("Download", null) // a parent deleted in Files covers the folder inside it
        val after = store.getPlan(plan.id)!!.actions.associateBy { it.sourcePath }
        val moved = after.getValue("Download/Phoenix Ledger")
        assertEquals(GoalPlanStore.ExecStatus.DONE, moved.execStatus)
        assertEquals("Documents/Archive/Phoenix Ledger", moved.execResultPath)
        val deleted = after.getValue("Download/phoenix-ledger-v2")
        assertEquals(GoalPlanStore.ExecStatus.DONE, deleted.execStatus)
        assertEquals("", deleted.execResultPath)
        assertFalse(deleted.included)
    }

    @Test
    fun folderSearchStaysFastAtPhoneScale() {
        // ~245k files, phone scale: 40 top folders x 50 project folders x 4 subfolders x 30 files.
        val items = ArrayList<Recovery.Item>(245_000)
        for (top in 0 until 40) for (proj in 0 until 50) for (sub in 0 until 4) for (f in 0 until 30) {
            val projName = if (top == 3 && proj < 6) "Phoenix Ledger $proj" else "project-$proj"
            val path = "Download/area$top/$projName/sub$sub/file$f.txt"
            items.add(Recovery.Item(File(rootDir, path), path, 1000L, 1_700_000_000_000L + f))
        }
        val intent = GoalPlanner.parseIntent("Find my old Phoenix Ledger project folders")
        val started = System.nanoTime()
        val found = GoalPlanner.findFolders(intent, "", items, emptySet())
        val ms = (System.nanoTime() - started) / 1_000_000
        println("folderSearch ${items.size} files: ${ms} ms, ${found.folders.size} folders")
        assertEquals(6, found.folders.size)
        assertTrue(found.folders.all { it.files == 120 && it.nameMatch })
        assertTrue("Took $ms ms", ms < 15_000)
    }
}
