package com.booxclaw.companion

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

object MessageBubbleView {

    private const val BODY_TAG = "bodyText"

    fun create(context: Context, message: ChatMessage, bodySizeSp: Float = 16f): View {
        val density = context.resources.displayMetrics.density
        val dp8 = (8 * density).toInt()
        val dp4 = (4 * density).toInt()
        val dp16 = (16 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp8
            }
        }

        when (message.sender) {
            "You" -> buildUserBubble(context, container, message, density, bodySizeSp)
            "Claude" -> buildClaudeBubble(context, container, message, density, bodySizeSp)
            else -> buildSystemBubble(context, container, message, density, bodySizeSp)
        }

        return container
    }

    private fun buildUserBubble(
        context: Context,
        container: LinearLayout,
        message: ChatMessage,
        density: Float,
        bodySizeSp: Float
    ) {
        val dp8 = (8 * density).toInt()
        val dp48 = (48 * density).toInt()

        // Outer wrapper to right-align the bubble
        container.gravity = Gravity.END

        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.msg_bg_user)
            setPadding(dp8, dp8, dp8, dp8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp48 // push left edge so bubble stays right
            }
        }

        val senderLabel = TextView(context).apply {
            text = message.sender
            setTextColor(Color.WHITE)
            textSize = bodySizeSp - 2f
            setTypeface(typeface, Typeface.BOLD)
        }

        val bodyText = TextView(context).apply {
            tag = BODY_TAG
            text = message.text
            setTextColor(Color.WHITE)
            textSize = bodySizeSp
            setLineSpacing(0f, 1.3f)
        }

        bubble.addView(senderLabel)
        bubble.addView(bodyText)
        container.addView(bubble)
    }

    private fun buildClaudeBubble(
        context: Context,
        container: LinearLayout,
        message: ChatMessage,
        density: Float,
        bodySizeSp: Float
    ) {
        val dp8 = (8 * density).toInt()
        val dp4 = (4 * density).toInt()
        val dp48 = (48 * density).toInt()

        container.gravity = Gravity.START

        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.msg_bg_claude)
            setPadding(dp8 + dp4, dp8, dp8, dp8) // extra left padding for the border
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp48 // keep some right margin
            }
        }

        val senderLabel = TextView(context).apply {
            text = message.sender
            setTextColor(Color.BLACK)
            textSize = bodySizeSp - 2f
            setTypeface(typeface, Typeface.BOLD)
        }

        val bodyText = TextView(context).apply {
            tag = BODY_TAG
            setTextColor(Color.BLACK)
            textSize = bodySizeSp
            setLineSpacing(0f, 1.3f)
        }

        // Apply markdown for finalized Claude messages, plain text while streaming
        if (!message.isStreaming) {
            MarkdownRenderer.setMarkdown(bodyText, message.text)
        } else {
            bodyText.text = message.text
        }

        bubble.addView(senderLabel)
        bubble.addView(bodyText)
        container.addView(bubble)
    }

    private fun buildSystemBubble(
        context: Context,
        container: LinearLayout,
        message: ChatMessage,
        density: Float,
        bodySizeSp: Float
    ) {
        val dp4 = (4 * density).toInt()

        container.gravity = Gravity.START

        val bodyText = TextView(context).apply {
            tag = BODY_TAG
            text = "${message.sender}: ${message.text}"
            setTextColor(Color.BLACK)
            textSize = bodySizeSp - 2f
            setTypeface(typeface, Typeface.ITALIC)
            setLineSpacing(0f, 1.3f)
            setPadding(dp4, dp4, dp4, dp4)
        }

        container.addView(bodyText)
    }
}
