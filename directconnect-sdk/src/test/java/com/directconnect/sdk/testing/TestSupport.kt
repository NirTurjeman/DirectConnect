package com.directconnect.sdk.testing

import android.content.Context
import com.directconnect.sdk.core.DirectConnectClient
import com.directconnect.sdk.model.DirectConnectEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Collections

/** The SDK only uses the context for Bluetooth permission checks, which a fake transport skips. */
fun unusedContext(): Context {
    val context = mock(Context::class.java)
    `when`(context.applicationContext).thenReturn(context)
    return context
}

/**
 * Starts collecting events and returns the growing list. Collection is confirmed to be
 * active before returning so no early event is missed.
 */
fun recordEvents(client: DirectConnectClient, scope: CoroutineScope): List<DirectConnectEvent> {
    val recorded = Collections.synchronizedList(mutableListOf<DirectConnectEvent>())
    val subscribed = CompletableDeferred<Unit>()
    scope.launch {
        client.events
            .onSubscription { subscribed.complete(Unit) }
            .collect { recorded.add(it) }
    }
    runBlocking { subscribed.await() }
    return recorded
}

fun awaitUntil(description: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(10)
    }
    throw AssertionError("Timed out waiting for: $description")
}
