<div align="center">

<img src="assets/logo.svg" width="120" alt="EraPorter" />

# EraPorter

**Turn any era game into an Android APK — in one click.**

<sub>Side by side on one phone · no emulator · a frozen fork of eratw-pocket (batch packager + per-game profiles)</sub>

[简体中文](README.md) · **English** · [日本語](README_JA.md)

<p>
<a href="https://github.com/Poboking/EraPorter/releases/latest"><img alt="release" src="https://img.shields.io/github/v/release/Poboking/EraPorter?style=for-the-badge&label=release&labelColor=6E4BFF&color=1FD3E6"></a>
<a href="#ready-made-android-builds-for-players"><img alt="18 APKs" src="https://img.shields.io/badge/APKs-18-3B7DFF?style=for-the-badge"></a>
<a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-6E4BFF?style=for-the-badge"></a>
</p>

<p>
<img alt="Android 5.0+ / API 21" src="https://img.shields.io/badge/Android_5.0%2B-API_21-3DDC84?style=flat-square&logo=android&logoColor=white">
<a href="https://github.com/Poboking/Kotera"><img alt="engine: Kotera (MIT)" src="https://img.shields.io/badge/engine-Kotera_%C2%B7_MIT-8B5CF6?style=flat-square"></a>
<img alt="Kotlin 2.0.20" src="https://img.shields.io/badge/Kotlin-2.0.20-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
<img alt="Jetpack Compose" src="https://img.shields.io/badge/UI-Jetpack_Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white">
</p>

<p>
<img alt="Rust leg parity 8/18" src="https://img.shields.io/badge/Rust_parity-8%2F18-DEA584?style=flat-square&logo=rust&logoColor=black">
<img alt="gates 4/4 PASS" src="https://img.shields.io/badge/gates-4%2F4_PASS-brightgreen?style=flat-square">
<img alt="smoke 18/18 PASS" src="https://img.shields.io/badge/smoke-18%2F18_PASS-success?style=flat-square">
<img alt="last commit" src="https://img.shields.io/github/last-commit/Poboking/EraPorter?style=flat-square&color=8B5CF6">
</p>

<p>
<img alt="status: frozen" src="https://img.shields.io/badge/status-frozen-9CA3AF?style=flat-square">
<img alt="no emulator required" src="https://img.shields.io/badge/no_emulator-required-FF69B4?style=flat-square">
<img alt="no telemetry" src="https://img.shields.io/badge/telemetry-none-11A97A?style=flat-square">
<img alt="made with coffee + ERB" src="https://img.shields.io/badge/made_with-%E2%98%95_%2B_ERB-6F4E37?style=flat-square">
</p>

</div>

---

## Ready-made Android builds (for players)

**Latest release:** https://github.com/Poboking/EraPorter/releases/latest

18 era games, each with its **own package name** (they can be installed side by side). Every APK was individually smoke-tested on an emulator: installs, cold-starts, reaches actual gameplay, advances, no in-game script errors, no app-level FATAL.

> The full list (game, package, engine profile, size, version) and the compatibility matrix are maintained in [README.md](README.md) and kept in sync with `MANIFEST.tsv` (shipped in the release).

### Install

1. Allow "install unknown apps" and tap the APK. **minSdk 21 (Android 5.0+)**, ABI `arm64-v8a` / `armeabi-v7a`.
2. First launch unpacks bundled game data into app-private storage (10–60 s; longer for eraMegaten / eraOCG2 / eraSQC), then the game reaches its title screen.
3. All 18 packages coexist; a newer build with the same package name upgrades in place.

### Verify (optional)

- The release ships `MANIFEST.tsv` with per-package `sha256` / byte size / version / package name / engine profile.
- Signature is the release cert `CN=eratw-android-port` (`apksigner verify --print-certs`).

### Known limitations

- **eraMegaten**: five functions the original engine itself rejects (`ArgSubscriptOnlyConst`) are degraded to "calling throws" stubs per the allowlist; normal play does not reach them.
- All measurements come from an Android emulator (AVD `eratw_api34`, x86_64 + `libndk_translation`) plus desktop vmdbg; **real-device differences are not covered yet**.
- 8 of the 18 ports are compiled by this repo's own Rust compiler (only allowed when its artifacts are byte-identical to the Kotlin leg); players are unaffected — it only changes build speed.

---

## Repository Layout

| Path | Description |
|---|---|
| `app` | Compose shell + assembly + packaging; settings, input bar, overlays, error reporting, update UI |
| `platform` | Platform capabilities: asset unpacking / material import, save import-export, audio focus, fonts, settings storage (Android library) |
| `render-canvas` | Android custom View: hit regions and drawing, consuming Kotera's display list |
| `mod-host` | Mod host layer: ModStore, install & ordering, tri-lingual copy table, zip gate, diagnostics (pure JVM, consumed by `:platform` and `:app`) |
| `buildSrc` | Packaging-time tasks and pure helpers: asset staging, corpus patches, erbc freshness, ART profile conversion |
| `devtools/` | Release health checks, update manifest / delta tools, error-report triage, performance and on-device probes |
| `tools/apkpack/` | APK content self-check: manifest / shards / STORED / compression accounting |
| `tools/report-endpoint/` | Cloudflare Worker template for the error-report endpoint (placeholder domain and KV id) |
| `badges/` | Fallback snapshot for the player-count / active-today badges (the README reads the live Worker shields endpoint directly, so refreshes are only minutes behind; CI keeps these JSON files fresh so the two badge lines can be pointed back to raw.githubusercontent if the endpoint fails or moves) |
| `gradle/libs.versions.toml` | Single source for dependency coordinates and Android / Kotlin versions |

## Build

Requires JDK 17+ and the Android SDK (AGP 8.8.2). Run all commands from the
repository root.

**The engine repo must be checked out as a sibling** (Gradle composite build):

```
parent/
├── Kotera/   ← engine (core-vm / render / sqlite-adapter / mod-* / tools/erbcc)
└── eratw-pocket/  ← this repo
```

Everyday small package (no game data; the CI tier):

```bash
./gradlew :app:assembleDebug -PeratwSkipAssets
```

Install-and-play full package (requires a game root and erbc artifacts):

```bash
./gradlew :app:assembleDebug -PeratwRequireComplete=1
```

Unit tests:

```bash
./gradlew :app:testDebugUnitTest :platform:testDebugUnitTest
```

The CI-equivalent command is:

```bash
./gradlew --no-daemon \
  :app:assembleDebug -PeratwSkipAssets \
  :app:testDebugUnitTest :platform:testDebugUnitTest
```

This repo ships no game data; bundled assets, artifacts, and update channels are
configured through variables / properties:

| Source | Purpose |
|---|---|
| `ERATW_GAMEDIR` / `-PeratwGameRoot` | Game root (`ERB/`, `CSV/`, `resources/`, `sound/`, configs); unset produces an erbc-only small package |
| `ERATW_ERBC_DIR` / `-PeratwErbcDir` | erbcc output directory; defaults to probing `../Kotera/tools/erbcc/build/erbc-out/erbc.v1` |
| `-PeratwSkipAssets` | Skip asset bundling entirely (device already unpacked / CI) |
| `-PeratwRequireComplete` | Release gate: fail if any bundled category is missing or the artifact is stale |
| `-PeratwErbcChunkMb` | Split `program.erbc` into `program.partNNN.erbc` + a `program.parts` manifest |
| `-PeratwErbcCompress` | Allow DEFLATE for program entries (default STORED; see the package report) |
| `-PeratwAbi` | Target ABI allow-list (default `arm64-v8a,armeabi-v7a`) |
| `ERATW_REPORT_ENDPOINT` / `ERATW_REPORT_TOKEN` / `-PeratwReportEndpoint` | Error-report endpoint and token; the release script reads the environment, direct Gradle builds use `-PeratwReportEndpoint` / `-PeratwReportToken`, and `local.report.properties` also works |
| `ERATW_UPDATE_MIRRORS` / `-PeratwUpdateMirrors` | Update mirror base URLs; the public repo default is empty (auto-update disabled), so configure explicitly |
| `ERATW_KCORE_ROOT` | Where devtools locate the sibling engine checkout (default `../Kotera`) |

`local.report.properties` is gitignored; see
[local.report.properties.example](local.report.properties.example). Leaving it
unconfigured only disables the reporting chain — packaging is unaffected.

## Packaging & Toolchain

Releases go through a single entry point:

```bash
python devtools/pack_release.py            # full package + health checks
python devtools/pack_release.py --skip-assets
```

It reads back the actual strings and configuration inside the APK (report
endpoint / token / corpus integrity / manifest and shards / STORED accounting)
and exits non-zero on any mismatch.

| Tool | Purpose |
|---|---|
| `devtools/pack_release.py` | Single release entry point and package health checks |
| `devtools/emit_update.py` | Update manifests, signatures, and block deltas (`--selftest` runs offline) |
| `devtools/update_drill.py` | Update drills / mock mirrors / resume verification |
| `devtools/triage_reports.py` | Fetch and triage player error reports (token read only from local config) |
| `devtools/apk_truth.py` / `hawkeye.py` / `soak.py` | APK truth, performance, and soak probes |
| `devtools/corpus-patches/` | Corpus content patches (CB-xxx) and manifest trace |
| `tools/apkpack/inspect_apk.py` | Three-way reconciliation of manifest / parts / actual package |
| `tools/report-endpoint/` | Report worker template (fill in your own domain and KV id at deploy time) |

## Architecture & Design Decisions

**Zero knowledge of game semantics.** The shell never parses scripts and knows
nothing about built-in behavior; it consumes the engine's display lists and
callbacks only. Upstream semantic fixes therefore sync into this repo at zero
cost — there is no game logic to chase. If a fix seems to require touching the
engine, please file the issue on
[Kotera](https://github.com/Poboking/Kotera) instead of working around it
here — a workaround in the shell is usually the next bug.

**Display-list rendering boundary.** `render-canvas` paints Kotera's display
lists onto the Android Canvas; hit testing, scrolling, and input pre-fill all
come from the engine-side pure-JVM `render` model. Desktop preview and a real
device run the same layout computation — UI differences can only originate in
the adapter itself.

**Composite-build wiring + build-time version reconciliation.** Kotera is
wired in via `includeBuild`, so after dependency substitution the engine inside
the APK is always built from the sibling checkout; the engine-side
sqlite-adapter (platform wiring of the real SQLite engine) and the RT2 official
Mods (mod-family / mod-memory / mod-livingworld) enter the APK through the same
substitution. erbcc's version and compiler
source fingerprint are verified during the app build; drift fails the build.
There is no window where the engine is upgraded but the bytecode is not
rebuilt.

**Material import and Mod landing.** Resource-pack / Mod detection, safety
gates, placement, and trilingual reporting all happen in the shell; the engine
only sees the final `resources/`, `CSV/`, and `.erbc`. A material source name
and a download job's `label` are different semantics, and source gates stop
stale language labels from leaking into player-facing text.

**Observable updates and reporting.** The update channel exposes readable
states for checking / progress / failure retry / mirror fallback; error reports
have a local queue, pruning, throttling, and manual export. Both work only with
explicitly configured endpoints, and the public repo has them disabled by
default.

**Packaging self-checks.** `pack_release.py` and `tools/apkpack/inspect_apk.py`
read back the real artifact and reconcile it at packaging time. Silent failures
(reporting chain, stale erbc, missing assets, misaligned shards) are stopped
there instead of being discovered by players.

## Corpus & Copyright

This repo distributes no EraTW game data (scripts, images, audio, saves,
configs) — bring your own legally obtained copy. At packaging time they enter
the artifact via properties, never the repository.

## Status & Feedback

Under active development; some platform capabilities (audio-focus acceptance,
edge-device smoke) are not yet closed out. Issues and PRs are welcome. When
reporting a game-behavior problem, please include a comparison against the
original (Emuera / PC build) — it makes it much easier to tell whether the
shell or the engine is at fault.

## Acknowledgments

- The **Kotera contributors** — the authoritative definitions of game
  semantics live there; this repo is just one of its frontends.
- **MinorShift** and **妊）|дﾟ)の中の人**, authors of Emuera — the reference for
  game-behavior compatibility.
- **まだ名前は無い人**, and everyone who has written eraTW dialogues, events,
  data, and documentation. This repo does not include the game itself; its
  copyright and terms of use are governed by the files that accompany the
  original project.
- The era community's script authors, content creators, and tool maintainers.

These acknowledgments do not alter the copyright or license terms of any
third-party material.

## Feedback and contributing

Issues and pull requests follow the manual help guidelines in [CONTRIBUTING.md](CONTRIBUTING.md) (there is no automated triage or merge bot). Report security issues privately as described in [SECURITY.md](SECURITY.md).

## License

[GPL-3.0](LICENSE). Kotera is MIT-licensed (the combination is
compatible and lawful); see its
[NOTICE.md](https://github.com/Poboking/Kotera/NOTICE.md) for Emuera
attribution. Game data remains the property of its original authors — neither
repo includes or replaces it.