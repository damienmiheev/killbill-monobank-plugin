/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ConvertedTest {
    @Test
    fun `refunds that add up to the charge send exactly the hryvnia paid`() {
        val charge = 4900L
        for (paid in listOf(234_563L, 247_352L, 234_567L, 49_000L)) {
            for (parts in listOf(listOf(4900L), listOf(1L, 4899L), listOf(1633L, 1633L, 1634L), List(4900) { 1L })) {
                var refunded = 0L
                var sent = 0L
                for (part in parts) {
                    val share = Converted.share(paid, charge, refunded, sent, part)
                    assertThat(share).isPositive()
                    refunded += part
                    sent += share
                }
                assertThat(sent).describedAs("$paid in ${parts.size} parts").isEqualTo(paid)
            }
        }
    }

    @Test
    fun `a share is rounded half up and never overflows`() {
        assertThat(Converted.share(paid = 4787, charge = 100, refunded = 0, sent = 0, refund = 50)).isEqualTo(2394)
        val huge = Long.MAX_VALUE / 2
        assertThat(Converted.share(huge, huge / 50, 0, 0, huge / 50)).isEqualTo(huge)
    }
}
