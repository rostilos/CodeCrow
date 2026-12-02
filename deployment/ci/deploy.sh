#!/usr/bin/env bash
# Runs on the CI runner. The target selects a single credential namespace.
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$SCRIPT_DIR/service-selection.sh"
codecrow_resolve_services "${CODECROW_DEPLOY_SERVICES:-all}"

TARGET="${1:-production}"
case "$TARGET" in
  production) PREFIX=""; DEFAULT_PATH=/opt/codecrow; COMPOSE_NAME=prod ;;
  stage) PREFIX=STAGE_; DEFAULT_PATH=/opt/codecrow-staging; COMPOSE_NAME=stage ;;
  *) echo "ERROR: Unknown deployment target." >&2; exit 1 ;;
esac

setting() {
  local key="$PREFIX$1"
  printf '%s' "${!key:-}"
}

required() {
  local value
  value="$(setting "$1")"
  if [[ -z "$value" ]]; then
    echo "ERROR: $PREFIX$1 is required for $TARGET deployment." >&2
    return 1
  fi
  printf '%s' "$value"
}

DEPLOY_KEY="$(required DEPLOY_SSH_KEY)"
HOST="$(required DEPLOY_HOST)"
SSH_USER="$(required DEPLOY_USER)"
HOST_KEY="$(required DEPLOY_HOST_FINGERPRINT)"
DEST_PATH="$(setting DEPLOY_PATH)"
DEST_PATH="${DEST_PATH:-$DEFAULT_PATH}"
PORT="$(setting DEPLOY_PORT)"
if [[ "$DEST_PATH" != /* || "$DEST_PATH" == / ]]; then
  echo "ERROR: ${PREFIX}DEPLOY_PATH must be an absolute deployment directory." >&2
  exit 1
fi
if [[ "$TARGET" == stage && ( "$DEST_PATH" =~ ^/opt/codecrow(/|$) || "$DEST_PATH" =~ ^/opt/codecrow-stage(/|$) ) ]]; then
  echo "ERROR: STAGE_DEPLOY_PATH must be separate from /opt/codecrow and /opt/codecrow-stage." >&2
  exit 1
fi

PAT="$(setting GHCR_PAT)"
if [[ -n "$PAT" ]]; then
  if [[ "$TARGET" == stage ]]; then
    REGISTRY_USER="${STAGE_GHCR_USER:-${GHCR_USER:?GHCR_USER is required}}"
  else
    REGISTRY_USER="${DEPLOY_GHCR_USER:?DEPLOY_GHCR_USER must be the GHCR_PAT owner}"
  fi
  REGISTRY_TOKEN="$PAT"
else
  REGISTRY_USER="${GHCR_USER:?GHCR_USER is required}"
  REGISTRY_TOKEN="${GHCR_TOKEN:?GHCR_TOKEN is required}"
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
BUNDLE="$WORK_DIR/bundle"
mkdir -p "$BUNDLE/config/java-shared/github-private-key" "$BUNDLE/config/inference-orchestrator" "$BUNDLE/config/rag-pipeline"

required ENV_DEPLOYMENT > "$BUNDLE/.env"
if codecrow_includes_service web-server "${CODECROW_RESOLVED_SERVICES[@]}" || codecrow_includes_service pipeline-agent "${CODECROW_RESOLVED_SERVICES[@]}"; then
  required ENV_JAVA_SHARED > "$BUNDLE/config/java-shared/application.properties"
fi
if codecrow_includes_service inference-orchestrator "${CODECROW_RESOLVED_SERVICES[@]}"; then
  required ENV_INFERENCE_ORCHESTRATOR > "$BUNDLE/config/inference-orchestrator/.env"
fi
if codecrow_includes_service rag-pipeline "${CODECROW_RESOLVED_SERVICES[@]}"; then
  required ENV_RAG_PIPELINE > "$BUNDLE/config/rag-pipeline/.env"
fi
APP_KEY="$(setting GITHUB_APP_PRIVATE_KEY)"
if [[ -n "$APP_KEY" ]]; then
  printf '%s\n' "$APP_KEY" > "$BUNDLE/config/java-shared/github-private-key/github-app-private-key.pem"
fi

cp "$ROOT_DIR/deployment/docker-compose.$COMPOSE_NAME.yml" "$BUNDLE/"
cp "$SCRIPT_DIR/server-deploy.sh" "$SCRIPT_DIR/service-selection.sh" "$BUNDLE/"
printf '%s\n' "$DEPLOY_KEY" > "$WORK_DIR/deploy_key"
printf '%s\n' "$HOST_KEY" > "$WORK_DIR/known_hosts"
SSH=(ssh -i "$WORK_DIR/deploy_key" -p "${PORT:-22}" -o BatchMode=yes -o StrictHostKeyChecking=yes -o "UserKnownHostsFile=$WORK_DIR/known_hosts")
DESTINATION="$SSH_USER@$HOST"
printf -v PATH_QUOTED '%q' "$DEST_PATH"
# The initializer marks the separate staging directory. Check the actual remote
# directory before extraction so stale stage credentials cannot touch live files.
if [[ "$TARGET" == stage ]]; then
  TARGET_CHECK="test -f \"\$dir/.codecrow-staging\""
else
  TARGET_CHECK="test ! -e \"\$dir/.codecrow-staging\""
fi
if ! tar -C "$BUNDLE" -cf - . | "${SSH[@]}" "$DESTINATION" \
  "umask 077; dir=\$(realpath -e -- $PATH_QUOTED) && test -d \"\$dir\" && $TARGET_CHECK && tar -xf - -C \"\$dir\""; then
  echo "ERROR: Upload failed. Check the deployment directory, target marker and SSH access." >&2
  exit 1
fi

printf -v OWNER_QUOTED '%q' "${GITHUB_REPOSITORY_OWNER:?GITHUB_REPOSITORY_OWNER is required}"
printf -v SERVICES_QUOTED '%q' "${CODECROW_DEPLOY_SERVICES:-all}"
printf -v TAG_QUOTED '%q' "${CODECROW_IMAGE_TAG:-}"
printf -v USER_QUOTED '%q' "$REGISTRY_USER"
PROJECT_NAME=""
if [[ "$TARGET" == production ]]; then
  PROJECT_NAME="${DEPLOY_PROJECT_NAME:-codecrow}"
fi
printf -v PROJECT_QUOTED '%q' "$PROJECT_NAME"
# Pass the registry token over SSH stdin, never in argv or a config archive.
printf '%s\n' "$REGISTRY_TOKEN" | "${SSH[@]}" "$DESTINATION" \
  "GITHUB_REPOSITORY_OWNER=$OWNER_QUOTED CODECROW_DEPLOY_SERVICES=$SERVICES_QUOTED CODECROW_IMAGE_TAG=$TAG_QUOTED CODECROW_DEPLOY_PROJECT=$PROJECT_QUOTED CODECROW_GHCR_USER=$USER_QUOTED CODECROW_GHCR_LOGIN_STDIN=true bash $PATH_QUOTED/server-deploy.sh $TARGET"
