# Elasticsearch + Kibana — Local Dev Setup

## Credentials
| Service       | URL                        | Username       | Password      |
|---------------|----------------------------|----------------|---------------|
| Elasticsearch | http://localhost:9200      | elastic        | changeme123   |
| Kibana        | http://localhost:5601      | elastic        | changeme123   |

---

## Start the stack
```bash
docker compose up -d
```
That's it. The `setup` container automatically sets the `kibana_system` password before
Kibana starts. No manual steps needed.

Wait ~30–60s for Kibana to fully initialise, then open http://localhost:5601

---

## Stop the stack (keep data)
```bash
docker compose down
```

## Full reset (wipe all data)
```bash
docker start elasticsearch
docker compose down -v
docker compose up -d
```

---

## Generate an API key for CommunityManager service
After the stack is up, run this once and paste the encoded key into ElasticSearchConfig.java:

```bash
curl -u elastic:changeme123 \
  -X POST "http://localhost:9200/_security/api_key" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "community-service-key",
    "role_descriptors": {
      "community_service_role": {
        "cluster": ["monitor"],
        "index": [{
          "names": ["communities*"],
          "privileges": ["read", "write", "create_index"]
        }]
      }
    }
  }'
```

The response contains an `encoded` field — that is your API key value.
Update `ElasticSearchConfig.java`:
```java
.withDefaultHeaders(new HttpHeaders() {{
    set("Authorization", "ApiKey <encoded-value-here>");
}})
```

---

## View data in Kibana
1. Open http://localhost:5601  → login: elastic / changeme123
2. Go to **Stack Management → Index Management** to see your indices
3. Go to **Discover** → create a data view for `communities*` to browse documents
4. Go to **Dev Tools** to run raw Elasticsearch queries, e.g.:
   ```
   GET communities/_search
   { "query": { "match_all": {} } }
   ```
docker compose down && docker compose up -d 