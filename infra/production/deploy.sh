#!/usr/bin/env bash
# Deploys image tag $1 of NELA on ERIKA's production app server, checks health, rolls back on failure.
# Called by CI over SSH:  cd /opt/nela && ./deploy.sh 0.1.0
#
# Rollback is safe because Flyway migrations are always backward compatible (expand, then
# contract), as in ERIKA.
set -euo pipefail

NEW_TAG="${1:?usage: deploy.sh <image-tag>}"
cd "$(dirname "$0")"
STATE_FILE=.deployed-tag
PREVIOUS_TAG="$(cat "$STATE_FILE" 2>/dev/null || true)"

set -a; source .env; set +a

# NELA's site block on ERIKA's Caddy (ADR 0004): render the domain, reload only if it changed.
publish_site() {
  local target="${NELA_CADDY_SITES_DIR:?}/nela.caddy"
  local rendered
  rendered="$(sed "s/__NELA_DOMAIN__/${NELA_DOMAIN:?}/g" nela.caddy)"
  if [[ ! -f "$target" ]] || [[ "$(cat "$target")" != "$rendered" ]]; then
    printf '%s\n' "$rendered" > "$target"
    docker exec "${NELA_CADDY_CONTAINER:?}" caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile
    echo "Caddy site for $NELA_DOMAIN updated"
  fi
}

deploy() {
  export NELA_IMAGE_TAG="$1"
  docker compose pull nela-api nela-worker nela-web
  docker compose up -d --remove-orphans
}

healthy() {
  # 1) API readiness on the loopback management port, 2) public health through Caddy. Status UP
  #    means the nela database, the nela bucket and the worker heartbeat are all fine.
  for _ in $(seq 1 60); do
    if curl -fsS http://127.0.0.1:8181/actuator/health/readiness >/dev/null 2>&1 &&
       curl -fsS "https://${NELA_DOMAIN}/api/v1/health" 2>/dev/null | grep -q '"status":"UP"'; then
      return 0
    fi
    sleep 3
  done
  return 1
}

echo "Deploying $NEW_TAG (previous: ${PREVIOUS_TAG:-none})"
publish_site
deploy "$NEW_TAG"

if healthy; then
  echo "$NEW_TAG" > "$STATE_FILE"
  docker image prune -f >/dev/null
  echo "Deployed $NEW_TAG"
else
  echo "Health check failed for $NEW_TAG" >&2
  docker compose logs --tail 200 nela-api nela-worker >&2 || true
  if [[ -n "$PREVIOUS_TAG" ]]; then
    echo "Rolling back to $PREVIOUS_TAG" >&2
    deploy "$PREVIOUS_TAG"
    healthy && echo "Rollback to $PREVIOUS_TAG healthy" >&2
  fi
  exit 1
fi
