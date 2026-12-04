package org.koitharu.kotatsu.parsers

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.site.en.orderAtsuPages

class DecemberSourceRepairsTest {
    @Test fun numericPageOrderOnlyChangesForCompleteUnambiguousFilenames() {
        val pages = JSONArray("""[{"image":"/2.webp"},{"image":"/0.webp"},{"image":"/1.webp?v=2"}]""")
        assertEquals(listOf("/0.webp", "/1.webp?v=2", "/2.webp"), orderAtsuPages(pages).map { it.getString("image") })
    }
    @Test fun hashedGappedAndRepeatedPageNamesKeepServerOrder() {
        for (names in listOf(listOf("b", "a"), listOf("0", "3"), listOf("0", "0"), listOf("4", "3"))) {
            val pages = JSONArray(names.map { mapOf("image" to "/$it.webp") })
            assertEquals(names.map { "/$it.webp" }, orderAtsuPages(pages).map { it.getString("image") })
        }
    }
}
