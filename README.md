# Kill Bill monobank plugin

[![CodeQL](https://github.com/damienmiheev/killbill-monobank-plugin/actions/workflows/codeql.yml/badge.svg?branch=main)](https://github.com/damienmiheev/killbill-monobank-plugin/actions/workflows/codeql.yml)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/damienmiheev/killbill-monobank-plugin/badge)](https://scorecard.dev/viewer/?uri=github.com/damienmiheev/killbill-monobank-plugin)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

A [Kill Bill](https://killbill.io) payment plugin for [monobank](https://monobank.ua) internet acquiring (Ukraine).

> **Status: 0.2.0.** Every operation below is tested against a real Kill Bill with the SDK's fake
> monobank, and in hryvnia also live against monobank's test merchant. Payments in EUR and USD are tested against the
> fake only: the test merchant refuses them, and none has gone through the plugin live yet.

It maps Kill Bill's payment API onto monobank with **one Kill Bill transaction per real monobank operation**:

| Kill Bill | monobank |
|---|---|
| PURCHASE with a saved card | `POST /api/merchant/wallet/payment` (debit) |
| PURCHASE / AUTHORIZE with `hosted=true` | `POST /api/merchant/invoice/create`, returns PENDING with `formUrl`; optionally saves the card |
| AUTHORIZE with a saved card | `wallet/payment` with `paymentType=hold` |
| CAPTURE | `POST /api/merchant/invoice/finalize` |
| VOID (an uncaptured hold only) | `POST /api/merchant/invoice/cancel` without an amount |
| REFUND, full or partial | `POST /api/merchant/invoice/cancel` with `amount` and `extRef` |
| Saved cards | Kill Bill payment methods backed by monobank wallet tokens |
| `getPaymentInfo` | refreshed from `GET /api/merchant/invoice/status`, so Kill Bill's Janitor can settle anything |

What it is built around:

- **No double charges.** monobank has no idempotency key, so the plugin keys every call by the Kill Bill
  transaction, never retries a call whose outcome is unknown (it becomes `UNKNOWN` and is resolved from monobank),
  and refuses a new charge on an account while an earlier one is unresolved.
- **No lost payments.** Webhooks are the fast path; `getPaymentInfo`, a reconcile job and Kill Bill's Janitor
  are the safety net. Hosted payments complete their Kill Bill invoice payment.
- **Hryvnia, and euro or dollars if you ask for them.** monobank takes hryvnia for a payment in EUR or USD, at its
  rate at that moment. With `currencies=UAH,EUR,USD` the plugin charges in them, keeps Kill Bill's books in the
  payment's own currency, and refunds the same share of the hryvnia the customer paid. Not for merchants with fiscal
  receipts or split payments, and holds stay UAH only. None of this has gone through the plugin
  live yet, so before you offer them, try a small page payment, a saved-card payment and a refund of each on your own
  merchant; the refund of the saved-card payment is the least certain (design A5). Any other currency is refused (`CURRENCY_NOT_SUPPORTED`)
  before calling monobank.
- **Card data stays at monobank.** Customers enter cards on monobank's page; the plugin keeps only monobank's
  token, encrypted, and never returns or logs it.

The full design, including the state machine and the threat model, is in [docs/design.md](docs/design.md).

## Requirements

| Plugin | Kill Bill | Java (runtime) | Database |
|---|---|---|---|
| 0.1.x, 0.2.x | 0.24.x (tested on 0.24.22) | 11 (Kill Bill 0.24's) | PostgreSQL |

A monobank acquiring merchant token. Card saving (tokenisation) must be switched on for the merchant by monobank.

## Install

1. Apply the schema to Kill Bill's database: [`src/main/resources/ddl-postgresql.sql`](src/main/resources/ddl-postgresql.sql)
   (upgrading: the files of [`src/main/resources/migration`](src/main/resources/migration) you don't have yet, before
   the new version starts; 0.2.0 has one). The plugin never creates tables and refuses to start without them.
2. Install the bundle from Maven Central
   (`io.github.damienmiheev:killbill-monobank-plugin:0.2.0`):
   `kpm install_java_plugin killbill-monobank --group-id=io.github.damienmiheev --artifact-id=killbill-monobank-plugin --version=0.2.0`,
   or put the jar at `/var/lib/killbill/bundles/plugins/java/killbill-monobank/<version>/killbill-monobank-<version>.jar`.
   Bake it into your Kill Bill image (owned by Kill Bill's user): Kill Bill recreates its plugins directory on
   first boot, so a file copied into a container before its first start is lost.
3. Set the system settings below and restart Kill Bill.
4. Upload each tenant's settings (below).

### System settings

Kill Bill properties, or `KB_…` environment variables (`KB_org_killbill_billing_plugin_monobank_kbUsername`, …).
Any value may be `env:NAME` to read it from the environment.

| Key (`org.killbill.billing.plugin.monobank.` …) | Required | Meaning |
|---|---|---|
| `kbUsername`, `kbPassword` | yes | A dedicated Kill Bill user whose role has only `payment:transition`, used to settle pending payments. Never `admin`. |
| `cardKeys` | yes | `id:base64key[,id:base64key…]`, 32-byte AES keys for card tokens. The first encrypts new tokens; older ids stay readable. |
| `tokenHmacKey` | yes | 32-byte base64 key used to recognise the same card saved twice. |
| `merchantTokenBindings` | no | `apiKey:alias[,…]`: lets the tenant with that Kill Bill API key use `merchantToken=env:<alias>`. |
| `notificationSharedSecret` | no | If set (at least 32 characters), webhook calls must carry it in `X-Notification-Secret` (for setups that forward monobank's webhook). |
| `apiBaseUrl` | no | Default `https://api.monobank.ua`. https only; plain http only for local and test hosts. |
| `readTimeoutSeconds` | no | Default 15, at most 25 (Kill Bill gives a plugin call 30 s). |
| `reconcileIntervalSeconds` | no | Default 300, from 30 to 3600; from 2 when Kill Bill runs in test mode (`org.killbill.server.test.mode=true`). |
| `statementMinIntervalSeconds` | no | Default 60. |

The plugin refuses to start, listing every problem, when a required setting is missing or invalid.

### Tenant settings

```bash
curl -u admin:password \
  -H "X-Killbill-ApiKey: $API_KEY" -H "X-Killbill-ApiSecret: $API_SECRET" \
  -H "X-Killbill-CreatedBy: admin" -H "Content-Type: text/plain" \
  --data-binary @monobank.properties \
  http://localhost:8080/1.0/kb/tenants/uploadPluginConfig/killbill-monobank
```

```properties
# monobank.properties
org.killbill.billing.plugin.monobank.merchantToken=env:shop
org.killbill.billing.plugin.monobank.webhookUrl=https://example.com/webhooks/monobank
```

| Key | Required | Meaning |
|---|---|---|
| `merchantToken` | yes | monobank's `X-Token`, or `env:<alias>` to read `MONOBANK_MERCHANT_TOKEN_<ALIAS>` from Kill Bill's environment and keep the token out of the database. The alias must be bound to this tenant's API key in `merchantTokenBindings`, so a tenant can never use another tenant's token. |
| `webhookUrl` | yes | The public URL monobank calls. Route it to `POST /plugins/killbill-monobank/notification`. |
| `redirectUrl` | no | Where monobank's page sends the customer back. |
| `destination` | no | Default text on monobank's page and receipt. |
| `language` | no | `uk` (default) or `en`. |
| `checkoutValiditySeconds` | no | Lifetime of a hosted page. Default 3600. |
| `currencies` | no | What the tenant charges in, separated by commas: `UAH`, `EUR`, `USD`. Default `UAH`. A wrong value (another currency, an empty entry as in `UAH,EUR,`) makes the whole configuration invalid and stops the tenant's payments, hryvnia included. EUR and USD payments carry no receipt items. See the design, A5 "Converted charges". |
| `basketItemCode` | no | When set, every payment carries a one-item basket (`merchantPaymInfo.basketOrder`) with this product code, unless the caller passes its own. Merchants with fiscal receipts or split payments need a basket. |
| `splitReceiverId` | no | The split receiver every basket item goes to (merchants with split payments). Implies a basket. |
| `basketFromInvoice` | no | `true`: a payment of a Kill Bill invoice (auto-pay, Kill Bill's retries, `POST /invoices/{id}/payments`) without the caller's `basketOrder` gets one item named after what the invoice charges (the plan's catalogue `prettyName`, or an external charge's description), 1 × the amount. Default `false`; ignored without a basket. Set Ukrainian `prettyName`s on your plans first. The name is in the account's language when the tenant has catalogue translations (below). See the design, A5. |
| `itemIcon.<name>` | no | An https link to an image for the invoice's item (`basketFromInvoice`), one key per catalogue plan or product name (the plan wins): `itemIcon.monitoring=https://shop.example/monitoring.png`. A link that isn't https is left out with a warning; payments go on. |

**Item names in the customer's language.** With `basketFromInvoice`, names are translated as on Kill Bill's own invoices: by the account's `locale`, from the texts uploaded to `POST /1.0/kb/invoices/catalogTranslation/{locale}` (tenant keys `CATALOG_TRANSLATION_<locale>`). The key is the `prettyName`, with its spaces escaped:

```properties
Моніторинг,\ 1\ місяць=Monitoring, 1 month
```

Upload a text for every language your accounts use, the catalogue's own included: as in Kill Bill, a name missing from the account's language is taken from Kill Bill's default locale (`org.killbill.default.locale`, `en_US`) before the catalogue's name is used. An account without a locale gets the catalogue's name.

There is no global fallback: a tenant without valid settings cannot make payments and reports unhealthy.

## Using it

Plugin properties (`pluginProperty=key=value` on Kill Bill's payment calls):

| Property | Meaning |
|---|---|
| `hosted=true` | Pay on monobank's page. The transaction is PENDING; read `formUrl` from the transaction's plugin properties (`GET /1.0/kb/payments/{id}?withPluginInfo=true`) and send the customer there. Without it, the payment method's saved card is charged; with no saved card the charge is declined (`NO_ACTIVE_CARD`), never turned into a page nobody sees. |
| `saveCard=true` | With `hosted=true`: save the card on the payment method (the customer must agree). |
| `redirectUrl`, `destination`, `validitySeconds` | Overrides for one hosted payment. |
| `callerRef` | Your own id for the payment (e.g. a checkout id); stored and returned as a property. |
| `basketOrder` | A JSON array of `{name, qty, sum, code}` (plus `splitReceiverId`, `unit`, `tax`, `uktzed`, `icon`: an https link, anything else is left out) adding up to the amount. On a capture or refund: the charge's own items with smaller quantities. Without it, a part capture or refund of a charge with the invoice's item (`basketFromInvoice`) sends that item with quantity = amount ÷ its price; the amount must be a multiple of the transaction's `amountStep`. |
| `initiationKind=client` | A saved-card charge made with the customer present (default `merchant`). |

Transactions return `formUrl`, `tdsUrl` (3-D Secure), `invoiceId`, `expiresAt`, `callerRef`, `reference` and `state` as
plugin properties, `convertedAmount` for a EUR or USD payment and its refunds (the kopiykas taken, or asked back
whatever became of the refund), and `amountStep` (minor units) on a hold, purchase or capture with the plugin's own
item: a part capture or refund of it must be a multiple of it (1 for the default item; `price ÷ gcd(price, 1000)` for
an invoice's item, since monobank changes only an item's quantity and the plugin sends at most 3 decimals). `state` is the plugin's own state of the transaction: `SENDING`, `PENDING`, `UNKNOWN`, `REVIEW`,
`SUCCESS`, `FAILED` or `CANCELED` (see the design, A4), in plugin info and in the answers to payment calls. It can
differ from Kill Bill's transaction status after an operator fixes that status by hand: a FAILED transaction fixed to
SUCCESS still says `FAILED` (the plugin refuses to refund it, since nothing was charged), and a REVIEW one keeps saying
`REVIEW` until the reconcile job closes the row in Kill Bill's state. A transaction refused before the plugin stored it
(for example `CURRENCY_NOT_SUPPORTED`, `NO_ACTIVE_CARD`, `PREVIOUS_CHARGE_UNRESOLVED`) has no plugin info, so no
`state`: nothing reached monobank for it. The rule for a caller that offers refunds: a payment is refundable only when
its PURCHASE (or, for a hold, its CAPTURE) carries `state` = `SUCCESS`; a missing `state` or any other value is not
refundable.

Routes under `/plugins/killbill-monobank/`:

| Route | Auth | What |
|---|---|---|
| `POST /notification` | monobank's signature (and `X-Notification-Secret` if configured) | monobank's webhook. |
| `POST /payments/{paymentId}/cancel` | Kill Bill credentials with `payment:transition` | Gives up an unpaid hosted page: 200 when cancelled, 409 when the customer paid or is paying, 503 when monobank has not settled the page yet (ask again), 404 for a payment of another tenant. |
| `GET /pubkey` | Kill Bill credentials | monobank's current webhook public key, for a forwarder that verifies before forwarding. `?refresh=true` re-reads it from monobank first (at most once a minute per merchant token, every 10 s while reads fail); call it when a signature fails, since monobank may have rotated the key; 503 when it can't be re-read now. A forwarder should answer monobank 5xx, never drop, a webhook that still fails after a refresh (design A7). |
| `GET /healthcheck` | none | Database, schema, reconcile job; with Kill Bill credentials also the counters, with tenant headers the tenant's settings. |

## Health

`GET /plugins/killbill-monobank/healthcheck` (and Kill Bill's `/1.0/healthcheck`). With tenant API key headers it
also reports whether that tenant's settings are valid. It is unhealthy when the database or schema is missing, the
tenant's settings are invalid, or the reconcile job has not run for three intervals (at least 90 s) and a minute. The counters an operator alerts
on (`stateConflict`, `unexpectedReversal`, `amountMismatch`, `unknownClosed`, `signatureFailed`, `webhooksIgnored`, `pubkeyRefreshFailed`,
`merchantTokenRefused`, `reconcileRunFailed`, `reconcileRowFailed`, `holdsNearExpiry`, `operationStale`, `basketFallback`,
`calls`, `open`, `openOldestAgeSeconds`, `reconcileIntervalSeconds`) are shown only to authenticated Kill Bill callers. It never calls monobank and
never returns secrets.

## Metrics

The same values are in Kill Bill's metrics registry (`/1.0/metrics`) under `killbill_monobank.` from the plugin's start:
calls by operation and outcome, the events above, open rows and the oldest one's age by state, holds near expiry, the
reconcile job's last run and interval. With Kill Bill's Prometheus bundle
(`org.kill-bill.billing:killbill-platform-osgi-bundles-prometheus`, the platform's version, in
`bundles/platform/`) they are served in Prometheus format at `/plugins/killbill-prometheus`, which answers without
credentials: keep it off the network or gate it. Names, meanings and the alerts to wire: [design A11](docs/design.md).

## Payments that need an operator

- **REVIEW**: monobank reported a different amount or currency than Kill Bill asked for (hryvnia for a EUR or USD payment is expected), or held a purchase. The
  Kill Bill transaction stays `UNKNOWN` and the plugin stores monobank's invoice id and status. Fix the transaction
  in Kill Bill (admin API); the reconcile job then closes the plugin's row in the same state.
- **state_conflict**: Kill Bill and monobank disagree on a final state, or monobank reports success for a charge the
  plugin had closed as failed. Nothing is overwritten; the counter rises and the log names the transaction.
- **unexpected_reversal**: a refund or chargeback the plugin did not start (made in monobank's portal).
- **holdsNearExpiry**: holds made more than 7 days ago that are neither captured nor voided; monobank releases them
  at 9.
- **operationStale**: a capture, void or refund monobank has not finished after 24 hours, or a refund of a EUR or USD payment with no known outcome by then; it is held for review
  because it blocks the next operation on that payment.

## Security

Kill Bill does not authenticate plugin routes, so do not expose Kill Bill itself to the internet; route only the
webhook. See the threat model in [docs/design.md](docs/design.md) and report vulnerabilities as described in
[SECURITY.md](SECURITY.md).

## Building and testing

Needs JDK 21 or newer (the bundle is compiled for Java 11) and Docker for the integration tests.

```bash
./mvnw verify            # unit tests, ktlint, the bundle, integration tests against a real Kill Bill
./mvnw -Pdetekt verify   # plus detekt
```

The integration tests boot Kill Bill 0.24.22 and PostgreSQL in Testcontainers with the built bundle baked into the
image. See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License 2.0](LICENSE). Not affiliated with monobank or Universal Bank.
