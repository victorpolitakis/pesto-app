package com.victorpolitakis.pesto.data

import androidx.datastore.core.DataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UnlockedDataStoreTest {
    private class FakeStore : DataStore<String> {
        var touched = false
        private val state = MutableStateFlow("saved")
        override val data get() = state.also { touched = true }

        override suspend fun updateData(transform: suspend (t: String) -> String): String {
            touched = true
            return transform(state.value).also { state.value = it }
        }
    }

    @Test
    fun `nothing is read or written before the first unlock`() = runTest {
        val file = FakeStore()
        val unlocked = CompletableDeferred<Unit>()
        val store = UnlockedDataStore(file) { unlocked.await() }
        val read = async { store.data.first() }
        val write = async { store.updateData { "$it+edit" } }
        runCurrent()
        assertFalse(file.touched)

        unlocked.complete(Unit)
        assertEquals("saved", read.await())
        assertEquals("saved+edit", write.await())
    }
}
