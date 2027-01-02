package uk.nktnet.webviewkiosk.config

import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowRestrictionsManager

internal fun ShadowRestrictionsManager.publishRestrictions(bundle: Bundle) {
    runBlocking { publishRestrictionsAndAwait(bundle) }
}

internal suspend fun ShadowRestrictionsManager.publishRestrictionsAndAwait(
    bundle: Bundle,
) {
    setApplicationRestrictions(bundle)
    ManagedRestrictions.get(RuntimeEnvironment.getApplication()).refresh()
}

internal fun awaitMainThreadCondition(condition: () -> Boolean) {
    repeat(500) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) {
            return
        }
        Thread.sleep(10)
    }
    assertTrue("Timed out waiting for worker result", condition())
}

/** Await an actual main-dispatched coroutine without blocking the paused looper. */
internal fun <T> awaitMainThreadResult(block: suspend () -> T): T {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var result: Result<T>? = null
    try {
        scope.launch { result = runCatching { block() } }
        awaitMainThreadCondition { result != null }
        return requireNotNull(result).getOrThrow()
    } finally {
        scope.cancel()
    }
}
