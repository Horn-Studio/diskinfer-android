package com.hornstudio.diskinfer

/** One request, one producer. Only materialize changed strings when the UI consumes them. */
internal class ChatStreamBuffer(private val inline: Boolean, private val showThinking: Boolean) {
    private val content = StringBuilder()
    private val reasoning = StringBuilder()
    private var split = false
    private var trimAnswer = false
    private var contentDirty = false
    private var reasoningDirty = false
    private var scheduled = false

    @Synchronized
    fun append(delta: String, isReasoning: Boolean = false): Boolean {
        if (isReasoning) {
            reasoning.append(delta)
            reasoningDirty = true
        } else {
            val start = content.length
            if (trimAnswer) {
                content.append(delta.trimStart())
                trimAnswer = content.isEmpty()
            } else content.append(delta)
            contentDirty = true
            if (inline && !split) {
                // Only a suffix of the previous chunk can be part of a new delimiter.
                for (marker in MARKERS) {
                    val pos = content.indexOf(marker, (start - marker.length + 1).coerceAtLeast(0))
                    if (pos < 0) continue
                    split = true
                    if (showThinking) {
                        reasoning.append(content.substring(0, pos).trim())
                        reasoningDirty = true
                    }
                    var end = pos + marker.length
                    while (end < content.length && content[end].isWhitespace()) end++
                    content.delete(0, end)
                    trimAnswer = content.isEmpty()
                    break
                }
            }
        }
        if (scheduled) return false
        scheduled = true
        return true
    }

    // null means unchanged; an empty string explicitly clears previously displayed text.
    @Synchronized
    fun drain(): Pair<String?, String?>? {
        if (!scheduled) return null
        scheduled = false
        val update = (if (contentDirty) content.toString() else null) to
            (if (reasoningDirty) reasoning.toString() else null)
        contentDirty = false
        reasoningDirty = false
        return update
    }

    private companion object {
        val MARKERS = arrayOf("<|end_of_thinking|>", "</think>")
    }
}
