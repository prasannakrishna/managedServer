Here are the queries to paste into Prometheus — copy each one into the search bar and hit Execute:

  ---
  Traffic

  Request rate (req/s) — overall
  sum(rate(http_server_requests_milliseconds_count{job="sellerService"}[1m]))

  Request rate broken down by endpoint
  sum by (uri, method) (rate(http_server_requests_milliseconds_count{job="sellerService"}[1m]))

  Error rate (4xx + 5xx as %)
  100 * sum(rate(http_server_requests_milliseconds_count{job="sellerService", outcome=~"SERVER_ERROR|CLIENT_ERROR"}[1m]))
  /
  sum(rate(http_server_requests_milliseconds_count{job="sellerService"}[1m]))

  ---
  Latency

  p50 / p95 / p99 across all endpoints
  histogram_quantile(0.99, sum(rate(http_server_requests_milliseconds_bucket{job="sellerService"}[1m])) by (le))

  p99 per endpoint (change 0.99 to 0.50 / 0.95)
  histogram_quantile(0.99, sum by (uri, le) (rate(http_server_requests_milliseconds_bucket{job="sellerService"}[1m])))

  ---
  JVM

  Heap used vs max
  sum by (id) (jvm_memory_used_bytes{job="sellerService", area="heap"})
  sum by (id) (jvm_memory_max_bytes{job="sellerService", area="heap"})

  GC pause time (ms/s)
  sum(rate(jvm_gc_pause_seconds_sum{job="sellerService"}[1m])) * 1000

  CPU usage (%)
  process_cpu_usage{job="sellerService"} * 100

  ---
  Database (HikariCP connection pool)

  Active vs idle connections
  hikaricp_connections_active{job="sellerService"}
  hikaricp_connections_idle{job="sellerService"}

  Connection acquisition wait time (ms)
  rate(hikaricp_connections_acquire_seconds_sum{job="sellerService"}[1m])
  /
  rate(hikaricp_connections_acquire_seconds_count{job="sellerService"}[1m]) * 1000

  ---
  Quick exploration tip

  To discover all metric names for the service, paste this into Prometheus and browse the dropdown:
  {job="sellerService"}

  Switch to the Graph tab (not Table) for any rate/histogram query to see it as a time series. Generate some more traffic first if the graph looks flat:

  for i in {1..30}; do
    curl -s -o /dev/null http://localhost:8092/api/v1/seller/suppliers?sellerId=seller-test
  done