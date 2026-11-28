#!/usr/bin/env bash
# Starts Zookeeper, Kafka, Elasticsearch, Kibana, Config Server and Keycloak.
# Logs for the two non-Docker services go to /tmp/managed/.
set -u

BASE="$HOME/IdeaProjects/managedServer"
KEYCLOAK_BIN="$HOME/keycloak-26.5.2/bin"
LOG_DIR=/tmp/managed
mkdir -p "$LOG_DIR"

if ! docker info >/dev/null 2>&1; then
  echo "Docker is not running. Start Docker Desktop and retry."; exit 1
fi

wait_for() { # name, command, timeout seconds
  local name=$1 cmd=$2 t=${3:-90} i=0
  while ! eval "$cmd" >/dev/null 2>&1; do
    i=$((i+2)); [ $i -ge $t ] && { echo "  $name: NOT READY after ${t}s"; return 1; }
    sleep 2
  done
  echo "  $name: ready"
}

echo "Zookeeper + Kafka"
docker start zookeeper >/dev/null
wait_for zookeeper "[ \"\$(docker inspect -f '{{.State.Health.Status}}' zookeeper)\" = healthy ]" 60
docker restart kafka >/dev/null   # restart so it reconnects to a fresh Zookeeper session
wait_for kafka "docker exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list" 60

echo "Elasticsearch + Kibana"
docker start elasticsearch >/dev/null
wait_for elasticsearch "curl -sf localhost:9200/_cluster/health" 120
docker start kibana >/dev/null
wait_for kibana "curl -sf localhost:5601/api/status" 180

echo "Config Server (8888)"
if curl -sf localhost:8888/actuator/health >/dev/null; then
  echo "  config server: already running"
else
  (cd "$BASE/configServer" && nohup ./mvnw spring-boot:run > "$LOG_DIR/configserver.log" 2>&1 &)
  wait_for "config server" "curl -sf localhost:8888/actuator/health" 90
fi

echo "Keycloak (8181)"
if curl -s -o /dev/null localhost:8181/; then
  echo "  keycloak: already running"
else
  (cd "$KEYCLOAK_BIN" && nohup ./kc.sh start-dev --http-port 8181 > "$LOG_DIR/keycloak.log" 2>&1 &)
  wait_for keycloak "curl -s -o /dev/null localhost:8181/" 90
fi

cat <<EOF

Kafka          localhost:9092
Elasticsearch  http://localhost:9200
Kibana         http://localhost:5601
Config Server  http://localhost:8888
Keycloak       http://localhost:8181
EOF
