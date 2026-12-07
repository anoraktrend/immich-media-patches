# Lazy Staging Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Browsing the gallery downloads zero originals; posting stages exactly the posted items at upload time.

**Architecture:** The provider stops staging on single-item `_data` queries (they return the item's content URI, as collection queries already do). Tumblr's single URI→File upload function (`foc.b`) gets a hook that stages synchronously for our URIs. Discord's send path already streams, so it needs no change — verified by test.

**Tech Stack:** Java extension (dexed into hosts), Kotlin Morphe patch module (smali injection), build.sh (kotlinc/javac + d8 + Morphe patcher 2.6.3), adb device verification.

**Spec:** `docs/2026-12-06-lazy-staging-design.md`

## Global Constraints

- Morphe jar: `/home/lucy/morphe/morphe-desktop-2.6.3-all.jar`; build with `MORPHE_JAR=… VERSION=<ver> ./build.sh` from the repo root.
- Preserve authority strings `app.impich.bridge` / `app.impich.permission.BRIDGE` and picker provider authorities `com.{discord,tumblr}.immich.media`.
- Extension stays plain Java, no host-app class dependencies; smali hooks referenced from `ImmichHooks` keep stable signatures.
- Tumblr base `hush-0.0.11.mpp`, Discord base `venus-1.21.1.mpp`, hosts from `/home/lucy/media/Android/apk-re/apks/`.
- Device: wake before tests; screen off after. `adb` may drop — recheck `adb devices` before device steps.
- Wake/log-filter commands: provider logs to tag `ImmichMedia`.

## Review Focus

- **Tumblr upload with a not-yet-staged file:** `foc.b` must stage synchronously before returning a File; a deferred/async stage fails the post with "Cannot access the file". Pinned by Task 3's post test.
- **Foreign and local rows:** rows MediaStore issued (ids like `1000006827`) and local Immich rows (`l/…`) must keep stock behaviour in `foc.b` and the provider. Pinned by Task 3's post of a local/foreign item.
- **Discord send paths:** if any Discord consumer reads `_data` as a real path, sends must not fail with FileNotFoundException. Pinned by Task 4's image+video send test.
- **Staging reuse:** posting the same item twice must not re-download (`ImmichBridge.copyToFile`/`ImmichNet.fetch` skip-if-exists). Pinned by Task 3's repeat-post log check.
- **Grid rendering without staging:** thumbs still load after `_data` stops staging (thumb/ endpoint path). Pinned by Task 2's browse check.

---

### Task 1: Spike — log staging caller stacks

**Files:**
- Modify: `extension/src/main/java/dev/immich/media/ImmichMediaProvider.java` (single-item `_data` staging block in `buildCursor`)

**Interfaces:**
- Consumes: existing `ImmichLog.d(String)`.
- Produces: logcat lines `staging caller` with a stack trace; findings recorded in this plan file under Task 1 (who binds rows, who uploads).

- [ ] **Step 1: Add the stack log**

In `buildCursor`, inside `if (contains(columns, "_data"))` before `ImmichStage.stage`, add:
`ImmichLog.d("staging caller for " + id + ":\n" + android.util.Log.getStackTraceString(new Throwable("staging")));`

- [ ] **Step 2: Build and install the spike**

`MORPHE_JAR=… VERSION=2.1.2-dev ./build.sh`; patch Tumblr (`hush-0.0.11.mpp` + bundle, `-e "Immich photo picker"`); `adb install -r`.

- [ ] **Step 3: Browse and post on device**

Clear logcat, open Tumblr's gallery, scroll ~2 screens, then post one image. Pull `adb logcat -d | grep -A 12 "staging caller"`.

- [ ] **Step 4: Record findings**

List the distinct caller classes/methods for row binding and for the upload. If any consumer other than `foc.b` resolves real paths at upload time, add it to Task 3's hook list. Commit: `git commit -m "spike: log staging callers"` (log text goes in the commit message body).

### Task 2: Provider — `_data` stops staging

**Files:**
- Modify: `extension/src/main/java/dev/immich/media/ImmichMediaProvider.java` (`buildCursor` single-item branch, the `contains(columns, "_data")` block)

**Interfaces:**
- Consumes: `ImmichStage.localPath(Context, String)` (unchanged, still used by `ImmichHooks.decodeFile` and Task 3's hook).
- Produces: single-item `_data` value = `"content://" + config.authority + "/media/" + id` (identical to `value("_data", …)`); the `staged` local and `ImmichStage.stage` call are removed from `buildCursor`. Size resolution (`client.size`) stays.

- [ ] **Step 1: Remove the staging call**

Delete the `File file = ImmichStage.stage(…)` block; drop the `staged` parameter plumbing (`row(columns, asset, id, staged)` → `row(columns, asset, id, null)`); update the `item …` log line to drop ` staged=` (there is no staging at query time any more); update the comment to say `_data` is the item URI and staging happens in `ImmichHooks` at upload/decode time.

- [ ] **Step 2: Build, patch Tumblr, install**

Same commands as Task 1 Step 2.

- [ ] **Step 3: Verify browsing downloads nothing**

Wake device, clear logcat, scroll the Tumblr gallery ~2 screens. `adb logcat -d | grep -c "staged="` → **0**; grid thumbnails still render (`ImmichMedia: open …/thumb/… preview=true` lines present).

- [ ] **Step 4: Commit**

`git commit -am "provider: _data returns the item URI; staging moves to upload time"`

### Task 3: Tumblr — stage on demand in `foc.b`

**Files:**
- Modify: `extension/src/main/java/dev/immich/media/ImmichHooks.java` (add `stageOriginal`)
- Modify: `patches/src/main/kotlin/dev/immich/patches/Patches.kt` (Tumblr `execute` block: inject into `foc.b`)

**Interfaces:**
- Consumes: `ImmichStage.localPath(Context, String): String` (stages synchronously, returns absolute path or null), `ImmichConfig.peek()`, `isImmichId(Context, long)`.
- Produces: `public static java.io.File stageOriginal(android.net.Uri uri)` — returns the staged File for our `content://<authority>/media/<id>` URIs, null otherwise; smali injection site `Lfoc;->b(Landroid/content/Context;Landroid/net/Uri;)Ljava/io/File;` (static, confirmed in jadx: `public static final File b(Context context, Uri uri)`).

- [ ] **Step 1: Add `ImmichHooks.stageOriginal(Uri): File`**

Body: null/foreign checks via `ImmichConfig.peek()` + authority + `isImmichId`; for ours: `String path = ImmichStage.localPath(config.context(), uri.toString()); return path == null ? null : new File(path);` plus an `ImmichLog.d("stageOriginal(...) -> …")` line.

- [ ] **Step 2: Inject into `foc.b` in the Tumblr patch**

Use `injectImmichShortcut(hook = "stageOriginal", descriptor = "(Landroid/net/Uri;)Ljava/io/File;", arguments = <Uri register via parameterRegister(1)>, prefix = null)` on the method found by `mutableClassDefBy("Lfoc;").methods.first { it.name == "b" && it.parameterTypes == listOf("Landroid/content/Context;", "Landroid/net/Uri;") }`.

- [ ] **Step 3: Build, patch Tumblr, install**

Same commands as Task 1 Step 2.

- [ ] **Step 4: Verify uploads stage and succeed**

User posts an image and a video. Expected: `ImmichMedia: stageOriginal(content://com.tumblr.immich.media/media/<id>)` exactly once per posted item immediately before upload; both posts succeed; `staged=` lines exist only for posted items.

- [ ] **Step 5: Verify foreign/local and repeat behaviour**

Post one item twice (second post must log no re-download, `copyToFile` skip); confirm a post of a local/foreign MediaStore row still works (hook defers to stock). Screen off after tests.

- [ ] **Step 6: Commit**

`git commit -am "tumblr: stage originals at upload time (foc.b seam)"`

### Task 4: Discord — verify streaming path needs no staging

**Files:** none expected.

**Interfaces:**
- Consumes: Task 2's provider change.

- [ ] **Step 1: Patch and install Discord**

`venus-1.21.1.mpp` + bundle, `-e "Immich photo picker"`, `adb install -r`.

- [ ] **Step 2: Verify sends**

Wake device; user sends one image and one video in Discord. Expected: both succeed; logcat shows `open …/media/<id> preview=false` streams and `resolved size` lines; no send errors.

- [ ] **Step 3: Contingency**

If a Discord send fails on a real-path read, identify the consumer from its stack (logcat `applog`/`ImmichMedia`), hook it like Task 3, and repeat. Otherwise no commit (nothing changed).

### Task 5: Release 2.2.0

**Files:**
- Modify: `README.md` (staging behaviour + verification table note), `docs/v2-orchestrator.md` (staging section), this plan's Task 1 findings folded into docs if still relevant.

- [ ] **Step 1: Update docs**

README: under the video note, replace "staged in full before upload" wording with "staged at upload time; browsing downloads nothing". Keep the latency note (one download at upload).

- [ ] **Step 2: Build release and sanity-patch Immich**

`MORPHE_JAR=… VERSION=2.2.0 ./build.sh`; patch stock Immich with the release `.mpp`; expect `libsqlite3x.so` Stored + `zipalign -c -p 4` clean.

- [ ] **Step 3: Commit, tag, release**

Commit `git commit -m "release v2.2.0: lazy staging"`, tag `v2.2.0`, push, `gh release create v2.2.0 patches-2.2.0.mpp` with notes (browsing downloads nothing; staging at upload; pickers must be re-patched).

- [ ] **Step 4: Memory checkpoint**

`memory_checkpoint` slug `lazy-staging`, summarising outcome and the spike findings.
