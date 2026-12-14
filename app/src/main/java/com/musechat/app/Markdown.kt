package com.musechat.app

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * Deliberately small Markdown renderer for the in-app document
 * viewer: headings, bold/italic, inline + fenced code, lists,
 * blockquotes, rules, links (shown as their text). Anything else
 * renders as plain text. Not a full CommonMark implementation.
 */
object Markdown {

    fun render(source: String, codeBg: Int, muted: Int): CharSequence {
        val out = SpannableStringBuilder()
        var inFence = false
        val lines = source.replace("\r\n", "\n").split("\n")
        for ((index, raw) in lines.withIndex()) {
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                continue
            }
            if (index > 0 && out.isNotEmpty()) out.append("\n")
            when {
                inFence -> appendStyled(out, line, codeBg, mono = true)
                line.isBlank() -> Unit
                line.matches(Regex("""\s*(-{3,}|\*{3,}|_{3,})\s*""")) ->
                    appendStyled(out, "─".repeat(24), muted, color = muted)
                else -> {
                    val heading = Regex("""^(#{1,6})\s+(.*)$""").find(line)
                    val bullet = Regex("""^(\s*)[-*+]\s+(.*)$""").find(line)
                    val numbered = Regex("""^(\s*)(\d+)[.)]\s+(.*)$""").find(line)
                    val quote = Regex("""^>\s?(.*)$""").find(line)
                    when {
                        heading != null -> {
                            val level = heading.groupValues[1].length
                            val start = out.length
                            appendInline(out, heading.groupValues[2], codeBg)
                            val size = when (level) {
                                1 -> 1.45f; 2 -> 1.3f; 3 -> 1.18f; else -> 1.08f
                            }
                            out.setSpan(
                                RelativeSizeSpan(size), start, out.length,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            out.setSpan(
                                StyleSpan(Typeface.BOLD), start, out.length,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        bullet != null -> {
                            out.append("  ".repeat(bullet.groupValues[1].length / 2))
                            out.append("•  ")
                            appendInline(out, bullet.groupValues[2], codeBg)
                        }
                        numbered != null -> {
                            out.append("  ".repeat(numbered.groupValues[1].length / 2))
                            out.append("${numbered.groupValues[2]}.  ")
                            appendInline(out, numbered.groupValues[3], codeBg)
                        }
                        quote != null -> {
                            val start = out.length
                            out.append("│ ")
                            appendInline(out, quote.groupValues[1], codeBg)
                            out.setSpan(
                                ForegroundColorSpan(muted), start, out.length,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            out.setSpan(
                                StyleSpan(Typeface.ITALIC), start, out.length,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        else -> appendInline(out, line, codeBg)
                    }
                }
            }
        }
        return out
    }

    private fun appendStyled(
        out: SpannableStringBuilder,
        text: String,
        bg: Int,
        mono: Boolean = false,
        color: Int? = null,
    ) {
        val start = out.length
        out.append(text)
        if (mono) {
            out.setSpan(
                TypefaceSpan("monospace"), start, out.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            out.setSpan(
                BackgroundColorSpan(bg), start, out.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        if (color != null) {
            out.setSpan(
                ForegroundColorSpan(color), start, out.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    // Inline: `code`, **bold**, *italic*, [text](url) -> text.
    private val inlineRegex = Regex(
        """(`[^`]+`)|(\*\*[^*]+\*\*)|(__[^_]+__)|(\*[^*\n]+\*)|(_[^_\n]+_)|(\[[^\]]+\]\([^)]+\))""",
    )

    private fun appendInline(
        out: SpannableStringBuilder,
        text: String,
        codeBg: Int,
    ) {
        var pos = 0
        for (match in inlineRegex.findAll(text)) {
            if (match.range.first > pos) {
                out.append(text.substring(pos, match.range.first))
            }
            val token = match.value
            val start = out.length
            when {
                token.startsWith("`") -> {
                    out.append(token.trim('`'))
                    out.setSpan(
                        TypefaceSpan("monospace"), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    out.setSpan(
                        BackgroundColorSpan(codeBg), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                token.startsWith("**") || token.startsWith("__") -> {
                    out.append(token.drop(2).dropLast(2))
                    out.setSpan(
                        StyleSpan(Typeface.BOLD), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                token.startsWith("[") -> {
                    out.append(token.substring(1, token.indexOf(']')))
                    out.setSpan(
                        StyleSpan(Typeface.BOLD), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                else -> {
                    out.append(token.drop(1).dropLast(1))
                    out.setSpan(
                        StyleSpan(Typeface.ITALIC), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
            pos = match.range.last + 1
        }
        if (pos < text.length) out.append(text.substring(pos))
    }
}
