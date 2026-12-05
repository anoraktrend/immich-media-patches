#!/usr/bin/env bash
# Builds the Morphe patch bundle (.mpp) for the Immich media picker patches.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$ROOT/build"
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/immich-media-patches"

MORPHE_JAR="${MORPHE_JAR:-/home/lucy/Downloads/morphe-desktop-1.15.0-all.jar}"
VERSION="${VERSION:-0.0.0-dev}"
ANDROID_JAR="${ANDROID_JAR:-/opt/android-sdk/platforms/android-36/android.jar}"
BUILD_TOOLS="${BUILD_TOOLS:-/opt/android-sdk/build-tools/37.0.0}"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.4.21}"

KOTLIN_COMPILER="$CACHE/kotlin-compiler-embeddable-$KOTLIN_VERSION.jar"
KOTLIN_STDLIB="$CACHE/kotlin-stdlib-$KOTLIN_VERSION.jar"
COROUTINES_VERSION="${COROUTINES_VERSION:-1.11.0}"
ANNOTATIONS_VERSION="${ANNOTATIONS_VERSION:-26.0.2}"
KOTLIN_COROUTINES="$CACHE/kotlinx-coroutines-core-jvm-$COROUTINES_VERSION.jar"
JETBRAINS_ANNOTATIONS="$CACHE/annotations-$ANNOTATIONS_VERSION.jar"

# Immich's drift schema uses SQLite STRICT tables, which the Android 13 framework
# engine cannot parse. The extension carries Requery's SQLite 3.49 engine instead.
REQUERY_VERSION="${REQUERY_VERSION:-3.49.0}"
REQUERY_AAR="$CACHE/sqlite-android-$REQUERY_VERSION.aar"
REQUERY_JAR="$CACHE/sqlite-android-$REQUERY_VERSION-classes.jar"
NATIVE_ABI="${NATIVE_ABI:-arm64-v8a}"

# Requery's SQLiteDatabase implements the AndroidX SupportSQLiteDatabase interface
# and mentions CancellationSignal in overloads. Immich ships neither, so carry the
# smallest set of those classes in the extension.
ANDROIDX_SQLITE_VERSION="${ANDROIDX_SQLITE_VERSION:-2.4.0}"
ANDROIDX_SQLITE_AAR="$CACHE/sqlite-$ANDROIDX_SQLITE_VERSION.aar"
ANDROIDX_SQLITE_JAR="$CACHE/sqlite-$ANDROIDX_SQLITE_VERSION-classes.jar"
ANDROIDX_CORE_VERSION="${ANDROIDX_CORE_VERSION:-1.16.0}"
ANDROIDX_CORE_AAR="$CACHE/core-$ANDROIDX_CORE_VERSION.aar"
ANDROIDX_CANCEL_JAR="$CACHE/core-cancellation-$ANDROIDX_CORE_VERSION.jar"
# Requery's connection code caches prepared statements in androidx.collection.LruCache.
ANDROIDX_COLLECTION_VERSION="${ANDROIDX_COLLECTION_VERSION:-1.2.0}"
ANDROIDX_COLLECTION_JAR="$CACHE/collection-$ANDROIDX_COLLECTION_VERSION-lrucache.jar"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }

die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

for tool in java javac jar curl; do
    command -v "$tool" >/dev/null 2>&1 || die "missing $tool"
done
[ -f "$MORPHE_JAR" ] || die "Morphe patcher jar not found: $MORPHE_JAR"
[ -f "$ANDROID_JAR" ] || die "android.jar not found: $ANDROID_JAR"
[ -x "$BUILD_TOOLS/d8" ] || die "d8 not found in $BUILD_TOOLS"

mkdir -p "$CACHE"

fetch_jar() {
    local target="$1" path="$2"
    if [ -f "$target" ]; then
        return
    fi
    log "Downloading $(basename "$target")"
    curl -fsSL -o "$target.tmp" "https://repo1.maven.org/maven2/$path"
    mv "$target.tmp" "$target"
}

# Prefer a locally resolved AAR, then fall back to Google's Maven repository.
fetch_google_aar() {
    local target="$1" group="$2" artifact="$3" version="$4"
    if [ -f "$target" ]; then
        return
    fi
    local cached
    cached="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/$group/$artifact/$version" -name '*.aar' 2>/dev/null | head -1)"
    if [ -n "$cached" ]; then
        cp "$cached" "$target"
        return
    fi
    log "Downloading $(basename "$target")"
    curl -fsSL -o "$target.tmp" \
        "https://dl.google.com/dl/android/maven2/${group//.//}/$artifact/$version/$artifact-$version.aar"
    mv "$target.tmp" "$target"
}

fetch_jar "$KOTLIN_COMPILER" "org/jetbrains/kotlin/kotlin-compiler-embeddable/$KOTLIN_VERSION/kotlin-compiler-embeddable-$KOTLIN_VERSION.jar"
fetch_jar "$KOTLIN_STDLIB" "org/jetbrains/kotlin/kotlin-stdlib/$KOTLIN_VERSION/kotlin-stdlib-$KOTLIN_VERSION.jar"
fetch_jar "$KOTLIN_COROUTINES" "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/$COROUTINES_VERSION/kotlinx-coroutines-core-jvm-$COROUTINES_VERSION.jar"
fetch_jar "$JETBRAINS_ANNOTATIONS" "org/jetbrains/annotations/$ANNOTATIONS_VERSION/annotations-$ANNOTATIONS_VERSION.jar"
if [ ! -f "$REQUERY_AAR" ]; then
    cached_aar="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/com.github.requery/sqlite-android/$REQUERY_VERSION" -name '*.aar' 2>/dev/null | head -1)"
    if [ -n "$cached_aar" ]; then
        cp "$cached_aar" "$REQUERY_AAR"
    else
        log "Downloading $(basename "$REQUERY_AAR")"
        curl -fsSL -o "$REQUERY_AAR.tmp" "https://jitpack.io/com/github/requery/sqlite-android/$REQUERY_VERSION/sqlite-android-$REQUERY_VERSION.aar"
        mv "$REQUERY_AAR.tmp" "$REQUERY_AAR"
    fi
fi
if [ ! -f "$REQUERY_JAR" ]; then
    log "Extracting Requery SQLite classes"
    unzip -p "$REQUERY_AAR" classes.jar > "$REQUERY_JAR.tmp"
    mv "$REQUERY_JAR.tmp" "$REQUERY_JAR"
fi

fetch_google_aar "$ANDROIDX_SQLITE_AAR" androidx.sqlite sqlite "$ANDROIDX_SQLITE_VERSION"
if [ ! -f "$ANDROIDX_SQLITE_JAR" ]; then
    unzip -p "$ANDROIDX_SQLITE_AAR" classes.jar > "$ANDROIDX_SQLITE_JAR.tmp"
    mv "$ANDROIDX_SQLITE_JAR.tmp" "$ANDROIDX_SQLITE_JAR"
fi

fetch_google_aar "$ANDROIDX_CORE_AAR" androidx.core core "$ANDROIDX_CORE_VERSION"
if [ ! -f "$ANDROIDX_CANCEL_JAR" ]; then
    log "Extracting CancellationSignal classes"
    unzip -p "$ANDROIDX_CORE_AAR" classes.jar > "$CACHE/core-$ANDROIDX_CORE_VERSION.tmp.jar"
    rm -rf "$CACHE/cancellation-classes"
    mkdir -p "$CACHE/cancellation-classes/androidx/core/os"
    for cls in CancellationSignal 'CancellationSignal$OnCancelListener' OperationCanceledException; do
        unzip -p "$CACHE/core-$ANDROIDX_CORE_VERSION.tmp.jar" "androidx/core/os/$cls.class" \
            > "$CACHE/cancellation-classes/androidx/core/os/$cls.class"
    done
    rm -f "$CACHE/core-$ANDROIDX_CORE_VERSION.tmp.jar"
    (cd "$CACHE/cancellation-classes" && jar --create --file "$ANDROIDX_CANCEL_JAR" androidx)
fi

if [ ! -f "$ANDROIDX_COLLECTION_JAR" ]; then
    log "Extracting LruCache class"
    collection_jar="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/androidx.collection/collection/$ANDROIDX_COLLECTION_VERSION" -name '*.jar' 2>/dev/null | grep -v sources | head -1)"
    if [ -z "$collection_jar" ]; then
        curl -fsSL -o "$CACHE/collection-$ANDROIDX_COLLECTION_VERSION.jar.tmp" \
            "https://dl.google.com/dl/android/maven2/androidx/collection/collection/$ANDROIDX_COLLECTION_VERSION/collection-$ANDROIDX_COLLECTION_VERSION.jar"
        collection_jar="$CACHE/collection-$ANDROIDX_COLLECTION_VERSION.jar.tmp"
    fi
    rm -rf "$CACHE/lrucache-classes"
    mkdir -p "$CACHE/lrucache-classes/androidx/collection"
    unzip -p "$collection_jar" "androidx/collection/LruCache.class" \
        > "$CACHE/lrucache-classes/androidx/collection/LruCache.class"
    rm -f "$CACHE/collection-$ANDROIDX_COLLECTION_VERSION.jar.tmp"
    (cd "$CACHE/lrucache-classes" && jar --create --file "$ANDROIDX_COLLECTION_JAR" androidx)
fi

rm -rf "$OUT"
mkdir -p "$OUT/patch-classes" "$OUT/extension-classes" "$OUT/dex" "$OUT/bundle/extensions"

log "Compiling patch module"
java -cp "$KOTLIN_COMPILER:$KOTLIN_STDLIB:$KOTLIN_COROUTINES:$JETBRAINS_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -classpath "$MORPHE_JAR" \
    -jvm-target 17 \
    -no-reflect \
    -nowarn \
    -d "$OUT/patch-classes" \
    $(find "$ROOT/patches/src" -name '*.kt')

log "Compiling extension"
javac -nowarn -source 8 -target 8 \
    -bootclasspath "$ANDROID_JAR" \
    -classpath "$REQUERY_JAR:$ANDROIDX_SQLITE_JAR:$ANDROIDX_CANCEL_JAR:$ANDROIDX_COLLECTION_JAR" \
    -d "$OUT/extension-classes" \
    $(find "$ROOT/extension/src" -name '*.java')

log "Dexing extension"
"$BUILD_TOOLS/d8" \
    --lib "$ANDROID_JAR" \
    --min-api 24 \
    --output "$OUT/dex" \
    "$REQUERY_JAR" "$ANDROIDX_SQLITE_JAR" "$ANDROIDX_CANCEL_JAR" "$ANDROIDX_COLLECTION_JAR" \
    $(find "$OUT/extension-classes" -name '*.class')

cp "$OUT/dex/classes.dex" "$OUT/bundle/extensions/immich-media.mpe"
cp -r "$OUT/patch-classes/." "$OUT/bundle/"

# The patch injects this library into Immich so the bridge can open STRICT tables.
log "Bundling SQLite native library"
mkdir -p "$OUT/bundle/native/$NATIVE_ABI"
unzip -p "$REQUERY_AAR" "jni/$NATIVE_ABI/libsqlite3x.so" \
    > "$OUT/bundle/native/$NATIVE_ABI/libsqlite3x.so"

cat > "$OUT/MANIFEST.MF" <<EOF
Manifest-Version: 1.0
Created-By: immich-media-patches
Implementation-Title: immich-media-patches
Implementation-Version: $VERSION
EOF

log "Packaging bundle"
(cd "$OUT/bundle" && jar --create --file "$OUT/immich-media-patches.mpp" --manifest "$OUT/MANIFEST.MF" .)

log "Built $OUT/immich-media-patches.mpp (version $VERSION)"
unzip -l "$OUT/immich-media-patches.mpp" | tail -n +4 | head -20
