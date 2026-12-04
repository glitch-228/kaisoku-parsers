# Signed source updates

## V2 source and website compatibility feed

Kaisoku's V2 host can load native manga and text-novel implementations, including new source identities, from a signed catalogue. New sources appear disabled in the source catalogue. Downloaded code takes effect on the next app start; the bundled implementations remain available as fallback. Mihon, LNReader and JAR extensions retain their own repositories and APIs.

The official source and shared website-compatibility descriptors live under:

- `https://raw.githubusercontent.com/glitch-228/kaisoku-parsers/source-updates/v2/sources/repository.json`
- `https://raw.githubusercontent.com/glitch-228/kaisoku-parsers/source-updates/v2/protection/repository.json`

The app pins the official public key. Shared website-compatibility policy accepts only that publisher; custom trusted repositories can supply sources. Repository priority chooses overlapping sources, while non-overlapping catalogues combine. Settings, source IDs, title IDs and chapter references remain host-owned. A module is trusted executable code, not sandboxed site data.

Updates default to enabled and Wi-Fi only when the user has no saved choice. Checks share a six-hour cadence with installed extensions. Installations are staged and verified, active code is not replaced within a process, and rejected generations can recover the previous healthy version. An APK is still required when the shared SDK, runtime dependencies, Android capabilities or native libraries change. The V2 contract deliberately excludes source bodies and catalogue membership.

### Reviewed publication

`source-modules.yml` publishes only reviewed `parsers-v2-YYYYMMDD.N` tags whose commits are reachable from master. A normal push or pull request cannot publish a feed. Configure the repository's `SOURCE_MODULE_SIGNING_KEY` Actions secret with the private half of the reviewed `api/source-publisher-v2.json` pin; keep the private key outside source control. The initial host acceptance record must contain executed Android new-ID, restart, rollback, protection and extension-isolation checks for this exact SDK contract.

For a local rehearsal:

```sh
./gradlew test checkNativeParserApi checkNativeModuleApi prepareModuleProbe \
    nativeSourceModuleBundle nativeProtectionModuleBundle \
    -PmoduleKeyFile=/private/source-publisher.pem \
    -PmoduleVersion=2026120501 -PmoduleReleaseTag=parsers-v2-20261205.1
python3 -m unittest discover -s bundle -p 'test_*.py' -v
python3 bundle/android_check.py --sdk "$ANDROID_HOME" --out build/androidAcceptance --serial emulator-5588
python3 bundle/publish_source_feed.py --tag parsers-v2-20261205.1 \
    --key /private/source-publisher.pem --acceptance build/androidAcceptance/acceptance.json --dry-run
```

The Android check requires an explicitly selected disposable emulator. Publishing requires the checked-out reviewed tag, matching packaged provenance, unchanged archive hashes and exact Android-checked manifests. Release assets are immutable and published without changing the latest release. Both feed pointers advance together only after their strict-HTTPS archive hashes are verified. No forced branch updates or automatic key rotation are used.

V2 uses the reviewed parent ABI in `api/source-module-v2.txt` and capability record. Module-private parser/context/enum copies map all returned models and request tags back to canonical host identities. Models, configuration, SDK types, extension APIs and runtime dependencies stay parent-owned. Namespace checks are not a security sandbox. Android8+ is required for native DEX delivery; ordinary extension checks continue on older supported Android versions.

## Legacy V1 repositories

The optional legacy format updates implementations of source IDs already present in an APK. Existing manually trusted repositories remain supported independently of the official V2 feed. Add an HTTPS repository descriptor in Sources settings and review its signing fingerprint and code trust. Repository and priority changes apply after restarting Kaisoku.

## Publisher build

1. Keep the signing key outside the checkout and back it up securely. Generate a publisher key once: `python3 bundle/native_parsers.py keygen --key /private/path/parser-publisher.pem`. Obtain the fingerprint through a trusted separate channel when verifying a publisher.
2. Compile/check the parser API: `./gradlew checkNativeParserApi`. The reviewed host declarations are in `api/native-parser-v1.txt`. A changed host contract or new source ID requires a matching APK; never bypass the gate to distribute incompatible updates.
3. Build using `./gradlew nativeParserBundle -PnativeParserKeyFile=/private/path/parser-publisher.pem -PnativeParserRepository=publisher-id -PnativeParserVersion=1 -PnativeParserManifestUrl=https://example.org/manifest.json -PnativeParserArchiveUrl=https://example.org/parsers-1.zip`. Optionally limit coverage with `-PnativeParserSources=MANGADEX,WEBTOONS`.
4. Inspect the output under `build/nativeParsers/`. Host the immutable archive and signed manifest through strict HTTPS, then publish its repository descriptor. Publishing and key distribution are separate operator actions; this build tool never uploads anything.

Use a strictly increasing positive integer version per publisher/host contract. Reusing a version with different content or returning an older version is rejected. Removing and readding the same publisher does not clear replay protection. Key replacement requires explicit removal and a new trust decision. A descriptor link alone never authorizes executable code.

## Format and limits

The descriptor contains `format:1`, a stable `id`, a display `title`, HTTPS `manifest` URL and a base64 X.509 RSA public `key` (3072–4096bits). The signed manifest contains base64 `payload` and `signature`. Signature verification is fixed to SHA256withRSA over the exact payload bytes; no server-selected algorithm is accepted. The JSON payload includes repository ID, host contract, version, archive URL/size/SHA256, provided source IDs and each DEX file's name/size/SHA256.

Archives contain only sequential `classes.dex`, `classes2.dex`, etc.; no host model/enum/interface replacement. Namespace ownership checks are structural defenses, not a sandbox. The publisher is trusted to execute app code. The builder rejects unsupported Android platform calls before D8. This native-update host contract requires minSDK26 and preserved parent interface/default bridges; it retains the existing public Kotlin binary API. The separate desugared-host checker remains available for older contracts. It includes no host dependency jars in the update.

Limits:8repositories,8DEX files,16MiB compressed archive,32MiB expanded code,512KiB signed envelope. Files are staged, verified and made read-only privately. Installation cannot switch a running request. Corrupt/evicted caches retain trust and replay records and can be repaired. Repeated interrupted startup or a confirmed load/linkage failure quarantines that version, restoring built-in implementations. No automatic retry of a parser HTTP request is introduced.

Checks run every6hours, Wi-Fi only by default. Manual checks are coalesced and throttled. This transport has strict platform TLS, no source cookies/interceptors, no browser/CAPTCHA handling and no connection retry. Trust, counters and code caches remain device-local and are not included in library backup/sync.
