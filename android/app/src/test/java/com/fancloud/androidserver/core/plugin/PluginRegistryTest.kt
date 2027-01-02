package com.fancloud.androidserver.core.plugin

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRegistryTest {

    private class StubPlugin(
        override val id: String,
        private val handler: suspend () -> Boolean,
    ) : BackgroundPlugin {
        override val displayName: String = id
        override val icon: ImageVector = ImageVector.Builder(
            name = id,
            defaultWidth = 1.dp,
            defaultHeight = 1.dp,
            viewportWidth = 1f,
            viewportHeight = 1f,
        ).build()

        override fun subscribedTopics(config: ServerConfig): Set<String> = setOf("alerts")

        override suspend fun onMessage(
            context: Context,
            message: NtfyMessage,
            config: ServerConfig,
        ): Boolean = handler()

        @Composable
        override fun Content() = Unit
    }

    private fun dummyMessage() = NtfyMessage(
        id = "m1",
        time = 1_798_765_800L,
        topic = "alerts",
        title = "t",
        body = "b",
        priority = 3,
        tags = emptyList(),
        rawJson = "{}",
    )

    @Test
    fun dispatchReturnsFalseOnPluginException() = runTest {
        val registry = PluginRegistry(
            listOf(StubPlugin("boom") { error("plugin failed") }),
        )
        val ok = registry.dispatch(ContextWrapper(null), dummyMessage(), ServerConfig())
        assertFalse(ok)
    }

    @Test
    fun dispatchRethrowsCancellationException() = runTest {
        val registry = PluginRegistry(
            listOf(StubPlugin("cancel") { throw CancellationException("cancelled") }),
        )
        var caughtCancellation = false
        try {
            registry.dispatch(ContextWrapper(null), dummyMessage(), ServerConfig())
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }
}
