package com.fancloud.androidserver.plugins.clipboard

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Isolated exported Share target (android:exported="true").
 * Accepts Intent.ACTION_SEND for text/plain, image/*, and general files (*/*).
 * NEVER accesses ClipboardManager.
 */
class ClipboardShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action != Intent.ACTION_SEND) {
            finishSilently()
            return
        }

        val mimeType = intent.type.orEmpty()
        val streamUri = extractStreamUri(intent)
        val app = application as AndroidServerApp
        val appCtx = applicationContext

        when {
            streamUri != null -> {
                val forcedType = if (mimeType.startsWith("image/", ignoreCase = true)) "Image" else null
                Toast.makeText(appCtx, "正在准备上传…", Toast.LENGTH_SHORT).show()
                AppRuntime.appScope.launch {
                    val staged = withContext(Dispatchers.IO) {
                        ClipboardMediaStore.stageFromUri(this@ClipboardShareActivity, streamUri, forcedType)
                    }
                    withContext(Dispatchers.Main) {
                        finishSilently()
                    }
                    staged.onSuccess { media ->
                        val res = app.clipboardPlugin.uploadStagedMediaAndRecord(media)
                        withContext(Dispatchers.Main) {
                            val msg = if (res.isSuccess) {
                                "已同步 ${media.fileName} 到电脑"
                            } else {
                                "同步失败: ${res.exceptionOrNull()?.message}"
                            }
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }.onFailure { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appCtx, "读取分享文件失败: ${err.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            mimeType == "text/plain" -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (sharedText.isNotBlank()) {
                    AppRuntime.appScope.launch {
                        val res = app.clipboardPlugin.uploadTextAndRecord(sharedText)
                        withContext(Dispatchers.Main) {
                            val msg = if (res.isSuccess) {
                                "分享文本已同步到电脑"
                            } else {
                                "同步失败: ${res.exceptionOrNull()?.message}"
                            }
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    Toast.makeText(appCtx, "分享内容为空", Toast.LENGTH_SHORT).show()
                }
                finishSilently()
            }

            else -> {
                Toast.makeText(appCtx, "暂不支持该分享内容", Toast.LENGTH_SHORT).show()
                finishSilently()
            }
        }
    }

    private fun extractStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun finishSilently() {
        if (!isFinishing) {
            finish()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
