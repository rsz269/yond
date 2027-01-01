#!/usr/bin/env bash
# Runs LiveServerTest against a real, throwaway T3 server, leaving your own T3 and its data alone.
# Worth running after a T3 update. Needs the `t3` command.
set -euo pipefail
cd "$(dirname "$0")/.."

port=${T3_TEST_PORT:-3799}
! (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null || { echo "error: port $port is taken; set T3_TEST_PORT" >&2; exit 1; }
home=$(mktemp -d)
mkdir "$home/data" "$home/project"
T3CODE_TELEMETRY_ENABLED=false t3 serve --base-dir "$home/data" --port "$port" --host 127.0.0.1 --no-browser \
    "$home/project" >"$home/server.log" 2>&1 &
server=$!
trap 'kill $server 2>/dev/null; wait $server 2>/dev/null || true; rm -rf "$home"' EXIT

for _ in {1..60}; do
    curl -sf "http://127.0.0.1:$port/.well-known/t3/environment" >/dev/null && break
    kill -0 $server 2>/dev/null || { tail -20 "$home/server.log" >&2; exit 1; }
    sleep 0.5
done
url=$(t3 pair --base-dir "$home/data" | sed -n 's/^Pairing URL: //p')
[[ -n $url ]] || { echo "error: t3 pair printed no pairing URL" >&2; exit 1; }
T3_PAIRING_URL="$url" ./gradlew --quiet testDebugUnitTest --rerun --tests '*LiveServerTest'
echo "Works with $(t3 --version)"
