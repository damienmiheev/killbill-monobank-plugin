/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.config.TenantSettings
import io.github.damienmiheev.killbill.monobank.config.TenantSettingsProvider
import io.github.damienmiheev.killbill.monobank.crypto.CardTokenCipher
import io.github.damienmiheev.killbill.monobank.crypto.CardTokenUnreadableException
import io.github.damienmiheev.killbill.monobank.db.CardStatus
import io.github.damienmiheev.killbill.monobank.db.PaymentMethodDao
import io.github.damienmiheev.killbill.monobank.db.PmRow
import io.github.damienmiheev.killbill.monobank.mono.MonobankClients
import io.github.damienmiheev.monobank.acquiring.common.AcquiringErrorCodes
import io.github.damienmiheev.monobank.core.MonobankApiException
import io.github.damienmiheev.monobank.core.MonobankException
import io.github.damienmiheev.monobank.core.MonobankNotFoundException
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Kill Bill payment methods backed by monobank saved cards (design A5 "Payment methods"). */
class CardService(
    private val paymentMethods: PaymentMethodDao,
    private val clients: MonobankClients,
    private val tenants: TenantSettingsProvider,
    private val cipher: CardTokenCipher,
    private val metrics: PluginMetrics,
    private val now: () -> Instant,
) {
    /** A new payment method starts without a card: the card only ever comes from monobank's answer. */
    fun add(
        tenantId: UUID,
        accountId: UUID,
        paymentMethodId: UUID,
    ): PmRow = paymentMethods.add(tenantId, accountId, paymentMethodId)

    fun find(paymentMethodId: UUID): PmRow? = paymentMethods.find(paymentMethodId)

    fun byAccount(accountId: UUID): List<PmRow> =
        paymentMethods.findByAccount(accountId).filter {
            it.cardStatus !=
                CardStatus.DELETED
        }

    /**
     * Marks the method deleted and removes the card at monobank, unless another live method holds the same card. While
     * the account saves a card, which may be the same one, the removal waits for [retryRemovals]. A
     * method already deleted is left to [retryRemovals]: its removal is done, still running or retried by the job.
     */
    fun delete(paymentMethodId: UUID) {
        val live = CardStatus.entries.toSet() - CardStatus.DELETED
        if (!paymentMethods.setStatus(paymentMethodId, CardStatus.DELETED, live)) return
        paymentMethods.find(paymentMethodId)?.let(::removeAtMonobank)
    }

    /**
     * Retries removals that failed earlier (called by the reconcile job). Only those last sent before [olderThan]: a
     * younger one may still be waiting for monobank's answer. [beforeEach] runs before each card: the job's sign of
     * life.
     */
    fun retryRemovals(
        olderThan: Instant,
        limit: Int,
        beforeEach: () -> Unit = {},
    ) {
        for (row in paymentMethods.deletedWithToken(olderThan, limit)) {
            beforeEach()
            if (paymentMethods.claimRemoval(row.paymentMethodId, olderThan)) removeAtMonobank(row)
        }
    }

    private fun removeAtMonobank(row: PmRow) {
        if (row.cardStatus != CardStatus.DELETED || row.tokenCiphertext == null || row.tokenKeyId == null) return
        // Asked before the other methods' cards: a save that settles in between is then seen as one of them
        if (paymentMethods.cardBeingSaved(row, now().minus(SAVE_WAIT))) {
            LOG.debug(
                "Card of payment method {} stays at monobank while its account saves a card; will retry",
                row.paymentMethodId,
            )
            return
        }
        if (paymentMethods.sameCardElsewhere(row)) {
            paymentMethods.forgetToken(row.paymentMethodId)
            return
        }
        val settings = (tenants.get(row.tenantId) as? TenantSettings.ParseResult.Valid)?.settings ?: return
        try {
            val token =
                cipher.open(
                    CardTokenCipher.Sealed(row.tokenKeyId, row.tokenCiphertext),
                    row.tenantId,
                    row.paymentMethodId,
                )
            clients.forToken(settings.merchantToken).wallet.deleteCard(token)
            paymentMethods.forgetToken(row.paymentMethodId)
            LOG.info("Card of payment method {} removed at monobank", row.paymentMethodId)
        } catch (e: MonobankException) {
            if (alreadyGone(e)) {
                LOG.info("Card of payment method {} was already gone at monobank", row.paymentMethodId)
                paymentMethods.forgetToken(row.paymentMethodId)
                return
            }
            metrics.monobankFailed(e)
            LOG.warn(
                "Could not remove the card of payment method {} at monobank ({}); will retry",
                row.paymentMethodId,
                e.outcome,
            )
        } catch (e: CardTokenUnreadableException) {
            LOG.error("Card token of deleted payment method {} cannot be read: {}", row.paymentMethodId, e.message)
            paymentMethods.forgetToken(row.paymentMethodId)
        }
    }

    /**
     * The merchant has no such card at monobank: an earlier removal worked though its answer was lost, it was removed
     * elsewhere, or the tenant's token is now another merchant's. Asking again can't change that.
     */
    private fun alreadyGone(e: MonobankException): Boolean =
        e is MonobankNotFoundException ||
            (e is MonobankApiException && e.errorCode == AcquiringErrorCodes.TOKEN_NOT_FOUND)

    private companion object {
        val LOG = LoggerFactory.getLogger(CardService::class.java)

        /** Longer than any payment page lives (30 days): a save never settled must not keep a removed card for good. */
        val SAVE_WAIT: Duration = Duration.ofDays(32)
    }
}
