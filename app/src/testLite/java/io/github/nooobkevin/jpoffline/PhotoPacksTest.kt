package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPacksTest {
    private val ready = LanguagePack.entries.associateWith { PackStatus(PackStage.Ready) }

    @Test fun firstPhotoRefreshesUnknownStatusAndUsesInstalledPacks() = runBlocking {
        val state = MutableStateFlow(LiteState())
        var waiting = false
        val result = state.awaitPhotoPacks(LiteTarget.Chinese, onWaiting = { waiting = true }, refresh = {
            state.value = state.value.copy(packs = ready)
        })
        assertTrue(waiting)
        assertEquals(PhotoPacks.Ready, result)
    }

    @Test fun firstPhotoWaitsForAnExistingPackOperation() = runBlocking {
        val state = MutableStateFlow(LiteState(packsBusy = true))
        val checked = CompletableDeferred<Unit>()
        val photo = async {
            state.awaitPhotoPacks(LiteTarget.Chinese, onWaiting = {}, refresh = { checked.complete(Unit) })
        }
        withTimeout(5_000) { checked.await() }
        assertFalse(photo.isCompleted)
        state.value = state.value.copy(packs = ready, packsBusy = false)
        assertEquals(PhotoPacks.Ready, photo.await())
    }

    @Test fun timeoutDoesNotCancelAnExistingPackOperation() = runBlocking {
        val state = MutableStateFlow(LiteState(packsBusy = true))
        val result = state.awaitPhotoPacks(LiteTarget.Chinese, onWaiting = {}, refresh = {}, timeoutMs = 50)
        assertEquals(PhotoPacks.TimedOut, result)
        assertTrue(state.value.packsBusy)
    }

    @Test fun timeoutAlsoBoundsTheRefreshItself() = runBlocking {
        val state = MutableStateFlow(LiteState())
        val result = state.awaitPhotoPacks(LiteTarget.Chinese, onWaiting = {},
            refresh = { awaitCancellation() }, timeoutMs = 50)
        assertEquals(PhotoPacks.TimedOut, result)
    }

    @Test fun knownMissingPackDoesNotStartAnotherCheck() = runBlocking {
        val packs = ready + (LanguagePack.Chinese to PackStatus(PackStage.Missing))
        val state = MutableStateFlow(LiteState(packs = packs))
        val result = state.awaitPhotoPacks(LiteTarget.Chinese,
            onWaiting = { error("Status was already known") }, refresh = { error("Unexpected pack check") })
        assertEquals(PhotoPacks.Unavailable, result)
    }
}
