/*
 * Copyright 2026 Dmytro Mikhieiev
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.damienmiheev.killbill.monobank

import io.github.damienmiheev.killbill.monobank.api.MonobankPaymentPluginApi
import io.github.damienmiheev.killbill.monobank.config.ConfigUnavailableException
import io.github.damienmiheev.killbill.monobank.config.SystemSettings
import io.github.damienmiheev.killbill.monobank.config.TenantSettingsProvider
import io.github.damienmiheev.killbill.monobank.core.CardService
import io.github.damienmiheev.killbill.monobank.core.CatalogNames
import io.github.damienmiheev.killbill.monobank.core.KillBillInvoiceReader
import io.github.damienmiheev.killbill.monobank.core.KillBillSettler
import io.github.damienmiheev.killbill.monobank.core.KillBillTranslationSource
import io.github.damienmiheev.killbill.monobank.core.NotificationHandler
import io.github.damienmiheev.killbill.monobank.core.PaymentService
import io.github.damienmiheev.killbill.monobank.core.PluginMetrics
import io.github.damienmiheev.killbill.monobank.core.TransactionSettler
import io.github.damienmiheev.killbill.monobank.crypto.CardTokenCipher
import io.github.damienmiheev.killbill.monobank.db.Db
import io.github.damienmiheev.killbill.monobank.db.NotificationDao
import io.github.damienmiheev.killbill.monobank.db.PaymentMethodDao
import io.github.damienmiheev.killbill.monobank.db.SchemaCheck
import io.github.damienmiheev.killbill.monobank.db.TransactionDao
import io.github.damienmiheev.killbill.monobank.health.MonobankHealthcheck
import io.github.damienmiheev.killbill.monobank.http.PluginServlet
import io.github.damienmiheev.killbill.monobank.mono.MonobankClients
import io.github.damienmiheev.killbill.monobank.reconcile.ReconcileJob
import org.killbill.billing.osgi.api.Healthcheck
import org.killbill.billing.osgi.api.OSGIPluginProperties
import org.killbill.billing.osgi.libs.killbill.KillbillActivatorBase
import org.killbill.billing.payment.plugin.api.PaymentPluginApi
import org.killbill.billing.tenant.api.TenantApiException
import org.killbill.billing.util.callcontext.TenantContext
import org.osgi.framework.BundleContext
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.Hashtable
import javax.servlet.Servlet
import javax.servlet.http.HttpServlet

/** The name Kill Bill knows the plugin by: payment methods, routes and tenant config all use it. */
const val PLUGIN_NAME = "killbill-monobank"

/**
 * OSGi entry point. Start fails, and Kill Bill reports the plugin as not running, when the system settings
 * are invalid or the schema is missing: the plugin never runs half-configured.
 */
class MonobankActivator : KillbillActivatorBase() {
    override fun start(context: BundleContext) {
        super.start(context)
        try {
            startPlugin(context)
        } catch (e: Exception) {
            // anything that stops the start: clean up, then let Kill Bill report it
            // Undo what the base class started (its restart watcher, the Kill Bill service trackers).
            runCatching { super.stop(context) }
            throw e
        }
    }

    private fun startPlugin(context: BundleContext) {
        val settings = SystemSettings.load(property = configProperties::getString, env = System::getenv)
        SchemaCheck.require(dataSource.dataSource)

        val tenants = tenantSettings(settings)
        dispatcher.registerEventHandlers(tenants)

        val now = ::killBillNow
        val db = Db(dataSource.dataSource)
        val transactions = TransactionDao(db, now)
        val paymentMethods = PaymentMethodDao(db, now)
        val notificationDao = NotificationDao(db, now)
        val cipher = CardTokenCipher(settings.cardKeys, settings.currentCardKeyId, settings.tokenHmacKey)
        val clients = MonobankClients(settings)
        val metrics = boundMetrics(settings)
        val payments = paymentService(transactions, paymentMethods, clients, tenants, cipher, metrics)
        val cards = CardService(paymentMethods, clients, tenants, cipher, metrics, now)
        val settler = KillBillSettler(killbillAPI, settings, transactions, metrics) { clock.clock.utcNow }
        val healthcheck =
            MonobankHealthcheck(
                dataSource.dataSource,
                tenants,
                metrics,
                java.time.Duration.ofSeconds(settings.reconcileIntervalSeconds),
                now,
            )
        val job =
            ReconcileJob(
                settings,
                tenants,
                clients,
                transactions,
                paymentMethods,
                notificationDao,
                payments,
                cards,
                settler,
                metrics,
                now,
            )
        this.clients = clients
        reconcile = job
        val notifications =
            NotificationHandler(
                settings,
                tenants,
                clients,
                transactions,
                paymentMethods,
                notificationDao,
                payments,
                // on the job's thread: the settler logs in as the plugin, never on a request thread
                TransactionSettler { job.settleSoon(it) },
                metrics,
                now,
            )

        register(
            context,
            PaymentPluginApi::class.java,
            MonobankPaymentPluginApi(payments, cards, transactions, clock.clock),
        )
        register(context, Healthcheck::class.java, healthcheck)
        register(
            context,
            Servlet::class.java,
            PluginServlet(
                healthcheck,
                notifications,
                payments,
                job::settleSoon,
                tenants,
                clients,
                killbillAPI.securityApi,
                metrics,
            ) as HttpServlet,
        )
        job.start()
        LOG.info("monobank plugin started: {}", settings)
    }

    /** Kill Bill's metrics registry serves the plugin's values (design A11); without one they stay local. */
    @Suppress("TooGenericExceptionCaught")
    private fun boundMetrics(settings: SystemSettings): PluginMetrics {
        val metrics = PluginMetrics()
        metrics.reconcileIntervalSeconds.set(settings.reconcileIntervalSeconds)
        try {
            metricRegistry?.metricRegistry?.let(metrics::bind)
                ?: LOG.warn("Kill Bill has no metrics registry; the plugin's metrics are only in its health check")
        } catch (e: RuntimeException) {
            // the registry is reporting only: payments never depend on it
            LOG.warn(
                "Could not bind Kill Bill's metrics registry; the plugin's metrics are only in its health check",
                e,
            )
        }
        return metrics
    }

    @Suppress("LongParameterList")
    private fun paymentService(
        transactions: TransactionDao,
        paymentMethods: PaymentMethodDao,
        clients: MonobankClients,
        tenants: TenantSettingsProvider,
        cipher: CardTokenCipher,
        metrics: PluginMetrics,
    ): PaymentService =
        PaymentService(
            transactions,
            paymentMethods,
            clients,
            tenants,
            cipher,
            metrics,
            ::killBillNow,
            invoices = KillBillInvoiceReader(killbillAPI) { clock.clock.utcNow },
            catalogNames = catalogNames(),
        )

    /** Catalogue names in the account's language, with the default locale Kill Bill's own invoices use. */
    private fun catalogNames(): CatalogNames =
        CatalogNames(
            KillBillTranslationSource(killbillAPI) { clock.clock.utcNow },
            configProperties.getString(CatalogNames.DEFAULT_LOCALE_PROPERTY)?.trim()?.ifEmpty { null }
                ?: CatalogNames.DEFAULT_LOCALE,
        )

    private fun killBillNow(): Instant =
        clock.clock.utcNow
            .toDate()
            .toInstant()

    private fun tenantSettings(settings: SystemSettings): TenantSettingsProvider {
        val tenantApi = killbillAPI.tenantUserApi
        return TenantSettingsProvider(
            readRaw =
                TenantSettingsProvider.killbillReader(
                    values = tenantApi::getTenantValuesForKey,
                    contextFor = ::tenantContext,
                ),
            boundAlias = { tenantId ->
                val apiKey =
                    try {
                        tenantApi.getTenantById(tenantId).apiKey
                    } catch (e: TenantApiException) {
                        throw ConfigUnavailableException("could not read the tenant (code ${e.code})", e)
                    }
                settings.merchantTokenBindings[apiKey]
            },
            env = System::getenv,
        )
    }

    // Kill Bill's restart (the plugin's restart file) calls this without stop(): the job must end here too.
    override fun stopAllButRestartMechanism(context: BundleContext) {
        reconcile?.close()
        reconcile = null
        clients?.clear()
        clients = null
        super.stopAllButRestartMechanism(context)
    }

    @Volatile
    private var reconcile: ReconcileJob? = null

    @Volatile
    private var clients: MonobankClients? = null

    private fun <S> register(
        context: BundleContext,
        type: Class<S>,
        service: S,
    ) {
        val props = Hashtable<String, String>()
        props[OSGIPluginProperties.PLUGIN_NAME_PROP] = PLUGIN_NAME
        registrar.registerService(context, type, service, props)
    }

    private fun tenantContext(tenantId: java.util.UUID): TenantContext =
        object : TenantContext {
            override fun getAccountId(): java.util.UUID? = null

            override fun getTenantId(): java.util.UUID = tenantId
        }

    private companion object {
        val LOG = LoggerFactory.getLogger(MonobankActivator::class.java)
    }
}
