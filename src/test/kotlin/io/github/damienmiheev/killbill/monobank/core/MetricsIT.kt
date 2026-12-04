/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.db.TxState
import io.github.damienmiheev.monobank.testkit.Fault
import io.github.damienmiheev.monobank.testkit.MonobankPaths
import io.github.damienmiheev.monobank.testkit.WebhookDelivery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.killbill.billing.payment.api.TransactionType
import java.time.Duration
import java.util.UUID

/** The values design A11 counts, on the paths that count them (real PostgreSQL, the fake monobank). */
class MetricsIT : ServiceHarness() {
    @Suppress("UNCHECKED_CAST")
    private fun calls(): Map<String, Long> = metrics.snapshot()["calls"] as Map<String, Long>

    private fun sql(statement: String) {
        dataSource.connection.use { c -> c.createStatement().use { it.execute(statement) } }
    }

    /** Any change of a row's state fails in the database until [dropStateTrap]. */
    private fun trapStateChanges() {
        sql(
            """
            create or replace function metrics_it_trap() returns trigger language plpgsql as
            ${'$'}${'$'} begin raise exception 'metrics_it: storing refused'; end ${'$'}${'$'};
            create trigger metrics_it_trap before update on monobank_transactions for each row
            when (new.state is distinct from old.state and new.state <> 'SENDING') execute function metrics_it_trap();
            """.trimIndent(),
        )
    }

    private fun dropStateTrap() = sql("drop trigger if exists metrics_it_trap on monobank_transactions")

    @Test
    fun `a merchant token monobank refuses is counted, and the call as refused`() {
        val (account, pm) = cardHolder()
        val tokenBefore = metrics.merchantTokenRefused.get()
        val refusedBefore = calls()["purchase.refused"] ?: 0
        fake.injectFault(
            MonobankPaths.WALLET_PAYMENT,
            Fault.response(403, """{"errCode":"FORBIDDEN","errText":"no"}"""),
        )

        val row = stored(payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "4.00")))

        assertThat(row.state).isEqualTo(TxState.CANCELED)
        assertThat(metrics.merchantTokenRefused.get()).isEqualTo(tokenBefore + 1)
        assertThat(calls()["purchase.refused"]).isEqualTo(refusedBefore + 1)
    }

    @Test
    fun `a merchant token refused while the job reads a status is counted too`() {
        // an UNKNOWN charge the job reads back from monobank once it is due
        val (account, pm) = cardHolder()
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.injectFault(MonobankPaths.WALLET_PAYMENT, Fault.timeout())
        val unknown = stored(payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "4.50")))
        fake.clearFaults()
        assertThat(unknown.state).isEqualTo(TxState.UNKNOWN)
        clock = clock.plus(Duration.ofMinutes(3))
        val before = metrics.merchantTokenRefused.get()
        fake.injectFault(MonobankPaths.ANY, Fault.response(403, """{"errCode":"FORBIDDEN","errText":"no"}"""))
        try {
            reconcile.runOnce()
        } finally {
            fake.clearFaults()
        }
        assertThat(metrics.merchantTokenRefused.get()).isGreaterThan(before)
    }

    @Test
    fun `each outcome of a call is counted under its operation`() {
        val (account, pm) = cardHolder()
        val before = calls()

        fun delta(key: String) = (calls()[key] ?: 0) - (before[key] ?: 0)

        stored(payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "1.50")))
        fake.injectFault(MonobankPaths.WALLET_PAYMENT, Fault.timeout())
        stored(payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "1.60")))
        fake.clearFaults()
        fake.pause()
        stored(
            payments.charge(
                op(
                    TransactionType.PURCHASE,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    null,
                    "1.70",
                    "hosted" to "true",
                ),
            ),
        )
        fake.resume()

        assertThat(delta("purchase.ok")).isEqualTo(1)
        assertThat(delta("purchase.unknown")).isEqualTo(1)
        assertThat(delta("purchase.unsent")).isEqualTo(1)
    }

    @Test
    fun `an answer held for review counts as review, a malformed one as unknown`() {
        val before = calls()

        fun delta(key: String) = (calls()[key] ?: 0) - (before[key] ?: 0)
        // monobank's answer in another currency: held for an operator
        val (a, pmA) = cardHolder()
        fake.injectFault(
            MonobankPaths.WALLET_PAYMENT,
            Fault.response(200, """{"invoiceId":"m1","status":"success","amount":100,"ccy":1}"""),
        )
        assertThat(stored(payments.charge(op(TransactionType.PURCHASE, a, UUID.randomUUID(), pmA, "1.00"))).state)
            .isEqualTo(TxState.REVIEW)
        // an answer without an invoice id: the SDK can't read it, the outcome stays unknown
        val (b, pmB) = cardHolder()
        fake.injectFault(
            MonobankPaths.WALLET_PAYMENT,
            Fault.response(200, """{"status":"success","amount":100,"ccy":980}"""),
        )
        assertThat(stored(payments.charge(op(TransactionType.PURCHASE, b, UUID.randomUUID(), pmB, "1.00"))).state)
            .isEqualTo(TxState.UNKNOWN)
        fake.clearFaults()

        assertThat(delta("purchase.review")).isEqualTo(1)
        assertThat(delta("purchase.unknown")).isEqualTo(1)
        assertThat(delta("purchase.error")).isEqualTo(0)
    }

    @Test
    fun `a call is counted by monobank's answer even when storing that answer failed`() {
        val (account, pm) = cardHolder()
        val before = calls()["purchase.ok"] ?: 0
        trapStateChanges()
        try {
            val answer = payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "4.20"))
            assertThat(stored(answer).state).isEqualTo(TxState.UNKNOWN)
        } finally {
            dropStateTrap()
        }
        assertThat(calls()["purchase.ok"]).isEqualTo(before + 1)
    }

    @Test
    fun `a row the job can't handle and a run that fails are counted, and the job goes on`() {
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        val page = hostedPage("4.30")
        fake.payInvoice(page.invoiceId!!)
        clock = clock.plus(Duration.ofMinutes(3))
        val rowsBefore = metrics.reconcileRowFailed.get()
        trapStateChanges()
        try {
            reconcile.runOnce()
        } finally {
            dropStateTrap()
        }
        assertThat(metrics.reconcileRowFailed.get()).isEqualTo(rowsBefore + 1)
        assertThat(transactions.findByRecord(page.recordId)!!.state).isEqualTo(TxState.PENDING)

        val runsBefore = metrics.reconcileRunFailed.get()
        sql("alter table monobank_transactions rename to monobank_transactions_away")
        try {
            reconcile.runSafely()
        } finally {
            sql("alter table monobank_transactions_away rename to monobank_transactions")
        }
        assertThat(metrics.reconcileRunFailed.get()).isEqualTo(runsBefore + 1)
    }

    @Test
    fun `open rows and the oldest one's age are set by a run`() {
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        val page = hostedPage("4.40")
        clock = clock.plus(Duration.ofMinutes(10))
        reconcile.runOnce()

        @Suppress("UNCHECKED_CAST")
        val open = metrics.snapshot()["open"] as Map<String, Long>

        @Suppress("UNCHECKED_CAST")
        val oldest = metrics.snapshot()["openOldestAgeSeconds"] as Map<String, Long>
        assertThat(transactions.findByRecord(page.recordId)!!.state).isEqualTo(TxState.PENDING)
        assertThat(open.getValue("pending")).isGreaterThanOrEqualTo(1)
        assertThat(oldest.getValue("pending")).isGreaterThanOrEqualTo(Duration.ofMinutes(10).seconds)
    }
}
