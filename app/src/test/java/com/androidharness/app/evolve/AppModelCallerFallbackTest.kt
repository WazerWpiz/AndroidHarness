package com.androidharness.app.evolve

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P13 — the hop loop ([callWithFallbacks]) that [AppModelCaller] uses to
 * try a role's primary model and then its fallback targets in order.
 * Helper-level only: the real caller needs an AppContainer, so the loop
 * itself is what is tested here, with a fake attempt function.
 */
class AppModelCallerFallbackTest {

    private fun resultFor(target: String, text: String = "answer from $target"): ModelCallResult =
        ModelCallResult(text, promptTokens = 10, completionTokens = 5, model = "$target-model")

    @Test
    fun `primary success uses one attempt and the primary pin`() = runBlocking {
        var attempts = 0
        val hops = mutableListOf<String>()
        val result = callWithFallbacks(
            targets = listOf("primary", "fallback"),
            attempt = { target ->
                attempts++
                resultFor(target)
            },
            onHop = { hops += it },
        )
        assertEquals("primary-model", result.model)
        assertEquals(1, attempts)
        assertEquals(emptyList<String>(), hops)
    }

    @Test
    fun `primary quota failure then fallback success returns the fallback pin`() = runBlocking {
        var attempts = 0
        val hops = mutableListOf<String>()
        val result = callWithFallbacks(
            targets = listOf("primary", "fallback"),
            attempt = { target ->
                attempts++
                if (target == "primary") {
                    throw ModelCallFailed("Harness free quota limit has been exhausted")
                }
                resultFor(target)
            },
            onHop = { hops += it },
        )
        assertEquals("fallback-model", result.model)
        assertEquals(2, attempts)
        assertEquals(listOf("fallback"), hops)
    }

    @Test
    fun `all targets failing throws the last failure`() = runBlocking {
        val failure = try {
            callWithFallbacks(
                targets = listOf("first", "second"),
                attempt = { target ->
                    throw ModelCallFailed("failed at $target")
                },
            )
            null
        } catch (e: ModelCallFailed) {
            e
        }
        assertEquals("failed at second", failure?.message)
    }

    @Test
    fun `blank output from the primary hops to the fallback`() = runBlocking {
        var attempts = 0
        val result = callWithFallbacks(
            targets = listOf("primary", "fallback"),
            attempt = { target ->
                attempts++
                if (target == "primary") resultFor(target, text = "   ") else resultFor(target)
            },
        )
        assertEquals("fallback-model", result.model)
        assertEquals(2, attempts)
    }

    @Test
    fun `cancellation from the primary is rethrown with no further attempt`() = runBlocking {
        var attempts = 0
        val thrown = try {
            callWithFallbacks(
                targets = listOf("primary", "fallback"),
                attempt = { target ->
                    attempts++
                    throw CancellationException("stop the run")
                },
            )
            null
        } catch (e: CancellationException) {
            e
        }
        assertEquals("stop the run", thrown?.message)
        assertEquals(1, attempts)
    }

    @Test
    fun `a single target behaves exactly like a call with no fallbacks`() = runBlocking {
        var attempts = 0
        val result = callWithFallbacks(
            targets = listOf("only"),
            attempt = { target ->
                attempts++
                resultFor(target)
            },
        )
        assertEquals("only-model", result.model)
        assertEquals(1, attempts)
    }
}
