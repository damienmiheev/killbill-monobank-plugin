# Changelog

All notable changes are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)
and the project uses [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.2.1] - 2026-12-26

### Added

- Webhooks answered 200 without a signature check (not an invoice status, or for no payment or card of this plugin) are counted: `webhooks_ignored`, `webhooksIgnored` in the detailed health check.

### Fixed

- Removing a card no longer deletes it at monobank while the same account is saving a card, which may be the same one: the removal waits until the save has settled, then checks again whether another payment method holds the card.

## [0.2.0] - 2026-12-26

### Added

- Payments in EUR and USD: tenant setting `currencies` (default `UAH`, so nothing changes until a tenant sets it). monobank takes hryvnia for them at its rate at that moment; Kill Bill's payment, and every refund, stay in the payment's own currency, and a refund gives back the same share of the hryvnia the customer paid (parts add up to it exactly). They carry no receipt items, so merchants with fiscal receipts or split payments can't use them. Holds stay UAH only. The hryvnia amounts are kept and shown (`convertedAmount`). A refund whose hryvnia amount monobank can't tell is canceled with nothing sent (`REFUND_AMOUNT_UNKNOWN`). Tested against the SDK's fake monobank only: no EUR or USD payment has gone through the plugin live yet, so try a small payment and refund of each kind on your own merchant first. Design A5, "Converted charges".
- The invoice's item (`basketFromInvoice`) and the page text taken from it are in the account's language when the tenant has Kill Bill catalogue translations (`CATALOG_TRANSLATION_<locale>`), with the same fallback as Kill Bill's invoices: a name missing from the account's language is taken from the default locale's text first. Nothing changes for a tenant without them. Captures and refunds keep the name of their charge.
- Tenant setting `itemIcon.<plan or product name>`: an https link to an image for the invoice's item. A caller's `basketOrder` items may have an `icon` too.

### Changed

- **Upload a `uk` translation first** if a tenant with `basketFromInvoice=true` has only `CATALOG_TRANSLATION_en` (or `_en_US`) uploaded and a Ukrainian catalogue: like its Kill Bill invoices, the page text and receipt items of its `uk` accounts would otherwise turn English, because a name missing from the account's language is taken from Kill Bill's default locale (`en_US`).
- **Schema:** apply `migration/V202612250000__converted_amount.sql` (one new nullable column) before starting this version; it refuses to start without it. Set `currencies` only once every Kill Bill node runs 0.2.0: an older node holds a paid EUR or USD charge for review and refunds its cents as kopiykas. Going back to 0.1.x is safe only while no EUR or USD payment was taken: 0.1.x would refund the payment's cents as kopiykas.
- A refund of a EUR or USD payment (possible before only for payments older than the UAH-only rule) sends hryvnia, not the payment's own minor units.

## [0.1.9] - 2026-12-23

### Fixed

- A deleted payment method's card was sometimes removed at monobank twice: the reconcile job retried a removal still waiting for monobank's answer. It now retries only removals older than any running call, on one node.
- A removal that worked but whose answer was lost was retried on every run when monobank answers the repeat with `TOKEN_NOT_FOUND`; the card now counts as removed.

## [0.1.8] - 2026-12-04

### Added

- The plugin's values are in Kill Bill's metrics registry (`/1.0/metrics`, and Prometheus with Kill Bill's Prometheus bundle) under `killbill_monobank.`: money calls by operation and outcome, webhook signature failures, key refresh failures, a refused merchant token, the anomaly counters, failed reconcile runs and rows, open rows and the oldest one's age by state, holds near expiry, the reconcile job's last run and interval (design A11). All are registry counters, created at 0 when the plugin starts.
- A failed `GET /pubkey?refresh=true` is logged at WARN and counted (it was silent).
- The detailed health check shows the new values too (`calls`, `open`, `openOldestAgeSeconds`, `pubkeyRefreshFailed`, `merchantTokenRefused`, `reconcileRunFailed`, `reconcileRowFailed`, `reconcileIntervalSeconds`).

## [0.1.7] - 2026-12-02

### Changed

- `reconcileIntervalSeconds` may go down to 2 s when Kill Bill runs in test mode (`org.killbill.server.test.mode=true`); otherwise it stays 30 to 3600, and the error says the 2 s floor needs test mode. The reconcile job's health heartbeat now beats for every item it works on.
- A row held for REVIEW keeps the amount monobank took or holds in `processed_amount_minor` (only when monobank says it took or holds it, in the row's own currency); Kill Bill is still told, and refunds are still capped by, the charge's own amount.

## [0.1.6] - 2026-11-24

The first release with receipt items from the invoice. (0.1.5 was tagged but never published: the publish
workflow's own check stopped on a race in a new integration test, fixed here; the plugin code is unchanged.)

### Added

- Tenant setting `basketFromInvoice=true`: a payment of a Kill Bill invoice without the caller's `basketOrder` (auto-pay,
  Kill Bill's retries, `POST /invoices/{id}/payments`) carries one receipt item named after what the invoice charges
  (the plan's catalogue `prettyName`, else its name; an external charge's description), quantity 1, priced at the
  amount, with the tenant's item code and split receiver. Its name is also the page text, ahead of the tenant's
  `destination` setting; a `destination` property on the payment still comes first.
  When the invoice can't be read or used (another account's, another currency, no charge line), the default item is
  sent, a warning is logged and the health counter `basketFallback` grows. Off by default.
- A part capture or refund of a charge with the invoice's item needs no `basketOrder`: the plugin sends that item with
  quantity = amount ÷ its price (at most 3 decimals; other amounts are refused before monobank is called,
  `INVALID_BASKET`). Charges with the default item or the caller's items work as before.
- The property `amountStep` (minor units) on a hold, purchase or capture with the default item (1) or the invoice's
  item: a part capture or refund must be a multiple of it. For every tenant with baskets.

### Changed

- Item names are cut so that a surrogate pair is never split (still at most 128 UTF-16 characters).

## [0.1.4] - 2026-11-21

### Added

- The property `state`: the plugin's own state (`SENDING`, `PENDING`, `UNKNOWN`, `REVIEW`, `SUCCESS`, `FAILED`,
  `CANCELED`) of every transaction the plugin stored (not ones it refused before calling monobank, which have no
  plugin info), in plugin info (`GET /1.0/kb/payments/{id}?withPluginInfo=true`) and in the answers to payment calls.
  It can differ from Kill Bill's status after a hand fix. The plugin already refused to refund a FAILED purchase that
  was fixed to SUCCESS in Kill Bill; `state` (still `FAILED`) now makes that visible to the caller. A REVIEW row fixed
  in Kill Bill reads `REVIEW` until the reconcile job closes it. The rule: a payment is refundable only when its
  PURCHASE (or, for a hold, its CAPTURE) carries `state` = `SUCCESS`; a missing `state` or any other value is not
  refundable.

## [0.1.3] - 2026-11-20

### Added

- `GET /plugins/killbill-monobank/pubkey?refresh=true`: re-reads monobank's webhook key before answering (at most
  once a minute per merchant token, every 10 s while reads fail) and answers 503 when it can't be re-read now. A
  forwarder that checks `X-Sign` itself calls it after a failed check, so a key rotation is picked up without a
  webhook reaching the plugin or a restart. A forwarder should answer monobank 5xx, never drop, a webhook that
  still fails after a refresh (design A7).

### Changed

- Built on the monobank SDK 1.1.0 (`WebhookVerifier.refreshPublicKey()`; also fixes a webhook verification answering
  "invalid signature" instead of "key unavailable" in a race during the key fetch back-off).

## [0.1.2] - 2026-11-13

The first published release, for Kill Bill 0.24. (0.1.0 and 0.1.1 were tagged but never published: their uploads
failed at signing and at the Central Portal's validation.)

### Added

- Built on the monobank SDK 1.0.0 from Maven Central (`io.github.damienmiheev:monobank-acquiring`).
- Release setup: the Publish workflow to Maven Central (manual, on a `v*` tag, `maven-central` environment; refuses
  snapshots and tags off main, re-runs the build checks before asking for approval, leaves the deployment for the
  maintainer to publish), `RELEASING.md` with the twice-run checklist, and `scripts/github-settings.sh` for the
  repository's rulesets, environments and security settings.
- Bundle skeleton for Kill Bill 0.24: activator, system and tenant settings (with `env:` secrets; a tenant's
  merchant-token alias must be bound to its API key), schema check on start (tables, columns and the unique indexes
  money safety relies on), health check, PostgreSQL schema with database-level guards against a second unresolved
  charge or refund, money conversion by each currency's ISO 4217 exponent.
- Payments: hosted PURCHASE and AUTHORIZE (with card saving), saved-card charges, CAPTURE, VOID, full and partial
  REFUND in UAH only (other currencies refused with `CURRENCY_NOT_SUPPORTED`), baskets for fiscal receipts and split
  payments.
- Idempotency per Kill Bill transaction, unknown outcomes kept UNKNOWN and resolved from monobank (status, statement),
  a database guard against a second charge while one is unresolved.
- monobank's webhook (signature over the raw bytes, deduplication, forward-only updates), settling Kill Bill through
  the payment control plugins so invoices are paid, the cancel and public-key routes, and a reconcile job.
- Encrypted card tokens bound to their payment method, removal at monobank on delete.

[Unreleased]: https://github.com/damienmiheev/killbill-monobank-plugin/compare/v0.2.1...HEAD
[0.2.1]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.2.1
[0.2.0]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.2.0
[0.1.9]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.9
[0.1.8]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.8
[0.1.7]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.7
[0.1.6]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.6
[0.1.4]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.4
[0.1.3]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.3
[0.1.2]: https://github.com/damienmiheev/killbill-monobank-plugin/releases/tag/v0.1.2
