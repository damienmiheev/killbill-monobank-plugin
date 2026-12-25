/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank.core

import org.joda.time.DateTime
import org.killbill.billing.osgi.libs.killbill.OSGIKillbillAPI
import org.slf4j.LoggerFactory
import java.io.StringReader
import java.util.Locale
import java.util.PropertyResourceBundle
import java.util.ResourceBundle
import java.util.UUID

/** What [CatalogNames] reads from Kill Bill; swapped for a stub in the service tests. Both may throw. */
interface TranslationSource {
    /** The account's locale as Kill Bill stores it (`en`, `en_US`), or null. */
    fun accountLocale(
        tenantId: UUID,
        accountId: UUID,
    ): String?

    /** The value of the tenant's key [key], or null. */
    fun tenantValue(
        tenantId: UUID,
        accountId: UUID,
        key: String,
    ): String?
}

/** [TranslationSource] through Kill Bill's account and tenant APIs (reads; Kill Bill caches these tenant values). */
class KillBillTranslationSource(
    private val killbill: OSGIKillbillAPI,
    private val now: () -> DateTime,
) : TranslationSource {
    override fun accountLocale(
        tenantId: UUID,
        accountId: UUID,
    ): String? = killbill.accountUserApi.getAccountById(accountId, PluginCallContext(tenantId, accountId, now())).locale

    override fun tenantValue(
        tenantId: UUID,
        accountId: UUID,
        key: String,
    ): String? =
        killbill.tenantUserApi
            .getTenantValuesForKey(key, PluginCallContext(tenantId, accountId, now()))
            ?.firstOrNull()
}

/**
 * Catalogue names in the account's language (design A5, "The name's language"), from the tenant values Kill Bill's
 * own invoices use: `CATALOG_TRANSLATION_<locale>`, properties text whose keys are the catalogue's names. The order
 * is that of Kill Bill 0.24.22 (HtmlInvoiceGenerator, DefaultTenantInternalApi, DefaultTranslatorBase): the text of
 * the account's locale (`en_US`, else `en`), then the text of [defaultLocale], then the name itself.
 */
class CatalogNames(
    private val source: TranslationSource,
    private val defaultLocale: String,
) {
    /**
     * Translates one charge's names for the account. Reads only when first used, each text at most once. Never
     * throws: a name that can't be translated stays as it is.
     */
    fun translator(
        tenantId: UUID,
        accountId: UUID,
    ): (String) -> String {
        val own by lazy { source.accountLocale(tenantId, accountId)?.ifEmpty { null }?.let(::toLocale) }
        val ownBundle by lazy { own?.let { bundle(tenantId, accountId, it) } }
        val defaultBundle by lazy { bundle(tenantId, accountId, toLocale(defaultLocale)) }
        return { name ->
            try {
                when {
                    // Kill Bill would take the server's locale here; the plugin keeps the catalogue's name
                    own == null -> name

                    else -> ownBundle.text(name) ?: defaultBundle.text(name) ?: name
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                // a locale Kill Bill doesn't take, a text that isn't properties, a failed read
                LOG.warn("Account {}: a catalogue name could not be translated and stays as it is", accountId, e)
                name
            }
        }
    }

    private fun ResourceBundle?.text(name: String): String? = this?.takeIf { it.containsKey(name) }?.getString(name)

    private fun bundle(
        tenantId: UUID,
        accountId: UUID,
        locale: Locale,
    ): ResourceBundle? {
        val language = locale.language
        val keys = listOfNotNull(locale.country.ifEmpty { null }?.let { "${language}_$it" }, language)
        return keys
            .firstNotNullOfOrNull { source.tenantValue(tenantId, accountId, KEY_PREFIX + it) }
            ?.let { PropertyResourceBundle(StringReader(it)) }
    }

    companion object {
        const val KEY_PREFIX = "CATALOG_TRANSLATION_"

        /** Kill Bill's setting for the locale tried after the account's own, and its default. */
        const val DEFAULT_LOCALE_PROPERTY = "org.killbill.default.locale"
        const val DEFAULT_LOCALE = "en_US"

        private val LOG = LoggerFactory.getLogger(CatalogNames::class.java)
        private val LOCALE = Regex("([a-z]{2})(?:_([A-Z]{2})?(?:_(.+))?)?")

        /** The locales Kill Bill takes: `en`, `en_US`, `en_US_x`, `en__x`; the variant names no tenant value. */
        private fun toLocale(value: String): Locale {
            val match = LOCALE.matchEntire(value)
            require(match != null && !value.endsWith("_")) { "not a Kill Bill locale" }
            return Locale(match.groupValues[1], match.groupValues[2])
        }
    }
}
