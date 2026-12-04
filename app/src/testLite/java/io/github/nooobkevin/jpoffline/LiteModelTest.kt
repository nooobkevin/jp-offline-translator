package io.github.nooobkevin.jpoffline

import android.app.Application
import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiteModelTest {
    private val ready = LanguagePack.entries.associateWith { PackStatus(PackStage.Ready) }

    @Test fun recordOpenKeepsFirstTimestampAcrossActivityRecreation() {
        val app: Application = RuntimeEnvironment.getApplication()
        val retained = LiteModel(app)
        assertEquals(1_000L, retained.recordOpen(1_000L))
        assertEquals(1_000L, retained.recordOpen(2_000L))
        assertEquals(3_000L, LiteModel(app).recordOpen(3_000L))
    }

    @Test fun afterForegroundTimeoutLateReadyPacksTranslatePendingPhotoOnce() = runBlocking {
        val photo = pendingPhoto()
        val state = MutableStateFlow(LiteState(photo = photo, busy = true))
        val allowReady = CompletableDeferred<Unit>()
        val calls = mutableListOf<LitePhoto>()
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) {
            state.value = state.value.copy(packsBusy = true)
            allowReady.await()
            state.value = state.value.copy(packs = ready, packsBusy = false)
        }
        assertEquals(PhotoPacks.TimedOut, state.awaitPhotoPacks(photo.target, {}, {}, timeoutMs = 30))
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { state.resumePendingPhoto(photo, calls::add) }
        assertTrue(calls.isEmpty())
        allowReady.complete(Unit)
        withTimeout(5_000) { refresh.join() }
        assertTrue(calls.isEmpty())
        state.value = state.value.copy(busy = false)
        withTimeout(5_000) { pending.join() }
        state.value = state.value.copy(packsBusy = true)
        state.value = state.value.copy(packsBusy = false)
        assertEquals(listOf(photo), calls)
    }

    @Test fun replacedDismissedAndRetargetedPhotosDoNotResume() = runBlocking {
        val photo = pendingPhoto()
        val initial = LiteState(photo = photo)
        val invalidated = listOf(
            initial.copy(photo = photo.copy()),
            initial.copy(photo = null),
            initial.copy(target = LiteTarget.English),
        )
        for (next in invalidated) {
            val state = MutableStateFlow(initial)
            val pending = launch(start = CoroutineStart.UNDISPATCHED) {
                state.resumePendingPhoto(photo) { error("Stale photo translated") }
            }
            state.value = next.copy(packs = ready)
            withTimeout(5_000) { pending.join() }
        }
    }

    private fun pendingPhoto() = LitePhoto(
        OcrImage(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), emptyList()),
        LiteTarget.Chinese,
    )
}
