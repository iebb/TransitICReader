# CardBal Card Decoding Reference

This document summarizes how CardBal reads and decodes each supported card
family. It reflects the current iOS implementation and the Android native port.
The [platform matrix](capabilities.md) records the current
cross-platform scope. It is an implementation reference, not an official specification for any card
network.

## Decode Pipeline

CardBal separates NFC reading from transaction interpretation:

1. Detect the card technology and select a decoder.
2. Read card metadata, balance fields, and raw transaction records.
3. Persist raw records in the wallet model and backup format.
4. Decode raw records into display transactions.
5. Resolve stations from portable station assets when a record contains station
   codes.

The cross-platform backup format keeps decoded wallet data plus raw records, so
iOS and Android can re-import the same card history and re-run platform-native
presentation logic.

## Platform Decoder Coverage

| Card family | iOS reader | Android reader | Notes |
| --- | --- | --- | --- |
| Japanese Transit IC | FeliCa | FeliCa | Full raw history and station lookup on both platforms. |
| Octopus | FeliCa + optional online enquiry | FeliCa + optional online enquiry | Saves the card number and calibrated balance offset by IDm for later offline scans. |
| Rakuten Edy | FeliCa | FeliCa | Balance, card number where available, and history. |
| WAON | FeliCa | FeliCa | Balance, WAON number, points, and paired-block history. |
| nanaco | FeliCa | FeliCa | Balance, points where available, metadata, and history. |
| MOIBA, K-Cash | ISO 7816 | ISO 7816 | KRW balance and SFI `4` records; not checked on physical cards. |
| T-money | ISO 7816 | ISO 7816 | KS X 6924 transaction records. |
| U-Money | ISO 7816 | ISO 7816 | Issuer `01` plus a `16` serial prefix selects MNT and Ulaanbaatar time on both. |
| EZL / Cashbee | ISO 7816 | ISO 7816 | KS X 6924 transaction records. |
| NAMANE | ISO 7816 | ISO 7816 | SFI 14 compact amounts and counters on both; dates remain unknown. |
| Snapper+ (New Zealand) | ISO 7816 | ISO 7816 | Positively identified KS X 6924 variant; NZD balance and paired transaction/history records. |
| Kartu Multi Trip / KMT (Indonesia, FeliCa generation) | FeliCa | FeliCa | Whole-IDR balance, optional printable card number, and raw history; history timestamps remain unresolved. |
| China T-Union | ISO 7816 | ISO 7816 | PBOC transaction records plus travel records on both platforms. |
| Local 天府通 CPU | ISO 7816 / CCID | Not implemented | CNY cash purse, purchase/top-up history and dated monthly ride allocations; [format review](tianfutong.md). |
| Newer Shenzhen Tong / Wuhan Tong | ISO 7816 / CCID | ISO-DEP | Local CNY balance, serial/validity and PBOC purchase/top-up history; Shenzhen Tong purchases name City Union stations. [Formats](china-local.md). |
| Mainland China purses without a known name | External ISO 7816 reader | ISO-DEP | Local CNY balance, number and history read by file ID. [Format](china-local.md#purses-read-by-file-id). |
| 互通行 Shenzhen Tong + Octopus | FeliCa / ACR122U | NFC-F | Reads the printed Shenzhen Tong number and CNY balance offline and keeps it separate from the Octopus purse. [Format](china-local.md). |
| Lingnan Pass (岭南通 / 羊城通 CPU) | ISO 7816 / CCID | ISO-DEP | Local CNY balance from `PAY.TICL`, card number, expiry and member card (羊城通, 广佛通, …) from `PAY.APPY`, PBOC purchase/top-up history with city; pairs with Octopus on 岭南通·八达通 cards. [Format](china-local.md#lingnan-pass). |
| Legacy Beijing Yikatong | External ISO 7816 / CCID | ISO-DEP | CNY balance and PBOC history. Short `OC` / `PBOC` names prevent built-in iPhone discovery. [Boundary](china-local.md#platform-boundary). |
| Lisboa Viva / navegante Zapping | ISO 7816 / CCID | ISO-DEP | EUR Zapping counter, contract details and public entry/transfer/exit events; event amounts unavailable. [Format](lisboa-zapping.md). |
| Named Calypso networks | ISO 7816 | ISO 7816 | Network-specific public contracts, counters and travel events. |
| IruCa / PASPY / SAPICA / OKICA / Ryuto | FeliCa | FeliCa | Balance and their configured record services on both. |
| Hanica (Hankyu / Hanshin Bus) | FeliCa | FeliCa | System 84A1, log 898F: dates and stop codes; JPY balance and fares only when exactly one known bus-platform layout makes the log self-consistent, otherwise recognised with the balance unconfirmed. |
| CEPAS / NETS FlashPay / stored-value EZ-Link / concession | ISO/MIFARE | ISO-DEP | SGD balance and records; no SimplyGo backend balance. Named EZ-Link (CAN 100…), NETS FlashPay (111…) or Concession (8000–8009…); any other valid purse is shown as CEPAS. |
| Opal / HSL / Waltti | DESFire | DESFire | Public purse, journey or ticket files according to the generation. |
| ORCA | DESFire | DESFire | USD purse, trips and reloads. [Format](desfire-stored-value.md). |
| Clipper | DESFire / Ultralight | DESFire / Ultralight | USD purse, trip/top-up history and mapped stations for the public DESFire format; disposable ticket state and validations. [Format](clipper.md). |
| Macau Pass / 澳门通 | ISO 7816 / CCID | ISO-DEP | MOP purse, serial, validity and recent transaction records; optional T-Union companion. [Format](macau-pass.md). |
| Madrid Tarjeta Transporte Público | DESFire + optional online read | DESFire + optional online read | Card, profile, pass and multi-trip ticket details through CRTM's service; local reading is impossible. [Format](madrid-ttp.md). |
| CharlieCard | MIFARE Classic (external reader) | MIFARE Classic | USD purse, serial, second card number and the last trips; read with bundled public keys. Built-in iPhone NFC cannot read it. [Format](charliecard.md). |

Both platforms try CEPAS before readers that change the implicit application,
then Macau Pass, Clipper and the remaining DESFire, Chinese, Calypso, Korean and FeliCa readers.

## Snapper+ and KMT

Both implementations use independently written parsers and synthetic protocol
tests. Physical-card validation is still needed.

Snapper+ shares AID `D4100000030001` with Korean cards. Identification requires
an unambiguous complete purse TLV with issuer `02` and nonempty SFI 4 records
matching Snapper's 46-byte signature; the AID or issuer alone is insufficient.
GET BALANCE `904C000004` stores signed NZD cents. SFI 4 supplies signed amounts,
balance and counter; optional 52-byte SFI 3 companions supply dates and tap state.
Dates use `Pacific/Auckland`; invalid and ambiguous dates remain unknown.
An unused card without identifying records cannot be positively labeled Snapper+.

The original ISO record number pairs SFI 3 and SFI 4 during a scan. A versioned
hex envelope (`53502B01`, record number, companion length, SFI 4, optional SFI 3)
keeps that pair together through rescans and backup imports. Merge identity uses
the full SFI 4 payload, ignoring its moving circular-file slot and preferring a
more complete companion. Operator and journey IDs are not mapped to Korean or
Japanese station codes. No NZ station database or inferred routes are added.

KMT requires successful polling of FeliCa system `90B7`. Balance service `1017`
(wire order `17 10`) exposes whole-IDR unsigned little-endian 32-bit values.
Optional identifier service `300B` (`0B 30`) is shown only for printable ASCII;
IDm remains the wallet identity. Up to 20 readable history blocks from `200F`
(`0F 20`) are retained as raw data. The available reference explicitly guesses
the historical epoch transition, so the app does not fabricate dates, fares or
Japanese-style station events from these records.

Protocol evidence: [Snapper format](https://github.com/metrodroid/metrodroid/wiki/Snapper),
[pinned Snapper reference](https://github.com/metrodroid/metrodroid/blob/b910c1806fd86aa545223baf1d21fc5afe68eee2/src/commonMain/kotlin/au/id/micolous/metrodroid/transit/snapper/SnapperTransitData.kt),
[pinned KMT reference](https://github.com/metrodroid/metrodroid/blob/b910c1806fd86aa545223baf1d21fc5afe68eee2/src/commonMain/kotlin/au/id/micolous/metrodroid/transit/kmt/KMTTransitData.kt),
[KMT epoch discussion](https://github.com/metrodroid/metrodroid/pull/522),
[Snapper issuer compatibility](https://www.snapper.co.nz/snapper-ios-app/).
These establish wire-format facts; GPL reference implementation, artwork and
personal card captures are not included in this BSD-licensed implementation.

## FeliCa Selection

FeliCa cards are read by polling known system codes and services.

| Family | System code | Balance service | History service | Extra services |
| --- | --- | --- | --- | --- |
| Japanese Transit IC | `0003` | `8B00` | `0F09` | Transit activity services `8F10`, `CB10`. |
| Octopus | `8008` | `1701` | Not established | Public block 0 supplies the encoded purse; online enquiry calibrates its offset. |
| IruCa | `80DE` | `8B00` | `0F09` | Both platforms; configured balance and history path. |
| PASPY | `8592` | `8B00` | `0F09` | Both platforms; configured balance and history path. |
| SAPICA | `865E` | `8B00` | `0F09` | Both platforms; configured balance and history path. |
| OKICA | `8FC1` | `8F02` | `8F02` | Gate activity `0F05`; SF entry `0B06`. |
| Edy | `FE00` | `1713` | `0F17` | Optional card number service on both. |
| WAON | `FE00` | `1768` | `0B68` | WAON number `4F68`, points `4B68`; history is read as paired blocks. |
| nanaco | `FE00` | `9755` | `4F56` | Optional number, points, and metadata on both. |

FeliCa reads stop when a block is empty or clearly zero-filled. Raw blocks are
stored with the service code so the transaction decoder can choose the correct
record layout later.

## Japanese Transit IC

Supported cards include Suica, PASMO, ICOCA, TOICA, manaca, Kitaca, SUGOCA,
nimoca, Hayakaken, and related compatible cards.

OKICA is polled separately on system `8FC1`. Its newest `8F02` transaction
record supplies the balance, and its transaction layout resolves Yui Rail
stations and Okinawa bus operators independently of the `0003` layout.

Read process:

- Poll FeliCa system `0003`.
- Read balance from service `8B00`.
- Read usage history from service `0F09`.
- Read additional transit activity from services `8F10` and `CB10` when
  available.
- Detect the card brand from the real serial prefix and known system overrides.

`0F09` usage records are 16 bytes:

| Field | Bytes | Decode |
| --- | --- | --- |
| Process and device | `0..3` | Use kind, product, and device context. |
| Date | `4..5` | Packed year, month, and day. |
| Entry station | `6..7` | Area plus line and station code. |
| Exit station | `8..9` | Area plus line and station code. |
| Balance | `10..11` | Little-endian yen balance. |
| Sequence and region hints | `12..15` | Sequence, region, and bus/station context. |

Transit activity records are 16 bytes:

| Field | Bytes | Decode |
| --- | --- | --- |
| Activity type | `0..1` | Activity and subtype. |
| Station | `2..3` | Station code. |
| Device | `4..5` | Terminal or device identifier. |
| Date | `6..7` | Packed date. |
| Time | `8..9` | BCD time. |
| Amount | `10..11` | Little-endian amount. |

Station lookup uses the portable Japanese station database generated from
`build/stations/jp_stations.sqlite`. Bus records use the bus code table and may
borrow context from related rail records when the card only stores partial
location data.

## IruCa, PASPY, and SAPICA

Both platforms carry explicit FeliCa profiles for these Japanese transit variants:

| Card | System code | Balance service | Balance bytes |
| --- | --- | --- | --- |
| IruCa | `80DE` | `008B` sent as `8B00` | Block bytes `11..12`, little-endian JPY. |
| PASPY | `8592` | `008B` sent as `8B00` | Block bytes `11..12`, little-endian JPY. |
| SAPICA | `865E` | `008B` sent as `8B00` | Block bytes `11..12`, little-endian JPY. |

These profiles use the same Suica-style raw history path as Japanese Transit IC:
standard history service `0F09` plus gate activity services `8F10` and `CB10`
when available. Portable backups keep their raw FeliCa records intact.

## Octopus

Both platforms poll system `8008` and read the 16-byte public block 0 from
service `0117` (wire order `17 01`). The first four bytes are an unsigned
big-endian amount in HK$0.10 units. A scan date does not identify whether a
particular card uses offset 350 or 500.

When the IDm has no saved calibration and **Settings > Privacy > Octopus Online**
is enabled, the reader performs an anonymous OCAP enquiry while the card remains
present. OCAP uses HTTPS POSTs, a bounded instruction interpreter and a FeliCa
relay. The service may issue authenticated reads and encrypted metadata writes
(for example exchange-rate updates); packets remain opaque to CardBal. Card
updates are off by default: only polling and the read/authenticate commands
`02`, `04`, `06`, `0A`, `0C`, `10`, `12` and `14` reach the card. Any other card
command is skipped, the service receives an empty card reply, and Raw Data
counts it as a skipped card update. **Settings > Privacy > Allow Card Updates**
(shown below Octopus Online, off by default) relays every command. The endpoint
comes from `OCTOPUS_ENQUIRY_BASE_URL` in the build environment or an ignored
local `.env`. GitHub store workflows use the repository secret of the same name.
An absent endpoint removes Octopus Online entirely: Settings shows neither
switch and scans never attempt an enquiry. The endpoint is included in the
built app and is not a runtime credential.

Calibration requires a normal server farewell, completed authentication and an
encrypted read, a card number, and an exact match between the returned balance
and the public purse re-read after enquiry: `offset = raw - balance * 10` must be
350 or 500. The service status remains available in Raw Data. In particular,
`R30` is not interpreted as overall service success, and an error-only zero
balance cannot create a calibration.

The card number and offset are saved locally under the normalized eight-byte
IDm, and are also included in the wallet data and ordinary backups. Later
scans use the current public purse with that saved offset without contacting
the service, including when Octopus Online is disabled. The switch defaults to
on and preserves a user's saved off setting. Until calibration is available,
the confirmed balance stays unavailable and Raw Data shows the two candidates.
The reader does not treat unverified additional public blocks as transaction
history. Existing saved history remains intact.

### Octopus – China T-Union cards

The enquiry result of a dual-currency card carries `cardDataVO.motRate`, the
yuan value of HK$1 (for example `"0.839"`), and `motExpiryDate`
(`yyyyMMddHHmm`, Hong Kong time). The rate is kept exactly as returned, saved
with the card's calibration, and shown as `HK$1 = CN¥{rate}` with its expiry.
CardBal never converts amounts itself.

- The iOS all-protocol reader can start from either interface. When Octopus is
  read first, it checks for the mainland interface only if an exchange rate is
  available; otherwise that scan finishes immediately. The companion timeout
  and same-card handling are described in [companion scans](shanghai.md#octopus-across-felica-and-iso-7816).
  Android reads both interfaces that one tag discovery exposes and does not
  wait for a second side.
- With online enquiry enabled, a card with a rate repeats the enquiry on every
  scan, because a top-up can
  change the rate. If that enquiry fails, the saved offset and last rate are
  used without an "unavailable" message. Calibrations saved before 2.5.2 carry
  no `rateChecked` mark and are enquired once more to learn whether the card
  has a rate. Android saves the rate, its expiry and that mark beside the
  calibration in the same `octopus` preferences.
- The scan result and Card Information show HKD Balance, CNY Balance, Exchange
  Rate and Rate Valid Until in place of Balance. Android adds the same rows to
  the scan result and the card detail screen, which have no Balance row of
  their own. The CNY balance appears only
  when the T-Union side was read within two minutes of the Octopus side,
  otherwise it reads Unavailable. The card face adds the CN¥ amount under the
  HKD balance. Cards without a rate look exactly as before.
- The debug log records the rate and its expiry, which describe the product
  rather than the cardholder.

The implementations use the OCAP exchange and calibration protocol defined in
`OctopusOnlineProtocol` on each platform.
`tests/runtime/fixtures/octopus-online.json` contains invented bytes used by
Swift and Android protocol/HTTP tests; no real card captures or identifiers are
included. Native app RF verification is still needed.

## Rakuten Edy

Read process:

- Poll FeliCa system `FE00`.
- Read balance from service `1713`.
- Read card number from the optional Edy number service.
- Read history from service `0F17`.

Edy history records are 16 bytes:

| Field | Bytes | Decode |
| --- | --- | --- |
| Type | `0` | Transaction kind. |
| Sequence | `2..3` | Big-endian sequence. |
| Date/time | `4..7` | Packed elapsed date/time. |
| Amount | `8..11` | Big-endian yen amount. |
| Balance | `12..15` | Big-endian yen balance. |

## WAON

Read process:

- Poll FeliCa system `FE00`.
- Read balance from service `1768`.
- Read WAON number from service `4F68`.
- Read points from service `4B68`.
- Read transaction history from service `0B68`.

The point count is a big-endian 24-bit value at bytes `0..2` of points
block 0. History also names returns, point downloads, refunds, automatic
charges, moves to a new card, and point exchanges. These less common operations
retain an unknown transaction category because their balance effect is not
inferred from the label.

WAON history is decoded as a 32-byte paired-block record:

| Field | Bytes | Decode |
| --- | --- | --- |
| Terminal data | `0..12` | Merchant or terminal context. |
| Sequence | `13..14` | Transaction sequence. |
| Type | `17` | Transaction kind. |
| Packed payload | `18..28` | Date/time, amount, balance, and points fields. |

## nanaco

Read process:

- Poll FeliCa system `FE00`.
- Read balance from service `9755`.
- Read optional number, points, and metadata services.
- Read history from service `4F56`.

Points service `0B56` (service ID `560B` before little-endian encoding for
card I/O) stores two big-endian 24-bit counters in block 1, at bytes `0..2`
and `5..7`; the displayed point total is their sum. Transaction types `5C`,
`6F`, and `70` represent top-ups.

These retail point layouts and transaction names follow the
[nanaco](https://github.com/treastrain/TRETJapanNFCReader/blob/03470a515c0b06d762de39e6d80f9a07ed502cae/Sources/FeliCa/Nanaco/NanacoCardData.swift)
and
[WAON](https://github.com/treastrain/TRETJapanNFCReader/blob/03470a515c0b06d762de39e6d80f9a07ed502cae/Sources/FeliCa/Waon/WaonCardData.swift)
formats in TRETJapanNFCReader. Optional point reads may be unavailable on
individual cards; failure does not prevent a balance or history read.

nanaco history records are 16 bytes:

| Field | Bytes | Decode |
| --- | --- | --- |
| Type | `0` | Transaction kind. |
| Amount | `1..4` | Big-endian amount. |
| Balance | `5..8` | Big-endian balance. |
| Date/time | `9..12` | Packed date/time. |
| Sequence | `13..14` | Big-endian sequence. |

## Korean KS X 6924 Cards

Supported AIDs:

| Card | AID prefix | Records |
| --- | --- | --- |
| T-money | `D410000003` | SFI `3` transit history, SFI `4` single transactions. |
| EZL / Cashbee | `D410000014` | SFI `3` transit history, SFI `4` single transactions. |
| NAMANE | `D410000029` | NAMANE-specific SFI `14` records. |

Read process:

- Select the matching ISO 7816 AID.
- Read the KS X 6924 balance with `904C000004` and require exact success/length.
- Read the configured SFI records with `READ RECORD`.
- Skip all-zero records.

Transaction dispatch:

- 52-byte records are parsed as KS X 6924 transit history.
- 14-byte NAMANE records are parsed by the NAMANE-specific parser.
- Other KS X 6924 records are parsed as single stored-value transactions.

Transit-history time decoding is profile-scoped by the inferred KOTRIS code in
bytes `09..10`. Standard rows use the observed 33-bit packed clock and regional
rows may use strict seven-byte BCD. The corpus-validated Mybi Busan and Busan
subway profiles use a 24-bit big-endian value with `day = value >> 11`,
`hour = (value >> 6) & 31`, and `minute = value & 63`, relative to
2011-11-12 in `Asia/Seoul`. Boarding records select clock A (`11..13`) and
alighting records select clock B (`14..16`); `FBF000` and invalid clock fields
are rejected. Non-BCD integrated-Mybi and Gwangju clock blocks remain
undecoded until their own records validate the same dialect. KORAIL's official mode table supplies
the code names, while the byte-field application and Mybi clock are explicitly
CardBal corpus inferences documented by the Korean Trip Atlas.

## China T-Union

Supported AID: `A000000632010105`.

Read process:

- Select the T-Union PBOC application.
- Extract FCI metadata when present, including tags such as `9F0C`, `9F00`,
  and `9F08`.
- Read balance with `805C000204`.
- Read PBOC stored-value transactions from SFI `0x18`, records 1 through 10.
- Read travel records from SFI `0x1E`, records 1 through 30.
- Retry ISO commands with corrected Le when the card returns `6Cxx`.
- Skip all-zero records.

PBOC transaction records are 23 bytes:

| Field | Bytes | Decode |
| --- | --- | --- |
| Counter and overdraft | `0..4` | Sequence and card state. |
| Amount | `5..8` | Big-endian cents. |
| Type | `9` | Transaction kind. |
| Terminal | `10..15` | Terminal identifier. |
| Date | `16..19` | BCD date. |
| Time | `20..22` | BCD time. |

Travel records are 48 bytes or longer:

| Field | Bytes | Decode |
| --- | --- | --- |
| Type | `0` | Travel record type. |
| Terminal | `1..8` | Terminal identifier. |
| Subtype | `9` | Ride subtype. |
| Station ID | `10..16` | Operator station code. |
| Amount | `17..20` | Big-endian cents; see the little-endian fallback below. |
| Balance | `21..24` | Big-endian cents. |
| Date/time | `25..31` | BCD date and time. |
| City ID | `32..33` | T-Union city code. |

Some terminals (Dongguan buses, city `6020`) write the travel fare
little-endian, so `C8000000` is ¥2.00. A big-endian fare up to ¥10,000
(1,000,000 fen) is used as read. Above that, the byte-reversed fare is used
when it is 1 to 100,000 fen (¥1,000). If the balance after the latest earlier
travel record is known and differs from this record's balance, the reversed
fare must also equal the drop. Any other fare is unknown and shown without an
amount. The limits are `TUnionTravelFare.limits` on iOS and
`TUnionTravelRecord.FARE_LIMITS` on Android. PBOC records are not affected.

Station source data lives in `build/stations/tunion_stations.sqlite`; iOS uses
the synchronized `TUnionLineStations.json` prefix registry and the unified
`cardbal_transit.sqlite`. Station lookup combines city ID and station ID and
uses the longest matching prefix because cards can store more detailed codes.
When no station prefix matches, reviewed exact terminal IDs can resolve the
station. SFI `18` purchase records only use globally unambiguous full terminal
IDs; SFI `1E` lookups also require the transaction city. Terminal-only stops
without a reviewed station-code match have names but no invented map position.
See [Trip Reader data](../data/tripreader.md) for sources and refresh instructions.

## Calypso public records

Both apps read network-specific public ticket and travel files. Generic RIDs or
`1TIC.ICA` alone do not identify a city. The codecs use versioned envelopes,
strict network/layout identification, checked status words and corrected-Le
retries. See [Calypso sources, supported layouts and the iPhone compatibility fallback](calypso.md).

## CEPAS and DESFire

See the [CEPAS purse/history protocol](cepas.md) and
[Opal, HSL/Waltti and Clipper layout notes](desfire-stored-value.md).
These include exact commands, units, timestamps, source revisions and bounds.

## Generic ISO 7816 Handling

Unknown or partially supported ISO 7816 cards are handled conservatively:

- Select known AIDs first.
- Try the card-family balance commands.
- Read configured SFI records.
- Store raw records even when the transaction parser cannot fully classify
  them.
- Avoid persisting empty all-zero records.

This keeps exports portable and lets a later decoder improvement re-interpret
older scans without needing to re-scan the physical card.

## Portable Station Assets

Japanese and Chinese station data are built into portable assets before being
copied into each platform:

```sh
python3 -m tools.stations.build --source csv --target all
```

The source is the public CSV catalog pinned by `data/stations/card-stations.lock.json`.
Derived portable exports live under `build/stations/`. App builds package the
consumed databases and manifests into:

- `ios/CardBal/Resources/`
- `android/app/build/generated/stationAssets/`

Important generated files:

| File | Purpose |
| --- | --- |
| `jp_stations.sqlite` | Japanese rail and bus station lookup. |
| `jp_stations_coverage.json` | Coverage metadata for Japanese station assets. |
| `tunion_stations.sqlite` | China T-Union city, line, and station lookup. |
| `manifest.json` | Cross-platform asset manifest and counts. |

Both platforms should use the portable SQLite databases instead of platform-only
station builders. The Android station database refreshes its copied asset cache
when assets change so regenerated station data is picked up after rebuilds.

## Shanghai applications and Octopus companion protocols

Both Chinese readers probe CU and TU AIDs on the connected card and
store their metadata and raw records separately. Shanghai CU terminal prefixes
use their own catalog namespace. Combined history retains source application,
SFI and index; only unambiguous mirrored transactions are reconciled. Partial
rescans retain the other application's saved history. Balance readings are never
summed across applications.

On iPhone, normal all-protocol scans can read the companion protocol of a
recognized Octopus/CU/TU/Lingnan card. Octopus-first scans require an exchange
rate before checking for the mainland interface. iOS 26.4+ changes polling configuration
within one session; older iOS releases open the second session only after the
first has ended. The first result survives a missing, failed or cancelled second
read. Linked entries are merged into one saved card on scan, reload and restore,
including entries saved separately before a combined read. HKD and CNY histories
remain independently decoded. See [the protocol reference and validation boundaries](shanghai.md).

Android preserves the same application records and probes both interfaces when
the Android tag exposes ISO-DEP and NFC-F together. Hardware that discovers one
interface at a time still needs a separate scan; cross-card links are not guessed.
