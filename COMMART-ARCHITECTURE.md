# Commart SCM Platform — Complete Architecture

---

## High-Level Architecture

```
┌─────────────────────────────────────────────────────────────────────────────────────────────┐
│                                    CLIENT LAYER                                               │
├─────────────────────────────────────────────────────────────────────────────────────────────┤
│                                                                                              │
│  ┌──────────────┐ ┌──────────────┐ ┌──────────────┐ ┌──────────────┐ ┌──────────────┐      │
│  │  Customer    │ │  SCM Portal  │ │  Warehouse   │ │  Delivery    │ │  Logistics   │      │
│  │  App (React) │ │  (React)     │ │  Operator    │ │  App         │ │  Operator    │      │
│  │  :5173       │ │  :5174       │ │  App         │ │  (Mobile)    │ │  App         │      │
│  │              │ │              │ │              │ │              │ │              │      │
│  │ • Products   │ │ • Seller     │ │ • Receiving  │ │ • Routes     │ │ • Fleet Mgmt │      │
│  │ • Cart       │ │ • Store      │ │ • Putaway    │ │ • Pickup     │ │ • Tracking   │      │
│  │ • Orders     │ │ • Warehouse  │ │ • Picking    │ │ • Delivery   │ │ • Planning   │      │
│  │ • Community  │ │ • Logistics  │ │ • Shipping   │ │ • POD        │ │ • Billing    │      │
│  │ • Chat (AI)  │ │ • Delivery   │ │ • Inventory  │ │ • Navigation │ │ • Exceptions │      │
│  │ • Addresses  │ │ • Finance    │ │ • Floor Plan │ │ • OTP verify │ │ • Reports    │      │
│  └──────────────┘ └──────────────┘ └──────────────┘ └──────────────┘ └──────────────┘      │
│                                                                                              │
└──────────────────────────────────────────┬──────────────────────────────────────────────────┘
                                           │
                                           ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────┐
│                              API GATEWAY (Tyk) :8080                                          │
│                     Authentication │ Rate Limiting │ Routing │ CORS                           │
└──────────────────────────────────────────┬──────────────────────────────────────────────────┘
                                           │
          ┌────────────────────────────────┼────────────────────────────────┐
          │                                │                                │
          ▼                                ▼                                ▼
┌─────────────────────┐  ┌─────────────────────────────────────┐  ┌─────────────────────┐
│   IDENTITY & ACCESS │  │         CORE BUSINESS SERVICES       │  │   INTELLIGENCE      │
├─────────────────────┤  ├─────────────────────────────────────┤  ├─────────────────────┤
│                     │  │                                     │  │                     │
│ authService  :8097  │  │ sellerService      :8086            │  │ aiService    :8099  │
│ userService  :8087  │  │ inventoryService   :8083            │  │ (Python/FastAPI)    │
│ customerSvc  :8082  │  │ orderService       :8085            │  │                     │
│                     │  │ carrierService     :8084            │  │ • Recommendations   │
│ • Keycloak (B2B)    │  │ storeService       :8092            │  │ • Forecasting       │
│ • JWT (B2C)         │  │ storeManager       :8091            │  │ • ETA Prediction    │
│ • OTP Login         │  │ shipmentService    :8085            │  │ • Route Optimizer   │
│ • DPoP Tokens       │  │ paymentService     :8085            │  │ • Anomaly Detection │
│ • Multi-tenant      │  │ customerService    :8082            │  │ • Supply Chain      │
│ • RBAC + Policies   │  │ communityManager   :8080            │  │   Optimizer         │
│                     │  │ cartService        :8081            │  │ • Chatbot           │
└─────────────────────┘  │ catalogService     :8083            │  │ • Invoice OCR       │
                         │                                     │  │ • Smart Notif       │
                         └─────────────────────────────────────┘  └─────────────────────┘
                                           │
          ┌────────────────────────────────┼────────────────────────────────┐
          │                                │                                │
          ▼                                ▼                                ▼
┌─────────────────────┐  ┌─────────────────────────────────────┐  ┌─────────────────────┐
│   LOGISTICS &       │  │      OPERATIONS & FULFILLMENT       │  │   FINANCIAL         │
│   TRANSPORT         │  │                                     │  │                     │
├─────────────────────┤  ├─────────────────────────────────────┤  ├─────────────────────┤
│                     │  │                                     │  │                     │
│ transportPlanner    │  │ wmsService         :8095            │  │ financeService:8098 │
│              :8095  │  │ orderGroupingService               │  │                     │
│ contractManager     │  │ locationManager                    │  │ • Invoicing         │
│         (MongoDB)   │  │ notificationService :8096           │  │ • Billing Cycles    │
│ locationManager     │  │                                     │  │ • Approvals         │
│                     │  │ • Receiving & Putaway               │  │ • Payments          │
│ • Transport Plans   │  │ • Picking & Packing                │  │ • Budgets           │
│ • Route Templates   │  │ • Shipping & Loading               │  │ • Tax (GST)         │
│ • Carrier Booking   │  │ • Allocation Engine                │  │ • Credit Mgmt       │
│ • Consignments      │  │ • Order Grouping                   │  │ • Reconciliation    │
│ • Transport Orders  │  │ • Notifications (SMS/Email/Push)   │  │ • P&L Reports       │
│ • Volumetrics       │  │                                     │  │                     │
└─────────────────────┘  └─────────────────────────────────────┘  └─────────────────────┘
                                           │
          ┌────────────────────────────────┼────────────────────────────────┐
          │                                │                                │
          ▼                                ▼                                ▼
┌─────────────────────┐  ┌─────────────────────────────────────┐  ┌─────────────────────┐
│   ANALYTICS &       │  │         EVENT BUS (Kafka)            │  │   OBSERVABILITY     │
│   DATA PLATFORM     │  │                                     │  │                     │
├─────────────────────┤  ├─────────────────────────────────────┤  ├─────────────────────┤
│                     │  │                                     │  │                     │
│ timeService  :8095  │  │ Topics:                             │  │ Grafana      :3000  │
│ spaceService :8097  │  │ • community.cart.checkout           │  │ Prometheus   :9090  │
│ moneyService :8096  │  │ • order.grouping.completed          │  │ Loki         :3100  │
│                     │  │ • seller.shipping-orders             │  │ Tempo        :3200  │
│ Airflow (ETL)       │  │ • transport.shipping-order.ready    │  │ Promtail            │
│ Cube.dev (Semantic) │  │ • transport.rts.created             │  │                     │
│ Superset (Dashboards│  │ • transport.plan.created            │  │ • Traces (OpenTel)  │
│ Analytics API :8001 │  │ • transport.order.created           │  │ • Metrics           │
│ Analytics DB  :5433 │  │ • transport.shipment.created        │  │ • Logs              │
│                     │  │ • transport.shipment.milestone      │  │ • Alerts            │
│ • Demand Trends     │  │ • transport.shipment.delivered      │  │                     │
│ • Cost Trends       │  │ • transport.asn.sent                │  │                     │
│ • Lead Time Trends  │  │ • org.events                        │  │                     │
│ • ML Training Data  │  │ • customer-events                   │  │                     │
│                     │  │ • inventory.events                  │  │                     │
└─────────────────────┘  └─────────────────────────────────────┘  └─────────────────────┘
                                           │
                                           ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────┐
│                              INFRASTRUCTURE                                                   │
├─────────────────────────────────────────────────────────────────────────────────────────────┤
│                                                                                              │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐       │
│  │PostgreSQL│  │ MongoDB  │  │  Redis   │  │  Kafka   │  │Keycloak  │  │Elastic-  │       │
│  │  :5432   │  │  :27017  │  │  :6379   │  │  :9092   │  │  :8181   │  │search    │       │
│  │          │  │          │  │          │  │          │  │          │  │  :9200   │       │
│  │Per-tenant│  │Contracts │  │OTP/Cache │  │Event Bus │  │B2B Auth  │  │Full-text │       │
│  │schemas   │  │Read Store│  │Rate Limit│  │Async Msg │  │SSO/OIDC  │  │Search    │       │
│  └──────────┘  └──────────┘  └──────────┘  └──────────┘  └──────────┘  └──────────┘       │
│                                                                                              │
└─────────────────────────────────────────────────────────────────────────────────────────────┘
                                           │
                                           ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────┐
│                              DEPLOYMENT (Kind / K8s)                                          │
├─────────────────────────────────────────────────────────────────────────────────────────────┤
│                                                                                              │
│  Namespaces: scm-infra │ scm-platform │ scm-services │ observability │ tyk                  │
│  CI/CD: GitHub Actions → Docker Build → Kind Load → kubectl apply                           │
│  Scripts: ~/k8s/build-images.sh │ ~/k8s/deploy.sh                                           │
│                                                                                              │
└─────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## Service Count Summary

| Layer | Services | Count |
|-------|----------|-------|
| **Client Apps** | Customer App, SCM Portal (Seller/Store/Warehouse/Logistics/Delivery), Warehouse Operator, Delivery App, Logistics Operator | 5 |
| **Identity** | authService, userService, customerService | 3 |
| **Core Business** | sellerService, inventoryService, orderService, carrierService, storeService, storeManager, shipmentService, paymentService, communityManager, cartService, catalogService | 11 |
| **Logistics** | transportPlanner, contractManager, locationManager | 3 |
| **Operations** | wmsService, orderGroupingService, notificationService | 3 |
| **Analytics** | timeService, spaceService, moneyService | 3 |
| **Financial** | financeService | 1 |
| **AI/ML** | aiService (Python) | 1 |
| **Data Platform** | Airflow, Cube.dev, Superset, Analytics API | 4 |
| **Infrastructure** | PostgreSQL, MongoDB, Redis, Kafka, Keycloak, Elasticsearch | 6 |
| **Observability** | Grafana, Prometheus, Loki, Tempo | 4 |
| **Gateway** | Tyk API Gateway | 1 |
| **Total** | | **~45 components** |

---

## Data Flow Summary

```
Customer places order
    → customerService → cartService → orderService
    → Kafka: community.cart.checkout
    → orderGroupingService (allocation + grouping)
        → locationManager (proximity scoring)
        → AI optimizer (best fulfillment plan)
    → sellerService (shipping orders created)
    → Kafka: transport.shipping-order.ready
    → carrierService (TR + RTS + carrier booking)
    → Seller selects carrier
    → Kafka: transport.rts.created
    → transportPlanner (creates transport plan)
    → Transport orders → carrierService (shipment execution)
    → Milestones posted → ASN sent → Store receives (GRN)
    → storeService (putaway → inventory updated)
    → Pick list → delivery partner → customer receives
    → financeService (invoices generated, settlements)
    → timeService/spaceService/moneyService (metrics captured)
    → Data Platform (aggregated for dashboards + AI training)
```
