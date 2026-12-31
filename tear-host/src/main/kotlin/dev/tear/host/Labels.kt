package dev.tear.host

import dev.tear.host.wire.LabelWire

/** The defect a collect call outside a check raises. */
internal const val COLLECT_ONLY_IN_CHECK: String = "collect is only available in check"

private const val MAX_COLLECT_LABELS: Int = 64
private const val MAX_TAG_BYTES: Int = 1024
private const val MAX_CATEGORY_BYTES: Int = 256

/**
 * Collects the labels one check reports, keeping first-call order and deduplicating by
 * (category, tag). It is separate from events, state and commands: collecting changes nothing
 * else the trial sends.
 */
internal class LabelCollector {
    private val collected = LinkedHashMap<Pair<String, String>, LabelWire>()

    fun beginCheck() {
        collected.clear()
    }

    fun collect(tag: String, category: String = "events") {
        if (tag.isEmpty() || utf8Bytes(tag) > MAX_TAG_BYTES) {
            throw HostError.defect("collect: tag must be a non-empty string up to 1024 bytes")
        }
        if (category.isEmpty() || utf8Bytes(category) > MAX_CATEGORY_BYTES) {
            throw HostError.defect("collect: category must be a non-empty string up to 256 bytes")
        }
        val key = category to tag
        if (collected.containsKey(key)) return
        if (collected.size >= MAX_COLLECT_LABELS) {
            throw HostError.defect("collect: more than 64 labels in one check")
        }
        collected[key] = LabelWire(tag, if (category == "events") null else category)
    }

    fun labels(): List<LabelWire> = collected.values.toList()
}

internal fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size
