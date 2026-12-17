#!/usr/bin/env bash
# Right before the vault flows (G10): a key-less TEST session on dev's business moved to Vezmo's new card fields
# (…/demo/mobile-session?track=vault), then what its checkout answers to this build and to an app before 0.2.0.
#
#   vault-api-check.sh <platform: android|ios|react-native> [minutes to wait for the route, default 25]
#
# - 0.2.0: the new card fields (`cardEngine` vault). Until dev's TEST route is live the business answers "not accepting
#   payments": asked again every 20 s, so the run can be dispatched first and the route turned on once it is built
#   (the live window is then only the flows). Still not live after the wait: the run stops here, before the flows.
# - 0.1.1: told to update ("This app needs an update…"), as today: the moved checkout is never shown to it.
set -euo pipefail
platform=$1 minutes=${2:-25}
api=https://api.dev.vezmo.com/api/v1
token=$(curl -sS -m 30 -X POST "$api/demo/mobile-session?track=vault" | jq -r '.data.clientToken // empty')
[ -n "$token" ] || { echo "::error::No session on dev's moved business (POST /demo/mobile-session?track=vault)."; exit 1; }
integration=$([ "$platform" = react-native ] && echo android || echo "$platform")
ask() { curl -sS -m 30 -o "$2" -w '%{http_code}' -X POST -H "Vezmo-SDK: $1" "$api/secure-payments/$token/checkout?integration=$integration" || true; }
deadline=$(( $(date +%s) + minutes * 60 ))
while :; do
  code=$(ask "$platform/0.2.0" /tmp/new.json)
  [ "$code" = 201 ] && [ "$(jq -r .data.cardEngine /tmp/new.json 2> /dev/null)" = vault ] && break
  [ "$(date +%s)" -lt "$deadline" ] ||
    { echo "::error::The moved business doesn't answer this build the new card fields after $minutes min: is dev's TEST route live?"; exit 1; }
  echo "$(date -u +%H:%M:%S) waiting for dev's TEST route: $code $(jq -c '.errors[0].message // .data.cardEngine' /tmp/new.json 2> /dev/null)"
  sleep 20
done
echo "0.2.0: $code $(jq -c '{cardEngine: .data.cardEngine, cardFields: .data.cardFields}' /tmp/new.json)"
code=$(ask "$platform/0.1.1" /tmp/old.json)
echo "0.1.1: $code $(jq -c '.errors[0]' /tmp/old.json)"
[ "$code" = 400 ] && jq -e '.errors[0].message | startswith("This app needs an update")' /tmp/old.json > /dev/null ||
  { echo "::error::An app before 0.2.0 isn't told to update on the moved business."; exit 1; }
echo "An app before 0.2.0 is told to update; this build gets the new card fields."
