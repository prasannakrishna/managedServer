# Finance platform: gap analysis (financeService, billingEngine, paymentService, escrowGatewayService, financingService, moneyService)

Status: v1 built and verified end to end — see FINANCE-CONTRACTS.md §6. Sections below describe the state before v1. Evidence (file:line) is in the per-service notes at the end.

## 1. Target flow and where it breaks today

```
operational events ──► billingEngine (rate) ──► financeService (invoice) ──► paymentService (collect)
                                                     ▲        │                     │
                                                     │        ▼                     ▼
                                               receipt / ledger ◄─────── payment.success (no invoiceId, no consumer)
                                                              │
                                     settlement (seller net) ─► escrow split / payout ─► bank
```

| Step | Today | Break |
|---|---|---|
| Charge rated | billingEngine rates and stores `charge_line_items` | Charges never leave PENDING (no write-back), so every billing run re-invoices them |
| Invoice raised | financeService creates invoices from delivery events and billing cycles | Duplicate invoices on redelivery, tax = 0, number = `currentTimeMillis`, two conflicting state machines |
| Payment done | paymentService collects via Cashfree, wallets | Payment has no invoice/order reference; nobody consumes `payment.success.events` |
| Invoice updated | `POST /invoices/{id}/pay` (manual) | Not driven by payments; no guard on amount or state; `markSettled` sets PAID without amounts |
| Receipt | none | — |
| Settlement / payout | escrow split from Kafka payload; wallet-to-account payouts | Split amounts are not computed or checked against the hold; no commission/fees/TCS/TDS; no settlement statement |
| Accounting | none | No ledger, so no trial balance, P&L or balance sheet you can trust |

## 2. What to build (new capabilities)

1. **General ledger (double entry)** in financeService: chart of accounts per legal entity, journal entries (balanced, immutable, reversal-only), posting rules per business event (invoice, receipt, refund, payout, fee, tax, loan disbursal/repayment, escrow hold/release), period open/close and lock, trial balance. All other reports (P&L, aging, cash flow) read from it.
2. **Document numbering**: gap-free sequences per legal entity, document type and financial year (GST invoice serial: unique per FY, max 16 chars). DB sequence row with lock, never `currentTimeMillis`.
3. **Payment allocation and receipts**: payments carry `invoiceId`/`orderId`; financeService consumes payment success, allocates to one or more invoices (partial, over-payment kept as customer advance), creates a numbered receipt, posts the journal, publishes `finance.invoice.paid`.
4. **Credit/debit notes, refunds, returns, chargebacks**: credit note linked to the original invoice (with tax reversal), PG refund call in paymentService, chargeback state, seller clawback from the next settlement.
5. **Marketplace settlement engine**: per order/seller: collected − commission − platform/logistics fees − GST on fees − GST TCS (s.52) − income-tax TDS (s.194-O) − financing repayment = seller net. Settlement cycle (e.g. T+N after delivery/return window), settlement statement per seller, payout batch through paymentService, escrow split computed from this (not taken from an event). Current TCS/TDS rates and thresholds need confirmation with your CA.
6. **GST compliance**: GSTIN of supplier/recipient, place of supply, HSN/SAC per line, CGST+SGST/IGST per line with defined rounding, B2B/B2C, e-invoice (IRN/QR from IRP) when turnover crosses the threshold, GSTR-1/GSTR-8 data extracts.
7. **Reconciliation**: (a) gateway: Cashfree settlement report vs `payment_transaction`; (b) bank: payouts vs bank statement; (c) internal: ledger vs wallet balances vs sum of wallet transactions vs invoice balances vs escrow partner. Exceptions queue with owner and SLA.
8. **Financing done properly**: underwriting inputs (KYC, trust score, verified shipment, advance % cap, one advance per shipment), repayment schedule, interest-first allocation, daily accrual with an accrual date (idempotent), overdue + penalty, journal postings, link to receivables.

## 3. Platform-wide hardening (applies to all six)

- **AuthN/AuthZ**: none today. Keycloak service-to-service tokens (client credentials) + user roles; maker-checker for manual adjustments, refunds, payouts and write-offs above a threshold; approver ≠ creator.
- **Idempotency**: idempotency key on every money-moving API and every consumer (unique constraint, not check-then-insert).
- **Transactional outbox** for every financial event (today all are sent before commit and failures only logged). paymentService's read-model outbox is the pattern to reuse.
- **Consumer error handling**: retry with backoff + DLT; no `catch (Exception) { log }`.
- **Concurrency**: `@Version` everywhere money changes, retry outside the transaction (paymentService's retry loop never runs), row locks for balance checks.
- **No remote calls inside DB transactions** (payouts, escrow partner, NBFC): use a state machine + outbox + webhook/poll.
- **Money types**: BigDecimal end to end, including events (several events and the billing aggregation use `double`); currency on every amount.
- **Schema**: Flyway migrations instead of `ddl-auto=update`; DB constraints for statuses.
- **Jobs**: ShedLock (or similar) so scheduled jobs run once across instances.
- **Retention**: finance data is archived, not deleted (paymentService purge job deletes by default).
- **Secrets**: no defaults in committed files; vault/env.
- **Audit**: immutable who/what/when for every state change, readable via API.
- **Tests**: money paths have almost no tests (escrow, financing, money: none).

## 4. Fix-now bugs (small, high risk)

| # | Service | Bug |
|---|---|---|
| 1 | financeService + billingEngine | Charges never marked AGGREGATED → re-invoiced every run |
| 2 | financeService | Delivery consumers create duplicate invoices on redelivery |
| 3 | financeService | `markPaid` accepts any amount/state (over-payment, pay a DRAFT) |
| 4 | paymentService | `POST /api/v1/payment/add-money` credits a wallet with no payment |
| 5 | escrowGatewayService | Split total not checked against hold; refund unbounded and not idempotent; failed split can never be retried |
| 6 | escrowGatewayService | `item_received` handler releases a random UUID lock |
| 7 | financingService | Repayment consumers/endpoint not idempotent → double-counted repayments; loan number from in-memory counter |
| 8 | financingService | Interest accrual job not idempotent; repayments reduce principal before interest |
| 9 | paymentService | Webhook: no amount check, no timestamp window, logs expected signature |
| 10 | all | `financedb`, `billingdb`, `financingdb` do not exist locally; data-platform points at `payment` (real: `paymentdb`) |

## 5. Suggested order

1. Fix-now bugs 1–9 + create missing DBs + auth on money endpoints.
2. Ledger + numbering + outbox/idempotency foundation.
3. Payment → invoice allocation → receipt → journal.
4. Settlement engine (commission, fees, TCS/TDS) → escrow split → payout batches.
5. Credit notes, refunds, chargebacks.
6. Reconciliation (gateway, bank, internal).
7. GST e-invoice/returns data, financing rework, data-platform sources.

## 6. Decisions needed

- Legal model: is Commart the merchant of record (sells to customer) or a marketplace collecting on behalf of sellers (commission model)? This decides invoice issuer, GST treatment and TCS/TDS.
- One legal entity or several (per state GSTIN)?
- Settlement cycle and return window (T+N).
- Escrow partner: the Cashfree escrow endpoint in code could not be confirmed as a real product; which partner/nodal account is used?
- Where the ledger lives: module in financeService (recommended) or separate ledgerService.
- moneyService stays cost analytics (it moves no money) — confirm.

## 7. Per-service notes (evidence)

### financeService (8094, financedb — DB missing)
- Statuses are strings; two state machines (`InvoiceService` unguarded, `InvoiceApprovalService` guarded); PARTIALLY_PAID not documented; OVERDUE used for "settlement failed"; `markOverdue` scans SENT which nothing sets.
- `POST /payments` saves an unlinked row; `markSettled` sets PAID without amounts.
- Consumers `transport.shipment.delivered`, `order.delivery.completed`: no dedupe, Double parsing, errors swallowed, DRAFT with tax 0.
- Events (`time-events`, `cost-events`, `finance.invoice.events`) sent before commit, amounts as double; `InvoiceEventPublisher` dead code.
- REST to `localhost:8136 settle-obligation` (target not found) and `localhost:8135` billing charges; no timeouts.
- TaxEngine not wired; CGST/SGST split can drift 0.01; no TDS/TCS/GSTIN/place of supply.
- BillingCycleService: double sums, `markChargesAggregated` log-only stub, hard-coded 30-day lookback.
- No auth (security auto-config excluded), no @Version, no idempotency, no outbox. Tests: `InvoiceApprovalServiceTest` only.

### billingEngine (8135, billingdb — DB missing)
- Rating engine is solid (versioned rate cards, tiers, slabs, fuel surcharge, HALF_UP).
- `charge_line_items` has no currency/tax; statuses not enforced; reverse twice → 500; reversal not published.
- Consumers: idempotency key from payload (null → lost), `validateSequence` stub, catch-all hides failures inside @Transactional, contract lookup `.block()` without timeout on listener thread.
- `chargePeriod = LocalDate.now()` (late events land in the wrong period).
- `GET /charges` without filters returns findAll. No auth. Only dev config missing. Tests: `TieredRatingServiceTest`.

### paymentService (8085, paymentdb)
- Cashfree order + webhook (HMAC ok; equals compare, no timestamp window, logs expected sig, PG secret reused for payouts); webhook does not compare amounts.
- `payment.success.events` + Kafka Streams router to customer/org sinks; dead-letter unconsumed; events published inside transaction.
- Wallet ledger single entry, fees always zero, no balance-vs-ledger check; retry loop ineffective; payout calls inside DB transaction; reversal can be rolled back with the failure.
- Legacy `VPaymentController`/`PaymentService` (Double, stub `CashfreeService`, `add-money` credits without payment).
- No refunds/chargebacks; no auth; purge job deletes 7-year-old finance data. Tests: context load + ReadModelIT.

### escrowGatewayService
- Hold/lock/split/release/refund over an unconfirmed Cashfree escrow API; no webhook; no @Version.
- Split not validated against hold, amounts trusted from `platform.shipment.delivered`; failed split stuck; refund key uses `Instant.now()`; `findLockIdByReference` returns a random UUID.
- Events published before commit; nobody consumes them. No auth, no tests.

### financingService (8133, financingdb — DB missing)
- Seller advances against shipments via NBFC adapter (localhost:9090).
- Eligibility hard-coded; 80% cap and trust score unused; no per-shipment limit.
- Disbursement: NBFC call inside transaction, rollback erases the local record; idempotency key new per retry; loan number from AtomicLong.
- Interest: simple daily, not idempotent, principal-first; no penalty; DEFAULTED after due+7.
- Repayments from `platform.escrow.split_completed` and `platform.financing.repayment_deducted` (no producer) not idempotent. No auth, no tests.

### moneyService (8111, moneydb)
- Cost-event store + unit economics (margin per product/seller). Moves no money; not part of the invoice→payout chain.
- `cost-events` consumer not idempotent, errors swallowed; GET `/unit-economics/{id}` writes and publishes; currencies summed together; admin UI calls routes that do not exist. No auth, no tests.
