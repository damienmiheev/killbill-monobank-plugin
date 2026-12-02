/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.it

import com.fasterxml.jackson.databind.JsonNode
import io.github.damienmiheev.monobank.testkit.FakeMonobankAcquiring
import io.github.damienmiheev.monobank.testkit.WebhookDelivery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration

/**
 * Kill Bill in test mode (`KB_org_killbill_server_test_mode=true`, as seqra-billing's test stack runs it) with a 2 s
 * reconcile interval, and a row held for review on a real Kill Bill.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestModeIT {
    private lateinit var fake: FakeMonobankAcquiring
    private lateinit var stack: KillBillStack

    @BeforeAll
    fun start() {
        fake = FakeMonobankAcquiring.builder().build().start()
        stack =
            KillBillStack(
                fake = fake,
                extraEnv = mapOf("KB_org_killbill_billing_plugin_monobank_reconcileIntervalSeconds" to "2"),
            )
        stack.start()
    }

    @AfterAll
    fun stop() {
        if (::stack.isInitialized) stack.close()
        if (::fake.isInitialized) fake.close()
    }

    private fun JsonNode.tx(index: Int = 0): JsonNode = path("transactions").path(index)

    private fun JsonNode.prop(key: String): String? =
        tx()
            .path("properties")
            .firstOrNull { it.path("key").asText() == key }
            ?.path("value")
            ?.asText()

    @Test
    fun `the bundle sees Kill Bill's test mode and runs the reconcile every 2 s`() {
        assertThat(stack.pluginState).isEqualTo("RUNNING")
        assertThat(
            stack.killbillLogs(),
        ).contains("monobank plugin started: SystemSettings(", "reconcileIntervalSeconds=2,")
    }

    @Test
    fun `a payment held for review tells Kill Bill its own amount, before and after an operator settles it`() {
        val tenant = stack.moneyTenant()
        val account = stack.createAccount(tenant)
        val pm = stack.addPaymentMethod(tenant, account)
        val pending = stack.pay(tenant, account, pm, "PURCHASE", "8.00", properties = mapOf("hosted" to "true"))
        val paymentId = pending.path("paymentId").asText()
        val invoiceId = stack.payment(tenant, paymentId, withPluginInfo = true).prop("invoiceId")!!

        // monobank takes 8.00, but the webhook the plugin reads says 0.01: the row is held for review
        fake.setWebhookDelivery(WebhookDelivery.MANUAL)
        fake.payInvoice(invoiceId)
        fake.dropPendingWebhooks { true }
        val body = fake.invoice(invoiceId)!!.statusJson.replace("\"amount\":800", "\"amount\":1")
        assertThat(body).contains("\"amount\":1,")
        assertThat(stack.notify(body, fake.signer.sign(body)).status).isEqualTo(200)

        val held = stack.payment(tenant, paymentId, withPluginInfo = true)
        assertThat(held.prop("state")).isEqualTo("REVIEW")
        // Kill Bill's Janitor leaves a PENDING transaction PENDING while the plugin answers UNDEFINED
        assertThat(held.tx().path("status").asText()).isEqualTo("PENDING")
        assertThat(held.tx().path("processedAmount").decimalValue()).isEqualByComparingTo("8.00")

        val fix =
            stack.fixTransactionState(
                tenant,
                paymentId,
                held.tx().path("transactionId").asText(),
                transactionStatus = "SUCCESS",
                paymentState = "PURCHASE_SUCCESS",
            )
        assertThat(fix.status).describedAs(fix.body).isBetween(200, 299)
        // the 2 s reconcile closes the row in Kill Bill's state
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        var settled = stack.payment(tenant, paymentId, withPluginInfo = true)
        while (settled.prop("state") != "SUCCESS") {
            check(System.nanoTime() < deadline) { "the review was never closed: $settled" }
            Thread.sleep(500)
            settled = stack.payment(tenant, paymentId, withPluginInfo = true)
        }
        assertThat(settled.tx().path("status").asText()).isEqualTo("SUCCESS")
        assertThat(settled.tx().path("processedAmount").decimalValue()).isEqualByComparingTo("8.00")

        // the refund cap is the row's own amount, not monobank's 0.01
        fake.setWebhookDelivery(WebhookDelivery.AUTOMATIC)
        val refund = stack.followUp(tenant, paymentId, "REFUND", "8.00")
        assertThat(refund.status).describedAs(refund.body).isEqualTo(201)
        val refunded =
            stack.awaitPayment(tenant, paymentId) {
                it.path("refundedAmount").decimalValue().compareTo(java.math.BigDecimal("8")) == 0
            }
        assertThat(
            refunded
                .path("transactions")
                .last()
                .path("status")
                .asText(),
        ).isEqualTo("SUCCESS")
    }
}
