package com.hornstudio.diskinfer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// A small dependency-free Markdown renderer for the chat bubbles. It covers the
// subset local models actually emit (headings, lists, fenced code, quotes,
// tables, bold/italic/inline code/strike/links). LaTeX is *not* rendered: $...$
// is shown as readable text (the user explicitly asked for no WebView).
private sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Bullets(val items: List<String>) : MdBlock
    data class Ordered(val items: List<String>) : MdBlock
    data class Code(val code: String, val lang: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Table(val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
    data object Space : MdBlock
}

private val headingPattern = Regex("^#{1,6}\\s+.*")
private val rulePattern = Regex("^(-{3,}|\\*{3,}|_{3,})$")
private val orderedItemPattern = Regex("^\\d+[.)]\\s+.*")
private val orderedPrefixPattern = Regex("^\\d+[.)]\\s+")
private val separatorPattern = Regex("^:?-{2,}:?$")

private fun parseMarkdown(source: String): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val blocks = ArrayList<MdBlock>()
    var i = 0
    fun flushParagraph(buf: List<String>) {
        val text = buf.joinToString("\n").trim()
        if (text.isNotEmpty()) blocks.add(MdBlock.Paragraph(text))
    }

    while (i < lines.size) {
        val raw = lines[i]
        val line = raw.trimEnd()
        val trimmed = line.trim()
        when {
            trimmed.isEmpty() -> {
                blocks.add(MdBlock.Space)
                i++
            }
            trimmed.startsWith("```") -> {
                val lang = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    code.append(lines[i]).append('\n')
                    i++
                }
                i++ // closing fence
                blocks.add(MdBlock.Code(code.toString().trimEnd('\n'), lang))
            }
            trimmed.matches(headingPattern) -> {
                val level = trimmed.takeWhile { it == '#' }.length
                blocks.add(MdBlock.Heading(level, trimmed.dropWhile { it == '#' }.trim()))
                i++
            }
            trimmed.matches(rulePattern) -> {
                blocks.add(MdBlock.Rule)
                i++
            }
            trimmed.startsWith(">") -> {
                val quoteLines = ArrayList<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().removePrefix(">").trim())
                    i++
                }
                blocks.add(MdBlock.Quote(quoteLines.joinToString("\n")))
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                val items = ArrayList<String>()
                while (i < lines.size) {
                    val t = lines[i].trim()
                    if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ")) {
                        items.add(t.substring(2).trim())
                        i++
                    } else if (t.isNotEmpty() && items.isNotEmpty() && (lines[i].startsWith("  ") || lines[i].startsWith("\t"))) {
                        items[items.size - 1] += " " + t
                        i++
                    } else {
                        break
                    }
                }
                blocks.add(MdBlock.Bullets(items))
            }
            trimmed.matches(orderedItemPattern) -> {
                val items = ArrayList<String>()
                while (i < lines.size) {
                    val t = lines[i].trim()
                    if (t.matches(orderedItemPattern)) {
                        items.add(t.replaceFirst(orderedPrefixPattern, ""))
                        i++
                    } else {
                        break
                    }
                }
                blocks.add(MdBlock.Ordered(items))
            }
            trimmed.startsWith("|") -> {
                val rows = ArrayList<List<String>>()
                while (i < lines.size && lines[i].trim().startsWith("|")) {
                    val cells = lines[i].trim().trim('|').split('|').map { it.trim() }
                    val isSeparator = cells.all { it.matches(separatorPattern) }
                    if (!isSeparator) rows.add(cells)
                    i++
                }
                blocks.add(MdBlock.Table(rows))
            }
            else -> {
                val buf = ArrayList<String>()
                while (i < lines.size) {
                    val t = lines[i].trim()
                    if (t.isEmpty() || t.startsWith("```") || t.startsWith("|") ||
                        t.matches(headingPattern) || t.startsWith(">") ||
                        t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ") ||
                        t.matches(orderedItemPattern)
                    ) {
                        break
                    }
                    buf.add(lines[i])
                    i++
                }
                flushParagraph(buf)
            }
        }
    }
    // collapse runs of Space blocks
    val out = ArrayList<MdBlock>()
    for (b in blocks) {
        if (b is MdBlock.Space && (out.isEmpty() || out.last() is MdBlock.Space)) continue
        out.add(b)
    }
    return out
}

private fun inlineAnnotated(
    text: String,
    baseColor: Color,
    linkColor: Color,
    codeBg: Color,
    emphasized: Boolean = false,
    italic: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    fun pushSegment(s: String) {
        if (s.isEmpty()) return
        var style = SpanStyle()
        if (emphasized) style = style.copy(fontWeight = FontWeight.Bold)
        if (italic) style = style.copy(fontStyle = FontStyle.Italic)
        pushStyle(style.copy(color = baseColor))
        append(s)
        pop()
    }

    while (i < text.length) {
        val rest = text.substring(i)
        when {
            rest.startsWith("**") || rest.startsWith("__") -> {
                val marker = rest.substring(0, 2)
                val end = text.indexOf(marker, i + 2)
                if (end > i + 2) {
                    val inner = text.substring(i + 2, end)
                    append(
                        inlineAnnotated(
                            inner, baseColor, linkColor, codeBg,
                            emphasized = true, italic = italic,
                        )
                    )
                    i = end + 2
                } else {
                    pushSegment(rest.substring(0, 1)); i++
                }
            }
            rest.startsWith("~~") -> {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    pushStyle(SpanStyle(color = baseColor, textDecoration = TextDecoration.LineThrough))
                    append(text.substring(i + 2, end))
                    pop()
                    i = end + 2
                } else {
                    pushSegment(rest.substring(0, 1)); i++
                }
            }
            rest.startsWith("`") -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    pushStyle(SpanStyle(color = baseColor, fontFamily = FontFamily.Monospace, background = codeBg))
                    append(text.substring(i + 1, end))
                    pop()
                    i = end + 1
                } else {
                    pushSegment("`"); i++
                }
            }
            rest.startsWith("*") || rest.startsWith("_") -> {
                val marker = rest.substring(0, 1)
                val end = text.indexOf(marker, i + 1)
                if (end > i + 1) {
                    append(
                        inlineAnnotated(
                            text.substring(i + 1, end), baseColor, linkColor, codeBg,
                            emphasized = emphasized, italic = true,
                        )
                    )
                    i = end + 1
                } else {
                    pushSegment(marker); i++
                }
            }
            rest.startsWith("[") -> {
                val close = text.indexOf(']', i)
                if (close > i && close + 1 < text.length && text[close + 1] == '(') {
                    val endUrl = text.indexOf(')', close + 2)
                    if (endUrl > close + 2) {
                        val label = text.substring(i + 1, close)
                        pushStyle(
                            SpanStyle(
                                color = linkColor,
                                textDecoration = TextDecoration.Underline,
                            )
                        )
                        append(label)
                        pop()
                        i = endUrl + 1
                        continue
                    }
                }
                pushSegment("["); i++
            }
            rest.startsWith("$") -> {
                // no TeX engine in a native bubble: keep the formula readable
                val end = text.indexOf('$', i + 1)
                if (end > i + 1) {
                    pushStyle(
                        SpanStyle(
                            color = baseColor,
                            fontFamily = FontFamily.Monospace,
                            fontStyle = FontStyle.Italic,
                            background = codeBg,
                        )
                    )
                    append(text.substring(i + 1, end))
                    pop()
                    i = end + 1
                } else {
                    pushSegment("$"); i++
                }
            }
            else -> {
                // consume one plain run
                var j = i + 1
                while (j < text.length) {
                    val c = text[j]
                    if (c == '*' || c == '_' || c == '`' || c == '~' || c == '[' || c == '$') break
                    j++
                }
                pushSegment(text.substring(i, j))
                i = j
            }
        }
    }
}

@Composable
fun MarkdownText(
    markdown: String,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val blocks = androidx.compose.runtime.remember(markdown) { parseMarkdown(markdown) }
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    Column(modifier = modifier) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Heading -> Text(
                    text = inlineAnnotated(block.text, color, linkColor, codeBg, emphasized = true),
                    fontSize = when (block.level) {
                        1 -> fontSize * 1.35f
                        2 -> fontSize * 1.22f
                        3 -> fontSize * 1.12f
                        else -> fontSize
                    },
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    modifier = Modifier.padding(top = if (block.level <= 2) 6.dp else 3.dp, bottom = 2.dp),
                )
                is MdBlock.Paragraph -> Text(
                    text = inlineAnnotated(block.text, color, linkColor, codeBg),
                    fontSize = fontSize,
                    color = color,
                    lineHeight = fontSize * 1.45f,
                )
                is MdBlock.Bullets -> Column {
                    for (item in block.items) {
                        Row(Modifier.padding(vertical = 1.dp)) {
                            Text("•", fontSize = fontSize, color = color, modifier = Modifier.padding(end = 6.dp))
                            Text(
                                text = inlineAnnotated(item, color, linkColor, codeBg),
                                fontSize = fontSize,
                                color = color,
                                lineHeight = fontSize * 1.4f,
                            )
                        }
                    }
                }
                is MdBlock.Ordered -> Column {
                    block.items.forEachIndexed { index, item ->
                        Row(Modifier.padding(vertical = 1.dp)) {
                            Text(
                                "${index + 1}.",
                                fontSize = fontSize,
                                color = color,
                                modifier = Modifier.widthIn(min = 18.dp).padding(end = 4.dp),
                            )
                            Text(
                                text = inlineAnnotated(item, color, linkColor, codeBg),
                                fontSize = fontSize,
                                color = color,
                                lineHeight = fontSize * 1.4f,
                            )
                        }
                    }
                }
                is MdBlock.Code -> Surface(
                    color = codeBg,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                ) {
                    Text(
                        text = block.code,
                        fontSize = (fontSize.value * 0.88f).sp,
                        color = color,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = fontSize * 1.3f,
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                        softWrap = false,
                    )
                }
                is MdBlock.Quote -> Row(Modifier.padding(vertical = 3.dp)) {
                    Box(
                        Modifier
                            .width(3.dp)
                            .height(IntrinsicHeightPlaceholder)
                            .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp))
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = inlineAnnotated(block.text, color, linkColor, codeBg, italic = true),
                        fontSize = fontSize,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = fontSize * 1.4f,
                    )
                }
                is MdBlock.Table -> Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    block.rows.forEachIndexed { index, row ->
                        Row(Modifier.fillMaxWidth()) {
                            row.forEach { cell ->
                                Text(
                                    text = inlineAnnotated(cell, color, linkColor, codeBg, emphasized = index == 0),
                                    fontSize = (fontSize.value * 0.9f).sp,
                                    color = color,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = 3.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (index == 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                MdBlock.Rule -> HorizontalDivider(
                    modifier = Modifier.padding(vertical = 6.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                MdBlock.Space -> Spacer(Modifier.height(6.dp))
            }
        }
    }
}

private val IntrinsicHeightPlaceholder = 40.dp
