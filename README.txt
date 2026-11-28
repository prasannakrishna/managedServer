Here's the best free option for each:


To run keycloack in dev
./kc.sh start-dev --http-port 8181


  Infrastructure Services — Free Managed Options

  ┌───────────────┬───────────────────────────────────┬───────────────────────────────────────────────────────┐
  │    Service    │         Best Free Option          │                   Free Tier Details                   │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ PostgreSQL    │ Neon (neon.tech)                  │ 0.5GB storage, 1 project, always free, no sleep       │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ MongoDB       │ MongoDB Atlas (cloud.mongodb.com) │ M0 free cluster, 512MB storage, shared, never expires │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ Elasticsearch │ Bonsai (bonsai.io)                │ 1 free cluster, 125MB, 3 shards, 10k docs             │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ Kafka         │ Upstash Kafka (upstash.com)       │ 10k messages/day, 1 cluster, serverless, free forever │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ Keycloak      │ Phase Two (phasetwo.io)           │ Free hosted Keycloak, 1000 users, SSO included        │
  ├───────────────┼───────────────────────────────────┼───────────────────────────────────────────────────────┤
  │ Config Server │ GitHub raw + local override       │ No managed option needed — see below                  │
  └───────────────┴───────────────────────────────────┴───────────────────────────────────────────────────────┘

  Details Per Service

  1. PostgreSQL — Neon (neon.tech)
  - Free: 0.5GB storage, 1 project with branching
  - Connection string: postgres://user:pass@ep-xxx.us-east-2.aws.neon.tech/dbname?sslmode=require
  - Supports multiple databases in 1 project (customerdb, catalogdb, inventorydb, etc.)
  - No cold start, always on

  2. MongoDB — MongoDB Atlas
  - Free: M0 shared cluster, 512MB
  - Sign up at cloud.mongodb.com, create free cluster
  - Connection string: mongodb+srv://user:pass@cluster0.xxxxx.mongodb.net/
  - Multiple databases in 1 cluster (customerdb, catalogdb, cartdb, etc.)

  3. Elasticsearch — Bonsai.io
  - Free: 125MB, good enough for dev search indices
  - Alternative: Elastic Cloud has 14-day free trial (then $95/mo)
  - Alternative: SearchBox on Heroku (free tier, very small)
  - For dev, Bonsai's 125MB should cover your ProductSearchKeyMapping and community search

  4. Kafka — Upstash
  - Free: 10,000 messages/day, 1 cluster
  - Serverless — no broker management
  - REST + Kafka protocol compatible
  - Connection via bootstrap.servers=xxx.upstash.io:9092 with SASL auth
  - 10k messages/day is tight but workable for dev

  5. Keycloak — Phase Two
  - Free hosted Keycloak at phasetwo.io
  - 1000 users, OIDC/SAML, custom themes
  - Alternative: Run Keycloak on Render free tier (sleeps after 15min idle, ~30s cold start)

  6. Config Server — No cloud needed
  - Your config server reads from GitHub (https://github.com/prasannakrishna/configuration.git)
  - Option A: Keep running locally (it's lightweight, ~100MB RAM)
  - Option B: Point services directly to GitHub raw URLs and remove config server dependency
  - Option C: Deploy on Render free tier

  Quick Setup

  Sign up for these (all free, no credit card needed for free tiers):

  1. neon.tech → Create project → Create databases (customerdb, catalogdb, inventorydb, etc.)
  2. cloud.mongodb.com → Create free M0 cluster
  3. bonsai.io → Create free cluster
  4. console.upstash.com → Create Kafka cluster
  5. phasetwo.io → Create Keycloak realm

  Then update your config server's properties files with the cloud connection strings. All your Java services keep running locally but connect to cloud infrastructure.

  What Your application.yml Changes Would Look Like

  # PostgreSQL (Neon)
  spring.datasource.url: jdbc:postgresql://ep-cool-name.us-east-2.aws.neon.tech/customerdb?sslmode=require

  # MongoDB (Atlas)
  spring.data.mongodb.uri: mongodb+srv://user:pass@cluster0.xxxxx.mongodb.net/customerdb

  # Kafka (Upstash)
  spring.kafka.bootstrap-servers: full-grouse-12345-us1-kafka.upstash.io:9092
  spring.kafka.properties.sasl.mechanism: SCRAM-SHA-256
  spring.kafka.properties.security.protocol: SASL_SSL

  # Elasticsearch (Bonsai)
  elasticsearch.host: https://user:pass@pine-12345.us-east-1.bonsaisearch.net:443

  Total Cost: $0
