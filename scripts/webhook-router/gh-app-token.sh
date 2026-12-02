#!/usr/bin/env bash
# Mint a 1-hour GitHub App Installation Token for cozyting-triage / cozyting-developer / cozyting-reviewer.
# Reads credentials from $COZYTING_APPS_ENV (default: ~/.config/cozyting/github-apps/apps.env).
# Never prints private keys or JWTs.
#
# Usage:
#   scripts/webhook-router/gh-app-token.sh <triage|developer|reviewer>
#   scripts/webhook-router/gh-app-token.sh <role> --gh <gh subcommand and args...>
#   scripts/webhook-router/gh-app-token.sh developer --git-push <branch>

set -euo pipefail

CONFIG_FILE="${COZYTING_APPS_ENV:-$HOME/.config/cozyting/github-apps/apps.env}"

usage() {
  cat <<'EOF' >&2
Usage:
  gh-app-token.sh <triage|developer|reviewer>                     Print a 1-hour Installation Token
  gh-app-token.sh <triage|developer|reviewer> --gh <args...>      Run gh CLI as the role's GitHub App
  gh-app-token.sh developer --git-push <branch>                   Push a feature branch as cozyting-developer[bot] (main/master blocked)
EOF
  exit 1
}

[ $# -ge 1 ] || usage
ROLE="$1"
shift

case "$ROLE" in
  triage|developer|reviewer) ;;
  -h|--help) usage ;;
  *) echo "Error: unknown role '$ROLE' (expected triage / developer / reviewer)" >&2; exit 1 ;;
esac

if [ ! -f "$CONFIG_FILE" ]; then
  echo "Error: config file not found: $CONFIG_FILE" >&2
  exit 1
fi

# shellcheck disable=SC1090
source "$CONFIG_FILE"

REPO="${GITHUB_REPO:-JasirVoriya/cozyting}"
case "$ROLE" in
  triage)
    APP_ID="${TRIAGE_APP_ID:-}"
    INSTALLATION_ID="${TRIAGE_INSTALLATION_ID:-}"
    PEM_PATH="${TRIAGE_PEM:-$HOME/.config/cozyting/github-apps/cozyting-triage.pem}"
    ;;
  developer)
    APP_ID="${DEVELOPER_APP_ID:-}"
    INSTALLATION_ID="${DEVELOPER_INSTALLATION_ID:-}"
    PEM_PATH="${DEVELOPER_PEM:-$HOME/.config/cozyting/github-apps/cozyting-developer.pem}"
    ;;
  reviewer)
    APP_ID="${REVIEWER_APP_ID:-}"
    INSTALLATION_ID="${REVIEWER_INSTALLATION_ID:-}"
    PEM_PATH="${REVIEWER_PEM:-$HOME/.config/cozyting/github-apps/cozyting-reviewer.pem}"
    ;;
esac

if [ -z "$APP_ID" ]; then
  echo "Error: missing ${ROLE} APP_ID in $CONFIG_FILE" >&2
  exit 1
fi
if [ ! -f "$PEM_PATH" ]; then
  echo "Error: private key file not found: $PEM_PATH" >&2
  exit 1
fi

# Mint RS256 JWT (10-minute lifetime) using openssl + python3 stdlib
mint_jwt() {
  local header payload unsigned sig
  header=$(printf '{"alg":"RS256","typ":"JWT"}' | openssl base64 -e -A | tr '+/' '-_' | tr -d '=')
  payload=$(python3 -c 'import json,sys,time; now=int(time.time()); print(json.dumps({"iat":now-60,"exp":now+540,"iss":sys.argv[1]},separators=(",",":")))' "$APP_ID" | openssl base64 -e -A | tr '+/' '-_' | tr -d '=')
  unsigned="${header}.${payload}"
  sig=$(printf '%s' "$unsigned" | openssl dgst -sha256 -sign "$PEM_PATH" -binary | openssl base64 -e -A | tr '+/' '-_' | tr -d '=')
  printf '%s.%s' "$unsigned" "$sig"
}

JWT="$(mint_jwt)"

if [ -z "$INSTALLATION_ID" ]; then
  INSTALLATION_ID=$(curl -fsSL \
    -H "Accept: application/vnd.github+json" \
    -H "Authorization: Bearer ${JWT}" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    "https://api.github.com/repos/${REPO}/installation" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
fi

TOKEN=$(curl -fsSL -X POST \
  -H "Accept: application/vnd.github+json" \
  -H "Authorization: Bearer ${JWT}" \
  -H "X-GitHub-Api-Version: 2022-11-28" \
  "https://api.github.com/app/installations/${INSTALLATION_ID}/access_tokens" \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')

if [ $# -eq 0 ]; then
  printf '%s\n' "$TOKEN"
  exit 0
fi

MODE="$1"
shift
case "$MODE" in
  --gh)
    exec env GH_TOKEN="$TOKEN" gh "$@"
    ;;
  --git-push)
    if [ "$ROLE" != "developer" ]; then
      echo "Error: --git-push is only allowed for the developer role" >&2
      exit 1
    fi
    [ $# -eq 1 ] || usage
    BRANCH="$1"
    if [ "$BRANCH" = "main" ] || [ "$BRANCH" = "master" ] || [ "$BRANCH" = "refs/heads/main" ]; then
      echo "Error: pushing directly to main/master via cozyting-developer is forbidden; push a feature branch and open a PR" >&2
      exit 1
    fi
    AUTH_B64=$(printf 'x-access-token:%s' "$TOKEN" | openssl base64 -e -A)
    exec git -c "http.https://github.com/.extraheader=AUTHORIZATION: basic ${AUTH_B64}" \
      push -u "https://github.com/${REPO}.git" "$BRANCH"
    ;;
  *)
    usage
    ;;
esac
