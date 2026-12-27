package app.echobay.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope

// Covered layers stay composed for navigation. Stop their UI reads independently
// of the playback service, and sample immediately when the layer returns.
@Composable
internal fun VisiblePolling(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    if (!LocalLayerActive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED, block)
    }
}
