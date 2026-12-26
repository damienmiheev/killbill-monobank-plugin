/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.core.PluginMetrics.Outcome
import io.github.damienmiheev.killbill.monobank.db.TxState
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.killbill.billing.payment.api.TransactionType
import org.killbill.commons.metrics.api.Counter
import org.killbill.commons.metrics.api.Gauge
import org.killbill.commons.metrics.api.Histogram
import org.killbill.commons.metrics.api.Meter
import org.killbill.commons.metrics.api.MetricRegistry
import org.killbill.commons.metrics.api.Timer
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class PluginMetricsTest {
    /** Kill Bill's registry as a plugin sees it: counters only (its gauges can't be used, design A11). */
    private class FakeRegistry(
        val failing: Boolean = false,
    ) : MetricRegistry {
        val counters = ConcurrentHashMap<String, AtomicLong>()

        /** From now on every bound counter throws, as a registry that broke after the plugin's start. */
        @Volatile
        var broken = false

        override fun counter(name: String): Counter {
            if (failing) throw IllegalStateException("registry down")
            val value = counters.computeIfAbsent(name) { AtomicLong() }
            return object : Counter {
                override fun inc(n: Long) {
                    check(!broken) { "registry broke" }
                    value.addAndGet(n)
                }

                override fun getCount(): Long {
                    check(!broken) { "registry broke" }
                    return value.get()
                }
            }
        }

        override fun <T> gauge(
            name: String,
            gauge: Gauge<T>,
        ): Gauge<T> = throw UnsupportedOperationException()

        override fun histogram(name: String): Histogram = throw UnsupportedOperationException()

        override fun meter(name: String): Meter = throw UnsupportedOperationException()

        override fun timer(name: String): Timer = throw UnsupportedOperationException()

        override fun remove(name: String): Boolean = false

        override fun getMetrics(): Map<String, *> = counters

        override fun getCounters(): Map<String, Counter> = counters.keys.associateWith { counter(it) }

        override fun getHistograms(): Map<String, Histogram> = emptyMap()

        override fun getGauges(): Map<String, Gauge<*>> = emptyMap()

        override fun getMeters(): Map<String, Meter> = emptyMap()

        override fun getTimers(): Map<String, Timer> = emptyMap()

        fun value(name: String): Long? = counters[PluginMetrics.PREFIX + name]?.get()
    }

    @Test
    fun `binding creates every name at 0, so a first event is an increase`() {
        val registry = FakeRegistry()
        PluginMetrics { 1_000L }.bind(registry)

        val names = registry.counters.keys.map { it.removePrefix(PluginMetrics.PREFIX) }
        assertThat(names).allMatch { it != "" }
        assertThat(registry.counters.keys).allMatch { it.startsWith(PluginMetrics.PREFIX) }
        assertThat(names).contains(
            "events.webhook_signature_failed",
            "webhooks_ignored",
            "events.pubkey_refresh_failed",
            "events.state_conflict",
            "events.unexpected_reversal",
            "events.amount_mismatch",
            "events.unknown_closed",
            "events.operation_stale",
            "events.basket_fallback",
            "events.reconcile_run_failed",
            "events.reconcile_row_failed",
            "events.merchant_token_refused",
            "holds_near_expiry",
            "reconcile_last_run_seconds",
            "reconcile_interval_seconds",
            "open.sending",
            "open.review",
            "open_oldest_age_seconds.unknown",
            "calls.purchase.ok",
            "calls.refund.declined",
            "calls.void.error",
        )
        // 5 operations × 7 outcomes, 11 events, 4 + 4 open values, 4 more values
        assertThat(names).hasSize(35 + 11 + 8 + 4)
        assertThat(registry.value("events.webhook_signature_failed")).isEqualTo(0)
        // bound at start: the job counts as alive from then
        assertThat(registry.value("reconcile_last_run_seconds")).isEqualTo(1_000L)
    }

    @Test
    fun `events and calls count in the registry and in the health check alike`() {
        val registry = FakeRegistry()
        val metrics = PluginMetrics()
        metrics.bind(registry)

        metrics.signatureFailed.incrementAndGet()
        metrics.signatureFailed.incrementAndGet()
        metrics.countCall(TransactionType.PURCHASE, Outcome.DECLINED)

        assertThat(registry.value("events.webhook_signature_failed")).isEqualTo(2)
        assertThat(registry.value("calls.purchase.declined")).isEqualTo(1)
        val snapshot = metrics.snapshot()
        assertThat(snapshot["signatureFailed"]).isEqualTo(2L)
        assertThat(snapshot["calls"]).isEqualTo(mapOf("purchase.declined" to 1L))
    }

    @Test
    fun `a value is set by the difference from what the registry holds, also after a plugin restart`() {
        val registry = FakeRegistry()
        val before = PluginMetrics()
        before.bind(registry)
        before.holdsNearExpiry.set(5)
        before.signatureFailed.incrementAndGet()

        // a restarted plugin: a new instance on the same registry (Kill Bill can't remove the old counters)
        val after = PluginMetrics()
        after.bind(registry)
        // the last value stays until the new job's first read (no alert resolves for a moment and fires again)
        assertThat(registry.value("holds_near_expiry")).isEqualTo(5)
        after.holdsNearExpiry.set(3)
        assertThat(registry.value("holds_near_expiry")).isEqualTo(3)
        assertThat(after.holdsNearExpiry.get()).isEqualTo(3)
        // monotonic counters keep counting across the restart
        after.signatureFailed.incrementAndGet()
        assertThat(registry.value("events.webhook_signature_failed")).isEqualTo(2)
    }

    @Test
    fun `open rows set counts and the oldest age per state, 0 when none`() {
        val registry = FakeRegistry()
        val metrics = PluginMetrics()
        metrics.bind(registry)
        val at = Instant.parse("2026-12-04T12:00:00Z")

        metrics.openRows(
            mapOf(
                TxState.UNKNOWN to (2L to at.minusSeconds(4000)),
                TxState.PENDING to (1L to at.minusSeconds(10)),
            ),
            at,
        )
        assertThat(registry.value("open.unknown")).isEqualTo(2)
        assertThat(registry.value("open_oldest_age_seconds.unknown")).isEqualTo(4000)
        assertThat(registry.value("open_oldest_age_seconds.pending")).isEqualTo(10)
        assertThat(registry.value("open.review")).isEqualTo(0)

        metrics.openRows(emptyMap(), at)
        assertThat(registry.value("open.unknown")).isEqualTo(0)
        assertThat(registry.value("open_oldest_age_seconds.unknown")).isEqualTo(0)
    }

    @Test
    fun `the job's sign of life is wall-clock seconds in the registry, Kill Bill's clock for the health check`() {
        val registry = FakeRegistry()
        var wall = 1_000L
        val metrics = PluginMetrics { wall }
        metrics.bind(registry)
        wall = 2_000L
        val kbClock = Instant.parse("2030-01-01T00:00:00Z")

        metrics.reconcileAlive(kbClock)

        assertThat(registry.value("reconcile_last_run_seconds")).isEqualTo(2_000L)
        assertThat(metrics.lastReconcileRun.get()).isEqualTo(kbClock)
    }

    @Test
    fun `a failing registry never reaches the caller and the values stay local`() {
        val metrics = PluginMetrics()
        metrics.bind(FakeRegistry(failing = true))

        metrics.unknownClosed.incrementAndGet()
        metrics.holdsNearExpiry.set(4)
        metrics.countCall(TransactionType.CAPTURE, Outcome.OK)

        assertThat(metrics.unknownClosed.get()).isEqualTo(1)
        assertThat(metrics.holdsNearExpiry.get()).isEqualTo(4)
    }

    @Test
    fun `a registry that breaks after binding never reaches the caller, and the values stay right`() {
        val registry = FakeRegistry()
        val metrics = PluginMetrics()
        metrics.bind(registry)
        metrics.signatureFailed.incrementAndGet()
        registry.broken = true

        metrics.signatureFailed.incrementAndGet()
        metrics.holdsNearExpiry.set(7)
        metrics.countCall(TransactionType.VOID, Outcome.OK)
        metrics.reconcileAlive(Instant.now())

        assertThat(metrics.signatureFailed.get()).isEqualTo(2)
        assertThat(metrics.holdsNearExpiry.get()).isEqualTo(7)
        assertThat(metrics.snapshot()["calls"]).isEqualTo(mapOf("void.ok" to 1L))
    }

    @Test
    fun `every row state maps to one call outcome`() {
        assertThat(Outcome.of(TxState.SUCCESS, null)).isEqualTo(Outcome.OK)
        assertThat(Outcome.of(TxState.PENDING, null)).isEqualTo(Outcome.OK)
        assertThat(Outcome.of(TxState.FAILED, "59")).isEqualTo(Outcome.DECLINED)
        assertThat(Outcome.of(TxState.CANCELED, PaymentService.NOT_SENT)).isEqualTo(Outcome.UNSENT)
        assertThat(Outcome.of(TxState.CANCELED, "1004")).isEqualTo(Outcome.REFUSED)
        assertThat(Outcome.of(TxState.UNKNOWN, PaymentService.OUTCOME_UNKNOWN)).isEqualTo(Outcome.UNKNOWN)
        assertThat(Outcome.of(TxState.SENDING, null)).isEqualTo(Outcome.UNKNOWN)
        assertThat(Outcome.of(TxState.REVIEW, null)).isEqualTo(Outcome.REVIEW)
        // a failure inside the plugin is ERROR whatever the row was set to
        assertThat(
            Outcome.of(TxState.UNKNOWN, PaymentService.OUTCOME_UNKNOWN, unexpected = true),
        ).isEqualTo(Outcome.ERROR)
    }
}
