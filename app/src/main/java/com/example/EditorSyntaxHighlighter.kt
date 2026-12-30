package com.example

import android.os.Bundle
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.SimpleAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.StyleReceiver
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.format.Formatter
import io.github.rosemoe.sora.lang.styling.MappedSpans
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import java.util.regex.Pattern

enum class EditorSyntax {
    XML,
    SMALI,
    JAVA,
    JSON,
    PROPERTIES,
    PLAIN
}

/**
 * Lightweight Sora-Editor syntax highlighter + Light/Dark color schemes matched to
 * the app's Technical Teal & Warm Amber palette.
 */
object EditorSyntaxHighlighter {

    fun createColorScheme(isDark: Boolean): EditorColorScheme {
        return EditorColorScheme().apply {
            if (isDark) {
                setColor(EditorColorScheme.WHOLE_BACKGROUND, 0xFF000000.toInt())
                setColor(EditorColorScheme.CURRENT_LINE, 0xFF0F181D.toInt())
                setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, 0xFF05080A.toInt())
                setColor(EditorColorScheme.LINE_NUMBER, 0xFF5D727C.toInt())
                setColor(EditorColorScheme.LINE_NUMBER_CURRENT, 0xFF6DD3E3.toInt())
                setColor(EditorColorScheme.LINE_DIVIDER, 0xFF1A242A.toInt())
                setColor(EditorColorScheme.TEXT_NORMAL, 0xFFE2E9EC.toInt())
                setColor(EditorColorScheme.SELECTION_INSERT, 0xFF6DD3E3.toInt())
                setColor(EditorColorScheme.SELECTION_HANDLE, 0xFF6DD3E3.toInt())
                setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, 0xFF1D4E59.toInt())
                setColor(EditorColorScheme.KEYWORD, 0xFF6DD3E3.toInt())
                setColor(EditorColorScheme.OPERATOR, 0xFFFBBF24.toInt())
                setColor(EditorColorScheme.LITERAL, 0xFF34D399.toInt())
                setColor(EditorColorScheme.COMMENT, 0xFF6E8591.toInt())
                setColor(EditorColorScheme.IDENTIFIER_NAME, 0xFFA7C8FF.toInt())
                setColor(EditorColorScheme.ATTRIBUTE_NAME, 0xFF2DD4BF.toInt())
                setColor(EditorColorScheme.ATTRIBUTE_VALUE, 0xFF6EE7B7.toInt())
                setColor(EditorColorScheme.HTML_TAG, 0xFFFB923C.toInt())
                setColor(EditorColorScheme.FUNCTION_NAME, 0xFFC4B5FD.toInt())
            } else {
                setColor(EditorColorScheme.WHOLE_BACKGROUND, 0xFFFFFFFF.toInt())
                setColor(EditorColorScheme.CURRENT_LINE, 0xFFEFF6F8.toInt())
                setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, 0xFFF4F7F9.toInt())
                setColor(EditorColorScheme.LINE_NUMBER, 0xFF7B8E97.toInt())
                setColor(EditorColorScheme.LINE_NUMBER_CURRENT, 0xFF0F6B7A.toInt())
                setColor(EditorColorScheme.LINE_DIVIDER, 0xFFDCE4E9.toInt())
                setColor(EditorColorScheme.TEXT_NORMAL, 0xFF141C20.toInt())
                setColor(EditorColorScheme.SELECTION_INSERT, 0xFF0F6B7A.toInt())
                setColor(EditorColorScheme.SELECTION_HANDLE, 0xFF0F6B7A.toInt())
                setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, 0xFFCBEFF4.toInt())
                setColor(EditorColorScheme.KEYWORD, 0xFF0F6B7A.toInt())
                setColor(EditorColorScheme.OPERATOR, 0xFFB45309.toInt())
                setColor(EditorColorScheme.LITERAL, 0xFF047857.toInt())
                setColor(EditorColorScheme.COMMENT, 0xFF64748B.toInt())
                setColor(EditorColorScheme.IDENTIFIER_NAME, 0xFF1D4ED8.toInt())
                setColor(EditorColorScheme.ATTRIBUTE_NAME, 0xFF0D9488.toInt())
                setColor(EditorColorScheme.ATTRIBUTE_VALUE, 0xFF059669.toInt())
                setColor(EditorColorScheme.HTML_TAG, 0xFFC2410C.toInt())
                setColor(EditorColorScheme.FUNCTION_NAME, 0xFF6D28D9.toInt())
            }
        }
    }

    fun createLanguage(syntax: EditorSyntax): Language {
        return when (syntax) {
            EditorSyntax.PLAIN -> EmptyLanguage()
            else -> RegexHighlightLanguage(syntax)
        }
    }

    private class RegexHighlightLanguage(private val syntax: EditorSyntax) : Language {
        private val analyzer = RegexAnalyzeManager(syntax)

        override fun getAnalyzeManager(): AnalyzeManager = analyzer

        override fun getInterruptionLevel(): Int = Language.INTERRUPTION_LEVEL_STRONG

        override fun requireAutoComplete(
            content: ContentReference,
            position: CharPosition,
            publisher: CompletionPublisher,
            extraArguments: Bundle
        ) = Unit

        override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int = 0

        override fun useTab(): Boolean = false

        override fun getFormatter(): Formatter = EmptyLanguage.EmptyFormatter.INSTANCE

        override fun getSymbolPairs(): io.github.rosemoe.sora.widget.SymbolPairMatch =
            io.github.rosemoe.sora.widget.SymbolPairMatch.DefaultSymbolPairs()

        override fun getNewlineHandlers(): Array<io.github.rosemoe.sora.lang.smartEnter.NewlineHandler>? = null

        override fun destroy() {
            analyzer.destroy()
        }
    }

    private class RegexAnalyzeManager(private val syntax: EditorSyntax) : SimpleAnalyzeManager<Unit>() {

        private val rules: List<Pair<Pattern, Int>> = when (syntax) {
            EditorSyntax.XML -> listOf(
                Pattern.compile("<!--.*?-->", Pattern.DOTALL) to EditorColorScheme.COMMENT,
                Pattern.compile("<\\?.*?\\?>") to EditorColorScheme.KEYWORD,
                Pattern.compile("</?[a-zA-Z0-9_.:-]+|/?\\s*>") to EditorColorScheme.HTML_TAG,
                Pattern.compile("\\b[a-zA-Z0-9_.:-]+(?==)") to EditorColorScheme.ATTRIBUTE_NAME,
                Pattern.compile("\"[^\"]*\"") to EditorColorScheme.ATTRIBUTE_VALUE
            )
            EditorSyntax.SMALI -> listOf(
                Pattern.compile("#.*") to EditorColorScheme.COMMENT,
                Pattern.compile("\"(\\\\.|[^\"\\\\])*\"") to EditorColorScheme.LITERAL,
                Pattern.compile("\\.(class|super|source|implements|field|end field|method|end method|locals|registers|param|end param|annotation|end annotation|line|prologue|return|packed-switch|sparse-switch|array-data|end array-data)\\b") to EditorColorScheme.KEYWORD,
                Pattern.compile("\\b(public|private|protected|static|final|abstract|synthetic|constructor|bridge|varargs|native|volatile|transient|interface|enum|annotation)\\b") to EditorColorScheme.ATTRIBUTE_NAME,
                Pattern.compile("\\b[vp][0-9]+\\b") to EditorColorScheme.OPERATOR,
                Pattern.compile("L[a-zA-Z0-9_/$-]+;") to EditorColorScheme.IDENTIFIER_NAME,
                Pattern.compile("\\b-?0x[0-9a-fA-F]+\\b|\\b-?[0-9]+\\b") to EditorColorScheme.FUNCTION_NAME
            )
            EditorSyntax.JSON -> listOf(
                Pattern.compile("\"(\\\\.|[^\"\\\\])*\"(?=\\s*:)") to EditorColorScheme.ATTRIBUTE_NAME,
                Pattern.compile("\"(\\\\.|[^\"\\\\])*\"") to EditorColorScheme.ATTRIBUTE_VALUE,
                Pattern.compile("\\b(true|false|null)\\b") to EditorColorScheme.KEYWORD,
                Pattern.compile("-?\\b[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?\\b") to EditorColorScheme.OPERATOR
            )
            EditorSyntax.JAVA -> listOf(
                Pattern.compile("//.*|/\\*.*?\\*/") to EditorColorScheme.COMMENT,
                Pattern.compile("\"(\\\\.|[^\"\\\\])*\"|'[^']*'") to EditorColorScheme.LITERAL,
                Pattern.compile("@[a-zA-Z0-9_]+") to EditorColorScheme.OPERATOR,
                Pattern.compile("\\b(package|import|public|private|protected|static|final|abstract|class|interface|enum|extends|implements|new|return|if|else|for|while|do|switch|case|default|break|continue|try|catch|finally|throw|throws|void|boolean|byte|short|int|long|float|double|char|true|false|null|this|super|instanceof|synchronized|volatile|transient|native)\\b") to EditorColorScheme.KEYWORD,
                Pattern.compile("\\b[0-9]+(\\.[0-9]+)?[lLfFdD]?\\b") to EditorColorScheme.FUNCTION_NAME
            )
            EditorSyntax.PROPERTIES -> listOf(
                Pattern.compile("^[#!].*", Pattern.MULTILINE) to EditorColorScheme.COMMENT,
                Pattern.compile("^[^=:\\s]+", Pattern.MULTILINE) to EditorColorScheme.ATTRIBUTE_NAME,
                Pattern.compile("=.*") to EditorColorScheme.ATTRIBUTE_VALUE
            )
            EditorSyntax.PLAIN -> emptyList()
        }

        override fun analyze(content: StringBuilder, delegate: Delegate<Unit>): Styles {
            val styles = Styles()
            val spans = MappedSpans.Builder()
            val text = content.toString()
            if (text.isEmpty() || rules.isEmpty()) {
                styles.spans = spans.build()
                return styles
            }

            // Cap highlighting length for extremely huge files to keep scrolling silky smooth
            val lines = text.split('\n')
            val maxLinesToStyle = minOf(lines.size, 8000)

            for (lineIndex in 0 until maxLinesToStyle) {
                if (delegate.isCancelled) break
                val line = lines[lineIndex]
                if (line.isEmpty()) continue

                val lineColors = IntArray(line.length) { EditorColorScheme.TEXT_NORMAL }
                for ((pattern, colorId) in rules) {
                    val matcher = pattern.matcher(line)
                    while (matcher.find()) {
                        val s = matcher.start().coerceIn(0, line.length)
                        val e = matcher.end().coerceIn(s, line.length)
                        for (idx in s until e) {
                            if (lineColors[idx] == EditorColorScheme.TEXT_NORMAL) {
                                lineColors[idx] = colorId
                            }
                        }
                    }
                }

                var col = 0
                while (col < line.length) {
                    val color = lineColors[col]
                    val startCol = col
                    while (col < line.length && lineColors[col] == color) col++
                    spans.addIfNeeded(lineIndex, startCol, TextStyle.makeStyle(color))
                }
            }

            styles.spans = spans.build()
            return styles
        }

        override fun setReceiver(receiver: StyleReceiver?) {
            super.setReceiver(receiver)
        }
    }
}
