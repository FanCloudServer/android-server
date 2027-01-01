package com.fancloud.androidserver.plugins.clipboard

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Translucent zero-animation proxy Activity to satisfy Android 10+ window focus
 * requirements for clipboard read/write when triggered from QS Tile or Notification actions.
 * Also handles Android Share Menu (ACTION_SEND text/plain).
 */
class ClipboardProxyActivity : Activity() {

    companion object {
        const val ACTION_UPLOAD = "com.fancloud.androidserver.action.UPLOAD_CLIPBOARD"
        const val ACTION_WRITE_LOCAL = "com.fancloud.androidserver.action.WRITE_LOCAL_CLIPBOARD"
        const val ACTION_PULL_AND_COPY = "com.fancloud.androidserver.action.PULL_AND_COPY"
        const val EXTRA_TEXT = "extra_text"
    }

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Share menu doesn't require clipboard focus; upload immediately and finish
        if (intent?.action == Intent.ACTION_SEND) {
            handled = true
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            if (sharedText.isNotBlank()) {
                uploadInBackground(sharedText)
            } else {
                Toast.makeText(applicationContext, "分享内容为空", Toast.LENGTH_SHORT).show()
            }
            finishSilently()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val cm = getSystemService(ClipboardManager::class.java)
        when (intent?.action) {
            ACTION_WRITE_LOCAL -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotEmpty()) {
                    cm.setPrimaryClip(ClipData.newPlainText("AndroidServer", text))
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(applicationContext, "已写入剪贴板", Toast.LENGTH_SHORT).show()
                    }
                }
                finishSilently()
            }

            ACTION_PULL_AND_COPY -> {
                val app = application as AndroidServerApp
                val appCtx = applicationContext
                AppRuntime.appScope.launch {
                    val res = SyncClipboardClient.fetchLatest(app.configStore.current)
                    withContext(Dispatchers.Main) {
                        res.onSuccess { p ->
                            if (p.type == "Text" && p.clipboard.isNotEmpty()) {
                                cm.setPrimaryClip(ClipData.newPlainText("AndroidServer", p.clipboard))
                                Toast.makeText(appCtx, "已拉取并复制最新文本", Toast.LENGTH_SHORT).show()
                            }
                        }.onFailure { err ->
                            Toast.makeText(appCtx, "拉取失败: ${err.message}", Toast.LENGTH_SHORT).show()
                        }
                        finishSilently()
                    }
                }
            }

            ACTION_UPLOAD -> {
                val clipText = cm.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(this)
                    ?.toString()
                    .orEmpty()

                if (clipText.isBlank()) {
                    Toast.makeText(applicationContext, "剪贴板为空或暂不支持", Toast.LENGTH_SHORT).show()
                } else {
                    uploadInBackground(clipText)
                }
                finishSilently()
            }

            else -> finishSilently()
        }
    }

    private fun uploadInBackground(text: String) {
        val app = application as AndroidServerApp
        val appCtx = applicationContext
        AppRuntime.appScope.launch {
            val res = SyncClipboardClient.uploadText(app.configStore.current, text)
            withContext(Dispatchers.Main) {
                val msg = if (res.isSuccess) "剪贴板已同步到电脑" else "同步失败: ${res.exceptionOrNull()?.message}"
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
