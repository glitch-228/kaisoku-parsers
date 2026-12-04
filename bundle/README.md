# Signed native parser repositories

This optional client format updates implementations of the APK's existing built-in sources. It does not replace Mihon, LNReader or JAR plugin repositories. Android8+ is required for native updates; the built-in parsers remain available on earlier supported versions. No signing key or hosted repository is supplied automatically.

Add an HTTPS `repository.json` link in Settings → Sources → Native parser updates. Review the full publisher fingerprint and explicitly trust the repository: its code has the app's permissions. Several repositories may be installed. Their visible order determines the winner for overlapping source IDs; non-overlapping sources combine. Enabling, disabling, removing and reprioritizing code takes effect after restarting Kaisoku. Source IDs, settings, library titles and chapter references stay unchanged.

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
