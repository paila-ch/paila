package io.paila.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrderApiClientFactsTest {

    @Test
    fun `parseFacts parses valid pending and approved facts`() {
        val json = """
            {
              "ok": true,
              "facts": [
                {
                  "id": "mem_abcdef012345",
                  "text": "Lives in Bern",
                  "status": "pending",
                  "createdAt": 1735689600000,
                  "approvedAt": null
                },
                {
                  "id": "mem_1234567890ab",
                  "text": "Prefers decaf coffee",
                  "status": "approved",
                  "createdAt": 1735603200000,
                  "approvedAt": 1735603300000
                }
              ],
              "remainingToday": 1
            }
        """.trimIndent()

        val parsed = OrderApiClient.parseFacts(json)
        assertEquals(2, parsed?.size)
        assertEquals(
            PailaFact(
                id = "mem_abcdef012345",
                text = "Lives in Bern",
                status = "pending",
                createdAtMs = 1735689600000L
            ),
            parsed?.get(0)
        )
        assertEquals(
            PailaFact(
                id = "mem_1234567890ab",
                text = "Prefers decaf coffee",
                status = "approved",
                createdAtMs = 1735603200000L
            ),
            parsed?.get(1)
        )
    }

    @Test
    fun `parseFacts handles empty, malformed, error, and incomplete items`() {
        assertEquals(emptyList<PailaFact>(), OrderApiClient.parseFacts("""{"ok":true,"facts":[]}"""))
        assertNull(OrderApiClient.parseFacts(""))
        assertNull(OrderApiClient.parseFacts("not json"))
        assertNull(OrderApiClient.parseFacts("""{"ok":false,"error":"disabled"}"""))
        assertNull(OrderApiClient.parseFacts("""{"ok":true}"""))

        val partial = OrderApiClient.parseFacts(
            """
            {
              "ok": true,
              "facts": [
                {"id": "", "text": "missing id"},
                {"id": "mem_111111111111", "text": "   "},
                {"id": "mem_222222222222", "text": "Valid fact"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(1, partial?.size)
        assertEquals("mem_222222222222", partial?.get(0)?.id)
        assertEquals("approved", partial?.get(0)?.status)
    }
}
