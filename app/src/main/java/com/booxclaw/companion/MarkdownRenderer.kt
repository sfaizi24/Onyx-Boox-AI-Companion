package com.booxclaw.companion

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spanned
import android.text.SpannableStringBuilder
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin

object MarkdownRenderer {

    private var markwon: Markwon? = null

    fun init(context: Context) {
        val density = context.resources.displayMetrics.density

        markwon = Markwon.builder(context)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(context))
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureTheme(builder: MarkwonTheme.Builder) {
                    builder
                        // Code spans
                        .codeTextColor(Color.BLACK)
                        .codeBackgroundColor(Color.WHITE)
                        .codeTypeface(Typeface.MONOSPACE)
                        .codeTextSize((14 * density).toInt())
                        // Code blocks
                        .codeBlockTextColor(Color.BLACK)
                        .codeBlockBackgroundColor(Color.WHITE)
                        .codeBlockTypeface(Typeface.MONOSPACE)
                        .codeBlockMargin((8 * density).toInt())
                        .codeBlockTextSize((14 * density).toInt())
                        // Headings
                        .headingBreakColor(Color.BLACK)
                        .headingTextSizeMultipliers(
                            floatArrayOf(1.6f, 1.4f, 1.2f, 1.1f, 1.0f, 1.0f)
                        )
                        // Block quotes
                        .blockQuoteColor(Color.BLACK)
                        .blockQuoteWidth((3 * density).toInt())
                        .blockMargin((16 * density).toInt())
                        // Lists
                        .listItemColor(Color.BLACK)
                        .bulletWidth((4 * density).toInt())
                        // Links — black + underlined, not blue
                        .linkColor(Color.BLACK)
                        // Thematic break
                        .thematicBreakColor(Color.BLACK)
                }
            })
            .build()
    }

    fun setMarkdown(textView: TextView, text: String) {
        val m = markwon
        if (m != null) {
            m.setMarkdown(textView, text)
        } else {
            textView.text = text
        }
    }

    fun toMarkdown(text: String): Spanned {
        return markwon?.toMarkdown(text)
            ?: SpannableStringBuilder(text)
    }
}
