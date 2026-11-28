# Community, catalog availability and the social wall: current state and target design

Written 28 Nov 2026 after reading catalogService, CommunityManager, feedService, inventoryService and scm-customer-app.
"Found" means seen in the code. "Assumption" means a number or choice I could not check.

## 1. What exists today

### Who owns what (and the duplicates)

| Data | Where it lives now | Problem |
|---|---|---|
| Communities, members | CommunityManager: Postgres `CustomerCommunityMapping` (role, joined date), ES index `community_members` | Fine as the source of truth. |
| User to community copy | catalogService: `user_community_mappings`, filled from Kafka topic `community-membership-events` | **I found no producer of that topic** in any service. The catalog copy is only filled if something outside this code publishes it. |
| Product to community | CommunityManager: keyword match. Product `searchKeys` (ES `product_search_keys`, `community_products`) are matched to community keywords into Mongo `product_community_affinity`, plus Postgres `CommunityProductMapping` (weight, approval, ratings). catalogService keeps its own `product_community_mappings` (approval rating, subscription count). | Two stores compute similar things. Ownership is unclear. |
| Wall posts, comments, votes | **Two implementations.** CommunityManager (`/api/community-wall`, Mongo `community_wall_*`) and feedService (`/api/v1/feed`, Postgres `feed_posts`, `feed_votes`, `feed_comments`). | The customer app only calls feedService. The CommunityManager wall has no caller I could find. |
| Reviews | feedService `product_reviews`, pending reviews after delivery (Kafka `transport.shipment.delivered`) | OK, belongs with the social platform. |
| Product facts | catalogService | OK. |
| Quantity | inventoryService is the truth. catalogService copies it into `available_quantity` from Kafka `inventory-events`. | See section 2. |

### The feed today
- The live controllers use `FeedService` (Postgres): one community at a time, `ORDER BY created_at DESC` per `community_id`. There is **no cross-community home feed, no ranking, no unread counts**.
- feedService also contains a **second engine that no controller uses**: `FeedEngine` (Mongo `Post`, a Redis sorted-set timeline per community trimmed to 1000, Redis vote de-duplication) and `RedisVoteService` (Redis counters flushed to Postgres every 30 seconds). It is a good start for phase 1, but it is not wired in and it stores posts in a different place than the live path.
- Hashtag search uses a Postgres JSONB scan.
- **Identity is taken from the request body** (`authorId`, `customerId`). Nothing checks who the caller is, and nothing checks that the caller is a member of the community, for reads or writes.
- The only cross-community feed that exists is the product feed `GET /api/community-products/feed/{userId}` (products, not posts).

### Verified purchase is not enforced (important, because it is the differentiator)
`ReviewService.submitReview` sets `isVerifiedPurchase = true` for every request with the comment `TODO: validate against orderService`. Any caller can submit a review with an invented `orderId` and get the verified badge. `POST /api/v1/feed/posts` also accepts `postType = PRODUCT_REVIEW` from any client, which creates a review-looking post with no proof at all. The ingredients for doing it right already exist: on the Kafka event `transport.shipment.delivered`, `PendingReviewService` creates a `PendingReview` per delivered item with `orderId`, `customerId`, `communityId`, `productId`, `sellerId`.

## 2. Real quantity a customer can buy

### What I found (verified by running the real consumer on a copy, 28 Nov)
The only producer of catalog stock events is `sellerService.InventoryPublishProducer`. Each seller "publish" is a new batch (quantity, batch number, expiry) sent as `INVENTORY_CREATED` with `availableQuantity` = the batch size, and catalogService adds it to the stored number. Adding is correct for a new batch. Everything else is missing:

| Step | Catalog `available_quantity` |
|---|---|
| Seller publishes a batch of 10 | 10 |
| The same Kafka message is delivered again (at-least-once delivery, a retry or a rebalance) | **20** (no idempotency key, so it counts twice) |
| Customers buy 6 (inventoryService allocates stock) | **20** (nothing tells the catalog; no consumer ever subtracts) |
| An `INVENTORY_UPDATED` says 4 are left | **24** (an update is added, not applied; and I found no service that sends `INVENTORY_UPDATED` anyway) |

So the catalog shows "total ever published", not "available now". It never goes down when stock is sold, reserved, adjusted or expires, and it can double on redelivery. `SubscriptionCapacityService` and `SupplyForecastService` read this number too, so subscription capacity is built on it. inventoryService publishes allocation and stock events on other topics, which the catalog does not read.

### Design
1. **Definition.** Sellable now (ATP) = `quantity - allocated - reserved`, per (product, variant, seller, serving facility). One-time purchase and subscription draw on different pools: the subscription pool is the capacity the catalog already models (`subscription-capacity`, trial stock), the one-time pool is the rest.
2. **Events carry the absolute ATP plus a version**, never deltas. inventoryService publishes `{productId, variantId, sellerId, facilityId, atp, version}` after every committed change (outbox table in the same transaction, so no event is lost or published for a rolled-back change).
3. **catalogService stores the latest version only**: it ignores an event whose version is not newer than the stored one. That makes redelivery and reordering harmless. Hot reads come from Redis (the `CatalogRedisCache` already exists), the database row is the fallback.
4. **The number on screen is advisory; the reservation is the truth.** Add to cart or checkout calls inventoryService for a short soft reservation (TTL, for example 10 minutes) and gets a yes or a smaller number back. Subscriptions reserve against the subscription pool for the first cycles.
5. **Which facility.** A community is served from the facility that serves its delivery area; the catalog shows ATP of that facility, not of the whole seller.
6. **Show honest numbers.** "In stock", "only 3 left" below a threshold, and the exact number only on the cart screen.

## 3. The social platform

### Decision
**One social service: feedService.** Retire the wall in CommunityManager (delete or migrate its Mongo data). CommunityManager keeps communities and membership only.

### The wall of 25 communities: home feed, not 25 walls
A customer in 25 communities sees **one Home feed** that merges all of them, with community chips to filter, a badge of new posts per community, and a mute / priority setting per community. Visiting a single community wall stays available for people who want it.

### How the home feed is built: pull for big communities, push only for signals
Pure push (write each post into every member's inbox) is wrong here: a community can have millions of members, so one post would mean millions of writes. Pure pull is cheap here because the cost depends on how many communities **one user** belongs to (about 25), not how big they are.

- **Per community**: the newest and the best-scoring posts live in Redis sorted sets (`comm:{id}:new`, `comm:{id}:top`, top 200 each), written when a post is created.
- **Home feed request**: take the user's community list (Redis set `user:{id}:communities`), read the first page of each list, merge and rank them, cache the merged page per user for 30-60 seconds, return a cursor.
- **Push is used for notifications only**: replies to my post or comment, mentions, a product I subscribed to is low on stock, a promotion from a seller I follow.
- **Very active users**: a background job can pre-build their page (hybrid), because their request is the most expensive. Add this only when measurements ask for it.

### Ranking (first version)
```
score = engagement  x  freshness  x  type weight  x  affinity  - repeat penalty
engagement  = Wilson lower bound of up/down votes + 0.5 x log(1 + comments)
freshness   = exp(-age_hours / 18)
type weight = verified-purchase review 1.3, usage review 1.2, promo reel 1.1, text 1.0
affinity    = how much this user reads, votes and buys in that community (0.7 to 1.3)
repeat      = penalty when a community already filled 3 of the last 10 slots
```
Pinned posts and moderator announcements go on top. These numbers are starting points to tune with real data, not measured values (assumption).

### Post types on the wall
Text, image, poll, product review (with a verified-purchase badge when the order is known), product-usage review, promotion reel, seller announcement. Every product card embeds the live ATP (section 2) and an Add or Subscribe button. That keeps the wall and the shop one experience.

### Storage that scales
| Concern | Now | Target |
|---|---|---|
| Posts and comments | Postgres, one table | Phase 1 keep Postgres, partition by hash of `community_id` and by month. Phase 2 move timelines to Cassandra / ScyllaDB / DynamoDB, partition key `(community_id, month)`, clustering on time. |
| Votes | Live path: one row per vote. Unused `RedisVoteService`: Redis sets plus counters, flushed every 30 s | Wire the Redis path in. Store (post, user) once for de-duplication, counters in Redis, flushed in batches (later through Kafka). Counts on a post are eventually consistent. |
| Home feed | Not present | Redis sorted sets as above. |
| Search, hashtags | JSONB scan | OpenSearch / Elasticsearch, indexed from Kafka. |
| Media (images, reels) | URL in the row | Object storage plus CDN. Clients upload straight to storage with a pre-signed URL. Video is transcoded to HLS in a worker. The service never handles the bytes. |
| Events | A few Kafka topics | `feed.post.created`, `feed.vote`, `feed.comment`, keyed by `community_id`, consumed by counters, search indexing, notifications, moderation, ranking features. |
| Membership | Mixed | Single producer: CommunityManager publishes `community.membership` (joined / left / role changed). Consumers: catalog, feed, search. |

### Scale reasoning (assumptions, to be replaced by measurement)
- 100 million daily users opening the feed 10 times a day is about 1 billion reads per day, 12 thousand per second on average, perhaps 50 thousand per second at peak. Home feed pages come from Redis, so the database sees a small fraction.
- 100 million posts per day is about 1.2 thousand writes per second. Votes and views are ten to a hundred times that, which is why they are counters and not rows.
- "Billions of members" means sharding by `community_id` and `user_id`, stateless services, Kafka partitions keyed the same way, a CDN for media, and regional deployments. No single Postgres instance holds this. Plan the keys now (section 4), buy the infrastructure when traffic requires it.

### Safety
Rate limits per user, spam and abuse scoring on create, report button, community moderators (the role already exists in membership), takedown that removes a post from the Redis lists, and an audit trail. Reels and user media need a moderation step before they reach other communities.

## 4. Product decisions (28 Nov 2026) and what they mean

### D1. A community can be served by several facilities
- Availability is kept per **(variant, seller, facility)**. A `community_facilities` mapping says which facilities can serve a community, and each facility has a serviceability rule (delivery pincodes).
- What a customer sees depends on **their delivery address**: take the facilities of the community that can deliver to that address, then show the best single-facility sellable quantity. "Best single facility" means what can really ship in one parcel. Showing the sum would promise stock that needs two shipments. Split shipments can come later as a separate decision.
- The soft reservation picks the facility (nearest with enough stock, then next). Two customers in the same community can be served from different facilities.
- The catalog read model is keyed by (variant, seller, facility); the Redis key includes the facility.

### D2. Reviews exist only for a delivered order of that exact product and seller
This is enforced on the server, never trusted from the client:
1. The delivery event creates a `PendingReview` (this already exists). It is the only proof of purchase.
2. A review is accepted **only through a pending review id**, and only if: the caller (identity from the token, not the body) is the `customerId` on it, it is still pending, the order is delivered (re-check with orderService), and it is inside the review window. One review per order line (order, product, seller, sku).
   **Review window (decided):** a delivery can be reviewed until the customer's **next checkout of that same subscription product**. cartService holds what is needed (`cartCheckOutDate` per cycle, subscription start and end dates, cycle status, community). Implementation: when cartService records the next cycle checkout, it sends an event; feedService then expires the pending reviews of the earlier cycles of that subscription and product. A review therefore always describes the delivery just before the next one. Purchases that have no next checkout (one-time purchase, last cycle, cancelled or ended subscription) use a fixed **30-day** window after delivery (decided).
3. `isVerifiedPurchase` is set by the server from that proof. The request cannot set it. The old direct `POST /reviews` is removed or runs the same checks.
4. The review post on the wall is **created by the server** from the saved review, in the community the purchase was made through. `POST /posts` rejects `postType = PRODUCT_REVIEW` from clients.
5. Ratings and averages are computed from verified reviews only. Each review shows "Verified purchase", the order month and the seller.
6. If the order is later refunded or returned, the review stays and gets a marker (it was a real purchase, but moderators and the seller see the return).

### D3. Sellers cannot post. Customers who are members, and moderators, can
- Feed write endpoints require a **customer token** (`userType = CUSTOMER`, realm `commart`). Seller and organisation users sign in through the `scm` realm, so their tokens are rejected by design.
- The caller must be a member of the community (a moderator is a member with the moderator role). Author id and name come from the token and the profile, not from the request.
- **A promoter is simply a community member who bought the product** (decided). There is no promoter role, flag or application. Usage reviews and promotion posts or reels about a product are accepted only from a member with a delivered order of that product, **from any time** (decided), checked on the server with the same proof as reviews. The post shows "Bought this product" and links to it. A member promotes a seller's product by using it and showing it.
- Moderators still moderate content (remove posts, handle reports) and may approve reels before they reach everyone's feed.
- There is no "customer linked to a seller" concept (decided), so no conflict-of-interest rule. The link between a customer and a seller is the product they bought. Residual risk: a seller buying their own product through a second customer account. Proof of delivery does not stop that. If it becomes a problem, add fraud signals later (same device, payment instrument, delivery address or mobile number as the seller's account) and report them to moderators; do not block automatically.

### D4. Members only
- Every read checks membership: community wall, home feed, comments, search, notifications. The home feed only contains the user's own communities, so the cache is per user and small.
- Search is always filtered by the user's community ids (OpenSearch filter on `communityId`).
- Media is not public. Images and video are served by short-lived signed URLs (or signed cookies at the CDN) after the membership check. No shareable public post links.
- When a user leaves a community, the membership event removes it from their community set at once, and the cached home page expires within 30-60 seconds.
- **Ratings are visible to members only, and they are per community** (decided). A member sees the average rating and the number of verified reviews **of the community the product is shown in**, together with the review text and photos on that community's wall. Other communities may like different things, so ratings from other communities are not mixed in. Nothing about reviews or ratings is public. Anonymous visitors and customers who have not joined a community see the product without rating or reviews, and a "join a community to see ratings" prompt.

### D5. Rating and criteria are per community
- **The rating summary is keyed by (community, product, seller)**, not by (product, seller) as `product_rating_summaries` in feedService is today. A review counts toward the community through which the purchase was made (the community on the subscription or order), and a customer in two communities can review the same product separately in each only if they bought it through each.
- **Community product criteria** decide whether a product qualifies and how it ranks in a community. Proposal: every community has criteria, with platform defaults a community can tune within limits: minimum average rating, minimum number of verified reviews, optional minimum share of positive reviews. A product that falls below the criteria stays visible but ranks lower or is flagged for moderators. This builds on what already exists: CommunityManager's `CommunityProductMapping` (`qualified` when weight is at least 25) and the catalog's `ApprovalRatingService`.
- **Small samples:** with 1 review of 5 stars a product would beat one with 200 reviews at 4.8. Rank with a smoothed average (a Bayesian average pulled toward the community's own average) and show the review count next to the rating.
- **A product with no reviews in a community yet** shows "No ratings in this community yet". It does not borrow ratings from other communities. Later, an optional hint such as "well rated in similar communities" could use community similarity, but that is a separate decision.
- **One owner for the numbers.** Today three places hold per-community ratings (CommunityManager `avgRating`, the catalog's `avgProductRating` and `approvalRating`, and feedService's global summary), and none is computed from feedService's verified reviews per community. feedService owns the verified-review aggregates per (community, product, seller) and publishes a versioned event `product.community.rating.updated {communityId, productId, sellerId, average, count, positiveShare, version}`. CommunityManager (which owns the product-community policy) and the catalog consume it as read-only copies and evaluate the criteria.

## 5. Order of work

| Phase | What | Why first |
|---|---|---|
| 0. Correctness and trust | (a) Fix catalog stock: versioned absolute availability from inventoryService (section 2), idempotent consumer. (b) Enforce verified purchase (D2) and key the rating summary by community (D5). (c) Take identity from the token and check membership on every feed read and write (D3, D4). (d) Add the missing `community-membership-events` producer. (e) Remove the duplicate wall in CommunityManager and the unused engine decision in feedService. | Fake verified reviews, anyone posting as anyone and wrong stock are wrong today. The differentiator is only credible once (b) is done. |
| 1. Home feed on the current stack | `GET /api/v1/feed/home?cursor=`: user's communities, per-community Redis lists (finish wiring the existing `FeedEngine` timeline idea into the live path), merge, ranking v1, per-community unread badges, mute. App: Home tab with community chips. | Delivers the single-wall experience. Redis is already used. |
| 2. Real-time availability per facility | Versioned ATP events, outbox in inventoryService, `community_facilities`, serviceability by pincode, soft reservation from cart. | Needed before promoting products on the wall. |
| 3. Scale-out | Counters in Redis plus batch flush, OpenSearch, media pipeline with signed URLs, partitioned post storage. | Follows load. |
| 4. Personalisation and reels | Affinity features, notification digests, reel upload, transcoding and moderation. | Needs data from phase 1. |

## 6. Decisions closed on 28 Nov 2026
1. Fallback review window with no next subscription checkout: 30 days after delivery.
2. Promotion proof: any delivered order of the product, from any time.
3. Rating scope: per community.
4. Still to confirm in D5: the default criteria numbers (minimum average rating, minimum review count, minimum positive share) and whether moderators may tune them. I will use conservative defaults and make them configuration.

## 7. To verify in the code before building phase 0
- Does the delivery event (`transport.shipment.delivered`) carry the subscription id and cycle, so a `PendingReview` can be tied to a subscription cycle? `PendingReview` has `orderId`, `customerId`, `communityId`, `productId`, `sellerId` today.
- Which event cartService emits at each cycle checkout (there is a `cart-subscriptions-topic`), and whether it has the customer, product and seller.

## 8. Data-driven ranking and AI (added 28 Nov 2026)

### What exists (found in the code)
- **data-platform** (Airflow batch jobs, Doris, Cube, Superset, a pull API on port 8001) ingests payments, time, money, space demand signals, finance and contracts (`config/sources.yml`). It does **not** ingest posts, reviews, votes, comments, community membership or subscription outcomes. Its community cube is built on `demand_daily_summary` only.
- **aiService** (Python, port 8099, local Ollama model `gemma2:2b`) already has routers for `review_intelligence` (sentiment by keywords, fake-review patterns, topics, seller score, trend), `recommendations` (collaborative filtering held **in memory**, so it is lost on restart), `smart_notifications` (channel and time), `community_validation`, `anomaly_detection` and `data_platform_client`. The review analysis says in its own comment "lightweight, replace with ML model in production".
- A community suggestion call took about 9 seconds with the local model, so an LLM must never sit on the request path of the feed.

### Principle: data decides slowly, the feed reacts quickly
| Speed | Computed where | Examples | Served from |
|---|---|---|---|
| Slow (daily, hourly) | data-platform | Product quality in a community, repeat rate, return rate, delivery reliability, demand trend | Redis hash `signals:{community}:{product}:{seller}` and a versioned Kafka event |
| Fast (seconds) | feedService | Votes, comments, freshness | Redis, in the ranker |
| Enrichment (on write, async) | aiService | Topics, sentiment, spam or fake score, language, summary | Stored on the post, read by the ranker |

### Product quality score per (community, product, seller)
Stars alone can be inflated, so the score also uses outcomes that are hard to fake:
```
quality = smoothed verified rating (Bayesian, pulled toward the community average)
        + share of buyers who re-subscribed or reordered after the delivery
        - return, refund and complaint rate
        + on-time-and-in-full delivery of that seller for this product
confidence = f(number of verified reviews, number of buyers)
```
It is computed by an Airflow job into a table `community_product_signals(community_id, product_id, seller_id, quality_score, confidence, review_count, positive_share, repeat_rate, return_rate, otif, trend, version, computed_at)`, then pushed to Redis and announced on Kafka. The community criteria in D5 are evaluated on this table. The weights above are a starting point to be tuned against outcomes, not measured values.

### How it bumps things on the wall
1. **Product-linked posts** (verified reviews, usage posts, promotions) get a boost in the ranker proportional to `quality_score x confidence`. Posts about products below the community criteria are ranked lower.
2. **"Top picks in your community" cards** are inserted into the home feed at fixed positions (for example every eighth item), chosen from qualified products. They only show products with sellable stock for the member's delivery address (section 2 and D1). Boosting an out-of-stock product only sends people to a dead end.
3. **Every boosted item says why:** "Top rated in your community: 4.7 from 38 verified buyers".
4. **Limits:** a cap on boosted slots per page, and an exploration slot for new products with little data (otherwise the best-known product always wins and new sellers never get a chance).
5. **Measure it.** Ranking changes are rolled out as experiments and judged on reorder rate, purchases per session, complaints and return rate, not on clicks. Superset and Doris in data-platform are the place to see this.

### Data to start collecting now
Ranking by data needs history, and the history has to start somewhere. Add these sources to data-platform in phase 0 or 1, even before anything uses them: feed posts, reviews, votes and comments (feedService database), community membership events, subscription cycles and cancellations (cartService), order lines with returns and refunds (orderService), delivery outcomes.

### Where aiService adds real value (in order of value and risk)
| Use | Mode | Notes |
|---|---|---|
| Post and review understanding: topic tags (freshness, packaging, price, taste), sentiment beyond stars, language | Async on write | Replace the keyword sentiment with a real model. Output feeds ranking and moderation. |
| Spam, abuse and fake-review signals, plus manipulation patterns (bursts, coordinated votes, a customer buying a seller's product from the seller's own device or address) | Async, to a moderator queue | A person decides borderline cases. No automatic takedown on a model score alone. |
| "What members say" summary per product per community | Cached, rebuilt after N new reviews | Built only from verified reviews of that community, labelled "AI summary", shows the number of reviews it used. |
| Catch-up digest for the member who joined 25 communities | Daily or weekly | Highlights, new top picks, replies to me. Timing and channel from `smart_notifications`. |
| "Ask the community": answer a question from verified reviews and posts | On demand, retrieval limited to the member's own communities | Members-only rule (D4) is enforced in retrieval, answers cite the posts. |
| Help for members who promote: caption, tags, translation | On demand | The member stays the author. |
| Recommendations | Batch | Train in data-platform, store in Redis, aiService only serves. The in-memory model is not production-safe. |

### Guardrails
- **No AI-written reviews.** AI may summarise and tag real verified content, never create reviews, ratings or promotions. That protects the verified-purchase differentiator.
- **Members-only content stays inside.** The local Ollama model keeps that true. If a hosted model is ever used, content must be redacted and covered by a data-processing agreement, and that is a separate decision.
- **The feed works without AI.** If aiService is down, features are missing and ranking falls back to votes and freshness.
- **Model quality has to be tested** on a labelled sample in the community's languages before any model drives moderation or ranking. `gemma2:2b` is small and may be weak on Indian languages.
- **Explainable and fair:** the "why" label, the exploration slot, and a review of which sellers gain or lose from each ranking change.

## 9. Phase 0 progress (28 Nov 2026)

### Done and verified: verified purchase (D2, D3 proof, D5 ratings)
Changed in three services. Nothing is committed. The running services still have the old code until restarted.

| Service | Change |
|---|---|
| orderService | `PATCH /api/v1/orders/{orderId}/status` publishes `order.delivered` (orderId, customerId, communityId, items with product, variant, seller) once, on the first move to `DELIVERED`. A failed publish does not undo the status change. |
| catalogService | `GET /api/catalog/products/{productId}/summary?sellerId=` returns name, brand, category and image only (no price, no stock). Used to put product names on review slots. |
| feedService | Review slots (`PendingReview`) are created from `order.delivered`, with a 30 day window (`feed.review.window-days`). A review can only be written against a slot, by the customer it belongs to; `isVerifiedPurchase` is set by the server. The direct `POST /reviews` is removed. `POST /posts` rejects `PRODUCT_REVIEW`; `PRODUCT_USAGE` and `PRODUCT_PROMOTION` need a delivered order of that product. Ratings are kept per (community, product, seller) in the new table `community_rating_summaries`, with a version, and published as `product.community.rating.updated`. Author, voter and commenter identity come from the Keycloak customer token when there is one. Token check in `commart.auth.mode` shadow (default), enforce or off. |

Verification: 5 + 2 + 47 unit tests, a contract test for the Kafka message between orderService and feedService, and a 25-step end-to-end run of feedService against the real Postgres and Keycloak (listener-free copy, enforce mode). The end-to-end run found two bugs that unit tests with mocks could not see, both fixed.

### Findings from this work
1. **Reviews never worked.** Submitting any review failed with a 500: the review event was sent as a `Map` through a Kafka template that writes string values. The old code made the same call. Events are now JSON strings, and a broker problem is logged and no longer blocks the review.
2. **The verified-review pipeline had no producer.** `transport.shipment.delivered` (carrierService) carries only shipment ids and the topic has never had a message; `order.delivered` did not exist. Nothing created review slots.
3. **`product.review.submitted` has no consumer** (the code comment claiming catalogService uses it was wrong). Catalog and CommunityManager do not receive ratings yet. The new versioned `product.community.rating.updated` event is also not consumed yet.
4. **`PATCH /api/v1/orders/{orderId}/status` is unauthenticated.** Anyone who can reach orderService can mark an order delivered and so create proof of purchase. It must be limited to the delivery and operator services before verified purchase can be trusted in production.
5. The Kafka test copy lesson: `spring.kafka.listener.auto-startup=false` does not stop the listeners here (the shared Kafka config has its own container factory). A second instance of a service joins the real consumer groups.

### What is not done yet
- **Caller identity is only checked for token holders.** While the app signs in through customerService (legacy tokens) feedService trusts the body, as before. The token rules start to bite when the app runs in Keycloak mode and `commart.auth.mode=enforce`.
- **Review window ends at the next subscription checkout** (D2): needs the cart's cycle-checkout event. Today every window is 30 days.
- **Membership checks** (D4) on every feed read and write. Needs the membership producer below.
- Catalog stock (section 2), the missing `community-membership-events` producer, removing the duplicate wall in CommunityManager, and the data-platform sources (section 8).
- The customer app still reads the platform-wide rating. Showing the community's rating needs the community id on the product pages.

### Restart order to try it
1. catalogService, orderService, then feedService (the new topic `order.delivered` is created on the first message).
2. Mark a test order delivered (`PATCH /api/v1/orders/{orderId}/status?status=DELIVERED`): a slot appears in `GET /api/v1/feed/pending-reviews/customer/{customerId}`.

## 10. Stock correctness: disputes, ITL, stock-check tasks (design, not built)

### 10.1 What exists
- inventoryService `InventoryTransactionLog` (ITL): append-only, has inventoryKey, parent/origin key, before/after qty, facilityId/Type, from/to facility, order/shipment/transfer ids, user, txn type. Doc says inventoryService is the single writer.
- Stock-check tasks: wmsService `StockCheck` + `/api/v1/cycle-counts` (SCHEDULED/IN_PROGRESS/COMPLETED/DISCREPANCY, submit/approve); storeService `StockCount` + `/api/stock-counts` (create, post). sellerService: none.
- notificationService `POST /api/v1/notifications/send` (channel, recipient, subject, message, metadata).
- inventoryService `InventoryStatus.QUARANTINED/ON_HOLD`, `QcStatus`, `LockStatus`.
- disputeService handles order/delivery disputes (MISSED_SLA, DAMAGED, LOST...), not stock counts. Not reused.

### 10.2 Gaps
1. ITL is written only from InventoryLifecycleController and ReverseLogisticsController. Allocation (AllocationEngine, InventoryAllocationService), reserve consumer, transfer service, command service, saga, seller sync and WMS/store consumers change stock without an ITL row. A trace cannot find "last location" until every writer logs.
2. Allocation queries filter on `isAllocatable` and `(quantity - allocatedQuantity) > 0`. Several ignore `reservedQuantity`, and none check status/QC/lock/dispute. A QUARANTINED or disputed row is still allocatable if `isAllocatable` is true.
3. No dispute concept for stock: no entity, no trigger, no event, no task creation in wms/store/seller, no notification.
4. sellerService has no stock-count task.
5. No result path: count outcome is not posted back to inventoryService as an adjustment.

### 10.3 Design
- Add `StockDispute` (inventoryService): id, inventoryKey, productId/variant/seller, facilityType/Id (owner), reason (REPLICA_MISMATCH, COUNT_VARIANCE, PICK_SHORT, NEGATIVE_ATP, MANUAL), expectedQty, observedQty, lastKnownFacility (from ITL), status OPEN / COUNT_REQUESTED / RESOLVED / CANCELLED, taskRef, openedAt/resolvedAt. Unique open dispute per inventoryKey.
- Disputed = not sellable: add `disputed` flag on Inventory (set on open, cleared on resolve). Add `AND i.disputed = false AND status = AVAILABLE` and `reservedQuantity` to every allocation query. ATP published to catalog counts disputed rows as 0.
- Trace on open: read ITL by inventoryKey, newest first (follow parentKey/originKey for splits/merges). Last confirmed location = latest row with a facility whose after-qty matches; owner = facilityType of that row (WAREHOUSE -> wmsService, STORE -> storeService, SELLER -> sellerService). If ITL is empty, fall back to the row's current facility.
- Event `inventory.dispute.opened` (JSON string) with the trace summary. Consumers: wmsService creates a StockCheck for the location+sku; storeService creates a StockCount; sellerService creates a new `StockCountTask`. inventoryService calls notificationService for the facility operator/seller.
- Result: owner system publishes `inventory.count.completed` (counted qty). inventoryService writes ADJUSTED_UP/DOWN ITL row, updates quantity, clears `disputed`, publishes new ATP. No automatic overwrite before that.
- Triggers: seller replica quantity differs from inventoryService; pick/short report; ATP < 0; wms/store count variance; manual from operator app.

### 10.4 Build order
1. Make every inventory writer log ITL (central `ItlWriter`, called from the save sites).
2. `disputed` flag + allocation query filters + ATP rule.
3. StockDispute, trace, event, notification.
4. wms/store consumers; new sellerService task.
5. Count-completed consumer and adjustment.

### 10.5 Built (uncommitted, needs restarts)
- catalogService: `catalog_facility_stock` (per product/variant/seller/facility, highest version wins), `StockAvailabilityService`, consumer on `inventory-availability`. Seller `INVENTORY_CREATED/UPDATED` no longer changes stock; production history deduped by `publishId`.
- inventoryService `stock/`: `Sellability` (one rule: allocatable, not disputed, status not QUARANTINED/DAMAGED/ON_HOLD/IN_TRANSIT/SHIPPED, QC not FAILED/DAMAGED/QUARANTINED/UNDER_INSPECTION, qty - allocated - reserved), applied to all allocation queries and the reserve consumer. `InventoryChangeTracker` (Hibernate listener) writes ITL for any Inventory change not already logged in the same transaction and queues availability keys after commit. `StockAvailabilityPublisher` publishes absolute ATP (1 s flush, reconcile at start and every 10 min). `TxnTypeConstraintUpdater` widens the ITL type CHECK constraint.
- inventoryService `dispute/`: `StockDispute`, `DisputeTracer` (ITL newest first, follows parent keys, detects in-transit), `StockDisputeService` (open/taskCreated/resolve/cancel), REST `/api/v1/inventory/disputes`, consumer for `inventory.count.task.created` / `inventory.count.completed`, `DisputeNotifier` -> notificationService `/api/v1/notifications/send` (PUSH). Seller sync: update below allocated+reserved opens REPLICA_MISMATCH instead of overwriting; updates ignored while disputed.
- wmsService: dispute -> `StockCheck` (disputeId, inventoryKey); result reported when COMPLETED (after supervisor approval for >5% variance).
- storeService: dispute -> `StockCount` with empty line; `PATCH /api/stock-counts/{id}/lines/{lineId}`; post refuses uncounted lines, reports total.
- sellerService: `seller_stock_count_tasks` (V5 migration, created in dev sellerdb), `GET /api/v1/seller/stock-count-tasks?sellerId=`, `POST /{taskId}/count`.
- Fixed existing bug: `findAllocatableWithCapability` had `@Lock` on a native query (Hibernate 6 rejects it, AllocationEngine always failed) -> `FOR UPDATE`; `::jsonb` casts replaced with CAST.

### 10.6 Still open
- Count below allocated: orders keep their allocation, `allocationShortfall` is in `inventory.dispute.resolved`; nothing re-allocates them yet.
- NEGATIVE_AVAILABILITY / PICK_SHORT triggers not wired (only manual, seller replica, and owner counts). WMS short-pick already creates its own triggered count but does not open an inventoryService dispute.
- Seller's own replica is not updated from the count result; store `systemQty` uses sku+location only.
- Notification recipient is facility id / seller id; no mapping to operator users yet.
- Existing catalog quantities are wrong until inventoryService's first reconcile publishes (on its restart).
- Dispute endpoints have no auth yet (same as other inventoryService endpoints).
