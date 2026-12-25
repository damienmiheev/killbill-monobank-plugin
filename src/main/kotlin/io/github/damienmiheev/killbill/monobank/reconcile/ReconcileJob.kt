/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.reconcile

import io.github.damienmiheev.killbill.monobank.config.SystemSettings
import io.github.damienmiheev.killbill.monobank.config.TenantSettings
import io.github.damienmiheev.killbill.monobank.config.TenantSettingsProvider
import io.github.damienmiheev.killbill.monobank.core.CardService
import io.github.damienmiheev.killbill.monobank.core.Converted
import io.github.damienmiheev.killbill.monobank.core.PaymentService
import io.github.damienmiheev.killbill.monobank.core.PluginMetrics
import io.github.damienmiheev.killbill.monobank.core.TransactionSettler
import io.github.damienmiheev.killbill.monobank.db.CardStatus
import io.github.damienmiheev.killbill.monobank.db.NotificationDao
import io.github.damienmiheev.killbill.monobank.db.PaymentMethodDao
import io.github.damienmiheev.killbill.monobank.db.TransactionDao
import io.github.damienmiheev.killbill.monobank.db.TxChange
import io.github.damienmiheev.killbill.monobank.db.TxRow
import io.github.damienmiheev.killbill.monobank.db.TxState
import io.github.damienmiheev.killbill.monobank.mono.MonobankClients
import io.github.damienmiheev.monobank.acquiring.MonobankAcquiring
import io.github.damienmiheev.monobank.acquiring.common.InvoiceStatus
import io.github.damienmiheev.monobank.core.MonobankApiException
import io.github.damienmiheev.monobank.core.MonobankException
import io.github.damienmiheev.monobank.core.MonobankServerException
import io.github.damienmiheev.monobank.core.RequestOutcome
import org.killbill.billing.payment.api.TransactionType
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The safety net (design A6): settles final rows Kill Bill has not heard about, refreshes open rows from monobank,
 * finds charges whose outcome is unknown in the statement, gives up expired pages, polls cards whose webhook was
 * lost, retries card removals and prunes old notifications. Every update is conditional and forward-only, so two
 * Kill Bill nodes running it at once do no harm; no lock is held across a call to monobank.
 */
@Suppress("LongParameterList")
class ReconcileJob(
    private val settings: SystemSettings,
    private val tenants: TenantSettingsProvider,
    private val clients: MonobankClients,
    private val transactions: TransactionDao,
    private val paymentMethods: PaymentMethodDao,
    private val notifications: NotificationDao,
    private val payments: PaymentService,
    private val cards: CardService,
    private val settler: TransactionSettler,
    private val metrics: PluginMetrics,
    private val now: () -> Instant,
) : AutoCloseable {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "killbill-monobank-reconcile").apply { isDaemon = true }
        }
    private val lastStatementCall = ConcurrentHashMap<UUID, Instant>()

    fun start() {
        // The values the registry serves are right from the plugin's start, not only after the first full run.
        executor.execute(::refreshValues)
        executor.scheduleWithFixedDelay(
            ::runSafely,
            settings.reconcileIntervalSeconds,
            settings.reconcileIntervalSeconds,
            TimeUnit.SECONDS,
        )
    }

    /** Settles [row] on the job's own thread, never on a caller's (the settler logs in as the plugin's user). */
    fun settleSoon(row: TxRow) {
        try {
            executor.execute { settleQuietly(row) }
        } catch (e: RejectedExecutionException) {
            LOG.debug("Plugin stopping; transaction {} is settled after the restart", row.transactionId, e)
        }
    }

    override fun close() {
        executor.shutdownNow()
        try {
            if (!executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warn("Reconcile run still busy after {} s; left to finish on its own", STOP_WAIT_SECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** A run that never throws; a failure is counted and logged (internal for tests). */
    internal fun runSafely() {
        try {
            runOnce()
        } catch (e: Throwable) {
            // never let one failure stop the schedule (an Error is logged too, then the next run tries again)
            metrics.reconcileRunFailed.incrementAndGet()
            LOG.error("Reconcile run failed; next run in {} s", settings.reconcileIntervalSeconds, e)
        }
    }

    /** One pass over everything that needs attention. Public for tests and operators. */
    fun runOnce() {
        heartbeat()
        for (row in transactions.unsettled(BATCH).filter(::settleable)) {
            heartbeat()
            settleQuietly(row)
        }
        val inFlight = Duration.ofSeconds(settings.readTimeoutSeconds).plus(SENDING_MARGIN)
        for (row in transactions.dueOpen(BATCH, now().minus(maxOf(MIN_AGE, inFlight)))) {
            heartbeat()
            try {
                reconcile(row)
            } catch (e: MonobankException) {
                metrics.monobankFailed(e)
                LOG.info("monobank unavailable for transaction {} ({}); retried later", row.transactionId, e.outcome)
                transactions.reschedule(row.recordId, now().plus(MIN_AGE))
            } catch (e: Exception) {
                // one broken row must not stop the others; it is looked at again later, not in a tight loop
                metrics.reconcileRowFailed.incrementAndGet()
                LOG.error("Could not reconcile transaction {}", row.transactionId, e)
                transactions.reschedule(row.recordId, now().plus(BROKEN_ROW_BACKOFF))
            }
        }
        for (pm in paymentMethods.pendingCards(now().minus(MIN_AGE), BATCH)) {
            heartbeat()
            pollCard(pm.tenantId, pm.sourceInvoiceId!!)
        }
        resolveReviews()
        cards.retryRemovals(now().minus(maxOf(MIN_AGE, inFlight)), BATCH, ::heartbeat)
        notifications.prune(now().minus(NOTIFICATION_RETENTION))
        refreshValues()
        heartbeat()
    }

    /** Open rows and holds for the metrics (design A11); reporting only, so a failure here stops nothing else. */
    @Suppress("TooGenericExceptionCaught")
    private fun refreshValues() {
        try {
            metrics.holdsNearExpiry.set(transactions.holdsOlderThan(now().minus(HOLD_WARNING_AGE)))
            metrics.openRows(transactions.openRows(), now())
        } catch (e: Exception) {
            // counted as a failed run, so the alerts that read these values don't go silent unnoticed
            metrics.reconcileRunFailed.incrementAndGet()
            LOG.warn("Could not read open rows for the metrics; the last values stay", e)
        }
    }

    /** The health check's sign of life, set as the run goes: a long run over slow monobank answers is no stall. */
    private fun heartbeat() = metrics.reconcileAlive(now())

    /** A row held for review is closed once an operator has fixed its Kill Bill transaction (design A11). */
    private fun resolveReviews() {
        for (row in transactions.review(BATCH)) {
            heartbeat()
            try {
                val state = settler.reviewedStatus(row) ?: continue
                transactions.transition(row.recordId, setOf(TxState.REVIEW), TxChange(state, settled = true))
                LOG.info("Transaction {} reviewed in Kill Bill as {}; closed", row.transactionId, state)
            } catch (e: Exception) {
                LOG.warn("Could not read the review of transaction {}; next run", row.transactionId, e)
            }
        }
    }

    private fun reconcile(row: TxRow) {
        val client = client(row.tenantId) ?: return
        when {
            row.invoiceId == null -> findUnknownCharge(row, client)

            row.expiresAt
                ?.plus(
                    EXPIRY_MARGIN,
                )?.isBefore(now()) == true && row.type in CHARGES -> giveUpPage(row, client)

            else -> refreshOrClose(row)
        }
    }

    /** A charge that may have reached monobank but has no invoice id: look for its reference in the statement. */
    private fun findUnknownCharge(
        row: TxRow,
        client: MonobankAcquiring,
    ) {
        val attempted = row.attemptedAt ?: row.createdAt
        if (!mayReadStatement(row)) return
        val found = client.merchant.findByReference(row.reference.toString(), attempted.minus(STATEMENT_LEAD))
        val item = found.firstOrNull()
        if (item != null) {
            applyStatus(row, item.invoiceId, client) {
                // this run's statement is spent: keep the invoice, the next one settles the row (design A5)
                val next = now().plusSeconds(settings.statementMinIntervalSeconds)
                transactions.transition(
                    row.recordId,
                    TxState.OPEN,
                    TxChange(TxState.UNKNOWN, invoiceId = item.invoiceId, nextCheckAt = next),
                )
            }
            return
        }
        closeOrRecheck(row, attempted)
    }

    /** An unpaid page past its lifetime: remove it, then let monobank's own status decide (never the local clock). */
    private fun giveUpPage(
        row: TxRow,
        client: MonobankAcquiring,
    ) {
        try {
            client.invoices.remove(row.invoiceId!!)
        } catch (e: MonobankApiException) {
            metrics.monobankFailed(e)
            if (e.outcome != RequestOutcome.REJECTED) throw e
            LOG.debug("monobank kept invoice {} (paid or being paid)", row.invoiceId, e)
        }
        applyStatus(row, row.invoiceId!!, client) {
            if (mayReadStatement(row)) {
                val rebuilt = payments.statusOrStatement(row, client)
                payments.apply(rebuilt, row.tenantId).toSettle.forEach(::settleQuietly)
            }
        }
    }

    /** Applies a charge's `invoice/status`, or does [whenBroken] when it fails for good for a converted charge. */
    private fun applyStatus(
        row: TxRow,
        invoiceId: String,
        client: MonobankAcquiring,
        whenBroken: () -> Unit,
    ) {
        val status =
            try {
                client.invoices.status(invoiceId)
            } catch (e: MonobankServerException) {
                if (!payments.isBrokenForGood(e, row)) throw e
                metrics.monobankFailed(e)
                return whenBroken()
            }
        payments.apply(status, row.tenantId).toSettle.forEach(::settleQuietly)
    }

    /** One statement per tenant and interval: false means [row] was put off until the next may be read. */
    private fun mayReadStatement(row: TxRow): Boolean {
        val next = lastStatementCall[row.tenantId]?.plusSeconds(settings.statementMinIntervalSeconds)
        if (next != null && next.isAfter(now())) {
            // read moments ago: come back after the interval instead of filling every batch
            transactions.reschedule(row.recordId, next)
            return false
        }
        lastStatementCall[row.tenantId] = now()
        return true
    }

    private fun refreshOrClose(stale: TxRow) {
        if (closedAsNeverSent(stale)) return
        // the batch was read a while ago: a refund may have got its share and been sent since
        val row = transactions.findByRecord(stale.recordId) ?: return
        var putOff = false
        val after = payments.refreshIfOpen(row) { mayReadStatement(row).also { putOff = !it } }
        if (putOff) return
        if (after.state.isFinal) {
            settleQuietly(after)
            return
        }
        // A refund or void that monobank has not listed yet, or a charge still processing.
        closeOrRecheck(after, after.attemptedAt ?: after.createdAt)
    }

    /** A converted refund stores its hryvnia right before it is sent (design A5): without it, it never was sent. */
    private fun closedAsNeverSent(row: TxRow): Boolean {
        if (!isConvertedRefund(row) || row.convertedAmountMinor != null) return false
        val closed =
            transactions.closeNeverSentRefund(
                row.recordId,
                PaymentService.REFUND_AMOUNT_UNKNOWN,
                "stopped before monobank was called; nothing was refunded",
            )
        if (closed) settleQuietly(transactions.findByRecord(row.recordId)!!)
        return closed
    }

    private fun isConvertedRefund(row: TxRow) =
        row.type == TransactionType.REFUND && Converted.isConverted(row.currency)

    /** Re-checks an unresolved row at 15 min, 1 h and 6 h; after 24 h without a trace it is closed as FAILED. */
    private fun closeOrRecheck(
        row: TxRow,
        attempted: Instant,
    ) {
        val age = Duration.between(attempted, now())
        val lost = row.state == TxState.UNKNOWN || row.state == TxState.SENDING
        // a refund of a EUR or USD charge may be done without a trace of our reference (design A5): never FAILED
        val hidden = isConvertedRefund(row)
        // a charge monobank's statement showed (its status failing for good, A5) did reach monobank: asked about again
        val known = row.type in CHARGES && Converted.isConverted(row.currency) && row.invoiceId != null
        if (lost && !hidden && !known) {
            if (age >= GIVE_UP_AFTER) {
                metrics.unknownClosed.incrementAndGet()
                LOG.error(
                    "unknown_closed: transaction {} (reference {}) left no trace at monobank in {}; " +
                        "closed as FAILED, check it",
                    row.transactionId,
                    row.reference,
                    age,
                )
                val closed =
                    transactions.transition(
                        row.recordId,
                        setOf(TxState.UNKNOWN, TxState.SENDING),
                        TxChange(
                            TxState.FAILED,
                            errorCode = "UNKNOWN_CLOSED",
                            errorMessage = "no trace at monobank after $age",
                        ),
                    )
                settleQuietly(closed)
                return
            }
        }
        val unfinished = row.state == TxState.PENDING || (lost && hidden)
        if (unfinished && row.type in FOLLOW_UPS && age >= GIVE_UP_AFTER) {
            // monobank never finished a capture, void or refund: it blocks the next one, so an operator decides.
            metrics.operationStale.incrementAndGet()
            LOG.error(
                "operation_stale: {} {} not finished at monobank after {} (invoice {}); held for review",
                row.type,
                row.transactionId,
                age,
                row.invoiceId,
            )
            transactions.transition(
                row.recordId,
                setOf(row.state),
                TxChange(TxState.REVIEW, errorCode = "OPERATION_STALE", errorMessage = "not finished after $age"),
            )
            return
        }
        val next = RECHECKS.firstOrNull { attempted.plus(it).isAfter(now()) }
        // A page or operation still pending after the last re-check is asked about every few hours, not every run.
        val at = if (next == null) now().plus(LATE_RECHECK) else maxOf(attempted.plus(next), now().plus(MIN_AGE))
        transactions.reschedule(row.recordId, at)
    }

    private fun pollCard(
        tenantId: UUID,
        invoiceId: String,
    ) {
        val client = client(tenantId) ?: return
        try {
            val status = client.invoices.status(invoiceId)
            payments.apply(status, tenantId)
            if (status.status == InvoiceStatus.EXPIRED || status.status == InvoiceStatus.FAILURE) {
                giveUpCard(invoiceId)
            }
        } catch (e: MonobankException) {
            metrics.monobankFailed(e)
            // the statement doesn't tell a card's token, so a status that fails for good never will (design A5)
            val settledLongAgo =
                transactions.findByInvoice(invoiceId).any {
                    e is MonobankServerException && payments.isBrokenForGood(e, it) && it.type in CHARGES &&
                        it.state.isFinal && it.createdAt.plus(GIVE_UP_AFTER).isBefore(now())
                }
            if (settledLongAgo) giveUpCard(invoiceId)
            LOG.info("Could not poll card invoice {} ({})", invoiceId, e.outcome)
        } catch (e: Exception) {
            LOG.error("Could not apply card invoice {}", invoiceId, e)
        }
    }

    private fun giveUpCard(invoiceId: String) =
        paymentMethods.findBySourceInvoice(invoiceId).forEach {
            paymentMethods.setStatus(it.paymentMethodId, CardStatus.FAILED, setOf(CardStatus.PENDING))
        }

    private fun settleable(row: TxRow): Boolean =
        (row.attemptedAt ?: Instant.MIN)
            .plus(Duration.ofSeconds(settings.readTimeoutSeconds).plus(SENDING_MARGIN))
            .isBefore(now())

    private fun settleQuietly(row: TxRow) {
        if (!row.state.isFinal || row.kbSettledAt != null) return
        try {
            settler.settle(row)
        } catch (e: Exception) {
            // Kill Bill unavailable
            LOG.warn("Could not settle transaction {}; tried again later", row.transactionId, e)
        }
        // Not settled (Kill Bill busy, payment not found, nothing to do yet): back off instead of retrying each run.
        val after = transactions.findByRecord(row.recordId) ?: return
        if (after.kbSettledAt == null && after.state.isFinal && after.state != TxState.CANCELED) {
            transactions.deferSettle(row.recordId, now().plus(SETTLE_BACKOFF))
        }
    }

    private fun client(tenantId: UUID): MonobankAcquiring? =
        (tenants.get(tenantId) as? TenantSettings.ParseResult.Valid)?.settings?.merchantToken?.let(clients::forToken)

    private companion object {
        val LOG = LoggerFactory.getLogger(ReconcileJob::class.java)
        const val BATCH = 100
        val CHARGES = setOf(TransactionType.PURCHASE, TransactionType.AUTHORIZE)
        val FOLLOW_UPS = setOf(TransactionType.CAPTURE, TransactionType.VOID, TransactionType.REFUND)
        val MIN_AGE: Duration = Duration.ofMinutes(2)
        val SENDING_MARGIN: Duration = Duration.ofSeconds(60)
        val STATEMENT_LEAD: Duration = Duration.ofMinutes(5)
        val EXPIRY_MARGIN: Duration = Duration.ofMinutes(5)
        val RECHECKS: List<Duration> = listOf(Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(6))
        val GIVE_UP_AFTER: Duration = Duration.ofHours(24)
        val LATE_RECHECK: Duration = Duration.ofHours(6)
        val BROKEN_ROW_BACKOFF: Duration = Duration.ofMinutes(30)
        val SETTLE_BACKOFF: Duration = Duration.ofMinutes(5)
        val HOLD_WARNING_AGE: Duration = Duration.ofDays(7)
        const val STOP_WAIT_SECONDS = 10L
        val NOTIFICATION_RETENTION: Duration = Duration.ofDays(400)
    }
}
