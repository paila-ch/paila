package io.paila.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FactListFormatterTest {

    @Test
    fun `rows puts pending first while preserving incoming order and drops blank text`() {
        val items = listOf(
            FactListFormatter.Row("a1", "Approved one", pending = false),
            FactListFormatter.Row("p1", "Pending one", pending = true),
            FactListFormatter.Row("blank1", "   ", pending = false),
            FactListFormatter.Row("a2", "Approved two", pending = false),
            FactListFormatter.Row("blank2", "", pending = true),
            FactListFormatter.Row("p2", "Pending two", pending = true)
        )

        val formatted = FactListFormatter.rows(items)
        assertEquals(listOf("p1", "p2", "a1", "a2"), formatted.map { it.id })
    }

    @Test
    fun `signature changes on content, status, or busyIds changes and ignores blank rows`() {
        val base = listOf(
            FactListFormatter.Row("mem_1", "Likes tea", pending = false),
            FactListFormatter.Row("mem_2", "Lives in Bern", pending = true)
        )
        val sigBase = FactListFormatter.signature(base, emptySet())
        val sigWithBlank = FactListFormatter.signature(
            base + FactListFormatter.Row("mem_3", "  ", pending = true),
            emptySet()
        )
        assertEquals(sigBase, sigWithBlank)

        val sigBusy = FactListFormatter.signature(base, setOf("mem_1"))
        assertNotEquals(sigBase, sigBusy)

        val sigTextChanged = FactListFormatter.signature(
            listOf(
                FactListFormatter.Row("mem_1", "Likes coffee", pending = false),
                FactListFormatter.Row("mem_2", "Lives in Bern", pending = true)
            ),
            emptySet()
        )
        assertNotEquals(sigBase, sigTextChanged)

        val sigStatusChanged = FactListFormatter.signature(
            listOf(
                FactListFormatter.Row("mem_1", "Likes tea", pending = false),
                FactListFormatter.Row("mem_2", "Lives in Bern", pending = false)
            ),
            emptySet()
        )
        assertNotEquals(sigBase, sigStatusChanged)
    }
}
