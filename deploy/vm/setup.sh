#!/usr/bin/env bash
# Builds and starts VeloCache on a fresh Ubuntu 22.04/24.04 VM (x86-64 or Arm).
# Run from the repository root on the VM:
#
#   bash deploy/vm/setup.sh                 # proxy, three Redis arms, origin
#   DEMO=1 bash deploy/vm/setup.sh          # also a steady load for the dashboard
#
# Needs: a VM with at least 2 GB of memory and the repository cloned on it. If there is no
# model in deploy/vm/models/<version>/, the published one is downloaded and its checksum checked.
# Installs Docker from Ubuntu's own packages if it is missing.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"

if ! command -v docker >/dev/null; then
  sudo apt-get update -q
  sudo apt-get install -y -q docker.io docker-compose-v2
  sudo usermod -aG docker "$USER"
  echo "Docker installed. Log out and back in (for the docker group), then run this again."
  exit 0
fi

mkdir -p deploy/vm/models
if [ -z "$(ls deploy/vm/models)" ]; then
  model_url="${MODEL_URL:-https://github.com/Kiyotaka6433/veloc/releases/download/model-2026-11/upload-scaled-hits.tar.gz}"
  model_sha="${MODEL_SHA256:-895b25d12ad49edb86dd73a5e04d262a092111cb4fdd654ccbf97b733a51b86f}"
  archive="$(mktemp)"
  if curl -fsSL "$model_url" -o "$archive" && echo "$model_sha  $archive" | sha256sum -c --quiet -; then
    tar xzf "$archive" -C deploy/vm/models
    echo "downloaded the trained model"
  else
    echo "could not download the model from $model_url; the learned arm will fall back to second-hit" >&2
  fi
  rm -f "$archive"
fi

env_file=deploy/vm/.env
if [ ! -f "$env_file" ]; then
  version="$(ls deploy/vm/models 2>/dev/null | head -1 || true)"
  {
    echo "PUBLIC_PORT=8080"
    echo "CACHE_BYTES=33554432"
    echo "MEAN_OBJECT_BYTES=3129"
    echo "MODEL_VERSION=${version}"
    echo "# Set to enable /admin/purge and model reload; keep it secret."
    echo "VELOCACHE_ADMIN_TOKEN="
  } > "$env_file"
  echo "wrote $env_file (model: ${version:-none, the learned arm falls back to second-hit})"
fi

docker build -f deploy/vm/Dockerfile -t velocache:local .
profile=()
[ -n "${DEMO:-}" ] && profile=(--profile demo)
docker compose -f deploy/vm/compose.yml --env-file "$env_file" "${profile[@]}" up -d --wait redis-lru redis-lfu redis-velo redis-learned origin proxy

port="$(grep '^PUBLIC_PORT=' "$env_file" | cut -d= -f2)"
for _ in $(seq 1 60); do
  curl -sf -o /dev/null "http://127.0.0.1:${port}/actuator/health" && break
  sleep 2
done
curl -sf "http://127.0.0.1:${port}/actuator/health" && echo
# The demo load starts only once the proxy answers, so it never hits a half-started stack.
[ -n "${DEMO:-}" ] && docker compose -f deploy/vm/compose.yml --env-file "$env_file" --profile demo up -d demo
echo "Dashboard: http://<this VM's public address>:${port}/admin/dashboard"
echo "Open port ${port}/tcp in the cloud provider's firewall (security list) to reach it."
