package com.fancloud.androidserver.plugins.clipboard

import android.app.Activity
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Internal-only (android:exported="false") translucent focus proxy Activity to satisfy
 * Android 10+ window focus requirements for clipboard read/write when triggered from
 * internal QS Tile or Foreground Notification actions.
 *
 * External share intents are strictly isolated in [ClipboardShareActivity].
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
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val app = application as AndroidServerApp
        val cfg = app.configStore.current
        val cm = getSystemService(ClipboardManager::class.java)
        when (intent?.action) {
            ACTION_WRITE_LOCAL -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotEmpty()) {
                    val ok = applicationContext.writeSystemClipboardSilently(
                        text = text,
                        maskPreview = cfg.maskClipboardPreview,
                    )
                    if (ok && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(applicationContext, "已写入剪贴板", Toast.LENGTH_SHORT).show()
                    }
                }
                finishSilently()
            }

            ACTION_PULL_AND_COPY -> {
                val appCtx = applicationContext
                AppRuntime.appScope.launch {
                    val res = SyncClipboardClient.fetchLatest(cfg)
                    withContext(Dispatchers.Main) {
                        res.onSuccess { p ->
                            if (p.type == "Text" && p.clipboard.isNotEmpty()) {
                                appCtx.copyRemoteText(
                                    text = p.clipboard,
                                    success = "已拉取并复制远端最新文本",
                                    maskPreview = cfg.maskClipboardPreview,
                                )
                            } else {
                                Toast.makeText(appCtx, "远端为 [${p.type}] ${p.file}", Toast.LENGTH_SHORT).show()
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
