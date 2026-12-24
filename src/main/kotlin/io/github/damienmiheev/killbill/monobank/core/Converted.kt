/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import io.github.damienmiheev.killbill.monobank.db.TxRow
import io.github.damienmiheev.killbill.monobank.money.Money
import java.math.BigInteger

/**
 * Charges in EUR and USD (design A5, "Converted charges"): monobank takes hryvnia for them at its own rate, reports
 * hryvnia once paid, and refunds hryvnia. Kill Bill only ever hears the row's own amount and currency.
 */
object Converted {
    const val UAH = "UAH"
    private val HRYVNIA = Money.currency(UAH)

    fun isConverted(currency: String): Boolean = currency != UAH

    /** Whether monobank's [ccy] is the hryvnia of a converted [row]: what it says it took once the row is paid. */
    fun inHryvnia(
        row: TxRow,
        ccy: Int,
    ): Boolean = isConverted(row.currency) && isHryvnia(ccy)

    fun isHryvnia(ccy: Int): Boolean = Money.isSameCurrency(ccy, HRYVNIA)

    /**
     * Whether [amount] in [ccy], as monobank reports a charge it took or holds, is the money of [row]: exactly the
     * row's own, or, for a converted charge, hryvnia at a believable rate ([RATES]).
     */
    fun sameMoney(
        row: TxRow,
        amount: Long,
        ccy: Int,
    ): Boolean =
        (amount == row.amountMinor && Money.isSameCurrency(ccy, Money.currency(row.currency))) ||
            (inHryvnia(row, ccy) && believable(row, amount))

    /** Whether [kopiykas] can be the hryvnia of a converted [row] at any rate the plugin believes. */
    fun believable(
        row: TxRow,
        kopiykas: Long,
    ): Boolean {
        val paid = BigInteger.valueOf(kopiykas)
        val asked = BigInteger.valueOf(row.amountMinor)
        return paid >= asked * BigInteger.valueOf(RATES.first) && paid <= asked * BigInteger.valueOf(RATES.last)
    }

    /**
     * The kopiykas a refund of [refund] gives back, when the charge of [charge] took [paid] kopiykas, and [refunded]
     * of it was refunded before by sending [sent] kopiykas (minor units of the charge's currency). Refunds that add up
     * to the charge send exactly what was paid.
     */
    fun share(
        paid: Long,
        charge: Long,
        refunded: Long,
        sent: Long,
        refund: Long,
    ): Long {
        val whole = BigInteger.valueOf(charge)
        val twice = BigInteger.valueOf(paid) * BigInteger.valueOf(refunded + refund) * BigInteger.TWO
        return ((twice + whole) / (whole * BigInteger.TWO)).longValueExact() - sent
    }

    /** Hryvnias per euro or dollar the plugin believes: wide on purpose, only an answer in a wrong unit is outside. */
    private val RATES = 10L..1000L
}
