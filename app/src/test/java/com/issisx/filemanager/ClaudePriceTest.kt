package com.issisx.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Prices checked against Anthropic's published list (platform.claude.com pricing page, Dec 16 2026). */
@RunWith(RobolectricTestRunner::class) // the request builder uses Android's org.json
@Config(sdk = [35])
class ClaudePriceTest {
    private fun usd(model: Haiku.ClaudeModel, inTok: Int, outTok: Int) = Haiku.actualUsd(model, inTok, outTok)

    @Test
    fun publishedBaseRates() {
        assertEquals(100_000 / 1e6 * 0.10 + 100_000 / 1e6 * 0.50, usd(Haiku.ClaudeModel.HAIKU, 100_000, 100_000), 1e-12)
        assertEquals(2.00 + 10.00, usd(Haiku.ClaudeModel.SONNET, 1_000_000, 1_000_000), 1e-9)
        assertEquals(4.00 + 20.00, usd(Haiku.ClaudeModel.OPUS, 1_000_000, 1_000_000), 1e-9)
    }

    @Test
    fun haikuPromptsOver100kTokensUseTheLongPromptRate() {
        // Exactly at the threshold: base rate.
        assertEquals(100_000 / 1e6 * 0.10 + 1_000 / 1e6 * 0.50, usd(Haiku.ClaudeModel.HAIKU, 100_000, 1_000), 1e-12)
        // One token over: whole request at $0.50 in / $2.50 out.
        assertEquals(100_001 / 1e6 * 0.50 + 1_000 / 1e6 * 2.50, usd(Haiku.ClaudeModel.HAIKU, 100_001, 1_000), 1e-12)
        // Sonnet and Opus have one flat rate.
        assertEquals(500_000 / 1e6 * 2.00 + 1_000 / 1e6 * 10.00, usd(Haiku.ClaudeModel.SONNET, 500_000, 1_000), 1e-12)
    }

    @Test
    fun estimateUsesTheSameTiers() {
        val est = Haiku.estimateCost(Haiku.ClaudeModel.HAIKU, payloadChars = 800_000, estimatedOutputTokens = 2_000)
        assertEquals(200_000, est.estimatedInputTokens)
        assertEquals(200_000 / 1e6 * 0.50 + 2_000 / 1e6 * 2.50, est.estimatedUsd, 1e-12)
    }

    @Test
    fun modelChipsQuoteOneBatchNotTheMillionTokenRate() {
        val haiku = Haiku.goalBatchUsd(Haiku.ClaudeModel.HAIKU, 60)
        val sonnet = Haiku.goalBatchUsd(Haiku.ClaudeModel.SONNET, 60)
        val opus = Haiku.goalBatchUsd(Haiku.ClaudeModel.OPUS, 60)
        println("Full 60-file batch estimate: Haiku $haiku, Sonnet $sonnet, Opus $opus")
        // A full batch is cents, nowhere near Sonnet's $2.00 per million tokens.
        assertTrue("Sonnet batch $sonnet", sonnet in 0.01..0.2)
        // Same tokens at each model's rate (a batch is far below Haiku's 100,000-token long-prompt tier).
        assertEquals(20.0, sonnet / haiku, 0.01) // model names differ by a character
        assertEquals(2.0, opus / sonnet, 0.001)
        // Fewer files cost less.
        assertTrue(Haiku.goalBatchUsd(Haiku.ClaudeModel.SONNET, 10) < sonnet)
        // The chips quote a text-heavy example batch (not a ceiling): an ordinary full batch (shorter paths, no
        // earlier topics) is estimated lower by the picker's own calculation, and of the same order.
        val ordinary = Haiku.prepareGoalPlan(
            "Gather tax receipts into Documents/Taxes",
            List(60) { i -> Haiku.Candidate("Download/Scan_2026_${i + 1}.pdf", "Receipt text ".repeat(40).take(500), 1L, 1L) },
            Haiku.ClaudeModel.SONNET
        ).costEstimate.estimatedUsd
        assertTrue("ordinary $ordinary <= chip $sonnet", ordinary <= sonnet)
        assertTrue("same order of size: ordinary $ordinary vs chip $sonnet", ordinary > sonnet / 3)
    }

    @Test
    fun oneDollarFormatForChipsAndPicker() {
        assertEquals("$0.16", Haiku.usdAmount(0.1612))
        assertEquals("$0.053", Haiku.usdAmount(0.0531))
        assertEquals("<$0.001", Haiku.usdAmount(0.0004))
        assertEquals("about $0.053", Haiku.usdAbout(0.0531))
        assertEquals("under $0.001", Haiku.usdAbout(0.0004))
    }
}
