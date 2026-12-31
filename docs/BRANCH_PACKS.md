# Appdar regional starter packs (1.200)

One application ID, one APK, four optional compressed assets. Country selection remains
automatic or manual in Settings. UK includes Ireland in Appdar's existing bounding box;
US, Australia and New Zealand have separate packs. Only the selected pack is imported
into Room and no personal location is sent to generate these files.

## Build a preloaded APK

From the repository root:

```sh
python3 scripts/build_branch_packs.py --list
python3 scripts/build_branch_packs.py
./gradlew :app:assembleDebug
```

The generator queries the existing Appdar brand mappings and bounding boxes via
OpenStreetMap Overpass, in small groups, with pauses and two mirrors. It writes
`data/src/main/assets/branch-packs/{UK,US,AU,NZ}.json.gz` atomically after all groups
succeed. You can generate a subset with `--regions UK`, but one APK can contain all
four. The APK produced without assets works as before: it downloads the missing region
on first use. Do not ship mock/test coordinates as real data.

Once the workflow is merged into the default branch, GitHub Actions → **Android build
and regional packs** → **Run workflow** → enable preload builds a debug APK and
publishes the separate OSM packs as artifacts. Use the existing signing configuration for
an upgrade-compatible release; a CI debug APK cannot replace an app signed with another key.

## Updates

The pack's generation date is used as the existing 30-day cache timestamp. On the first
app refresh after expiry, Appdar continues using the local regional data while it downloads
a replacement in the background. A failed or incomplete download does not delete existing
locations. The app does not promise an exact clock-time update while Android restricts
background activity. The force-refresh button marks the data stale rather than destroying it.
The widget never performs bulk downloads.

Map data © OpenStreetMap contributors, available under the
[Open Database Licence (ODbL) 1.0](https://www.openstreetmap.org/copyright).
Distribute the source packs and attribution alongside builds containing these packs,
and comply with ODbL share-alike obligations. The app retains its attribution in Settings.

## Regression checklist (physical Pixel / GrapheneOS)

- Install over 1.190 using the same signing key; check saved profiles, settings and Room data.
- Test with sandboxed Google Play enabled and disabled. Allow the app's location permission.
- Place each widget size, lock/unlock repeatedly and check that previous results remain visible if a GPS fix is unavailable.
- Test airplane mode, then reconnect; opening the dashboard must recover without a manual refresh.
- Grant location permission from Settings and return to the app; check automatic refresh.
- Fresh install with UK pack, enable location and disable network: check local branch results.
- Select another region and test a matching location; returning to UK must reuse its existing cache.
- Force-refresh while offline: verify existing locations survive. Reconnect and confirm refresh completes.
- On API 36 and newer, resize widgets, verify click targets and check logcat for remote-view memory and foreground-service exceptions.

Local automated pack generation tests: `python3 -m unittest discover -s scripts -p test_branch_packs.py -v`.
Full Android compilation and the physical-device checks are required before production release.

## Server release build notes

- The eight Android library modules declare `consumer-rules.pro`. Their checked-in, comment-only files intentionally contain no custom rules and allow the release merge tasks to run.
- The app accepts either `{UK,US,AU,NZ}.json.gz` (preferred) or uncompressed `.json` with exactly the same validated pack schema: region, brandDbVersion, generatedAt (epoch milliseconds), and branches (brand/latitude/longitude arrays). A legacy/different JSON structure still needs conversion.
- Keep release keystores and their credentials on the signing server. GitHub's debug build uses API 36; the server's API 37 setup can be used after reviewing its Gradle changes. A locally signed APK must have a matching certificate to update an installed app; Play App Signing may use a different distribution certificate from the upload key.
- The current PR uses a generated GitHub Actions snapshot for testing; its artifacts expire after their retention period. Rebuild or retrieve current packs before the production release rather than relying on that temporary run.
