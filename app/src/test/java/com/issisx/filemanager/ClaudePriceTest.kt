package com.issisx.filemanager

import org.junit.Assert.assertEquals
import org.junit.Test

/** Prices checked against Anthropic's published list (platform.claude.com pricing page, Dec 16 2026). */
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
}
