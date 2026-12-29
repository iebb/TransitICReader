# Card decoding on iPhone and Android

Both apps implement the following on-card decoding, with platform exceptions
listed below.
The checks use invented protocol bytes and production parsers; physical-card RF
validation and access to every card generation remain separate requirements.
An identifier, successful SELECT, logo or listed chip family does not count as
balance, ticket or travel-record support.

| Family | Balance / ticket data on both | Records on both |
| --- | --- | --- |
| Japanese transit IC | JPY purse | Usage and gate activity; Japanese station and bus lookup |
| IruCa, PASPY, SAPICA | Existing JPY profiles | Same profile-specific usage/gate services on both |
| OKICA | Latest transaction's JPY purse | Yui Rail / bus usage and top-ups; OKICA station codes |
| Ryuto | Latest transaction's JPY purse | Boarding/alighting time and numeric bus-stop codes |
| Edy | JPY purse, optional card number and issue date | Payments, top-ups and gifts |
| WAON | JPY purse, optional number/points | Paired-block payments/top-ups |
| nanaco | JPY purse, optional number/points/dates | Payments, top-ups, point redemption and transfers |
| Octopus | Online enquiry plus IDm-specific offline HKD purse calibration on both platforms | Card number and offset saved locally; no unverified public-block history |
| MOIBA, K-Cash | KRW purse and metadata; not checked on physical cards | Single transactions |
| T-money, EZL/Cashbee | KRW purse and metadata | Single transactions and Korean transit timestamps/fares; reviewed station aliases |
| U-Money | Issuer + serial-prefix identification, MNT purse | Compatible records in Ulaanbaatar time; no Korean station inference |
| NAMANE | KRW purse | SFI 14 compact transaction amounts/counters; no guessed dates |
| Snapper+ | Positively identified NZD purse | Paired SFI 3/4 records, signed fares/reversals and New Zealand dates |
| KMT FeliCa generation | IDR purse and optional card number | Raw history retained; historical epoch remains unresolved |
| T-Union / City Union | CNY purse; T-Union purse minus debt | PBOC and travel records; application/file identity retained in backups |
| Older Shenzhen Tong (FeliCa) | CNY balance and printed number, when readable | Not read |
| Mainland China purses read by file ID | CNY balance, number and validity; Android and external readers | PBOC purchases/top-ups without places |
| Newer Shenzhen Tong / Wuhan Tong | Local CNY purse, serial and readable validity | PBOC purchases/top-ups; Shenzhen purchases use City Union station lookup, Wuhan terminals remain numeric |
| Lingnan Pass / Yang Cheng Tong | Local CNY purse, card number, expiry and member-card issuer | PBOC purchases/top-ups with city identification |
| Legacy Beijing Yikatong | Local CNY purse on Android and iOS/macOS external readers | PBOC purchases/top-ups; built-in iPhone discovery unavailable for the short application names |
| Lisboa Viva / navegante Zapping | EUR counter for provider 31 / tariff 33592 | Entry/transfer/exit events in Lisbon local time; no fare inferred |
| NETS FlashPay / stored-value EZ-Link | Signed SGD-cent purse, CAN | CEPAS payments, MRT/bus transactions, reloads/refunds |
| Madrid Tarjeta Transporte Público | Online read through CRTM: card number, profile, passes, multi-trip tickets and validity | Last use per ticket; no trip history or purse |
| CharlieCard | Signed USD-cent purse, serial and second card number | Last 12 trips with bus/subway/ticket-machine mode and fare; issue and expiry dates |
| Opal DESFire | Signed AUD-cent purse | Last-event summary only; no fare inferred from that summary |
| HSL V1/V2 / Waltti DESFire | EUR purse and ticket-product validity | Journey logs, last reload and embedded ticket validations |
| Clipper public DESFire layout | Signed USD-cent purse, serial and optional expiry | Trips and reloads; pending/completed halves reconciled, agency/route/station lookup |
| ORCA DESFire | USD-cent purse and number | Trips, tap-off refunds and reloads; no agency or station names |
| Clipper Ultralight tickets | Product, passenger type, validity and remaining rides | Recent validations with station lookup; no cash purse |
| Macau Pass / 澳门通 ISO-DEP application | MOP purse, serial and validity | Recent PBOC-style purchases/top-ups; optional T-Union companion kept separately |
| Navigo / OPUS / MOBIB / Rav-Kav | Network-specific contracts, passes and applicable trip/value counters | Public travel events; numeric operator/route/location fields |

The shared Calypso reader identifies the network from public environment fields and
requires decoded ticket or event data. Shared application names such as
`1TIC.ICA` are not evidence that a card belongs to Nice. See the
[Calypso reference](calypso.md) for supported layouts and the separate iPhone
La Carte compatibility path, which can retain a scan with raw replies only.

For the complete reader list, including Hanica and iOS-only Tianfu Tong, see
the [decoder reference](cards.md#platform-decoder-coverage).

## Persistence and display

CEPAS, DESFire and Calypso records use bounded, versioned hex envelopes.
Both platforms preserve the same bytes in backups and select the corresponding
codec before any generic Japanese or Korean decoder. Moving ring-buffer slots
do not create extra visible events. Clipper completion and HSL/Waltti embedded
validation reconciliation operate on the whole history collection.

Amounts keep their original integer currency units until presentation. Issuer
time zones are explicit. An unavailable amount is shown as unavailable, not a
zero charge. KMT raw records remain available without an invented epoch.
Android also consumes the pinned unified CSV-built station catalog for Korean
aliases, Chinese terminal aliases and distance-weighted Japanese route drawing;
Japanese edge vertices use the same compressed geohash representation as iOS.
Application-specific records survive Android import, rescan and export.

## Boundaries

These additions cover readable physical-card generations. SimplyGo account
balances are not obtained from a CEPAS purse. Newer Clipper generations and
protected DESFire files are not enabled by recognizing an older application.
Myki, Nol, AT HOP and other identifier-only implementations are not counted.

The local Tianfu Tong CPU reader is implemented on iOS but remains an Android
parity gap. Legacy Beijing is implemented in both codebases, but its 2-/4-byte
application names cannot be declared for built-in Core NFC discovery. These
are explicit exceptions to built-in phone parity.

iPad and macOS require a compatible external USB NFC / CCID reader. iPhone
also offers that reader path; see [external readers](../development/external-nfc-readers.md).
The project has no watchOS app or WatchConnectivity sync implementation.

MIFARE Classic cards, including Classic EasyCard and
Bip!, have not been advertised as iPhone NFC support. Core NFC does not expose
Classic sector access; Android additionally needs compatible hardware and the
appropriate keys. The only bundled card keys are the public MBTA CharlieCard
keys, used for reading only; see [CharlieCard](charliecard.md). No
card-writing commands are included. Clipper adaptations and their upstream
fixture retain GPL-3.0-or-later notices and the original station-data
attribution; see [Clipper](clipper.md).

## Evidence and tests

- [CEPAS wire notes](cepas.md)
- [DESFire application layouts and transport](desfire-stored-value.md)
- [Clipper formats, tickets, station data and upstream licence](clipper.md)
- [Macau Pass application and read limitations](macau-pass.md)
- [Calypso layouts and primary sources](calypso.md)
- [China local purse layouts and iPhone boundary](china-local.md)
- [Lisboa Zapping contracts, counters and history](lisboa-zapping.md)
- Ryuto service `898F` / system `8B5D` and log fields: MIT
  [TRETJapanNFCReader at 03470a5](https://github.com/treastrain/TRETJapanNFCReader/blob/03470a515c0b06d762de39e6d80f9a07ed502cae/Sources/FeliCa/Ryuto/RyutoCardData.swift)
  and [service definition](https://github.com/treastrain/TRETJapanNFCReader/blob/03470a515c0b06d762de39e6d80f9a07ed502cae/Sources/FeliCa/Ryuto/RyutoCardItemType.swift).

Shared invented-byte fixtures live under `tests/runtime/fixtures`; Swift runtime
checks and Android JUnit tests consume them. Native simulator/APK builds check
that the real readers and display/backup integration compile together.
