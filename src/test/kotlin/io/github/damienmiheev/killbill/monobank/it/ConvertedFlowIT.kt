/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.it

import com.fasterxml.jackson.databind.JsonNode
import io.github.damienmiheev.monobank.testkit.FakeMonobankAcquiring
import io.github.damienmiheev.monobank.testkit.MonobankPaths
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration

/** Payments in EUR (design A5) through a real Kill Bill 0.24.22, on a merchant without receipts. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConvertedFlowIT {
    private lateinit var fake: FakeMonobankAcquiring
    private lateinit var stack: KillBillStack
    private lateinit var tenant: KillBillStack.TestTenant

    @BeforeAll
    fun start() {
        fake = FakeMonobankAcquiring.builder().build().start()
        stack = KillBillStack(fake = fake).start()
        tenant =
            stack.moneyTenant(
                "org.killbill.billing.plugin.monobank.basketItemCode=seqra\n" +
                    "org.killbill.billing.plugin.monobank.currencies=UAH,EUR",
            )
    }

    @AfterAll
    fun stop() {
        if (::stack.isInitialized) stack.close()
        if (::fake.isInitialized) fake.close()
    }

    private fun JsonNode.lastTx(): JsonNode = path("transactions").last()

    private fun JsonNode.prop(key: String): String? =
        lastTx()
            .path("properties")
            .firstOrNull { it.path("key").asText() == key }
            ?.path("value")
            ?.asText()

    private fun JsonNode.id(): String = path("paymentId").asText()

    private fun settled(
        payment: String,
        type: String,
        count: Int,
    ): JsonNode =
        stack
            .awaitPayment(tenant, payment) {
                it.path("transactions").size() == count && it.lastTx().path("status").asText() == "SUCCESS"
            }.also { assertThat(it.lastTx().path("transactionType").asText()).isEqualTo(type) }

    private fun awaitCardActive(pm: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while ("ACTIVE" !in stack.get("/1.0/kb/paymentMethods/$pm?withPluginInfo=true", tenant).body) {
            check(System.nanoTime() < deadline) { "card never became ACTIVE" }
            Thread.sleep(300)
        }
    }

    @Test
    fun `a euro account pays by page and saved card, is refunded in euro, and can hold hryvnia`() {
        val account = stack.createAccount(tenant, currency = "EUR")
        val pm = stack.addPaymentMethod(tenant, account)

        val page =
            stack.pay(
                tenant,
                account,
                pm,
                "PURCHASE",
                "49.00",
                currency = "EUR",
                properties = mapOf("hosted" to "true", "saveCard" to "true"),
            )
        fake.payInvoice(stack.payment(tenant, page.id(), withPluginInfo = true).prop("invoiceId")!!)
        val paid = settled(page.id(), "PURCHASE", 1)
        assertThat(paid.path("purchasedAmount").decimalValue()).isEqualByComparingTo("49.00")
        assertThat(paid.path("currency").asText()).isEqualTo("EUR")
        assertThat(paid.lastTx().path("processedAmount").decimalValue()).isEqualByComparingTo("49.00")
        assertThat(paid.lastTx().path("processedCurrency").asText()).isEqualTo("EUR")
        val shown = stack.payment(tenant, page.id(), withPluginInfo = true)
        assertThat(shown.prop("convertedAmount")).isEqualTo("247352") // 49 × 50.48
        awaitCardActive(pm)

        val renewal = stack.pay(tenant, account, pm, "PURCHASE", "29.00", currency = "EUR")
        settled(renewal.id(), "PURCHASE", 1)
        for ((count, amount) in listOf(2 to "9.99", 3 to "19.01")) {
            val answer = stack.followUp(tenant, renewal.id(), "REFUND", amount, "EUR")
            assertThat(answer.status).describedAs(answer.body).isEqualTo(201)
            settled(renewal.id(), "REFUND", count)
        }
        val refunded = stack.payment(tenant, renewal.id())
        assertThat(refunded.path("refundedAmount").decimalValue()).isEqualByComparingTo("29.00")
        val sent =
            fake
                .requests()
                .filter { it.path == MonobankPaths.INVOICE_CANCEL }
                .sumOf { Regex("\"amount\":(\\d+)").find(it.body)!!.groupValues[1].toLong() }
        assertThat(sent).isEqualTo(146_392) // 29 × 50.48, all of it

        // a card check: monobank holds hryvnia only
        val refused = stack.pay(tenant, account, pm, "AUTHORIZE", "1.00", currency = "EUR")
        assertThat(refused.lastTx().path("gatewayErrorCode").asText()).isEqualTo("CURRENCY_NOT_SUPPORTED")
        val hold = stack.pay(tenant, account, pm, "AUTHORIZE", "1.00", currency = "UAH")
        settled(hold.id(), "AUTHORIZE", 1)
        val voided = stack.followUp(tenant, hold.id(), "VOID")
        assertThat(voided.status).describedAs(voided.body).isIn(200, 204)
        settled(hold.id(), "VOID", 2)
    }
}
