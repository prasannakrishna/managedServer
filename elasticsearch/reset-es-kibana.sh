#!/bin/bash
set -e

# --------------------------
# CONFIG
# --------------------------
ES_CONTAINER="elasticsearch"
KB_CONTAINER="kibana"
DOCKER_COMPOSE_FILE="docker-compose.yml"
ELASTIC_PASSWORD="changeme123"   # <- fixed password you will use for 'elastic' user

# --------------------------
# STEP 1: Stop and remove everything
# --------------------------
echo ">>> Stopping and removing stack (including volumes)..."
docker compose -f $DOCKER_COMPOSE_FILE down -v

# --------------------------
# STEP 2: Start Elasticsearch only
# --------------------------
echo ">>> Starting Elasticsearch..."
docker compose -f $DOCKER_COMPOSE_FILE up -d $ES_CONTAINER

# --------------------------
# STEP 3: Wait until Elasticsearch is ready
# --------------------------
echo ">>> Waiting for Elasticsearch to become ready..."
until curl -s http://localhost:9200 >/dev/null; do
  sleep 5
  echo "   ... still waiting"
done
echo ">>> Elasticsearch is up!"

# --------------------------
# STEP 4: Reset 'elastic' superuser password
# --------------------------
echo ">>> Resetting elastic superuser password..."
docker exec $ES_CONTAINER \
  bin/elasticsearch-reset-password -u elastic -b -s > reset-pass.txt

ELASTIC_PASSWORD=$(grep "New value" reset-pass.txt | awk '{print $4}')

echo ">>> Elastic superuser password reset to: $ELASTIC_PASSWORD"

# --------------------------
# STEP 5: Generate Kibana service token
# --------------------------
echo ">>> Creating Kibana service account token..."
TOKEN=$(docker exec $ES_CONTAINER \
  bin/elasticsearch-service-tokens create elastic/kibana kibana \
  | grep 'AAEAA' | awk '{print $3}' | tr -d '\r')

echo ">>> Generated Kibana Token: $TOKEN"

# --------------------------
# STEP 6: Patch docker-compose.yml with new token
# --------------------------
echo ">>> Patching docker-compose.yml..."
# Remove old envs
sed -i '' '/ELASTICSEARCH_SERVICEACCOUNTTOKEN=/d' $DOCKER_COMPOSE_FILE
sed -i '' '/ELASTICSEARCH_USERNAME=/d' $DOCKER_COMPOSE_FILE
sed -i '' '/ELASTICSEARCH_PASSWORD=/d' $DOCKER_COMPOSE_FILE

# Insert new token line after ELASTICSEARCH_HOSTS
sed -i '' "/ELASTICSEARCH_HOSTS/a\\
      - ELASTICSEARCH_SERVICEACCOUNTTOKEN=$TOKEN
" $DOCKER_COMPOSE_FILE

# --------------------------
# STEP 7: Start Kibana
# --------------------------
echo ">>> Starting Kibana..."
docker compose -f $DOCKER_COMPOSE_FILE up -d $KB_CONTAINER

echo ">>> Setup complete!"
echo ">>> Kibana URL: http://localhost:5601"
echo ">>> Elasticsearch URL: http://localhost:9200"
echo ">>> Superuser login -> user: elastic | pass: $ELASTIC_PASSWORD"
echo ">>> Kibana uses service token internally."
