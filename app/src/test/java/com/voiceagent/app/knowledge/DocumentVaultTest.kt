package com.voiceagent.app.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentVaultTest {

    @Test
    fun chunkText_splitsLongDocumentIntoOverlappingChunks() {
        val repeated = (1..40).joinToString(" ") { idx -> "Sentence number $idx covers Kotlin coroutines and Android architecture." }
        val chunks = DocumentVault.chunkText(repeated, chunkSize = 400, overlap = 80)

        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.length <= 400 })
        // Verify overlap preserves boundary words between consecutive chunks
        val firstTail = chunks[0].takeLast(25)
        assertTrue(chunks[1].contains(firstTail.substringAfter(' ')))
    }

    @Test
    fun searchChunks_ranksRelevantDocumentAndRedactsSensitiveData() {
        val docs = listOf(
            VaultDocument(
                id = "doc-1",
                title = "Refund_Policy.pdf",
                sourceType = "pdf",
                timestamp = 1000L,
                chunks = listOf(
                    "Customers may request a full refund within 14 days of purchase. Support OTP is 491820 and PAN ABCDE1234F."
                )
            ),
            VaultDocument(
                id = "doc-2",
                title = "Grocery_List.txt",
                sourceType = "text",
                timestamp = 2000L,
                chunks = listOf(
                    "Milk, bread, coffee beans, and fresh tomatoes for weekend dinner."
                )
            )
        )

        val matches = DocumentVault.searchChunks(
            query = "what did my document say about refund policy?",
            documents = docs,
            topK = 3
        )

        assertEquals(1, matches.size)
        assertEquals("Refund_Policy.pdf", matches[0].documentTitle)
        assertTrue(matches[0].text.contains("full refund within 14 days"))
        assertFalse(matches[0].text.contains("491820"))
        assertFalse(matches[0].text.contains("ABCDE1234F"))
        assertTrue(matches[0].text.contains("[REDACTED]"))
    }

    @Test
    fun searchChunks_returnsEmptyWhenNothingMatches() {
        val docs = listOf(
            VaultDocument(
                id = "doc-2",
                title = "Grocery_List.txt",
                sourceType = "text",
                timestamp = 2000L,
                chunks = listOf("Milk, bread, coffee beans.")
            )
        )
        val matches = DocumentVault.searchChunks("quantum mechanics syllabus", docs, topK = 3)
        assertTrue(matches.isEmpty())
    }
}
