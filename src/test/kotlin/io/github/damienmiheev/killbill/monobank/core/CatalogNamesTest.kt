/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** The order of Kill Bill 0.24.22's own invoices: the account's locale, its language, the default locale, the name. */
class CatalogNamesTest {
    private val values = mutableMapOf<String, String>()
    private val read = mutableListOf<String>()
    private var failing = false

    private fun translate(
        locale: String?,
        name: String,
        default: String = "en_US",
    ): String = translator(locale, default)(name)

    private fun translator(
        locale: String?,
        default: String = "en_US",
    ): (String) -> String {
        val source =
            object : TranslationSource {
                override fun accountLocale(
                    tenantId: UUID,
                    accountId: UUID,
                ) = locale

                override fun tenantValue(
                    tenantId: UUID,
                    accountId: UUID,
                    key: String,
                ): String? {
                    read += key.removePrefix("CATALOG_TRANSLATION_")
                    check(!failing) { "the database is down" }
                    return values[key]
                }
            }
        return CatalogNames(source, default).translator(UUID.randomUUID(), UUID.randomUUID())
    }

    private fun text(
        locale: String,
        properties: String,
    ) {
        values["CATALOG_TRANSLATION_$locale"] = properties
    }

    @Test
    fun `a name with spaces and Cyrillic letters is translated by the account's language`() {
        text("en", "Моніторинг,\\ 1\\ місяць=Monitoring, 1 month")
        assertThat(translate("en", "Моніторинг, 1 місяць")).isEqualTo("Monitoring, 1 month")
        assertThat(translate("en_GB", "Моніторинг, 1 місяць")).isEqualTo("Monitoring, 1 month")
        assertThat(translate("en", "Other")).isEqualTo("Other")
    }

    @Test
    fun `the country's text wins whole over the language's`() {
        text("en_GB", "A=British A")
        text("en", "A=A\nB=English B")
        assertThat(translate("en_GB", "A", default = "de_DE")).isEqualTo("British A")
        // as Kill Bill: a text found for en_GB is the only one read for the account
        assertThat(translate("en_GB", "B", default = "de_DE")).isEqualTo("B")
    }

    @Test
    fun `a name the account's language lacks is taken from Kill Bill's default locale`() {
        text("en", "A=English A\nB=English B")
        text("uk", "A=Українською")
        assertThat(translate("uk", "A")).isEqualTo("Українською")
        assertThat(translate("uk", "B")).isEqualTo("English B")
        assertThat(translate("fr", "A")).isEqualTo("English A")
        assertThat(translate("fr", "A", default = "uk_UA")).isEqualTo("Українською")
    }

    @Test
    fun `no locale, a wrong locale, a broken text or a failed read keeps the name`() {
        text("en", "A=English A")
        assertThat(translate(null, "A")).isEqualTo("A")
        assertThat(translate("", "A")).isEqualTo("A")
        for (wrong in listOf("en-US", "english", "EN", "en_", "en_us")) {
            assertThat(translate(wrong, "A")).describedAs(wrong).isEqualTo("A")
        }
        text("de", "A=\\uZZZZ")
        assertThat(translate("de", "A")).isEqualTo("A")
        failing = true
        assertThat(translate("en", "A")).isEqualTo("A")
    }

    @Test
    fun `each text is read at most once a charge, and none before a name needs it`() {
        text("en", "A=English A")
        val names = translator("en")
        assertThat(read).isEmpty()
        assertThat(listOf("A", "A").map(names)).containsOnly("English A")
        assertThat(read).containsExactly("en")
        assertThat(listOf("B", "C").map(names)).containsExactly("B", "C")
        assertThat(read).containsExactly("en", "en_US", "en")
    }
}
