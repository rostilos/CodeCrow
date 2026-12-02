#!/usr/bin/env bash
# Run once with sudo from a checkout; Docker/Compose and a deploy user must exist.
# Usage: sudo bash deployment/ci/server-init-stage.sh DEPLOY_USER [/opt/codecrow-staging]
set -euo pipefail
umask 077

DEPLOY_USER="${1:?Usage: server-init-stage.sh DEPLOY_USER [STAGE_DIRECTORY]}"
DEPLOY_DIR="${2:-/opt/codecrow-staging}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
if [[ "$DEPLOY_DIR" != /* ]]; then
  echo "ERROR: Choose an absolute staging directory." >&2
  exit 1
fi
DEPLOY_DIR="$(realpath -m -- "$DEPLOY_DIR")"
if [[ "$DEPLOY_DIR" == / || "$DEPLOY_DIR" =~ ^/opt/codecrow(/|$) || "$DEPLOY_DIR" =~ ^/opt/codecrow-stage(/|$) ||
      -e "$DEPLOY_DIR/docker-compose.prod.yml" ]]; then
  echo "ERROR: Choose a fresh staging directory separate from the live stack." >&2
  exit 1
fi
mkdir -p "$DEPLOY_DIR"/backups "$DEPLOY_DIR"/config/{java-shared/github-private-key,inference-orchestrator,rag-pipeline}
if [[ ! -f "$DEPLOY_DIR/.env" && -f "$SCRIPT_DIR/../config/stage/.env.sample" ]]; then
  cp "$SCRIPT_DIR/../config/stage/.env.sample" "$DEPLOY_DIR/.env"
fi
PEM="$DEPLOY_DIR/config/java-shared/github-private-key/github-app-private-key.pem"
if [[ ! -e "$PEM" ]]; then
  touch "$PEM"
fi
for cfg in config/java-shared/newrelic-web-server.yml config/java-shared/newrelic-pipeline-agent.yml; do
  if [[ ! -e "$DEPLOY_DIR/$cfg" ]]; then
    printf 'common: &defaults\n  agent_enabled: false\nproduction:\n  <<: *defaults\n' > "$DEPLOY_DIR/$cfg"
    chmod 644 "$DEPLOY_DIR/$cfg"
  fi
done
for cfg in config/inference-orchestrator/newrelic.ini config/rag-pipeline/newrelic.ini; do
  if [[ ! -e "$DEPLOY_DIR/$cfg" ]]; then
    printf '[newrelic]\nmonitor_mode = false\n' > "$DEPLOY_DIR/$cfg"
    # New Relic may read this mount after the service drops privileges.
    chmod 644 "$DEPLOY_DIR/$cfg"
  fi
done
touch "$DEPLOY_DIR/.codecrow-staging"
chown -R "$DEPLOY_USER:$(id -gn "$DEPLOY_USER")" "$DEPLOY_DIR"
chmod 700 "$DEPLOY_DIR" "$DEPLOY_DIR/config" "$DEPLOY_DIR/backups"
echo "Staging directory prepared: $DEPLOY_DIR"
echo "Grant $DEPLOY_USER Docker access, configure STAGE_* secrets, and prepare a compatible database schema before deploying."
echo "See /docs/developer/configuration#staging-deployment."
