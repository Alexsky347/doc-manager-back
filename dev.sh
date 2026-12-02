#!/usr/bin/env bash
# Local environment helper. Works with podman or docker.
#
#   ./dev.sh init        create .env with random secrets
#   ./dev.sh up          start the infrastructure (backend runs with ./gradlew quarkusDev)
#   ./dev.sh full        start everything in containers, frontend included
#   ./dev.sh down        stop (add -v to also delete the data)
#   ./dev.sh status      show containers and their health
#   ./dev.sh logs [svc]  follow the logs
set -euo pipefail
cd "$(dirname "$0")"

PODMAN_SOCKET="/run/user/$(id -u)/podman/podman.sock"
if command -v podman >/dev/null 2>&1; then
  COMPOSE=(podman compose)
else
  # e.g. inside a toolbox/distrobox: docker compose driving the host's Podman
  if [[ -z "${DOCKER_HOST:-}" && -S "$PODMAN_SOCKET" ]]; then
    export DOCKER_HOST="unix://$PODMAN_SOCKET"
  fi
  COMPOSE=(docker compose)
fi
FULL=(-f compose.yaml -f compose.full.yaml)

random_secret() {
  openssl rand -base64 24 | tr -d '/+='
}

init() {
  if [[ -f .env ]]; then
    echo ".env already exists, leaving it untouched"
    return
  fi
  sed -e "s/^POSTGRES_PASSWORD=.*/POSTGRES_PASSWORD=$(random_secret)/" \
      -e "s/^KEYCLOAK_ADMIN_PASSWORD=.*/KEYCLOAK_ADMIN_PASSWORD=$(random_secret)/" \
      -e "s/^OIDC_CLIENT_SECRET=.*/OIDC_CLIENT_SECRET=$(random_secret)/" \
      -e "s/^DEMO_USER_PASSWORD=.*/DEMO_USER_PASSWORD=$(random_secret)/" \
      -e "s/^RUSTFS_SECRET_KEY=.*/RUSTFS_SECRET_KEY=$(random_secret)/" \
      .env.example > .env
  echo ".env created. Demo user: demo, password: DEMO_USER_PASSWORD in .env"
}

case "${1:-}" in
  init)   init ;;
  up)     "${COMPOSE[@]}" up -d ;;
  full)   "${COMPOSE[@]}" "${FULL[@]}" up -d --build ;;
  down)   shift; "${COMPOSE[@]}" "${FULL[@]}" down "$@" ;;
  status) "${COMPOSE[@]}" "${FULL[@]}" ps ;;
  logs)   shift; "${COMPOSE[@]}" "${FULL[@]}" logs -f "$@" ;;
  *)      sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
