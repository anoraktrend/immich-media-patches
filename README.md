# Immich media picker patches (Morphe)

Morphe patches that make an app's built-in photo picker browse an
[Immich](https://immich.app) server instead of local `MediaStore` content. Nothing is
synced to the device: the picker lists the Immich timeline and uploads the originals.

Verified end to end on Android 13 and Android 16 (arm64), including the recommended
base flow (original APKM + the host's community patch set + these patches):

| App | Picker | Preview | Send |
| --- | --- | --- | --- |
| `com.discord` 351.11 - Stable | Immich library | thumbnails (~13 KB/cell) | messages — photos and videos, full-resolution original |
| `com.tumblr` 47.0.0.108 | Immich library | renders in composer | photo posts, video posts, messenger images |

Videos need their own seams because each host's upload pipeline reaches the asset
without passing through the hooks that images use: Discord's video path reads
duration/dimensions and transcodes straight from the attachment URI
(`MediaResolver.handleVideoMetadata` / `handleVideo`), and Tumblr builds video item URIs
onto the MediaStore video collection at several call sites that never call
`GalleryMedia.d()`. Both are covered since 2.1.1; since 2.2.0 the original is staged
once, at upload time, and browsing the gallery downloads nothing (a large video still
takes as long as its single download; parallel ranged downloads through the bridge are
a possible follow-up).

## Releases

The [latest release](https://github.com/anoraktrend/immich-media-patches/releases)
carries `patches-<version>.mpp` (Discord 351.11, Tumblr 47.0.0.108). Download it and
patch, or point Morphe at this repository and it fetches the newest release itself:

```bash
java -jar morphe-desktop-*.jar patch \
  -p patches-<version>.mpp \
  -e "Immich photo picker" \
  -o out/app.apk \
  app.apkm
```

### Base patch sets

The verified hosts are normally patched on top of their community base sets, from the
**original APKM** in one Morphe run:

| Host | Base | Bundle |
| --- | --- | --- |
| Discord 351.11 - Stable | [Venus Patches](https://github.com/VenusIsJaded/Venus-Patches) 1.21.1 | `patches-1.21.1.mpp` |
| Tumblr 47.0.0.108 | [HushTumblr](https://github.com/SysAdminDoc/HushTumblr) 0.0.11 | `patches-0.0.11.mpp` |

Our compatibility entries mirror those bases (`APKM`, the bundle version code, and
Tumblr's genuine signer), so Morphe accepts the same stock bundle for both patch sets.
Select the base's default patches plus **Immich photo picker**:

```bash
java -jar morphe-desktop-2.2.0-all.jar patch \
  -p patches-1.21.1.mpp \
  -p patches-<version>.mpp -e "Immich photo picker" \
  -o out/discord.apk \
  discord-351.11.apkm
```

HushTumblr 0.0.11 needs Morphe 2.2.0 or newer (its patches use the newer patcher API);
these patches on their own still load on Morphe 1.15.0.

By default the patched apps take their configuration from the **Immich app** on the
device (bridge mode): patch the official Immich 3.4.2 APK with **Immich photo bridge**
too. The patch adds the signature-guarded provider in place and carries its own SQLite
engine, so the Immich app is still the only component that talks to the server. To bake a
server URL and API key into the picker APK instead, pass the `immichBaseUrl` /
`immichApiKey` options — both are optional since v2, see Configuration.

## The Immich app (bridge mode)

The bridge is not a separate app and does not need a custom Immich build. Patch the
official Immich 3.4.2 APK (`app.alextran.immich`, versionCode `3042299`) from
[GitHub releases](https://github.com/immich-app/immich/releases/tag/v3.4.2):

```bash
java -jar morphe-desktop-2.6.3-all.jar patch \
  -p patches-<version>.mpp -e "Immich photo bridge" \
  -o out/immich.apk \
  immich-3.4.2-arm64-v8a.apk
```

The patch injects the provider and the SQLite 3.49 engine the Immich timeline needs.
Immich's drift schema creates `STRICT` tables, which Android 13's framework SQLite
(3.32) cannot even parse — the framework marks the database corrupt. The `.mpp` carries
`libsqlite3x.so` and adds it to the APK stored uncompressed and page-aligned; Requery's
Java classes ship in the patch extension. No pre-processed Immich base is required.

Morphe re-signs Immich and the pickers with the same per-install key, so the
`signature` bridge permission is granted automatically. Sign in to Immich as usual; the
pickers then list the app's own timeline (server + not-yet-backed-up local assets).

## How it works

Each patched app gets a private, read-only `ContentProvider`:

| URI | Serves |
| --- | --- |
| `content://<pkg>.immich.media/thumb` | grid listing (images + videos, newest first) |
| `content://<pkg>.immich.media/thumb/<id>` | preview thumbnail (`/thumbnail?size=thumbnail`) |
| `content://<pkg>.immich.media/media/<id>` | original asset (`/original`), used for uploads |
| `content://<pkg>.immich.media/image`, `/video` | type filtered listings |

Numeric ids handed to the app are synthetic and persisted in a small SQLite database
(`immich_media.db`) so drafts that store content URIs keep working across restarts.

Two behaviours matter beyond plain streaming:

- **Size.** Immich's search API reports no file size, but both apps validate media by
  `_size`. Single-item queries resolve it with a `HEAD` on `/original` and cache it.
- **Staging.** Both apps eventually resolve media through Fresco's
  `UriUtil.getRealPathFromUri`, which reads the `_data` column and wraps the result in
  `new File(...)`. Single-item queries that ask for `_data` therefore download the
  original into `cache/immich/staged/<uuid>-<filename>` and return that real path.
  Staged files older than six hours are swept at provider start.

In **direct** mode the server URL and API key are baked in at patch time: they are
written into the patched `AndroidManifest.xml` as `<meta-data>` and read back by the
provider. In **bridge** mode (the default) nothing is baked in; the Immich app supplies
the server and session at runtime.

## Layout

```
build.sh                     builds build/immich-media-patches.mpp
build-immich.sh              legacy: built the retired from-source Immich fork
tools/bridge-probe/          tiny APK exercising the v2 bridge (trusted + untrusted builds)
patches/src/main/kotlin/     Morphe patch module (Kotlin)
extension/src/main/java/     runtime injected into the APK (Java, dexed to extensions/*.mpe)
docs/new-patches.md          adding support for another app
```

`build.sh` needs the Morphe desktop jar, an `android.jar` and Android build-tools
(`d8`). Override with `MORPHE_JAR`, `ANDROID_JAR` and `BUILD_TOOLS`.

```bash
./build.sh                  # -> build/immich-media-patches.mpp
./patch.sh discord <apk>    # options come from the gitignored .env
```

## Configuration

Create a gitignored `.env` next to this file (see `.env.example`) or pass the options
directly:

```bash
java -jar morphe-desktop-*.jar patch \
  -p build/immich-media-patches.mpp \
  -e "Immich photo picker" \
  -O immichBaseUrl=https://immich.example.com \
  -O immichApiKey=xxxxxxxxxxxxxxxxxxxxxxx \
  -o out/app.apk \
  app.apk
```

Both options are optional since v2: leave them empty and the patched app takes its
configuration from the Immich app on the device (bridge mode, nothing baked in); set
them to keep a fallback for devices without it (direct mode, the v1 behaviour). The
API key is never stored in this repository.

## Host apps

| App | Seams patched |
| --- | --- |
| `com.discord` 351.11 | `ContentResolverMedia$Companion.queryMedia` (collection URI), `MediaResolver.resolveToUri$media_release` (preview URI → original before upload), provider + split requirement removal |
| `com.tumblr` 47.0.0.108 | `PostGalleryFragment.A5()` (collection URI), `plc.j` / `plc$a.g` (grid thumbnails), `plc.o` / `v6` (`File.exists()` row filter), `GalleryMedia.<init>` and `.d()`, `ImageData$a.b(J)` (post payload URI), `BitmapFactory.decodeFile` across `com/tumblr/**`, provider + split requirement removal |

Use the **original APKM** (the same bundle the base patch set targets); Morphe merges
the splits while patching. If you assemble a merged APK yourself, it works too, but the
declared compatibility is the stock bundle — the supported input is the APKM. Both
host manifests carry `requiredSplitTypes`; the patch removes it so the merged output
installs as one APK.

Extending the set to another app — including hosts you cannot test yourself — is a
documented workflow: [`docs/new-patches.md`](docs/new-patches.md).

## Traps worth keeping

Both apps are hostile to `content://` media in ways that only show up at runtime.
Every row below cost a debugging cycle:

| Where | Behaviour | What the patch does |
| --- | --- | --- |
| `ContentResolver.openFileDescriptor` callers | Throws `FileNotFoundException: Not a whole file` when the provider's `AssetFileDescriptor` declares a length — it cannot tell a whole file from a slice | Always return `UNKNOWN_LENGTH`; size comes from the fd's stat size |
| `UriUtil.getRealPathFromUri` (Fresco, both apps) | Reads `_data` and wraps it in `new File(...)`; a content URI can never be uploaded | Serve a real staged path for single-item `_data` queries |
| Tumblr `sld.g` | Checks `File(_data).exists()`; when false it correctly falls back to `ContentResolver.openInputStream` | Do **not** force `exists()` true here, or it takes the `FileInputStream` path instead |
| Tumblr `plc.o`, `v6`, `E5` | Drop every row whose `_data` "file" does not exist | Redirect `File.exists()` in the gallery converters only |
| Tumblr `GalleryMedia.<init>` | Rewrites its `_data` argument to `"file://" + Uri.parse(data).getPath()`, destroying provider URIs | Keep `content://` values verbatim |
| Tumblr `ImageData$a.b(J)` | Builds post attachment URIs by **string concatenation** off `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` | Return the provider URI for our ids |
| Tumblr `postform.helpers.a.e`, `plc.o`, `v6`, Kanvas, GIF encoder | Call `BitmapFactory.decodeFile(_data)` when an item reports no dimensions; fatal for content URIs and non-raster formats like SVG | Redirect every `decodeFile` in `com/tumblr/**` to a hook that decodes the staged file or the stream |
| Any provider cursor | `MatrixCursor` getters are hard casts, so `getInt()` on a `Long` column throws `ClassCastException` | Return a `CoercingCursor` with window-style numeric coercion |
| Any provider URI string | `java.io.File` collapses `content://` to `content:/`, so scheme checks on a `File` path must match `"content:"`, not `"content://"` | Always match the scheme only |
| Tumblr upload queue | `PostTaskWorker` reports WorkManager `SUCCESS` even when the post failed | Judge success by the post landing, never by the worker result |
| Immich metadata | `originalMimeType` does not always match the stored bytes (a PNG uploaded as `.jpg`) | Sniff cached originals and report the detected type |
| Immich thumbnails | `/thumbnail` returns WebP regardless of the source format | Report `image/webp` for preview URIs so image loaders pick the right decoder |

## Debugging

The extension traces to `ImmichMedia` in logcat **and** to
`files/immich-debug.log` inside the app (some ROMs keep log buffers too small to
trust). Every query, open, staged path, `exists()` decision and `getType` result is
recorded there, and both apps' own error loggers are routed into the same file for the
packages that matter. That trace is what isolated every trap above.

## Notes

* `MediaStore` queries are replaced wholesale; the app never sees local media while the
  Immich backend is reachable. Listing pages are cached for two minutes.
* Thumbnails and originals are cached under the app's `cache/immich/` directory.
* Downloads happen off the main thread even when the caller is a UI component.
* Releases are cut from `build/immich-media-patches.mpp` (`VERSION=x.y.z ./build.sh`)
  and published as `patches-<version>.mpp`; Morphe can fetch them from this repository.

## The bridge

The bridge ships in two halves from the same bundle. Immich gets the provider and its
SQLite engine from **Immich photo bridge**; the pickers get a thin local provider from
**Immich photo picker** that proxies rows and stages `_data` paths. The full design,
verified SQL and security model are in [`docs/v2-orchestrator.md`](docs/v2-orchestrator.md).

**Status (2026-12-05):** verified end to end on the official Immich 3.4.2 APK patched
in place, with no pre-modified base and no `.env`. The probe reports the live server,
20 timeline rows, and byte-identical thumb/original streams; Discord and Tumblr list the
Immich library, render thumbnails and send full-resolution originals. The earlier
from-source fork has been retired.

## License

Released into the public domain under [The Unlicense](LICENSE) — do whatever you
like with it, with no warranty.
