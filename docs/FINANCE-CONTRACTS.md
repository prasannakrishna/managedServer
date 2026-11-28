# Finance contracts (v1)

Business model: Commart is a marketplace. It never sells goods; it collects buyer money on behalf of the
supplying party (seller, carrier, warehouse, store) into an **escrow account** and releases it per the
contract between the parties. Commart's own revenue is **subscription** (its own invoices, collected to
Commart's operating account). One legal entity (Commart). Escrow partner: **Axis Bank** (integration pending;
adapter is a placeholder, a simulated adapter is used in dev). Cashfree is the payment gateway only.
TDS/TCS: **placeholders** (rates configurable, default 0, disabled).

## 1. Rules for every service

- Kafka payloads are JSON **strings** (StringSerializer). Money is a **decimal string** (`"1234.50"`), never a JSON
  float, parsed as BigDecimal. Currency (`"INR"`) travels with every amount.
- Events are written to a **transactional outbox** in the same DB transaction as the change and relayed to Kafka
  after commit (retry until sent). Never `kafkaTemplate.send` inside business logic.
- Every consumer is **idempotent**: table `processed_messages(consumer, message_id)` with a unique constraint,
  inserted in the same transaction as the effect. `message_id` = the event's `eventId`.
- Consumer failures: retry with backoff (3), then dead-letter topic `<topic>.DLT`. No swallowing.
- Every event has `eventId` (stable for the same fact: derived from the business id, not random per send),
  `eventType`, `occurredAt` (ISO-8601 UTC), `schemaVersion: 1`.
- No remote call (gateway, escrow, NBFC) inside a DB transaction that also holds money state: persist intent,
  commit, call, record result.
- `@Version` on every entity holding money or status; status transitions checked in one place.
- Auth: `commart.auth.mode` off|shadow|enforce (default shadow) bearer-token filter validating Keycloak JWTs
  (issuer `http://localhost:8181/realms/scm`; also accept `.../realms/commart`). Same pattern as
  feedService `security/CustomerTokenFilter`. Shadow logs, does not block.

## 2. Topics

### `payment.collected` (producer: paymentService)
Published once when a gateway payment reaches SUCCESS (webhook or status poll).
```json
{ "eventId": "pay-<transactionId>", "eventType": "PAYMENT_COLLECTED", "schemaVersion": 1,
  "occurredAt": "...", "paymentId": "<transactionId>", "pgOrderId": "...", "cfPaymentId": "...",
  "amount": "1180.00", "currency": "INR", "method": "UPI",
  "payerPartyId": "CUST-1", "payerType": "CUSTOMER",
  "collectionAccount": "ESCROW|OPERATING",
  "invoiceIds": ["..."], "orderId": "ORD-1", "bankReference": "..." }
```
`collectionAccount`: OPERATING only for Commart's own (subscription) invoices; everything else ESCROW.

### `escrow.hold.created` (producer: escrowGatewayService)
`{ eventId: "hold-<holdId>", holdId, paymentId, orderId, invoiceIds, amount, currency, occurredAt }`

### `finance.invoice.paid` (producer: financeService)
`{ eventId: "inv-paid-<invoiceId>", invoiceId, invoiceNumber, issuerPartyId, recipientPartyId, totalAmount,
  paidAmount, currency, receiptIds, occurredAt }`

### `finance.settlement.instructed` (producer: financeService)
```json
{ "eventId": "stl-<settlementId>", "eventType": "SETTLEMENT_INSTRUCTED", "schemaVersion": 1,
  "settlementId": "...", "invoiceId": "...", "orderId": "...", "paymentId": "...",
  "currency": "INR", "totalAmount": "1180.00",
  "lines": [ { "lineId": "...", "partyId": "SELLER-1", "partyType": "SELLER", "role": "PAYEE", "amount": "1062.00" },
             { "lineId": "...", "partyId": "NBFC-1", "partyType": "NBFC", "role": "FINANCING_REPAYMENT", "amount": "118.00", "loanId": "..." },
             { "lineId": "...", "partyId": "COMMART", "partyType": "PLATFORM", "role": "TDS", "amount": "0.00" } ],
  "dueAt": "...", "occurredAt": "..." }
```
Invariant: sum(lines.amount) == totalAmount. Roles: PAYEE, FINANCING_REPAYMENT, TDS, TCS, OTHER_PARTY.
Zero-amount lines are omitted.

### `escrow.settlement.completed` / `escrow.settlement.failed` (producer: escrowGatewayService)
```json
{ "eventId": "stl-done-<settlementId>-<attempt>", "settlementId": "...", "invoiceId": "...", "attempt": 1,
  "status": "COMPLETED|FAILED", "reason": null,
  "lines": [ { "lineId": "...", "partyId": "...", "role": "...", "amount": "...", "partnerRef": "..." , "loanId": "..."} ],
  "occurredAt": "..." }
```

### `billing.charges.aggregated` — not an event; REST:
billingEngine `POST /api/v1/billing/charges/mark-aggregated` body `{ "invoiceId": "...", "chargeIds": ["..."] }`
→ moves PENDING → AGGREGATED and sets invoiceId; idempotent (already AGGREGATED with same invoiceId = ok;
other status or other invoice = 409 listing the conflicting ids).

### financingService REST for settlement deductions
`GET /api/v1/financing/loans/seller/{sellerId}/outstanding` →
`{ "sellerId": "...", "currency": "INR", "totalOutstanding": "...", "loans": [ { "loanId", "nbfcPartyId", "outstanding" } ] }`

## 3. Ledger (financeService, Commart book)

| Code | Account | Type |
|---|---|---|
| 1000 | Operating bank (Commart) | ASSET |
| 1100 | Escrow bank – Axis (held for parties) | ASSET |
| 1200 | Subscription receivable | ASSET |
| 2100 | Payable to parties (sub-ledger by partyId) | LIABILITY |
| 2200 | TDS payable (placeholder) | LIABILITY |
| 2210 | TCS payable (placeholder) | LIABILITY |
| 2300 | GST output payable | LIABILITY |
| 2400 | Customer advances / unapplied cash (sub-ledger by payer) | LIABILITY |
| 4100 | Subscription revenue | INCOME |

Postings:
- Party invoice paid into escrow: Dr 1100 / Cr 2100[issuer] (applied); unapplied part Cr 2400[payer].
- Settlement completed: Dr 2100[issuer] total / Cr 1100 per payout line; TDS/TCS lines Cr 2200/2210 (and the
  matching escrow movement Cr 1100 is not made for retained tax; retained tax stays as liability).
  Note: FINANCING_REPAYMENT lines are payouts to the NBFC: Cr 1100.
- Commart subscription invoice issued: Dr 1200 / Cr 4100 (taxable) + Cr 2300 (GST).
- Subscription payment (OPERATING): Dr 1000 / Cr 1200.
Entries are balanced, immutable, corrected only by reversal; posting into a CLOSED period is rejected.

## 4. Settlement timing

On `finance.invoice.paid`, financeService creates a Settlement (status SCHEDULED) for invoices whose issuer is
not Commart. `dueAt` = from the contract between issuer and recipient (contractManager
`GET /api/v1/contracts/between-parties?party1Id=&party2Id=`, terms `paymentCycle`): ADVANCE / ON_DELIVERY →
now; NET_n → paidAt + n days; no contract → `finance.settlement.default-days` (default 7, covers return
window). A scheduler instructs due settlements (outbox → `finance.settlement.instructed`).

## 5. Disputes, refunds, penalties, recovery (v1)

Principle: **the contract decides**. No service hard-codes refund or penalty amounts.

### 5.1 contractManager: structured dispute terms
New embedded terms on Contract: `disputeTerms` (JSON-mapped, versioned with the contract):
```json
{ "returnWindowDays": 7,
  "approvalThreshold": "10000.00",
  "rules": [
    { "disputeType": "DAMAGED", "liableRole": "CARRIER",
      "refund":  { "basis": "GOODS_VALUE|INVOICE_TOTAL|FIXED|NONE", "percent": "100", "fixed": null, "cap": null },
      "penalty": { "basis": "NONE|FIXED|PER_DAY_DELAY|PERCENT_OF_VALUE", "amount": null, "percent": null, "cap": "5000.00",
                   "beneficiaryRole": "AFFECTED_PARTY|RAISED_BY|BUYER" },
      "clauseRef": "7.2" } ] }
```
`liableRole` is one of SOURCE / DEST (the contract's own parties) or a PartyType (SELLER, CARRIER, WAREHOUSE, STORE, DELIVERY).
Fallback when a rule is absent for a type: SlaTerms.penaltyPerDayDelay for MISSED_SLA; otherwise no refund, no penalty, and
the evaluation says `ruleFound=false` (resolver must decide manually; that always needs approval).

`POST /api/v1/contracts/{contractId}/evaluate-dispute`
request `{ disputeType, goodsValue, invoiceTotal, hoursOverdue, currency }`
response `{ contractId, contractNumber, contractVersion, ruleFound, clauseRef, liablePartyId, liablePartyType,
            refundAmount, penaltyAmount, penaltyBeneficiaryRole, approvalThreshold, returnWindowDays, currency }`
`returnWindowDays` is also used by financeService as the minimum settlement delay for buyer→party invoices.

### 5.2 disputeService
- Ids are Strings (order/shipment/party ids are not UUIDs elsewhere). Existing UUID columns migrated to varchar.
- Status: OPEN → INVESTIGATING → PENDING_APPROVAL → RESOLVED → CLOSED; ESCALATED from OPEN/INVESTIGATING; guarded.
- Resolve: request `{ contractId (optional; else looked up via /active from the parties), faultPartyId (optional; else
  contract liable party / FaultAttributionEngine), goodsValue, invoiceId, hoursOverdue, notes }` → calls evaluate-dispute →
  stores the money outcome. If refund+penalty > approvalThreshold (default 10000) or ruleFound=false → PENDING_APPROVAL;
  `POST /{id}/approve` by a different actor than the resolver → RESOLVED.
- `platform.sla.breached` consumer accepts the real BreachEvent (shipmentId, responsiblePartyId/Type, hoursOverdue,
  optional orderId/orgId) and raises MISSED_SLA disputes idempotently (one per shipment+breachType).

### 5.3 Topics
`dispute.opened`: `{ eventId: "dsp-open-<disputeId>", disputeId, disputeNumber, disputeType, orderId, shipmentId, invoiceId,
  raisedByPartyId, raisedByPartyType, occurredAt }`

`dispute.resolved` (only when RESOLVED, i.e. after approval if needed):
```json
{ "eventId": "dsp-res-<disputeId>", "disputeId": "...", "disputeType": "...", "orderId": "...", "shipmentId": "...",
  "invoiceId": "...", "contractId": "...", "contractVersion": 3, "clauseRef": "7.2", "currency": "INR",
  "refund":  { "amount": "500.00", "toPartyId": "CUST-1", "toPartyType": "CUSTOMER", "borneByPartyId": "CARRIER-1" },
  "penalty": { "amount": "200.00", "fromPartyId": "CARRIER-1", "toPartyId": "SELLER-1" },
  "approvedBy": "...", "occurredAt": "..." }
```
Zero/absent refund or penalty = no money action; settlement hold is released.

### 5.4 financeService behaviour
- `dispute.opened` → every not-yet-instructed Settlement whose invoice matches orderId/shipmentId/invoiceId goes ON_HOLD.
  (Escrow only pays on instruction, so ON_HOLD = funds frozen.) Already instructed/settled → nothing to hold; outcome is
  handled by recovery.
- `dispute.resolved`:
  - **Refund** borne by party X for invoice I:
    - If I's settlement is not yet instructed: credit note CN/... against I (tax reversed proportionally), settlement lines
      gain `REFUND` (to buyer) and X's PAYEE line shrinks (if X is the payee); if X is not the payee, the refund is a
      Recovery from X (below) and the buyer line is paid when recovered.
    - If already settled: credit note + Recovery(from X, to buyer, amount).
  - **Penalty** from party F to party B: if F is payee of a held/scheduled settlement for this order → line `PENALTY`
    moves amount from F's PAYEE line to B. Otherwise → Recovery(from F, to B).
  - Hold released; settlement continues on its schedule.
- **Recovery (new cycle)**: table recoveries (id, fromPartyId, toPartyId, toRole REFUND|PENALTY, amount, recovered,
  status OPEN/PARTIAL/RECOVERED/DEBIT_NOTE_RAISED, sourceDisputeId, createdAt, dueBy). Every future settlement where the
  `fromParty` is PAYEE nets open recoveries first-in-first-out: line `RECOVERY` (to the beneficiary, carries recoveryId),
  PAYEE reduced, never below zero. Ageing job: if not fully recovered by `finance.recovery.max-days` (default 30), raise a
  DEBIT_NOTE invoice from beneficiary (issuer) to the fault party (recipient) for the remainder, status DEBIT_NOTE_RAISED;
  it is then collected and settled like any invoice. Statement per party shows open recoveries.
- Ledger: refund/penalty/recovery are reallocations of 2100 between parties plus the escrow payout (Dr 2100[X] / Cr 1100
  for the buyer refund payout; Dr 2100[F] / Cr 2100[B] for penalty netting, then B's payout Dr 2100[B] / Cr 1100).
  Credit note: document only for party invoices (Commart does not own the revenue); for Commart's own invoices
  Dr 4100 + Dr 2300 / Cr 1200.

### 5.5 Settlement line roles (extended)
PAYEE, FINANCING_REPAYMENT, TDS, TCS, OTHER_PARTY, REFUND (to buyer), PENALTY (to beneficiary), RECOVERY (to
beneficiary, carries recoveryId). Each line may carry `refId` (disputeId / recoveryId / loanId).

### 5.6 escrowGatewayService
- REFUND lines pay back the buyer (partyType CUSTOMER; partner refund to source where supported, else payout).
- `dispute.opened` → holds for orderId flagged `frozen` (manual release/split/refund endpoints refuse); `dispute.resolved`
  → unfrozen. Settlement instructions are still executed (they already reflect the hold).

### 5.7 slaWatchdogService
- BreachEvent gains optional `orderId`, `orgId` (passed through from `platform.shipment.created` if present) and `eventId`
  (`breach-<shipmentId>-<breachType>`).

## 6. Implementation status (v1 built)

Built in financeService, paymentService, escrowGatewayService, financingService, billingEngine, disputeService,
contractManager, slaWatchdogService. Every service: transactional outbox, idempotent consumers (`processed_messages`),
retry 3 + `<topic>.DLT`, `commart.auth.mode` (default shadow), declared topics (`config/FinanceTopicsConfig`),
advisory-locked jobs, BigDecimal money, decimal-string amounts in events.

Verified:
- Unit + Postgres/Mongo integration tests per service: finance 93, payment 36, escrow 35, financing 24, billing 24,
  dispute 51, contractManager 38, slaWatchdog 5.
- End-to-end on an isolated Kafka (auto-create off) with all seven services running: contract with dispute terms →
  seller invoice (GST, gap-free number) → buyer dispute before payment → signed Cashfree webhook twice → one
  `payment.collected` → escrow hold frozen → invoice PAID + one receipt → settlement ON_HOLD → resolution evaluated by
  the contract (refund 50 % of goods value borne by carrier, ₹200 penalty to seller) → recoveries from carrier → seller
  paid in full via escrow → carrier's own invoice settles with PAYEE 480 + RECOVERY 700 → all party payables 0, trial
  balance balanced, escrow bank account net 0. Maker-checker: outcome > ₹10,000 waits; resolver cannot approve; a second
  person can.

Deviations recorded during the build:
- Invoice numbers `INV2627000001` style (≤16 chars) for every document type; `documentType` (INVOICE/CREDIT_NOTE/
  DEBIT_NOTE) is separate from the business `invoiceType`.
- Settlement retry events: `eventId stl-<id>-<attempt>`, payload carries `attempt`.
- TDS/TCS lines are retained in escrow (not paid out) and posted to 2200/2210; rates are placeholders (0, disabled).
- Disputes raised before payment: finance holds settlements created later; escrow freezes holds created later.
- Escrow partner: `escrow.partner=simulated` (dev), `axis` (placeholder, throws until the Axis API is wired), `cashfree`.

Open / needs a decision or an external dependency:
- Axis Bank escrow API (adapter placeholder), Cashfree payout status endpoint shape (`/standard-transfer?transfer_id=`
  assumed), NBFC API (financing adapter points at localhost:9090).
- TDS/TCS rates and rules (tax advice).
- `commart.auth.mode=enforce` once callers send tokens (X-Actor is spoofable in shadow mode).
- financingService `/advance-request` now requires `shipmentValue` (callers must send it).
- Refunds borne by a party whose money was already paid out are recovered from that party's next settlements; the buyer
  is paid when recovered (an instant-refund guarantee would need a platform float decision).
- No Flyway migrations yet (ddl-auto=update on new, empty DBs).

## 7. v2: org escrow wallets, contract-cycle settlement, credibility-based release

Decisions (product owner): escrow **Model A** now (one pooled escrow account at the bank; per-org balances kept by
Commart), built ready for **Model B** (bank virtual account per org). Money becomes available when the contract's return
window ends. The inventory **financial owner** (seller by default; warehouse/store when the contract transfers ownership)
receives sale proceeds, pays all its partners' invoices from them, and only then receives the remainder — and how much
of the remainder is released depends on the owner's **credibility** (a farmer with prepaid annual subscriptions must
not be able to take the money and disappear). Holding caps are by **value** only.
v2 replaces the v1 rule "settle each party invoice to its issuer when paid" for buyer→owner invoices.

### 7.1 Escrow wallet per org (financeService is the book of record in Model A)
One wallet per org (party). Immutable `wallet_entries` (walletId, bucket, amount ±, refType, refId, eventId unique);
bucket balances are sums. Buckets:
- `UNEARNED` – buyer paid, goods/cycle not yet delivered (one-time orders until delivered; prepaid subscriptions per
  undelivered cycle).
- `PENDING` – delivered, inside the return window.
- `AVAILABLE` – earned and cleared; used to pay the owner's liabilities.
- `RESERVED` – earmarked for an instructed payout/partner payment (released back if the payout fails).
- `ROLLING_RESERVE` – part of the owner's margin held back by credibility; released after `finance.release.reserve-hold-days` (30) if no open dispute.
- `PAID_OUT` – cumulative payouts (memo).
Commart system wallets: `COMMART-TAX` (TDS/TCS retained), `COMMART-REFUND-RESERVE`.
Ledger: account 2100 keeps the party sub-ledger; wallet buckets are a dimension of 2100 lines (`bucket` column on
journal lines for 2100) so the trial balance is unchanged; sum of all wallets == escrow bank balance (1100).

### 7.2 Proceeds and earning
- `payment.collected` for a buyer→owner invoice: credit owner wallet `UNEARNED` (per invoice line; if lines carry
  `inventoryKey`, the owner is resolved per line from inventoryService
  `GET /api/v1/inventory/{inventoryKey}/financial-owner` → `{ inventoryKey, ownerPartyId, ownerType, sellerId }`;
  otherwise the invoice issuer is the owner).
- Invoices may carry `subscriptionId` and `scheduledDeliveries` (n). Each `order.delivered` whose orderId matches the
  invoice `orderRef` (or a cycle order of that subscription: event field `subscriptionId` when present) moves
  invoiceTotal/n (last cycle takes the rounding remainder; one-time invoice: n=1) from UNEARNED → PENDING with
  `availableAt = deliveredAt + returnWindowDays` (contract `disputeTerms.returnWindowDays`, default
  `finance.settlement.default-days`). A scheduler moves PENDING → AVAILABLE when due.
- Refunds/disputes act on the bucket the money is in (UNEARNED/PENDING first, then AVAILABLE, then Recovery as v1).

### 7.3 Liabilities and contract cycles
- Partner invoices (issuer = logistics/warehouse/store/delivery/other org, recipient = owner) become **payables** of the
  owner, due on the partner contract's cycle: contractManager `paymentCycle` (NET_n → invoiceDate+n; ADVANCE/ON_DELIVERY
  → immediate) — settlement run dates per party pair.
- Settlement run (scheduler, per owner, when any payable is due): pay due payables FIFO by due date from AVAILABLE
  (internal transfer owner → partner wallet AVAILABLE, then the partner's own payout run pays the partner out).
  Shortfall: pay what is available, the rest stays due and carries forward; when the unpaid amount exceeds the contract
  `creditLimit` or stays unpaid > `finance.payables.max-overdue-days` (30) → Recovery + debit note (v1 mechanism).
- Owner payout run (owner's own cycle: `finance.payout.default-cycle-days` 15, or a contract/org setting): only when no
  payable is due-and-unpaid. Payout = Release Engine result (7.4). Payout instruction → escrow (§7.5).

### 7.4 Release Engine (credibility)
Inputs (each via REST, 3 s timeout, missing → conservative default, all recorded on the release decision):
- `reliability` R ∈[0,1] + band: catalogService `GET /api/catalog/sellers/{sellerId}/reliability`
  (composite of SellerReliabilityScore across products, weighted by production volume; band from SellerReliabilityBand).
- `community` C ∈[0,1]: feedService `GET /api/v1/feed/ratings/seller/{sellerId}` → verified-review rating across
  communities normalised (avg/5), plus review count; < `finance.release.min-reviews` (5) → neutral 0.5.
- `disputes` D ∈[0,1]: disputeService `GET /api/v1/disputes/party/{partyId}/stats?days=180` → faultRate
  (disputes where party at fault / orders); D = 1 − min(1, faultRate × 5).
- `shelfValue` S: inventoryService `GET /api/v1/inventory/owner/{ownerId}/value` → value of the owner's sellable stock
  held in Commart-network custody (warehouse/store), at pricePerUnit.
- `capacity`: catalogService subscription capacity for the owner's subscribed products; overcommitted → no advance.
Credibility T = 0.5·R + 0.3·C + 0.2·D (weights configurable); band RED → T = 0; new seller (no data) → T = 0.3.
Decision for available-after-liabilities A and wallet UNEARNED U:
- Rolling reserve on earned money: hold `A × (1 − T) × finance.release.max-reserve-rate` (0.20) into ROLLING_RESERVE.
- Advance against prepaid subscriptions (optional, only if not overcommitted and T ≥ `finance.release.min-advance-trust`
  0.6): `min(U, U × T × finance.release.max-advance-rate (0.5) + S × finance.release.shelf-coverage (0.5))`, moved
  UNEARNED → payout; recorded as `advanceReleased` and earned first by later deliveries.
- Payout = A − reserve + advance (never negative). The decision (inputs, formula version, amounts) is stored as
  `release_decisions` and shown on the statement.

### 7.5 Escrow (escrowGatewayService) – Model A, ready for B
- `EscrowBankAdapter` capabilities: `virtualAccounts`, `internalTransfer`, `splitPayout`, `refundToSource`,
  `balanceEnquiry`. Simulated (dev) supports all; Axis placeholder; Cashfree (payouts only).
- `escrow_virtual_accounts` (orgId, model A: internal id only; model B: bank VAN, IFSC, status). Created on
  `org.wallet.opened` (financeService event when a wallet is first created).
- New instruction topic `finance.payout.instructed` `{ eventId, payoutId, orgId, amount, currency, bankAccountRef?,
  purpose (OWNER_PAYOUT|PARTNER_PAYOUT|REFUND|TAX), lines? }` → escrow executes (Model A: payout from pool; Model B:
  VA→bank) → `escrow.payout.completed|failed`. Internal transfers (owner→partner) are book-only in Model A; in Model B
  escrow calls the bank's VA-to-VA transfer (`finance.transfer.instructed` → `escrow.transfer.completed|failed`).
- Daily reconciliation job: adapter balanceEnquiry (simulated = sum of holds − payouts) vs financeService
  `GET /api/v1/finance/wallets/totals` (sum of all buckets except PAID_OUT); mismatch → `escrow.reconciliation.mismatch`
  event + stored report; endpoint `GET /api/v1/escrow/reconciliation/latest`.
- Payment holds from v1 stay (per payment); v1 per-invoice `finance.settlement.instructed` remains supported for
  non-owner flows but buyer→owner invoices now settle through wallets.

### 7.6 Holding caps (value)
Holding contracts (SELLER_STORE, SELLER_WMS, STORE_WMS terms) gain `maxInventoryValueHeld` (₹). inventoryService checks on
transfer/receipt into a facility: current value held for that owner at that facility (qty × pricePerUnit) + incoming ≤
cap, else 409 with details (and an `inventory.holding_cap.exceeded` event). Cap lookup: contractManager `/active`.

### 7.7 Contract event types and reverse logistics
DisputeType + contract `disputeTerms.rules` gain THEFT, UNSOLD, EXPIRED, RETURN (in addition to DAMAGED, LOST, QUALITY,
SHORT_DELIVERY, WRONG_ITEM, MISSED_SLA, BILLING_DISPUTE). A rule may carry `reverseLogistics: { action:
RETURN_TO_OWNER|DISPOSE|LIQUIDATE|NONE, bearerRole }`; `dispute.resolved` carries it and disputeService also publishes
`reverse.logistics.requested { eventId, disputeId, orderId, shipmentId, action, bearerPartyId, clauseRef }` for the
workflow layer.

### 7.8 Statement with unit economics
`GET /api/v1/finance/wallets/{orgId}/statement?from=&to=` – bucket movements, payables paid, release decisions, payouts,
plus per product sold: revenue, and costs from moneyService `GET /api/money/unit-economics/{productId}/view?sellerId=` (new, read-only; the existing GET recomputes and writes)
(COGS, logistics, storage, store, delivery, promotion, tax) → margin per unit and total.

### 7.9 v2 implementation status

Built: financeService (wallets, earning, payables, payout runs, release engine, statement), escrowGatewayService
(capabilities, virtual accounts A/B, payouts funded FIFO from holds, transfers, three-way reconciliation),
catalogService (seller reliability endpoint), feedService (seller rating endpoint), inventoryService (financial-owner,
owner stock value, value holding caps), moneyService (read-only unit economics view), contractManager
(`maxInventoryValueHeld`, THEFT/UNSOLD/EXPIRED/RETURN, reverse logistics in rules), disputeService (new types,
`reverse.logistics.requested`, party stats).

Verified: unit + Postgres ITs per service (finance 168, escrow 52, inventory 96, catalog 15, feed 52, money 5,
contractManager 49, dispute 59) and an isolated end-to-end run (real finance, escrow, payment, contractManager on an
isolated Kafka; credibility inputs stubbed): farmer's annual subscription (3 deliveries, ₹3,540) lands in UNEARNED →
carrier's ₹354 invoice becomes a payable → first delivery earns ₹1,180 → payable paid from the farmer's money → carrier
paid out → farmer payout by credibility (T 0.92: reserve ₹13.22, advance ₹1,585.60, payout ₹2,398.38) → further payout
runs do not advance more → statement shows per-unit cost ₹650 and margin ₹350 → reconciliation bank = escrow records =
finance wallets → trial balance balanced.

Decisions/deviations recorded:
- The advance limit applies to the total advance outstanding (advanced, not yet earned), not per payout run
  (`ReleaseFormula.decide(..., outstandingAdvance, ...)`); found in the end-to-end run.
- Payables are created when the owner APPROVES a partner invoice.
- Advance base is prepaid subscription money only; one-time order money is never advanced.
- `finance.wallet.enabled=false` restores v1 per-invoice settlement for buyer invoices.
- Dispute fault rate is per resolved dispute (disputeService has no order counts).
- inventoryService maps facility → operator via `inventory.holding-cap.facility-operators.<facilityId>` (default:
  facility id); Kafka receipts over the cap are recorded and flagged (`capExceeded`), REST moves/transfers get 409.
- Escrow payout failure is final per payoutId (finance issues a new payout); a bank timeout needs a status lookup in
  the real adapter before marking it failed (TODO for Axis).
- GST on buyer invoices flows into the owner's proceeds (owner remits its own GST); no tax split in the wallet path.
