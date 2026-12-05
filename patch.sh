#!/usr/bin/env bash
# Convenience wrapper: ./patch.sh discord|tumblr|immich <input> [output]
#
# Base patch sets: set BASE_BUNDLE to the host's community bundle to combine it in
# the same run, e.g.
#   BASE_BUNDLE=build-deps/venus-1.21.1.mpp ./patch.sh discord discord.apkm
#
# Signing: Morphe's built-in per-install signer is the verified path. It signs the
# Immich patch and every picker with the same key, which is what makes the bridge's
# signature-level permission grant. Setting KEYSTORE_* in .env overrides it.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MORPHE_JAR="${MORPHE_JAR:-/home/lucy/morphe/morphe-desktop-2.6.3-all.jar}"
BUNDLE="$ROOT/build/immich-media-patches.mpp"

[ -f "$ROOT/.env" ] && . "$ROOT/.env"

# Both options are optional: without them the patched app takes its configuration
# from the Immich app on the device (bridge mode).

target="${1:-}"
input="${2:-}"
[ -n "$target" ] && [ -n "$input" ] || {
    echo "usage: $0 <discord|tumblr|immich> <input> [output]" >&2
    exit 1
}

case "$target" in
    discord|tumblr) patch_name="Immich photo picker" ;;
    immich) patch_name="Immich photo bridge" ;;
    *) echo "unknown target: $target" >&2; exit 1 ;;
esac

output="${3:-$ROOT/build/$target-immich.apk}"

[ -f "$BUNDLE" ] || "$ROOT/build.sh"

BUNDLES=()
[ -n "${BASE_BUNDLE:-}" ] && BUNDLES+=(-p "$BASE_BUNDLE")
BUNDLES+=(-p "$BUNDLE")

KEYSTORE_ARGS=()
if [ -n "${KEYSTORE_PATH:-}" ] && [ -f "$KEYSTORE_PATH" ]; then
    KEYSTORE_ARGS+=(--keystore "$KEYSTORE_PATH")
    [ -n "${KEYSTORE_ALIAS:-}" ] && KEYSTORE_ARGS+=(--keystore-entry-alias "$KEYSTORE_ALIAS")
    if [ -n "${KEYSTORE_PASSWORD:-}" ]; then
        KEYSTORE_ARGS+=(--keystore-password "$KEYSTORE_PASSWORD" --keystore-entry-password "$KEYSTORE_PASSWORD")
    fi
    echo "signing with: $KEYSTORE_PATH"
fi

PATCH_OPTIONS=()
[ -n "${IMMICH_URL:-}" ] && PATCH_OPTIONS+=(-O "immichBaseUrl=$IMMICH_URL")
[ -n "${IMMICH_API_KEY:-}" ] && PATCH_OPTIONS+=(-O "immichApiKey=$IMMICH_API_KEY")

java -Djava.awt.headless=true -jar "$MORPHE_JAR" patch \
    "${BUNDLES[@]}" \
    -e "$patch_name" \
    "${PATCH_OPTIONS[@]}" \
    "${KEYSTORE_ARGS[@]}" \
    -o "$output" \
    "$input"
