/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.api.transactionProperties
import io.github.damienmiheev.killbill.monobank.db.TxRow
import io.github.damienmiheev.killbill.monobank.db.TxState
import io.github.damienmiheev.monobank.testkit.FakeMonobankAcquiring
import io.github.damienmiheev.monobank.testkit.Fault
import io.github.damienmiheev.monobank.testkit.MonobankPaths
import io.github.damienmiheev.monobank.testkit.WebhookDelivery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.killbill.billing.catalog.api.Currency
import org.killbill.billing.payment.api.TransactionType
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Charges in EUR and USD (design A5, "Converted charges"), on a merchant without receipts or split payments. */
abstract class ConvertedIT(
    private val statusFailsAfterRefund: Boolean,
) : ServiceHarness() {
    override fun newFake(): FakeMonobankAcquiring =
        FakeMonobankAcquiring
            .builder()
            .conversionRate(Currency.EUR.numeric(), BigDecimal("47.8737"))
            .brokenStatusAfterConvertedRefund(statusFailsAfterRefund)
            .build()
            .start()

    // the tenant sends baskets for its hryvnia charges
    override val basketConfig = "org.killbill.billing.plugin.monobank.basketItemCode=seqra"
    override val extraTenantConfig = "org.killbill.billing.plugin.monobank.currencies=UAH,EUR,USD"

    private fun euro(
        type: TransactionType,
        account: UUID,
        payment: UUID,
        pm: UUID?,
        amount: String,
        vararg props: Pair<String, String>,
    ) = op(type, account, payment, pm, amount, *props).copy(currency = Currency.EUR)

    private fun euroPage(amount: String): Pair<Operation, TxRow> {
        val pm = UUID.randomUUID()
        val account = UUID.randomUUID()
        paymentMethods.add(tenantId, account, pm)
        val op =
            euro(
                TransactionType.PURCHASE,
                account,
                UUID.randomUUID(),
                pm,
                amount,
                "hosted" to "true",
                "saveCard" to "true",
            )
        return op to stored(payments.charge(op))
    }

    /** A saved-card charge in euro whose webhook never came: the hryvnia isn't known yet. */
    private fun euroByCard(amount: String): Pair<Operation, TxRow> {
        val (account, pm) = cardHolder()
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        val op = euro(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, amount)
        val row = stored(payments.charge(op))
        fake.dropPendingWebhooks { true }
        fake.setWebhookDelivery(WebhookDelivery.AUTOMATIC)
        return op to row
    }

    private fun refund(
        charge: Operation,
        amount: String,
    ): TxRow =
        stored(
            payments.refund(
                euro(TransactionType.REFUND, charge.accountId, charge.paymentId, charge.paymentMethodId, amount),
            ),
        )

    private fun row(row: TxRow): TxRow = transactions.findByRecord(row.recordId)!!

    private fun cancels() = fake.requests().filter { it.path == MonobankPaths.INVOICE_CANCEL }.map { it.body }

    @Test
    fun `a page in euro is paid in hryvnia, told to Kill Bill in euro and refunded in parts to the last kopiyka`() {
        val (op, page) = euroPage("49.00")
        val created = fake.requests().last { it.path == MonobankPaths.INVOICE_CREATE }.body
        assertThat(created).contains("\"amount\":4900", "\"ccy\":978").doesNotContain("basketOrder")

        fake.payInvoice(page.invoiceId!!)
        val paid = awaitRow(page) { it.state == TxState.SUCCESS }
        assertThat(fake.invoice(page.invoiceId)!!.statusJson).contains("\"ccy\":980")
        assertThat(paid.amountMinor to paid.currency).isEqualTo(4900L to "EUR")
        assertThat(paid.processedAmountMinor).isEqualTo(4900)
        assertThat(paid.convertedAmountMinor).isEqualTo(234_581) // 49 × 47.8737 = 2345.81
        assertThat(transactionProperties(paid).map { it.key to it.value })
            .contains("convertedAmount" to "234581")
            .noneMatch { it.first == "amountStep" }

        val before = cancels().size
        for ((amount, minor) in listOf("16.33" to 1633L, "16.33" to 1633L, "16.34" to 1634L)) {
            val row = awaitRow(refund(op, amount)) { it.state.isFinal }
            assertThat(row.state).isEqualTo(TxState.SUCCESS)
            assertThat(row.processedAmountMinor to row.currency).isEqualTo(minor to "EUR")
        }
        val sent = transactions.findByPayment(op.paymentId).filter { it.type == TransactionType.REFUND }
        assertThat(sent.sumOf { it.convertedAmountMinor!! }).isEqualTo(234_581)
        assertThat(cancels().drop(before)).hasSize(3).noneMatch { it.contains("items") }
        val more = euro(TransactionType.REFUND, op.accountId, op.paymentId, op.paymentMethodId, "0.01")
        assertThat(refusalCode(payments.refund(more))).isEqualTo(PaymentService.INVALID_OPERATION)
    }

    @Test
    fun `the card saved on a euro page is charged in euro and refunded in full`() {
        val (op, page) = euroPage("49.00")
        fake.payInvoice(page.invoiceId!!)
        awaitRow(page) { it.state == TxState.SUCCESS }
        awaitCard(op.paymentMethodId!!)
        val renewal = euro(TransactionType.PURCHASE, op.accountId, UUID.randomUUID(), op.paymentMethodId, "29.00")

        val charged = stored(payments.charge(renewal))

        assertThat(charged.state).isEqualTo(TxState.SUCCESS)
        assertThat(charged.processedAmountMinor).isEqualTo(2900)
        assertThat(fake.requests().last { it.path == MonobankPaths.WALLET_PAYMENT }.body).doesNotContain("basketOrder")
        // the answer speaks euro; the hryvnia comes with the webhook
        assertThat(awaitRow(charged) { it.convertedAmountMinor != null }.convertedAmountMinor).isEqualTo(138_834)
        val back = awaitRow(refund(renewal, "29.00")) { it.state.isFinal }
        assertThat(back.state to back.convertedAmountMinor).isEqualTo(TxState.SUCCESS to 138_834L)
    }

    @Test
    fun `a refund waits, canceled with nothing sent, until monobank tells the hryvnia paid`() {
        val (op, charged) = euroByCard("10.00")
        assertThat(row(charged).convertedAmountMinor).isNull()
        fake.injectFault(MonobankPaths.INVOICE_STATUS, Fault.response(503, "{}"))
        val before = cancels().size

        val early = refund(op, "4.00")

        assertThat(early.state).isEqualTo(TxState.CANCELED)
        assertThat(early.errorCode).isEqualTo(PaymentService.REFUND_AMOUNT_UNKNOWN)
        assertThat(cancels()).hasSize(before)

        fake.clearFaults()
        val again = awaitRow(refund(op, "4.00")) { it.state.isFinal }
        assertThat(again.state to again.convertedAmountMinor).isEqualTo(TxState.SUCCESS to 19_150L)
        assertThat(row(charged).convertedAmountMinor).isEqualTo(47_874)
    }

    @Test
    fun `the hryvnia is read from the statement when the status fails for good`() {
        val (op, _) = euroByCard("10.00")
        fake.injectFault(MonobankPaths.INVOICE_STATUS, Fault.response(500, INTERNAL_ERROR))
        val back = refund(op, "10.00")
        assertThat(back.convertedAmountMinor).isEqualTo(47_874)
        fake.clearFaults()
        assertThat(awaitRow(back) { it.state.isFinal }.state).isEqualTo(TxState.SUCCESS)
    }

    @Test
    fun `a refund whose answer and webhook were lost is found, beside an equal one that came before it`() {
        val (op, _) = euroByCard("10.00")
        val first = awaitRow(refund(op, "5.00")) { it.state.isFinal }
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeout())
        val lost = refund(op, "5.00")
        fake.clearFaults()
        fake.dropPendingWebhooks { true }
        assertThat(lost.state).isEqualTo(TxState.UNKNOWN)

        reconcileAfter(Duration.ofMinutes(3))

        assertThat(first.state).isEqualTo(TxState.SUCCESS)
        assertThat(row(lost).state).isEqualTo(TxState.SUCCESS)
        assertThat(settled.map { it.recordId }).contains(lost.recordId)
    }

    @Test
    fun `a refund that never reached monobank is held for review, not failed, after a day`() {
        val (op, _) = euroByCard("10.00")
        val first = awaitRow(refund(op, "5.00")) { it.state.isFinal }
        assertThat(first.state).isEqualTo(TxState.SUCCESS)
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeoutWithoutProcessing())
        val lost = refund(op, "5.00")
        fake.clearFaults()

        reconcileAfter(Duration.ofMinutes(3))
        assertThat(row(lost).state).isEqualTo(TxState.UNKNOWN)
        reconcileAfter(Duration.ofHours(25))

        assertThat(row(lost).state to row(lost).errorCode).isEqualTo(TxState.REVIEW to "OPERATION_STALE")
    }

    @Test
    fun `of two part refunds at once one waits its turn, and each sends its own share`() {
        val (op, _) = euroByCard("10.00")
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.delay(Duration.ofSeconds(1)))
        val pool = Executors.newFixedThreadPool(2)
        val calls =
            List(2) {
                Callable {
                    payments.refund(
                        euro(TransactionType.REFUND, op.accountId, op.paymentId, op.paymentMethodId, "3.33"),
                    )
                }
            }
        val answers = pool.invokeAll(calls).map { it.get() }
        pool.shutdown()
        fake.clearFaults()
        assertThat(answers.filterIsInstance<Answer.Refused>().map { it.code })
            .containsExactly(PaymentService.PREVIOUS_OPERATION_UNRESOLVED)
        answers.filterIsInstance<Answer.Stored>().forEach { awaitRow(it.row) { row -> row.state.isFinal } }
        awaitRow(refund(op, "3.33")) { it.state.isFinal }
        awaitRow(refund(op, "3.34")) { it.state.isFinal }

        val refunds = transactions.findByPayment(op.paymentId).filter { it.type == TransactionType.REFUND }
        assertThat(refunds.map { it.state }).containsOnly(TxState.SUCCESS)
        // each sent its own share of what was refunded so far, in the order they were claimed
        var euros = 0L
        var kopiykas = 0L
        for (row in refunds.sortedBy { it.recordId }) {
            euros += row.amountMinor
            kopiykas += row.convertedAmountMinor!!
            assertThat(kopiykas).isEqualTo((47_874 * euros + 500) / 1000)
        }
        assertThat(euros to kopiykas).isEqualTo(1000L to 47_874L)
    }

    @Test
    fun `an answer in the wrong unit is held for review with what monobank took`() {
        val (_, page) = euroPage("49.00")
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(page.invoiceId!!)
        fake.dropPendingWebhooks { true }
        val wrong = fake.invoice(page.invoiceId)!!.statusJson.replace("234581", "4901")
        handler.handle(wrong.toByteArray(), fake.signer.sign(wrong), null)

        val held = row(page)
        assertThat(held.state).isEqualTo(TxState.REVIEW)
        assertThat(held.processedAmountMinor).isNull()
        assertThat(held.convertedAmountMinor).isEqualTo(4901)
    }

    @Test
    fun `an amount monobank could not have taken is never refunded by, even once an operator accepts the charge`() {
        val (op, page) = euroPage("49.00")
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(page.invoiceId!!)
        fake.dropPendingWebhooks { true }
        val wrong = fake.invoice(page.invoiceId)!!.statusJson.replace("234581", "4901")
        handler.handle(wrong.toByteArray(), fake.signer.sign(wrong), null)
        reviewed[page.recordId] = TxState.SUCCESS
        reconcile.runOnce()
        assertThat(row(page).state).isEqualTo(TxState.SUCCESS)

        val back = refund(op, "49.00")

        assertThat(back.convertedAmountMinor).isEqualTo(234_581) // asked again
        assertThat(row(page).convertedAmountMinor).isEqualTo(234_581)
    }

    @Test
    fun `a refund that never reached monobank isn't taken for an equal one made in the cabinet before it`() {
        val (op, charged) = euroByCard("10.00")
        fake.refundExternally(charged.invoiceId!!, 23_937)
        clock = clock.plus(Duration.ofMinutes(5))
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeoutWithoutProcessing())
        val lost = refund(op, "5.00")
        fake.clearFaults()
        assertThat(lost.convertedAmountMinor).isEqualTo(23_937)

        reconcileAfter(Duration.ofMinutes(3))

        assertThat(row(lost).state).isEqualTo(TxState.UNKNOWN)
    }

    @Test
    fun `a lost refund beside a cabinet one made after it is never closed by the wrong entry`() {
        val (op, charged) = euroByCard("10.00")
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeoutWithoutProcessing())
        val lost = refund(op, "5.00")
        fake.clearFaults()
        fake.refundExternally(charged.invoiceId!!, 1000)

        reconcileAfter(Duration.ofMinutes(3))

        // told apart by our reference while the status works; an operator's while only the statement tells
        assertThat(row(lost).state).isEqualTo(if (statusFailsAfterRefund) TxState.REVIEW else TxState.UNKNOWN)
    }

    @Test
    fun `a refund that stopped before monobank was called is closed as not sent, and may be tried again`() {
        val (op, _) = euroByCard("10.00")
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeoutWithoutProcessing())
        val stopped = refund(op, "5.00")
        fake.clearFaults()
        // Kill Bill died after the claim, before the hryvnia was worked out
        sql("state = 'SENDING', converted_amount_minor = null", stopped)

        reconcileAfter(Duration.ofMinutes(3))

        assertThat(row(stopped).state to row(stopped).errorCode)
            .isEqualTo(TxState.CANCELED to PaymentService.REFUND_AMOUNT_UNKNOWN)
        assertThat(transactions.noteRefundShare(stopped.recordId, 1)).isFalse() // a late call can't send it
        assertThat(awaitRow(refund(op, "10.00")) { it.state.isFinal }.convertedAmountMinor).isEqualTo(47_874)
    }

    @Test
    fun `nothing is refunded after a refund whose hryvnia isn't known`() {
        val (op, _) = euroByCard("10.00")
        val first = awaitRow(refund(op, "1.00")) { it.state.isFinal }
        sql("converted_amount_minor = null", first)
        val before = cancels().size

        val next = refund(op, "1.00")

        assertThat(next.state to next.errorCode)
            .isEqualTo(TxState.CANCELED to PaymentService.REFUND_AMOUNT_UNKNOWN)
        assertThat(cancels()).hasSize(before)
    }

    @Test
    fun `a paid page whose webhooks were lost settles though its status fails for good`() {
        val (_, page) = euroPage("10.00")
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(page.invoiceId!!)
        fake.refundExternally(page.invoiceId, 1000)
        fake.dropPendingWebhooks { true }

        // Kill Bill's own read never waits for a statement
        val before = fake.requestCount(MonobankPaths.STATEMENT)
        val read = payments.refreshIfOpen(row(page))
        assertThat(read.state).isEqualTo(if (statusFailsAfterRefund) TxState.PENDING else TxState.SUCCESS)
        assertThat(fake.requestCount(MonobankPaths.STATEMENT)).isEqualTo(before)

        // the job looks at a page once it has expired
        reconcileAfter(Duration.ofHours(25))
        assertThat(row(page).state).isEqualTo(TxState.SUCCESS)
        assertThat(row(page).convertedAmountMinor).isEqualTo(47_874)
    }

    @Test
    fun `a charge the statement showed is never closed as failed, whatever monobank answers later`() {
        val (_, charged) = euroByCard("10.00")
        // its answer was lost, and the statement showed the invoice a day later
        sql("state = 'UNKNOWN', converted_amount_minor = null, kb_settled_at = null, next_check_at = now()", charged)
        fake.injectFault(MonobankPaths.INVOICE_STATUS, Fault.response(500, INTERNAL_ERROR), 1000)
        fake.injectFault(MonobankPaths.STATEMENT, Fault.response(503, "{}"), 1000)
        reconcileAfter(Duration.ofHours(25))
        assertThat(row(charged).state).isEqualTo(TxState.UNKNOWN)

        fake.clearFaults()
        reconcileAfter(Duration.ofHours(12))
        assertThat(row(charged).state).isEqualTo(TxState.SUCCESS)
    }

    @Test
    fun `a card whose page can't be read any more is given up after a day`() {
        val (op, page) = euroPage("10.00")
        fake.payInvoice(page.invoiceId!!)
        awaitRow(page) { it.state == TxState.SUCCESS }
        awaitCard(op.paymentMethodId!!)
        dataSource.connection.use { c ->
            c.createStatement().use {
                it.executeUpdate(
                    "update monobank_payment_methods set card_status = 'PENDING' " +
                        "where kb_payment_method_id = '${op.paymentMethodId}'",
                )
            }
        }
        fake.injectFault(MonobankPaths.INVOICE_STATUS, Fault.response(500, INTERNAL_ERROR), 1000)
        reconcileAfter(Duration.ofMinutes(3))
        assertThat(paymentMethods.find(op.paymentMethodId)!!.cardStatus.name).isEqualTo("PENDING")
        reconcileAfter(Duration.ofHours(25))
        assertThat(paymentMethods.find(op.paymentMethodId)!!.cardStatus.name).isEqualTo("FAILED")
        fake.clearFaults()
    }

    @Test
    fun `a refund isn't sent when monobank told the hryvnia too late for Kill Bill`() {
        val (op, charged) = euroByCard("10.00")
        val before = cancels().size
        var seconds = 0L
        nanoTime = { Duration.ofSeconds(27 * seconds++).toNanos() } // each answer takes 27 s

        val late = refund(op, "4.00")

        assertThat(late.state to late.errorCode)
            .isEqualTo(TxState.CANCELED to PaymentService.REFUND_AMOUNT_UNKNOWN)
        assertThat(cancels()).hasSize(before)
        assertThat(row(charged).convertedAmountMinor).isEqualTo(47_874) // kept for the next try
        nanoTime = System::nanoTime
        fake.injectFault(MonobankPaths.INVOICE_STATUS, Fault.response(503, "{}"))
        assertThat(refund(op, "4.00").convertedAmountMinor).isEqualTo(19_150)
    }

    @Test
    fun `the job never closes a refund that got its share since the job read it`() {
        val (op, _) = euroByCard("10.00")
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeoutWithoutProcessing())
        val sent = refund(op, "5.00")
        assertThat(sent.convertedAmountMinor).isEqualTo(23_937)
        for (state in listOf("SENDING", "UNKNOWN")) {
            sql("state = '$state'", sent)
            assertThat(transactions.closeNeverSentRefund(sent.recordId, "X", "x")).isFalse()
            assertThat(row(sent).state.name).isEqualTo(state)
        }
    }

    @Test
    fun `a lost refund is looked for at the charge that paid, not at a declined one before it`() {
        val (op, _) = euroByCard("10.00")
        val declined = euro(TransactionType.PURCHASE, op.accountId, op.paymentId, op.paymentMethodId, "10.00")
        fake.injectFault(MonobankPaths.WALLET_PAYMENT, Fault.response(400, NOT_ENOUGH_MONEY))
        val failed = stored(payments.charge(declined))
        fake.clearFaults()
        sql("record_id = -record_id, invoice_id = 'declined'", failed) // as if it was declined before the other paid
        val first = awaitRow(refund(op, "5.00")) { it.state.isFinal } // from now on the status may be broken
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeout())
        val lost = refund(op, "5.00")
        fake.clearFaults()
        fake.dropPendingWebhooks { true }

        reconcileAfter(Duration.ofMinutes(3))

        assertThat(listOf(row(first).state, row(lost).state)).containsOnly(TxState.SUCCESS)
    }

    @Test
    fun `dollars work the same`() {
        val (account, pm) = cardHolder()
        val op = op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "20.00").copy(currency = Currency.USD)
        val paid = awaitRow(stored(payments.charge(op))) { it.convertedAmountMinor != null }
        assertThat(paid.processedAmountMinor to paid.currency).isEqualTo(2000L to "USD")
        val back =
            op(TransactionType.REFUND, account, op.paymentId, pm, "20.00").copy(currency = Currency.USD)
        val refunded = awaitRow(stored(payments.refund(back))) { it.state.isFinal }
        assertThat(refunded.state to refunded.convertedAmountMinor).isEqualTo(TxState.SUCCESS to 91_020L)
    }

    /** Runs the job until every row had its turn: one statement is read per interval, and other tests leave rows. */
    private fun reconcileAfter(wait: Duration) {
        clock = clock.plus(wait)
        repeat(10) {
            reconcile.runOnce()
            clock = clock.plus(Duration.ofSeconds(2))
        }
    }

    private fun sql(
        change: String,
        row: TxRow,
    ) = dataSource.connection.use { c ->
        c.createStatement().use {
            it.executeUpdate("update monobank_transactions set $change where record_id = ${row.recordId}")
        }
    }

    @Test
    fun `holds, other currencies and receipt items are refused before monobank is called`() {
        val (account, pm) = cardHolder()
        val (paid, _) = euroByCard("10.00")
        val before = fake.requests().size
        val basket = "basketOrder" to """[{"name":"A","qty":1,"sum":500,"code":"a"}]"""

        val hold = euro(TransactionType.AUTHORIZE, account, UUID.randomUUID(), pm, "5.00")
        assertThat(refusalCode(payments.charge(hold))).isEqualTo(PaymentService.CURRENCY_NOT_SUPPORTED)
        val pounds = op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "5.00").copy(currency = Currency.GBP)
        assertThat(refusalCode(payments.charge(pounds))).isEqualTo(PaymentService.CURRENCY_NOT_SUPPORTED)
        val withItems = euro(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "5.00", basket)
        assertThat(refusalCode(payments.charge(withItems))).isEqualTo(PaymentService.INVALID_BASKET)
        val back =
            euro(TransactionType.REFUND, paid.accountId, paid.paymentId, paid.paymentMethodId, "5.00", basket)
        assertThat(refusalCode(payments.refund(back))).isEqualTo(PaymentService.INVALID_BASKET)
        assertThat(fake.requests()).hasSize(before)
    }

    @Test
    fun `a hryvnia hold still works on the same tenant`() {
        val (account, pm, payment) = hold()
        val voided = stored(payments.void(op(TransactionType.VOID, account, payment, pm, null)))
        assertThat(awaitRow(voided) { it.state.isFinal }.state).isEqualTo(TxState.SUCCESS)
    }

    private fun Currency.numeric(): Int =
        java.util.Currency
            .getInstance(name)
            .numericCode

    private companion object {
        const val NOT_ENOUGH_MONEY = """{"errCode":"INSUFFICIENT_FUNDS","errText":"not enough money"}"""
        const val INTERNAL_ERROR = """{"errCode":"INTERNAL_ERROR","errText":"unexpected end of JSON input"}"""
    }
}

/** monobank as its test merchant was: the invoice's status fails for good after a refund. */
class ConvertedStatusFailsIT : ConvertedIT(statusFailsAfterRefund = true)

/** monobank as the live merchant answered: the status keeps working. */
class ConvertedStatusWorksIT : ConvertedIT(statusFailsAfterRefund = false)
