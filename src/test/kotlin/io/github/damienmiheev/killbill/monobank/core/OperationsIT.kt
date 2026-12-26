/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import com.sun.net.httpserver.HttpServer
import io.github.damienmiheev.killbill.monobank.config.SystemSettings
import io.github.damienmiheev.killbill.monobank.config.TenantSettingsProvider
import io.github.damienmiheev.killbill.monobank.crypto.CardTokenCipher
import io.github.damienmiheev.killbill.monobank.db.CardStatus
import io.github.damienmiheev.killbill.monobank.db.Db
import io.github.damienmiheev.killbill.monobank.db.NotificationDao
import io.github.damienmiheev.killbill.monobank.db.PaymentMethodDao
import io.github.damienmiheev.killbill.monobank.db.TransactionDao
import io.github.damienmiheev.killbill.monobank.db.TxRow
import io.github.damienmiheev.killbill.monobank.db.TxState
import io.github.damienmiheev.killbill.monobank.mono.MonobankClients
import io.github.damienmiheev.killbill.monobank.reconcile.ReconcileJob
import io.github.damienmiheev.monobank.testkit.FakeMonobankAcquiring
import io.github.damienmiheev.monobank.testkit.Fault
import io.github.damienmiheev.monobank.testkit.MonobankPaths
import io.github.damienmiheev.monobank.testkit.SplitReceiver
import io.github.damienmiheev.monobank.testkit.WebhookDelivery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.killbill.billing.catalog.api.Currency
import org.killbill.billing.payment.api.PluginProperty
import org.killbill.billing.payment.api.TransactionType
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Holds, capture and void, refunds, review, settling, reconcile, giving up pages and health. */
class OperationsIT : ServiceHarness() {
    @Test
    fun `a refund whose answer was lost is settled from the invoice's cancel list`() {
        val (account, pm) = cardHolder()
        val payment = UUID.randomUUID()
        assertThat(
            stored(payments.charge(op(TransactionType.PURCHASE, account, payment, pm, "20.00"))).state,
        ).isEqualTo(TxState.SUCCESS)

        fake.setWebhookDelivery(WebhookDelivery.MANUAL) // the answer and the webhook are both lost
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.timeout())
        val refund = stored(payments.refund(op(TransactionType.REFUND, account, payment, pm, "5.00")))
        fake.clearFaults()
        assertThat(refund.state).isEqualTo(TxState.UNKNOWN)

        val tooMuch = payments.refund(op(TransactionType.REFUND, account, payment, pm, "20.00"))
        assertThat(tooMuch).isInstanceOf(Answer.Refused::class.java)

        fake.dropPendingWebhooks { true }
        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(awaitRow(refund) { it.state.isFinal }.state).isEqualTo(TxState.SUCCESS)
    }

    @Test
    fun `a hold is captured once, and every capture or void after that is refused without a call`() {
        val (account, pm, payment) = hold()

        assertThat(refusalCode(payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "10.01"))))
            .isEqualTo(PaymentService.INVALID_OPERATION)
        // a basket that does not add up is refused before anything is stored or sent
        val finalizeBefore = fake.requestCount(MonobankPaths.INVOICE_FINALIZE)
        val badBasket = """[{"name":"A","qty":1,"sum":100,"code":"a"}]"""
        assertThat(
            refusalCode(
                payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "5.00", "basketOrder" to badBasket)),
            ),
        ).isEqualTo(PaymentService.INVALID_BASKET)
        assertThat(fake.requestCount(MonobankPaths.INVOICE_FINALIZE)).isEqualTo(finalizeBefore)
        val usd = op(TransactionType.CAPTURE, account, payment, pm, "5.00").copy(currency = Currency.USD)
        assertThat(refusalCode(payments.capture(usd))).isEqualTo(PaymentService.INVALID_OPERATION)

        val finalizeCalls = fake.requestCount(MonobankPaths.INVOICE_FINALIZE)
        val captured = stored(payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "6.00")))
        assertThat(captured.state).isEqualTo(TxState.SUCCESS)
        assertThat(captured.processedAmountMinor).isEqualTo(600)
        // A merchant with receipts or split payments refuses a partial finalize without items (seen live: 1001).
        val finalize = fake.requests().last { it.path == MonobankPaths.INVOICE_FINALIZE }.body
        assertThat(
            finalize,
        ).contains("\"items\"", "\"sum\":100", "\"qty\":6.00", "\"splitReceiverId\":\"${SplitReceiver.DEFAULT.id}\"")

        val cancelCalls = fake.requestCount(MonobankPaths.INVOICE_CANCEL)
        assertThat(refusalCode(payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "1.00"))))
            .isEqualTo(PaymentService.INVALID_OPERATION)
        assertThat(refusalCode(payments.void(op(TransactionType.VOID, account, payment, pm, null))))
            .isEqualTo(PaymentService.INVALID_OPERATION)
        assertThat(fake.requestCount(MonobankPaths.INVOICE_FINALIZE) - finalizeCalls).isEqualTo(1)
        assertThat(fake.requestCount(MonobankPaths.INVOICE_CANCEL)).isEqualTo(cancelCalls)

        // what was captured can be refunded, in its own currency only and never above the captured amount
        assertThat(
            refusalCode(
                payments.refund(op(TransactionType.REFUND, account, payment, pm, "2.00", "basketOrder" to badBasket)),
            ),
        ).isEqualTo(PaymentService.INVALID_BASKET)
        val usdRefund = op(TransactionType.REFUND, account, payment, pm, "1.00").copy(currency = Currency.USD)
        assertThat(refusalCode(payments.refund(usdRefund))).isEqualTo(PaymentService.INVALID_OPERATION)
        assertThat(refusalCode(payments.refund(op(TransactionType.REFUND, account, payment, pm, "6.01"))))
            .isEqualTo(PaymentService.INVALID_OPERATION)
        // monobank is still settling the partial capture: it refuses the refund (1004), nothing is refunded and the
        // refused row does not block the retry
        val early = stored(payments.refund(op(TransactionType.REFUND, account, payment, pm, "6.00")))
        assertThat(early.state).isEqualTo(TxState.CANCELED)
        assertThat(early.errorCode).isEqualTo(PaymentService.CAPTURE_SETTLING)
        // any other 1004 ("not found") keeps monobank's own code and text
        fake.injectFault(
            MonobankPaths.INVOICE_CANCEL,
            Fault.response(404, """{"errCode":"1004","errText":"invoice not found"}"""),
        )
        val notFound = stored(payments.refund(op(TransactionType.REFUND, account, payment, pm, "6.00")))
        fake.clearFaults()
        assertThat(notFound.errorCode).isEqualTo("1004")
        assertThat(notFound.errorMessage).isEqualTo("invoice not found")
        fake.settleFinalize(captured.invoiceId!!)
        val refund = stored(payments.refund(op(TransactionType.REFUND, account, payment, pm, "6.00")))
        assertThat(awaitRow(refund) { it.state.isFinal }.state).isEqualTo(TxState.SUCCESS)
        val cancel = fake.requests().last { it.path == MonobankPaths.INVOICE_CANCEL }.body
        assertThat(
            cancel,
        ).contains("\"items\"", "\"sum\":100", "\"qty\":6.00", "\"splitReceiverId\":\"${SplitReceiver.DEFAULT.id}\"")
    }

    @Test
    fun `a capture and a void racing on one hold reach monobank once`() {
        val (account, pm, payment) = hold()
        fake.injectFault(MonobankPaths.INVOICE_FINALIZE, Fault.delay(Duration.ofMillis(800)))
        fake.injectFault(MonobankPaths.INVOICE_CANCEL, Fault.delay(Duration.ofMillis(800)))
        val before =
            fake.requestCount(MonobankPaths.INVOICE_FINALIZE) + fake.requestCount(MonobankPaths.INVOICE_CANCEL)
        val pool = Executors.newFixedThreadPool(2)
        val answers =
            pool
                .invokeAll(
                    listOf(
                        Callable { payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "10.00")) },
                        Callable { payments.void(op(TransactionType.VOID, account, payment, pm, null)) },
                    ),
                ).map { it.get() }
        pool.shutdown()

        assertThat(answers.filterIsInstance<Answer.Stored>()).hasSize(1)
        assertThat(answers.filterIsInstance<Answer.Refused>()).hasSize(1)
        val after =
            fake.requestCount(MonobankPaths.INVOICE_FINALIZE) + fake.requestCount(MonobankPaths.INVOICE_CANCEL)
        assertThat(after - before).isEqualTo(1)
    }

    @Test
    fun `an unused hold is voided, counted when it nears monobank's 9 days, and not captured after them`() {
        // every hold already in the table is older than 7 days at the time checked below
        val earlier = transactions.holdsOlderThan(clock.plus(Duration.ofDays(1)))
        val (account, pm, payment) = hold()
        clock = clock.plus(Duration.ofDays(8))
        reconcile.runOnce()
        assertThat(metrics.holdsNearExpiry.get()).isEqualTo(earlier + 1)

        clock = clock.plus(Duration.ofDays(2))
        assertThat(refusalCode(payments.capture(op(TransactionType.CAPTURE, account, payment, pm, "10.00"))))
            .isEqualTo(PaymentService.INVALID_OPERATION)

        val (account2, pm2, payment2) = hold()
        val voided = stored(payments.void(op(TransactionType.VOID, account2, payment2, pm2, null)))
        assertThat(awaitRow(voided) { it.state.isFinal }.state).isEqualTo(TxState.SUCCESS)
        assertThat(fake.invoice(voided.invoiceId!!)!!.status).isEqualTo("reversed")
    }

    @Test
    fun `a webhook that arrives while the call still runs is settled by the call's own answer only`() {
        val (account, pm) = cardHolder()
        fake.injectFault(MonobankPaths.WALLET_PAYMENT, Fault.answerAfterWebhooks())
        val paid = stored(payments.charge(op(TransactionType.PURCHASE, account, UUID.randomUUID(), pm, "4.00")))

        assertThat(paid.state).isEqualTo(TxState.SUCCESS)
        assertThat(paid.kbSettledAt).isNotNull
        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(settled.map { it.recordId }).doesNotContain(paid.recordId)
    }

    @Test
    fun `a row held for review stays out of Kill Bill until an operator fixes it there`() {
        val page = hostedPage("8.00")
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(page.invoiceId!!)
        fake.dropPendingWebhooks { true }
        val body = fake.invoice(page.invoiceId)!!.statusJson.replace("\"amount\":800", "\"amount\":1")
        handler.handle(body.toByteArray(), fake.signer.sign(body), null)
        assertThat(transactions.findByRecord(page.recordId)!!.state).isEqualTo(TxState.REVIEW)

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        val held = transactions.findByRecord(page.recordId)!!
        assertThat(held.state).isEqualTo(TxState.REVIEW)
        assertThat(held.invoiceId).isEqualTo(page.invoiceId)
        assertThat(settled.map { it.recordId }).doesNotContain(page.recordId)

        reviewed[page.recordId] = TxState.SUCCESS
        reconcile.runOnce()
        val closed = transactions.findByRecord(page.recordId)!!
        assertThat(closed.state).isEqualTo(TxState.SUCCESS)
        assertThat(closed.kbSettledAt).isNotNull
        // monobank's amount stays on the row; Kill Bill is told, and refunds are capped by, the row's own amount
        assertThat(held.processedAmountMinor).isEqualTo(1)
        assertThat(closed.processedAmountMinor).isEqualTo(1)
        assertThat(closed.killBillAmountMinor).isEqualTo(800)
        val above = payments.refund(op(TransactionType.REFUND, page.accountId, page.paymentId, null, "8.01"))
        assertThat(refusalCode(above)).isEqualTo(PaymentService.INVALID_OPERATION)
        val full = stored(payments.refund(op(TransactionType.REFUND, page.accountId, page.paymentId, null, "8.00")))
        assertThat(full.state).isIn(TxState.SUCCESS, TxState.PENDING)
    }

    @Test
    fun `a settle that fails is tried again later, not on every run`() {
        val page = hostedPage()
        val attempts =
            java.util.concurrent.atomic
                .AtomicInteger()
        settleHook = {
            if (it.recordId == page.recordId) {
                attempts.incrementAndGet()
                throw IllegalStateException("Kill Bill is down")
            }
        }
        fake.payInvoice(page.invoiceId!!)
        awaitRow(page) { it.state == TxState.SUCCESS }
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (attempts.get() == 0) {
            check(System.nanoTime() < deadline) { "the webhook never tried to settle" }
            Thread.sleep(50)
        }
        assertThat(attempts.get()).isEqualTo(1) // the webhook tried

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(attempts.get()).isEqualTo(2) // the job tried once, then backs off

        clock = clock.plus(Duration.ofSeconds(30))
        reconcile.runOnce()
        assertThat(attempts.get()).isEqualTo(2)

        settleHook = {}
        clock = clock.plus(Duration.ofMinutes(10))
        reconcile.runOnce()
        assertThat(transactions.findByRecord(page.recordId)!!.kbSettledAt).isNotNull
    }

    @Test
    fun `a card removal that may still wait for monobank's answer is left alone by the reconcile job`() {
        val (account, pm) = cardHolder()
        // where `delete` is while monobank has its call: the row is deleted, the token still there
        paymentMethods.setStatus(pm, CardStatus.DELETED, setOf(CardStatus.ACTIVE))

        reconcile.runOnce()
        clock = clock.plus(Duration.ofSeconds(119))
        reconcile.runOnce()
        assertThat(removals(account)).isZero()

        clock = clock.plus(Duration.ofSeconds(2))
        reconcile.runOnce()
        assertThat(removals(account)).isEqualTo(1)
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
    }

    @Test
    fun `a card removal that failed is sent again by the job only, and by one node`() {
        val (account, pm) = cardHolder()
        failRemoval(pm, Fault.timeoutWithoutProcessing())
        clock = clock.plus(Duration.ofMinutes(3))

        cards.delete(pm) // Kill Bill deletes the method once more: the job may be at it
        assertThat(removals(account)).isEqualTo(1)

        val olderThan = clock.minus(Duration.ofMinutes(2))
        // another node takes the row after this one has read it
        cards.retryRemovals(olderThan, 100) { paymentMethods.claimRemoval(pm, olderThan) }
        reconcile.runOnce()
        assertThat(removals(account)).isEqualTo(1)

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(removals(account)).isEqualTo(2)
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
    }

    @Test
    fun `a card saved again before its failed removal is retried stays at monobank`() {
        val (account, pm) = cardHolder()
        failRemoval(pm, Fault.timeoutWithoutProcessing())
        val deleted = paymentMethods.find(pm)!!
        val again = UUID.randomUUID()
        paymentMethods.add(tenantId, account, again)
        paymentMethods.activate(
            again,
            deleted.tokenCiphertext!!,
            deleted.tokenKeyId!!,
            deleted.tokenHmac!!,
            null,
            null,
            null,
        )

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()

        assertThat(removals(account)).isEqualTo(1) // the failed one
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
        assertThat(paymentMethods.find(again)!!.cardStatus).isEqualTo(CardStatus.ACTIVE)
    }

    @Test
    fun `a failed removal waits while the account saves a card, which may be the same one`() {
        val (account, pm) = cardHolder()
        failRemoval(pm, Fault.timeoutWithoutProcessing())
        clock = clock.plus(Duration.ofMinutes(3))

        // the same card, saved again on a page just paid: monobank answers its old token, and we don't know yet
        val again = UUID.randomUUID()
        paymentMethods.add(tenantId, account, again)
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        val page = savingPage(account, again)
        fake.payInvoice(page.invoiceId!!)
        reconcile.runOnce()
        assertThat(removals(account)).isEqualTo(1) // the failed one

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(paymentMethods.find(again)!!.cardStatus).isEqualTo(CardStatus.ACTIVE)
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
        assertThat(removals(account)).isEqualTo(1)
    }

    @Test
    fun `a card saved again while its removal is being checked stays at monobank`() {
        val (account, pm) = cardHolder()
        failRemoval(pm, Fault.timeoutWithoutProcessing())
        val deleted = paymentMethods.find(pm)!!
        val again = UUID.randomUUID()
        paymentMethods.add(tenantId, account, again)
        savingPage(account, again)
        clock = clock.plus(Duration.ofMinutes(3))

        // the save's webhook arrives between the removal's two looks: just before it asks for a save under way
        val service =
            newCards {
                paymentMethods.activate(
                    again,
                    deleted.tokenCiphertext!!,
                    deleted.tokenKeyId!!,
                    deleted.tokenHmac!!,
                    null,
                    null,
                    null,
                )
                clock
            }
        service.retryRemovals(clock.minus(Duration.ofMinutes(2)), 100)

        assertThat(removals(account)).isEqualTo(1) // the failed one
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
        assertThat(paymentMethods.find(again)!!.cardStatus).isEqualTo(CardStatus.ACTIVE)
    }

    @Test
    fun `a card deleted while the account saves a card is removed once the page ended unpaid`() {
        val (account, pm) = cardHolder()
        val again = UUID.randomUUID()
        paymentMethods.add(tenantId, account, again)
        savingPage(account, again)

        cards.delete(pm)
        assertThat(removals(account)).isZero()
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNotNull()

        clock = clock.plus(Duration.ofHours(2))
        reconcile.runOnce()
        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce()
        assertThat(removals(account)).isEqualTo(1)
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
    }

    /** An unpaid page that saves its card as [pm]. */
    private fun savingPage(
        account: UUID,
        pm: UUID,
    ): TxRow =
        stored(
            payments.charge(
                op(
                    TransactionType.PURCHASE,
                    account,
                    UUID.randomUUID(),
                    pm,
                    "1.00",
                    "hosted" to "true",
                    "saveCard" to "true",
                ),
            ),
        )

    @Test
    fun `a card removed at monobank whose answer was lost is not asked for forever`() {
        val (account, pm) = cardHolder()
        failRemoval(pm, Fault.timeout())

        clock = clock.plus(Duration.ofMinutes(3))
        reconcile.runOnce() // monobank: 400 TOKEN_NOT_FOUND

        assertThat(removals(account)).isEqualTo(2)
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNull()
    }

    /** Deletes [pm] while monobank's answer is [fault], so its card is left for the job. */
    private fun failRemoval(
        pm: UUID,
        fault: Fault,
    ) {
        fake.injectFault(MonobankPaths.WALLET_CARD, fault)
        cards.delete(pm)
        fake.clearFaults()
        assertThat(paymentMethods.find(pm)!!.tokenCiphertext).isNotNull()
    }

    /** How many times monobank was asked to remove [account]'s one saved card. */
    private fun removals(account: UUID): Int {
        val token = fake.invoices().first { it.cardToken != null && it.walletId == account.toString() }.cardToken
        return fake.requests().count { it.path == MonobankPaths.WALLET_CARD && it.query["cardToken"] == token }
    }

    @Test
    fun `two nodes reconciling at once give up an expired page once`() {
        val page = hostedPage()
        clock = clock.plus(Duration.ofHours(2))
        val other = newReconcileJob()
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.invokeAll(listOf(Callable { reconcile.runOnce() }, Callable { other.runOnce() })).forEach { it.get() }
        } finally {
            pool.shutdown()
            other.close()
        }
        val closed = transactions.findByRecord(page.recordId)!!
        assertThat(closed.state).isEqualTo(TxState.FAILED)
        assertThat(closed.kbSettledAt).isNotNull
        assertThat(fake.invoice(page.invoiceId!!)!!.status).isEqualTo("expired")
    }

    @Test
    fun `an unpaid page is given up, a paid one is not, and another tenant's page is not found`() {
        val unpaid = hostedPage()
        val done = payments.cancelHosted(unpaid.paymentId, tenantId)
        assertThat(done).isInstanceOf(PaymentService.Cancellation.Done::class.java)
        assertThat((done as PaymentService.Cancellation.Done).row.state).isEqualTo(TxState.FAILED)

        val paid = hostedPage()
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(paid.invoiceId!!)
        assertThat(payments.cancelHosted(paid.paymentId, tenantId))
            .isInstanceOf(PaymentService.Cancellation.AlreadyPaid::class.java)
        assertThat(transactions.findByRecord(paid.recordId)!!.state).isEqualTo(TxState.SUCCESS)

        assertThat(payments.cancelHosted(paid.paymentId, UUID.randomUUID()))
            .isEqualTo(PaymentService.Cancellation.NotFound)
        assertThat(payments.cancelHosted(UUID.randomUUID(), tenantId)).isEqualTo(PaymentService.Cancellation.NotFound)
    }

    @Test
    fun `a page monobank no longer finds after removing it is given up as cancelled by the merchant`() {
        val page = hostedPage()
        fake.injectFault(
            MonobankPaths.INVOICE_STATUS,
            Fault.response(404, """{"errCode":"NOT_FOUND","errText":"invoice not found"}"""),
        )
        val done = payments.cancelHosted(page.paymentId, tenantId)

        assertThat(done).isInstanceOf(PaymentService.Cancellation.Done::class.java)
        val row = (done as PaymentService.Cancellation.Done).row
        assertThat(row.state).isEqualTo(TxState.FAILED)
        assertThat(row.errorCode).isEqualTo(PaymentService.CANCELED_BY_MERCHANT)
    }

    @Test
    fun `a review fixed as failed in Kill Bill closes the row as failed`() {
        val page = hostedPage("8.00")
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(page.invoiceId!!)
        fake.dropPendingWebhooks { true }
        val body = fake.invoice(page.invoiceId)!!.statusJson.replace("\"amount\":800", "\"amount\":2")
        handler.handle(body.toByteArray(), fake.signer.sign(body), null)
        assertThat(transactions.findByRecord(page.recordId)!!.state).isEqualTo(TxState.REVIEW)

        reviewed[page.recordId] = TxState.FAILED
        reconcile.runOnce()

        assertThat(transactions.findByRecord(page.recordId)!!.state).isEqualTo(TxState.FAILED)
    }

    @Test
    fun `a refund monobank never finishes is held for review after a day`() {
        val (account, pm) = cardHolder()
        val payment = UUID.randomUUID()
        stored(payments.charge(op(TransactionType.PURCHASE, account, payment, pm, "30.00")))
        fake.setRefundSettlement(io.github.damienmiheev.monobank.testkit.RefundSettlement.MANUAL)
        try {
            val refund = stored(payments.refund(op(TransactionType.REFUND, account, payment, pm, "10.00")))
            assertThat(refund.state).isEqualTo(TxState.PENDING)
            val blocked = payments.refund(op(TransactionType.REFUND, account, payment, pm, "5.00"))
            assertThat(refusalCode(blocked)).isEqualTo(PaymentService.PREVIOUS_OPERATION_UNRESOLVED)

            val before = metrics.operationStale.get()
            clock = clock.plus(Duration.ofHours(25))
            reconcile.runOnce()

            val stale = transactions.findByRecord(refund.recordId)!!
            assertThat(stale.state).isEqualTo(TxState.REVIEW)
            assertThat(stale.errorCode).isEqualTo("OPERATION_STALE")
            // monobank reported no amount for it: nothing is stored
            assertThat(stale.processedAmountMinor).isNull()
            assertThat(metrics.operationStale.get()).isEqualTo(before + 1)
        } finally {
            fake.setRefundSettlement(io.github.damienmiheev.monobank.testkit.RefundSettlement.AUTOMATIC)
        }
    }

    @Test
    fun `a test-mode interval of 2 s is judged stalled no sooner than production's 30 s`() {
        val health =
            io.github.damienmiheev.killbill.monobank.health.MonobankHealthcheck(
                dataSource,
                TenantSettingsProvider(readRaw = { null }, boundAlias = { null }, env = { null }),
                metrics,
                Duration.ofSeconds(2),
            ) { clock }
        reconcile.runOnce()
        clock = clock.plus(Duration.ofSeconds(149)) // 90 s (three of 30 s) and a minute
        assertThat(health.getHealthStatus(null, null).isHealthy).isTrue()
        clock = clock.plus(Duration.ofSeconds(2))
        assertThat(health.getHealthStatus(null, null).details["reconcile"]).isEqualTo("stalled")
    }

    @Test
    fun `the plugin is unhealthy only when the reconcile job has stopped running`() {
        val health =
            io.github.damienmiheev.killbill.monobank.health.MonobankHealthcheck(
                dataSource,
                TenantSettingsProvider(readRaw = { null }, boundAlias = { null }, env = { null }),
                metrics,
                Duration.ofSeconds(30),
            ) { clock }
        reconcile.runOnce()
        assertThat(health.getHealthStatus(null, null).isHealthy).isTrue()

        clock = clock.plus(Duration.ofSeconds(149)) // three intervals and a minute
        assertThat(health.getHealthStatus(null, null).isHealthy).isTrue()
        clock = clock.plus(Duration.ofSeconds(2))
        val stalled = health.getHealthStatus(null, null)
        assertThat(stalled.isHealthy).isFalse()
        assertThat(stalled.details["reconcile"]).isEqualTo("stalled")

        reconcile.runOnce()
        assertThat(health.getHealthStatus(null, null).isHealthy).isTrue()
    }

    @Test
    fun `monobank's whole-second status time does not lose to the fractional time of an earlier answer`() {
        // Seen live: a saved-card hold answered `processing` with modifiedDate 19:04:33.525289; invoice/status then
        // said `hold` with modifiedDate 19:04:33 (whole seconds). The newer answer must win.
        val claimed =
            (
                transactions.claim(
                    io.github.damienmiheev.killbill.monobank.db.NewTx(
                        tenantId = tenantId,
                        accountId = UUID.randomUUID(),
                        paymentId = UUID.randomUUID(),
                        paymentMethodId = null,
                        invoiceKbId = null,
                        transactionId = UUID.randomUUID(),
                        type = TransactionType.AUTHORIZE,
                        callerRef = null,
                        invoiceId = null,
                        amountMinor = 100,
                        currency = "UAH",
                        saveCard = false,
                    ),
                ) as io.github.damienmiheev.killbill.monobank.db.Claim.Claimed
            ).row
        val second = Instant.parse("2026-11-12T19:04:33Z")
        transactions.transition(
            claimed.recordId,
            TxState.OPEN,
            io.github.damienmiheev.killbill.monobank.db.TxChange(
                TxState.PENDING,
                invoiceId = "inv-precision",
                monoStatus = "processing",
                monoModifiedAt = second.plusNanos(525_289_000),
            ),
        )
        val held =
            transactions.transition(
                claimed.recordId,
                TxState.OPEN,
                io.github.damienmiheev.killbill.monobank.db.TxChange(
                    TxState.SUCCESS,
                    monoStatus = "hold",
                    monoModifiedAt = second,
                ),
            )
        assertThat(held.state).isEqualTo(TxState.SUCCESS)
        assertThat(held.monoStatus).isEqualTo("hold")
    }

    @Test
    fun `an answer from an earlier second still loses to a newer one`() {
        val claimed =
            (
                transactions.claim(
                    io.github.damienmiheev.killbill.monobank.db.NewTx(
                        tenantId = tenantId,
                        accountId = UUID.randomUUID(),
                        paymentId = UUID.randomUUID(),
                        paymentMethodId = null,
                        invoiceKbId = null,
                        transactionId = UUID.randomUUID(),
                        type = TransactionType.AUTHORIZE,
                        callerRef = null,
                        invoiceId = null,
                        amountMinor = 100,
                        currency = "UAH",
                        saveCard = false,
                    ),
                ) as io.github.damienmiheev.killbill.monobank.db.Claim.Claimed
            ).row
        val second = Instant.parse("2026-11-12T19:04:33Z")
        transactions.transition(
            claimed.recordId,
            TxState.OPEN,
            io.github.damienmiheev.killbill.monobank.db.TxChange(
                TxState.PENDING,
                invoiceId = "inv-older",
                monoStatus = "processing",
                monoModifiedAt = second.plusNanos(525_289_000),
            ),
        )
        val stale =
            transactions.transition(
                claimed.recordId,
                TxState.OPEN,
                io.github.damienmiheev.killbill.monobank.db.TxChange(
                    TxState.PENDING,
                    monoStatus = "created",
                    monoModifiedAt = second.minusMillis(1),
                ),
            )
        assertThat(stale.monoStatus).isEqualTo("processing")
    }
}
