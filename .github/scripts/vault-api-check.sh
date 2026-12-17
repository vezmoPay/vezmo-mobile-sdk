#!/usr/bin/env bash
# Before the vault flows (G10): a key-less TEST session on dev's business moved to Vezmo's new card fields
# (…/demo/mobile-session?track=vault), then what its checkout answers to this build and to an app before 0.2.0.
#
#   vault-api-check.sh <platform: android|ios|react-native>
#
# - 0.2.0: the new card fields (`cardEngine` vault, dev's fake vault app). Anything else means dev's TEST route is not
#   live: the run stops here, before any device time.
# - 0.1.1: told to update ("This app needs an update…"), as today: the business's moved checkout is never shown to it.
set -euo pipefail
platform=$1
api=https://api.dev.vezmo.com/api/v1
token=$(curl -sS -m 30 -X POST "$api/demo/mobile-session?track=vault" | jq -r '.data.clientToken // empty')
[ -n "$token" ] || { echo "::error::No session on dev's moved business (POST /demo/mobile-session?track=vault)."; exit 1; }
integration=$([ "$platform" = react-native ] && echo android || echo "$platform")
ask() { curl -sS -m 30 -o "$2" -w '%{http_code}' -X POST -H "Vezmo-SDK: $1" "$api/secure-payments/$token/checkout?integration=$integration"; }
code=$(ask "$platform/0.2.0" /tmp/new.json)
echo "0.2.0: $code $(jq -c '{cardEngine: .data.cardEngine, cardFields: .data.cardFields, error: .errors[0].message}' /tmp/new.json)"
[ "$code" = 201 ] && [ "$(jq -r .data.cardEngine /tmp/new.json)" = vault ] ||
  { echo "::error::The moved business doesn't answer this build the new card fields: is dev's TEST route live?"; exit 1; }
code=$(ask "$platform/0.1.1" /tmp/old.json)
echo "0.1.1: $code $(jq -c '.errors[0]' /tmp/old.json)"
[ "$code" = 400 ] && jq -e '.errors[0].message | startswith("This app needs an update")' /tmp/old.json > /dev/null ||
  { echo "::error::An app before 0.2.0 isn't told to update on the moved business."; exit 1; }
echo "An app before 0.2.0 is told to update; this build gets the new card fields."
