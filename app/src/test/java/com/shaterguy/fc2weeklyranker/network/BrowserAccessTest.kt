package com.shaterguy.fc2weeklyranker.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BrowserAccessTest {
    @Test fun readsAreBoundedAndNavigationIsExclusive() = runTest {
        val access = BrowserAccess()
        val release = CompletableDeferred<Unit>()
        var active = 0
        var peak = 0
        val reads = List(8) {
            async {
                access.read {
                    peak = maxOf(peak, ++active)
                    release.await()
                    active--
                }
            }
        }
        runCurrent()
        assertEquals(4, active)
        val events = mutableListOf<String>()
        val navigation = async { access.exclusive { assertEquals(0, active); events += "navigate" } }
        val later = async { access.read { events += "read" } }
        runCurrent()
        assertTrue(events.isEmpty())
        release.complete(Unit)
        reads.awaitAll()
        navigation.await()
        later.await()
        assertEquals(4, peak)
        assertEquals(listOf("navigate", "read"), events)
    }

    @Test fun cancellingAPartiallyAdmittedWriterReturnsEveryPermit() = runTest {
        val access = BrowserAccess()
        val release = CompletableDeferred<Unit>()
        val reader = async { access.read { release.await() } }
        runCurrent()
        val writer = async { access.exclusive { fail("must not run") } }
        runCurrent()
        writer.cancelAndJoin()
        access.ifIdle { fail("reader is still running") }
        val siblings = List(3) { async { access.read { release.await() } } }
        runCurrent()
        release.complete(Unit)
        reader.await()
        siblings.awaitAll()
        assertTrue(access.exclusive { true })
    }
}
