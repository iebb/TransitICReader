# Trip Reader / 读卡识途 station data

CardBal's China station catalog includes the
[Trip Reader public dataset](https://github.com/domosekai/tripreader-data)
and separately attributed format and mapping evidence from
`tripreader-1.7.17-cn.apk`, available from the author's
[download directory](https://support.domosekai.com/download/).
The authoritative app data comes from the
[pinned CSV catalog](station-assets.md).

See [Shanghai dual-application decoding](../decoding/shanghai.md) for
application selection, balances and history reconciliation.

## T-Union bus route names in History

For a bus boarding, exit or trip with no matched station or terminal, History
can show the city and **Route** instead of an unresolved stop. Only a 48-byte
T-Union `1E` event (type `03`, `04`, `02` or `06`, subtype `02`) qualifies. The
key is the city (bytes 32–33) and the first four hex characters of the line/stop
field (bytes 10–11), not a terminal or the number printed on a bus. For example,
Taiyuan `0012` means route `13`. A uniquely linked payment can show the ride's
label; an unpaired debit cannot. Labels never identify a stop, change a saved
ride, or supply an endpoint to a map, station report or export.

The original `bus-tu.csv` files for [Shanghai](https://github.com/domosekai/tripreader-data/tree/c5584d6b8d9a39d7162b7b9781134be52db66186/Shanghai)
and [Taiyuan](https://github.com/domosekai/tripreader-data/tree/c5584d6b8d9a39d7162b7b9781134be52db66186/Shanxi/Taiyuan)
are by Domosekai Limited and Trip Reader data contributors, licensed under
[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). From the local
`data/maintenance/tunion_tripreader_source.json` snapshot, the two apps share
one sorted UTF-8 table of city, code and original name. It keeps the `公交`
rows with no stations, omitting Shanghai's compound `1663`, `3455` and `4131`
labels and all Dalian operator data. Shanghai has 337 codes and Taiyuan 172,
representing 500 distinct city/name pairs, **not** stops or live schedules.

Regenerate offline with `python3 -m tools.maintenance.stations.tunion_bus_routes`.
Review any source, coverage or checksum change before updating the pinned table.
The station database and its import are separate.

## Station and terminal mappings

The maintenance source includes these short-form and supplement mappings:

| City | Mappings | Source |
| --- | ---: | --- |
| Ningbo | 79 short-form station codes | Published `Zhejiang/Ningbo/metro-tu.csv` |
| Xiamen | 45 BRT stop codes | Published `Fujian/Xiamen/brt-tu.csv`, also present in the APK |
| Taizhou | 3 rail station codes | APK rail table: 仙居南 `34503113`, 临海南 `34503116`, 台州西 `34503119` |

Seventy-eight Ningbo aliases inherit the existing coordinates only where city,
station name, transport type, and mapped OSM identity agree unambiguously.
The remaining mappings have no fabricated coordinates. Route edges remain
separate from aliases.

The app’s station catalog also contains exact terminal mappings. The published
Trip Reader data supplies the SFI `18` terminals in Nanning, where the complete
terminal ID can identify a station on Line 3. The Shenzhen entries use complete
SFI `1E` terminal IDs from verified station reports.

| City | Terminal mappings | Record field |
| --- | ---: | --- |
| Hangzhou | 3,403 | SFI `18`, full 6-byte terminal |
| Nanjing | 580 | SFI `18`, full 6-byte terminal, bicycle stops |
| Shaoxing | 469 | SFI `18`, full 6-byte terminal |
| Jiaxing | 163 | SFI `18`, full 6-byte terminal |
| Nanning | 2 | SFI `18`, full 6-byte terminal |
| Dalian | 35 | SFI `1E`, full 8-byte terminal, BRT stops |
| Hefei | 12 | SFI `1E`, full 8-byte terminal, BRT stops |
| Shenzhen | 3 | SFI `1E`, full 8-byte terminal, metro gates |

Terminal IDs live in `tunion_terminal_stations`, separate from the
`cn.tunion.station_key` identifier namespace. Each row preserves its city,
record kind, stop name, line, source, and optional station-code link. The APK's
4,014 exact gate-to-station relationships take precedence; other links require
an unambiguous same-city name and transport type. A gate number never becomes
a physical station or a station prefix.

For T-Union purchase records, a full terminal ID can supply the location only
if it has exactly one city match. Travel records first use their station code,
then a full terminal match in the same city. An 8-byte travel terminal can use
the 6-byte table only when its leading two bytes are zero. Top-ups and other
card families do not use T-Union purchase-terminal inference. The raw-details
view and city atlas use the same lookup.

## Source handling

The explicit maintenance importer loads the complete recursive tree at public repository revision
`c5584d6b8d9a39d7162b7b9781134be52db66186`. A truncated tree, failed download,
conflicting mapping, or unexpected code format aborts the refresh. Existing
station names and coordinates take precedence over older CSV names.

The source snapshot contains 4,126 station rows, 781 line rows, terminal rows,
per-file SHA-256 hashes, and attribution. Its line metadata includes operator
and route labels; these labels are not imported as physical stops. The 65
short Xi'an codes describe a terminal subfield rather than the station field.
They are counted as excluded until their record discriminator is implemented.
City Union terminal formats, historical date-dependent names, and other card
protocols are outside this T-Union import.

The three APK supplement rows are in
`tools/maintenance/stations/data/tripreader-apk-stations.json`. They were read from
`M0.W.f1054a` in the official APK with SHA-256
`b8cc78e73c3775f602656b4cde46c6ec4994ca364cdf985c5a18c6f68fe111b1`.
The APK's terminal tables also supply 4,014 exact station-code links for the
published gates. Eleven aliases resolve the current name 长安 in place of the
older 长安（东方学院） label; the original CSV name remains in source metadata.
No APK, decompiled application code, or personal card history is included.

## Shanghai City Union

The catalog includes **614 CU terminal-prefix mappings** from the same pinned
public `Shanghai/cu.csv`. They remain in `cityunion_terminal_prefixes`, with city
code `2000`; TU Shanghai stays `2900`. The generator links **577** prefixes to TU
station identities only on a unique city/name/line/mode match, exposing those links
as `cn.cityunion.terminal_prefix`. The remaining 37 retain names and provenance
without fabricated coordinates. These are additional identifiers, not 614 new
physical stations. Both portable and iOS databases retain every source row.

## Shenzhen terminals and city aliases

The catalog includes **284 Shenzhen station terminal prefixes** from
public `Guangdong/Shenzhen/cu.csv` at the same pinned revision. CU city `5180`
is Shenzhen; TU city `5840` is Shenzhen. The City Union table contains
**898** rows: 614 Shanghai and 284 Shenzhen. Thirty broader line/operator
prefixes from Shenzhen are excluded. No coordinates or TU station links are
inferred for the new rows.

Shenzhen metro uses the terminal field in CU file `18` and TU file `1E`, as
documented in the public Shenzhen README. For TU travel city `5840`, an
eight-byte terminal starting `00000002` resolves through the CU table using
`5180` plus the terminal's final four bytes. Prefix matching runs only after
the city and discriminator are verified. Other cities retain their exact
terminal rules. Both iOS and Android use this lookup.

The station-field key `584000000000000016` is not unique to one Shenzhen
station and must not be used as a station alias. Unknown Shenzhen trips
display and report their terminal as `TU:5840:1E:<terminal>` instead of
presenting the seven-byte field as a station identifier.

Observed TU travel city `0344` resolves to 香港 and the existing `9101` city
boundary. No MTR station code is inferred from a single report. City Union
`2000` continues to resolve to 上海市, including Android's card title, region
and transaction location when no station is known. The Shanghai pre-2017
terminal ambiguity guard is retained. Existing Android cards also resolve
the title from saved CU city metadata; custom titles take precedence.

The [Shenzhen format notes](https://github.com/domosekai/tripreader-data/blob/c5584d6b8d9a39d7162b7b9781134be52db66186/Guangdong/Shenzhen/README.md)
and [public CSV](https://github.com/domosekai/tripreader-data/blob/c5584d6b8d9a39d7162b7b9781134be52db66186/Guangdong/Shenzhen/cu.csv)
provide the terminal namespaces and source rows. Station names alone cannot
resolve an unknown record format or establish a physical station link.
Xcode and Gradle regenerate app assets from the catalog pin; see
[station data](station-assets.md) for contributing and testing CSV changes.

## Attribution

Published CSV data is by **Domosekai Limited and the Trip Reader data
contributors**, under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
CardBal normalizes identifiers, combines the rows with existing mappings,
separates record formats, and retains current names when older sources differ.
The APK supplement has separate provenance; the public repository's license
is not asserted for APK-only data. OSM-derived coordinates retain their
[OpenStreetMap attribution](https://www.openstreetmap.org/copyright).

## Refresh and verify

```sh
python3 -m tools.stations.build --source csv --target all --no-sync-android

PYTHONWARNINGS='error::ResourceWarning' python3 -m unittest discover \
  -s tests -t . -p 'test_*.py' -q
```

Both `build/stations/` and `ios/CardBal/Resources/` copies must match byte for byte.
The unified generator checks terminal-row parity as well as station/graph
parity, SQLite integrity, and relational invariants before publishing a build.
The Swift regression harness executes the production resolver and record
decoders with station prefixes, terminal collisions, wrong cities, unmatched
gates, and purchase versus top-up records.

## Backup import

Settings imports a Trip Reader backup on iOS (Backup › File Backup) and Android
(Backup › Import Trip Reader Backup). The backup, `tripreader_yyyyMMdd.sqlite`,
is the app's Room history database, often in WAL mode; the importer reads a temporary copy.
The format was identified from the 1.7.17 APK above and confirmed with a real
backup. Neither is included.

| Table | Columns used | Meaning |
| --- | --- | --- |
| `card_table` | `cdRawNo` | Card key: hex of SFI `15` bytes 10–20 |
| | `isCU`, `isTU` | City Union and T-Union applications present |
| | `cdCURawInfo`, `cdTURawInfo` | Each application's 30-byte SFI `15` file, hex |
| | `cdBalance`, `cdCUBalance`, `cdTUBalance` | Fen; `-99999999` is no reading |
| | `cdLastUpdate` | Last read, epoch milliseconds |
| `tran_table` | `txCUResult`, `txSFI` | 23-byte PBOC ledger record and its file (`18`, `10`, …) |
| | `txCU`, `txCUTopUp`, `txCUForeign` | Ledger record belongs to City Union |
| | `txTU18`, `txTUTopUp` | Ledger record belongs to T-Union |
| | `txTU`, `txTUResult` | 48-byte T-Union SFI `1E` travel record |

A dual card stores each application's balance separately and their sum in
`cdBalance`; otherwise `cdBalance` is the last application read. A ledger row
flagged for both applications belongs to City Union, which Trip Reader reads
first. A negative T-Union balance is overdraft debt.

CardBal does not reinterpret these columns. It replays the files through its
own City Union and T-Union readers as a read-only virtual card, so an imported
card has the same serial, storage identity, fields and balance as a scan, then
attaches every backed-up record. The backup can hold more than the 30 records a
card file returns. Records are deduplicated and ordered by their own timestamps.
The backup's last-update time becomes the reading time.

An imported card merges with a matching saved card. The saved card keeps its id,
appearance and wallet place; each application keeps its newer reading, so an
older backup adds history without rolling back a balance. On iOS a file import
also restores a previously deleted card. The backup has no UID: a UID from an
earlier scan is kept. Beijing, Shenzhen Tong, Lingnan Pass, Suzhou and Tianfu
Tong cards, and cards without a readable serial, are counted as skipped.
This remains a backup-schema boundary even where CardBal has live NFC
readers, including Shenzhen/Beijing and the iOS Tianfu Tong reader.
Trip Reader's titles, comments, colors and trip annotations are not imported.

`tests/runtime/test_tripreader_backup.py` builds a synthetic WAL backup with
this schema and imports it through the production iOS readers and wallet merge;
`TripReaderBackupTest` covers the Android reader. To check a local backup without
committing it, run the runtime test with `CARDBAL_TRIPREADER_BACKUP=/path/to/file`;
it prints a masked summary.
