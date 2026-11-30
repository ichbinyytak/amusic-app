package com.amusic.app.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.amusic.app.R
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 服务器地址配置弹窗（带严格 URL 规范化校验与恢复默认支持）
 */
object ServerConfigDialog {

    fun normalizeAndValidateServerUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            return null
        }
        val lower = trimmed.lowercase()
        val withScheme = when {
            lower.startsWith("http://") -> "http://" + trimmed.substring(7)
            lower.startsWith("https://") -> "https://" + trimmed.substring(8)
            trimmed.contains("://") -> return null
            else -> "http://$trimmed"
        }
        val parsed = withScheme.toHttpUrlOrNull() ?: return null
        if (parsed.host.isBlank()) return null
        return withScheme.trimEnd('/')
    }

    fun show(
        context: Context,
        currentUrl: String,
        onUrlUpdated: (newUrl: String) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val padHorizontal = (20 * density).toInt()
        val padVertical = (12 * density).toInt()
        val defaultUrl = context.getString(R.string.default_server_url)

        val input = EditText(context).apply {
            setText(currentUrl)
            setSelection(currentUrl.length)
            hint = "http://192.168.x.x:8088 或 https://域名"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(padHorizontal, padVertical, padHorizontal, padVertical)
        }

        val container = FrameLayout(context).apply {
            setPadding(padHorizontal, (8 * density).toInt(), padHorizontal, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("设置 Amusic 服务器地址")
            .setView(container)
            .setPositiveButton("保存并刷新", null)
            .setNeutralButton("恢复默认", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val validated = normalizeAndValidateServerUrl(input.text.toString())
                if (validated == null) {
                    input.error = "请输入合法的 http:// 或 https:// 服务器地址"
                } else {
                    dialog.dismiss()
                    onUrlUpdated(validated)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                input.error = null
                input.setText(defaultUrl)
                input.setSelection(defaultUrl.length)
            }
        }
        dialog.show()
    }
}
