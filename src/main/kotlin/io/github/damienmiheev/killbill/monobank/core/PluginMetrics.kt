/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.db.TxState
import io.github.damienmiheev.monobank.core.MonobankAuthException
import io.github.damienmiheev.monobank.core.MonobankException
import org.killbill.billing.payment.api.TransactionType
import org.killbill.commons.metrics.api.Counter
import org.killbill.commons.metrics.api.MetricRegistry
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * What an operator alerts on (design A11): reported by the detailed health check and, once [bind]s to Kill Bill's
 * metrics registry, served from it (`/1.0/metrics`, and Prometheus with Kill Bill's Prometheus bundle) under
 * [PREFIX].
 *
 * Every value is a registry *counter*: Kill Bill 0.24 registers a plugin's gauge only on its first read and can't
 * remove one (so after a plugin restart the old bundle's gauge would keep answering), while a counter can be moved to
 * any value. Monotonic values are only incremented; the others are [Metric.set] to a new value.
 */
class PluginMetrics(
    /** Wall-clock seconds for [reconcileLastRunSeconds], so `time() - value` in PromQL is its age. */
    private val wallSeconds: () -> Long = { System.currentTimeMillis() / MILLIS },
) {
    /** One value: a local count until [bind], then the registry's counter of the same name. */
    class Metric internal constructor(
        val name: String,
        private val owner: PluginMetrics,
    ) {
        private val local = AtomicLong()

        @Volatile
        internal var remote: Counter? = null

        fun get(): Long = remote?.let { r -> owner.guarded(null) { r.count } } ?: local.get()

        fun incrementAndGet(): Long {
            val now = local.incrementAndGet()
            remote?.let { r -> owner.guarded(Unit) { r.inc(1) } }
            return now
        }

        /** Moves the value to [value] (the registry's counter by the difference from its current count). */
        @Synchronized
        fun set(value: Long) {
            local.set(value)
            remote?.let { r -> owner.guarded(Unit) { r.inc(value - r.count) } }
        }

        @Synchronized
        internal fun bind(counter: Counter) {
            counter.inc(0) // creates it: a first event is then an increase, not a new series
            remote = counter
        }

        internal fun local(): Long = local.get()
    }

    /** The outcome of one money call to monobank (`PaymentService.call`). */
    enum class Outcome {
        /** An answer that moved the row on (SUCCESS, or PENDING for a page). */
        OK,

        /** A decline code: FAILED. */
        DECLINED,

        /** monobank refused the request (not a decline): CANCELED. */
        REFUSED,

        /** The request never left: CANCELED. */
        UNSENT,

        /** It may have reached monobank (a timeout): UNKNOWN. */
        UNKNOWN,

        /** Held for an operator: REVIEW. */
        REVIEW,

        /** An unexpected failure in the plugin: UNKNOWN. */
        ERROR,
        ;

        companion object {
            /** [unexpected]: the call failed inside the plugin (a bug; monobank's malformed answers are UNKNOWN). */
            fun of(
                state: TxState,
                errorCode: String?,
                unexpected: Boolean = false,
            ): Outcome =
                if (unexpected) {
                    ERROR
                } else {
                    when (state) {
                        TxState.SUCCESS, TxState.PENDING -> OK
                        TxState.FAILED -> DECLINED
                        TxState.CANCELED -> if (errorCode == PaymentService.NOT_SENT) UNSENT else REFUSED
                        TxState.UNKNOWN, TxState.SENDING -> UNKNOWN
                        TxState.REVIEW -> REVIEW
                    }
                }
        }
    }

    private val all = ConcurrentHashMap<String, Metric>()
    private val registry = AtomicReference<MetricRegistry?>(null)
    private val warned = AtomicBoolean(false)

    private fun metric(name: String): Metric =
        all.computeIfAbsent(name) { n ->
            Metric(n, this).also { m -> registry.get()?.let { r -> guarded(Unit) { m.bind(r.counter(PREFIX + n)) } } }
        }

    // events (monotonic)
    val stateConflict = metric("events.state_conflict")
    val unexpectedReversal = metric("events.unexpected_reversal")
    val amountMismatch = metric("events.amount_mismatch")
    val unknownClosed = metric("events.unknown_closed")
    val signatureFailed = metric("events.webhook_signature_failed")

    /**
     * Answered 200 with no signature check: not an invoice status, or for no payment or card of this plugin. Not under
     * `events.`, which operators alert on: some are normal when other systems share the merchant.
     */
    val webhooksIgnored = metric("webhooks_ignored")
    val pubkeyRefreshFailed = metric("events.pubkey_refresh_failed")
    val operationStale = metric("events.operation_stale")

    /** A reconcile run that threw (the next run tries again). */
    val reconcileRunFailed = metric("events.reconcile_run_failed")

    /** A row the reconcile job could not handle for an unexpected reason (looked at again later). */
    val reconcileRowFailed = metric("events.reconcile_row_failed")

    /** monobank refused the tenant's merchant token (403): every call fails until the settings are fixed. */
    val merchantTokenRefused = metric("events.merchant_token_refused")

    /** Invoice charges sent with the default basket item because the invoice's item couldn't be built. */
    val basketFallback = metric("events.basket_fallback")

    // values (set by the reconcile job)
    val holdsNearExpiry = metric("holds_near_expiry")
    val reconcileLastRunSeconds = metric("reconcile_last_run_seconds")
    val reconcileIntervalSeconds = metric("reconcile_interval_seconds")
    private val open = OPEN_STATES.associateWith { metric("open.${it.name.lowercase()}") }
    private val openOldest = OPEN_STATES.associateWith { metric("open_oldest_age_seconds.${it.name.lowercase()}") }

    // calls by operation and outcome (monotonic)
    private val calls = ConcurrentHashMap<Pair<String, Outcome>, Metric>()

    init {
        for (type in CALLED_TYPES) for (outcome in Outcome.entries) call(type.name.lowercase(), outcome)
    }

    private fun call(
        operation: String,
        outcome: Outcome,
    ): Metric = calls.computeIfAbsent(operation to outcome) { metric("calls.$operation.${outcome.name.lowercase()}") }

    /** Kill Bill's clock: the health check's stall rule (design A11). */
    val lastReconcileRun = AtomicReference<Instant?>(null)
    val lastWebhookVerified = AtomicReference<Instant?>(null)
    val lastMonobankCall = AtomicReference<Instant?>(null)

    fun countCall(
        type: TransactionType,
        outcome: Outcome,
    ) {
        call(type.name.lowercase(), outcome).incrementAndGet()
    }

    /**
     * Every failed call to monobank passes here: a refused merchant token (403) is counted and logged, wherever it came
     * from (a charge, a status read, a card removal, the webhook key).
     */
    fun monobankFailed(e: MonobankException) {
        if (e is MonobankAuthException) {
            merchantTokenRefused.incrementAndGet()
            LOG.error("monobank refused the merchant token (403): check the tenant's settings")
        }
    }

    /** The reconcile job's sign of life: [lastReconcileRun] on Kill Bill's clock, the metric on the wall clock. */
    fun reconcileAlive(at: Instant) {
        lastReconcileRun.set(at)
        reconcileLastRunSeconds.set(wallSeconds())
    }

    /** Rows in each open state and the age of the oldest (0 when none), as of [at] on Kill Bill's clock. */
    fun openRows(
        rows: Map<TxState, Pair<Long, Instant?>>,
        at: Instant,
    ) {
        for (state in OPEN_STATES) {
            val (count, oldest) = rows[state] ?: (0L to null)
            open.getValue(state).set(count)
            openOldest.getValue(state).set(oldest?.let { maxOf(0L, at.epochSecond - it.epochSecond) } ?: 0L)
        }
    }

    /**
     * Serves every value from Kill Bill's registry from now on. Values the registry already holds from before a plugin
     * restart stay as they are for monotonic counters; set values are set again here and by the next run.
     */
    fun bind(metricRegistry: MetricRegistry) {
        registry.set(metricRegistry)
        for (m in all.values) {
            guarded(Unit) {
                val counter = metricRegistry.counter(PREFIX + m.name)
                m.bind(counter)
            }
        }
        reconcileLastRunSeconds.set(wallSeconds()) // the start counts as alive until the first run
        reconcileIntervalSeconds.set(reconcileIntervalSeconds.local())
        // Open rows and holds keep the registry's last values until the job's first read at start (no false resolve).
    }

    /** A registry failure never reaches a payment or the job: logged once, the local value stays right. */
    @Suppress("TooGenericExceptionCaught")
    internal fun <T> guarded(
        fallback: T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: RuntimeException) {
            if (warned.compareAndSet(false, true)) LOG.warn("Kill Bill's metrics registry failed; values stay local", e)
            fallback
        }

    fun snapshot(): Map<String, Any> =
        linkedMapOf<String, Any>(
            "stateConflict" to stateConflict.get(),
            "unexpectedReversal" to unexpectedReversal.get(),
            "amountMismatch" to amountMismatch.get(),
            "unknownClosed" to unknownClosed.get(),
            "signatureFailed" to signatureFailed.get(),
            "webhooksIgnored" to webhooksIgnored.get(),
            "pubkeyRefreshFailed" to pubkeyRefreshFailed.get(),
            "holdsNearExpiry" to holdsNearExpiry.get(),
            "operationStale" to operationStale.get(),
            "basketFallback" to basketFallback.get(),
            "reconcileRunFailed" to reconcileRunFailed.get(),
            "reconcileRowFailed" to reconcileRowFailed.get(),
            "merchantTokenRefused" to merchantTokenRefused.get(),
            "calls" to
                calls.entries
                    .map { (k, m) -> "${k.first}.${k.second.name.lowercase()}" to m.get() }
                    .filter { it.second != 0L }
                    .sortedBy { it.first }
                    .toMap(),
            "open" to open.entries.associate { (s, m) -> s.name.lowercase() to m.get() },
            "openOldestAgeSeconds" to openOldest.entries.associate { (s, m) -> s.name.lowercase() to m.get() },
            "reconcileIntervalSeconds" to reconcileIntervalSeconds.get(),
        ).apply {
            lastReconcileRun.get()?.let { put("lastReconcileRun", it.toString()) }
            lastWebhookVerified.get()?.let { put("lastWebhookVerified", it.toString()) }
            lastMonobankCall.get()?.let { put("lastMonobankCall", it.toString()) }
        }

    companion object {
        /** Every name in Kill Bill's registry starts with this; Prometheus shows `killbill_monobank_…`. */
        const val PREFIX = "killbill_monobank."
        val OPEN_STATES = listOf(TxState.SENDING, TxState.PENDING, TxState.UNKNOWN, TxState.REVIEW)

        /** The transaction types the plugin sends to monobank; their calls exist from the start. */
        val CALLED_TYPES =
            listOf(
                TransactionType.PURCHASE,
                TransactionType.AUTHORIZE,
                TransactionType.CAPTURE,
                TransactionType.VOID,
                TransactionType.REFUND,
            )
        private const val MILLIS = 1000L
        private val LOG = LoggerFactory.getLogger(PluginMetrics::class.java)
    }
}
