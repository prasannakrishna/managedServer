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
