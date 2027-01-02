package io.paila.bridge.ui

object FactListFormatter {
    data class Row(val id: String, val text: String, val pending: Boolean)

    fun rows(items: List<Row>): List<Row> {
        val nonBlank = items.filter { it.text.isNotBlank() }
        val pending = nonBlank.filter { it.pending }
        val approved = nonBlank.filter { !it.pending }
        return pending + approved
    }

    fun signature(items: List<Row>, busyIds: Set<String>): String {
        val ordered = rows(items)
        return buildString {
            ordered.forEach { row ->
                append(row.id).append(':')
                append(if (row.pending) 'P' else 'A').append(':')
                append(if (row.id in busyIds) 'B' else 'I').append(':')
                append(row.text).append('|')
            }
        }
    }
}
