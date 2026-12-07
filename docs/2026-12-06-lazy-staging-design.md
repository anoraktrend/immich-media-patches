# Lazy staging — stop downloading originals for browsed rows

Date: 2026-12-06
Status: proposed

## Intent and why

The provider stages (fully downloads) an original every time a host queries a
single item's `_data` column. Tumblr's grid row binding triggers that for every
visible row, so browsing the gallery downloads dozens of multi-megabyte files
in the background that are never used. Posting needs at most a few files.

## Goals

- Browsing the gallery downloads nothing.
- Posting stages exactly the items being posted, at upload time.
- Image and video sends keep working in Tumblr and Discord (no regression to
  the verified flows).

## Non-goals

- No change to the video attach latency beyond this (the original is still
  downloaded once before transcoding; that is network-bound).
- No bridge contract changes, no ranged/parallel downloads.

## Anti-goals

- Breaking Tumblr's upload with "Cannot access the file", or either host's
  send path.

## Approach (chosen: A — stage on demand at the upload seam)

1. **Spike first (instrumented build):** the provider logs the caller stack
   when it stages on a single-item `_data` query. Browse the Tumblr grid and
   post once; the stacks confirm which code storms the grid and that
   `foc.b(Context, Uri): File` is Tumblr's only real-path consumer at upload
   time (RE notes say it has 3 referrers: `e1o`, `f0b`, `foc`).
2. **Provider:** single-item `_data` queries return the item's content URI —
   the same value collection queries already return — instead of staging.
   Row binding stops downloading.
3. **Tumblr patch:** hook `foc.b` so that one of our content URIs is staged
   synchronously (`ImmichStage.localPath`) and returned as a real file;
   everything else runs stock. Upload time is the only place staging happens.
4. **Discord:** no code change expected — its send path streams through
   ContentResolver. Verified by test.
5. **Fallback:** if the spike shows other real-path consumers, hook them the
   same way; as a last resort, keep staging behind a size cap (approach B).

## Verification

- Tumblr: scroll the grid — provider log shows no `staged=` downloads; post an
  image and a video — exactly those items stage at upload; both posts succeed.
- Discord: send an image and a video — both work as in 2.1.1.
- Immich probe unchanged (`PROBE OK`).

## Left to the builder

- Exact smali for the `foc.b` hook (guard on our authority, defer to stock
  otherwise), its injection site, and log wording.
