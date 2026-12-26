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
     * Translates one charge's names for the account. Reads only when first used, the locale and each text at most
     * once. Never throws: after a first failure (logged once) nothing more is read, and a name that can't be
     * translated stays as it is.
     */
    fun translator(
        tenantId: UUID,
        accountId: UUID,
    ): (String) -> String = Translator(tenantId, accountId)::translate

    private inner class Translator(
        private val tenantId: UUID,
        private val accountId: UUID,
    ) {
        private var failed = false

        // none of these throws, so each runs once
        private val own by lazy { attempt { accountLocale() } }
        private val ownBundle by lazy { attempt { own?.let(::bundle) } }
        private val defaultBundle by lazy { attempt { bundle(toLocale(defaultLocale)) } }

        fun translate(name: String): String =
            // without a locale Kill Bill would take the server's; the plugin keeps the catalogue's name
            if (own == null) name else ownBundle.text(name) ?: defaultBundle.text(name) ?: name

        private fun <T> attempt(read: () -> T?): T? {
            if (failed) return null
            return try {
                read()
            } catch (e: BadTranslationException) {
                failed = true
                LOG.warn("Account {}: catalogue names stay untranslated: {}", accountId, e.message)
                null
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                failed = true
                LOG.warn("Account {}: catalogue names stay untranslated: Kill Bill's read failed", accountId, e)
                null
            }
        }

        private fun accountLocale(): Locale? =
            source.accountLocale(tenantId, accountId)?.ifEmpty { null }?.let(::toLocale)

        private fun bundle(locale: Locale): ResourceBundle? {
            val language = locale.language
            val keys = listOfNotNull(locale.country.ifEmpty { null }?.let { "${language}_$it" }, language)
            for (key in keys.map { KEY_PREFIX + it }) {
                val text = source.tenantValue(tenantId, accountId, key) ?: continue
                return try {
                    PropertyResourceBundle(StringReader(text))
                } catch (e: IllegalArgumentException) {
                    throw BadTranslationException("$key is not valid Java properties text", e)
                }
            }
            return null
        }
    }

    /** Wrong data, not a failed read: said in one log line, without the stack. */
    private class BadTranslationException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    private fun ResourceBundle?.text(name: String): String? = this?.takeIf { it.containsKey(name) }?.getString(name)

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
            if (match == null || value.endsWith("_")) {
                throw BadTranslationException("Kill Bill doesn't take the locale '${logSafe(value)}'")
            }
            return Locale
                .Builder()
                .setLanguage(match.groupValues[1])
                .setRegion(match.groupValues[2])
                .build()
        }
    }
}
