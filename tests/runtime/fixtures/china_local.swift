// Invented protocol fixtures shared with Android. No personal card captures.
@MainActor func testChineseLocal() async throws {
    let root = URL(fileURLWithPath: CommandLine.arguments[1])
    let fixture = try JSONSerialization.jsonObject(with: Data(contentsOf: root.appendingPathComponent("tests/runtime/fixtures/china_local_synthetic.json"))) as! [String: Any]
    for item in fixture["balances"] as! [[String: Any]] {
        check(ChineseLocalProtocol.balanceMinor(Data(hexString: item["hex"] as! String)) == (item["minor"] as? NSNumber)?.int64Value, "China balance flag/sign/length")
    }
    let histories = fixture["histories"] as! [[String: Any]]
    for item in histories {
        let bytes = Data(hexString: item["hex"] as! String)
        let history = ChineseLocalDecoder.decodeRecord(data: bytes)
        if item["invalid"] as? Bool == true { check(history == nil, "Invalid China record decoded") }
        else {
            check(history != nil && history!.currencyCode == "CNY" && history!.issuerTimeZone == "Asia/Shanghai", "China history currency/timezone")
            check(history!.amountKnown == (item["amount"] as? NSNumber != nil), "Unknown type acquired a fare")
            check(history!.amount == Decimal((item["amount"] as? NSNumber)?.int64Value ?? 0) / 100, "China amount sign/units")
            check(history!.entryStationCode == nil && history!.exitStationCode == nil, "China terminal became a station")
        }
    }
    for item in fixture["cards"] as! [[String: Any]] {
        let card = NFCISO7816Tag(); let aid = item["aid"] as! String
        card.available = [aid]; card.balances = [aid: Data(hexString: "800004D2")]
        card.binaryFiles = [aid: [item["sfi"] as! Int: Data(hexString: item["info"] as! String)]]
        if let serial = item["serialFile"] as? String { card.binaryFiles[aid]![10] = Data(hexString: serial) }
        card.files = [aid: [24: histories.prefix(4).map { Data(hexString: $0["hex"] as! String) }]]
        let snapshot = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date())
        check(snapshot.cardFamily == item["family"] as! String && snapshot.realSerialNumber == item["serial"] as? String, "China identity/serial")
        check(snapshot.balanceText == "CNY 12.34", "China cash units")
        check(snapshot.rawTransactions.count == 4 && snapshot.rawTransitHistory.isEmpty, "China histories lost or duplicated")
        let saved = try JSONDecoder().decode([TransitApplication].self, from: JSONEncoder().encode(snapshot.applications!))
        check(saved == snapshot.applications && saved[0].records.allSatisfy { $0.sfi == 24 }, "China backup lost source records")
        check(card.commands.allSatisfy { [UInt8(0xA4), 0xB0, 0xB2, 0x5C].contains($0.instructionCode) }, "Unexpected APDU")
        if item["kind"] as? String == "beijing" {
            card.binaryFiles = [:]
            do { _ = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date()); preconditionFailure("Generic PBOC named Beijing") }
            catch NFCTestError.unsupportedCard { }
        }
        card.failBalances = true
        do { _ = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date()); preconditionFailure("ID-only China read accepted") }
        catch NFCTestError.unsupportedCard { }
    }
    let suzhou = "535558494E2E4444463031"
    let info = Data(hexString: "000000000000000000000001234567890123456720240101203012310000")
    let locked = NFCISO7816Tag()
    locked.available = [suzhou]
    locked.binaryFiles = [suzhou: [0x15: info]]
    locked.failBalances = true
    let snapshot = try await ChineseLocalDecoder.decode(tag: .iso7816(locked), scannedAt: Date())
    check(snapshot.cardFamily == "Suzhou Citizen Card" && snapshot.realSerialNumber == "00012345678901234567"
          && snapshot.balanceText == nil && snapshot.applications?.first?.balanceText == nil, "Protected Suzhou purse")
    check(snapshot.resultFields.contains { $0.title == "Expiry Date" && $0.value == "2030-12-31" }, "Suzhou expiry")
    let suzhouFare = Data(hexString: "0123000000FF0000FA0601020304050620260715083041")
    let transaction = ChineseLocalDecoder.decodeRecord(data: suzhouFare, family: "Suzhou Citizen Card")
    check(transaction?.amount == Decimal(string: "-2.50"), "Suzhou uses three amount bytes")
    check(locked.commands.allSatisfy { [UInt8(0xA4), 0xB0, 0xB2, 0x5C].contains($0.instructionCode) }, "Unexpected Suzhou command")
    locked.binaryFiles = [:]
    do { _ = try await ChineseLocalDecoder.decode(tag: .iso7816(locked), scannedAt: Date()); preconditionFailure("Accepted Suzhou selection alone") }
    catch NFCTestError.unsupportedCard { }
    for (status, sameCard) in [(UInt16(0x9000), true), (0x63C2, true), (0x6983, true), (0x6C03, true), (0x9000, false)] {
        var attempts = 0
        var authenticated = false
        let access = ChineseLocalProtocol.SuzhouPIN(cardInfo: sameCard ? info : Data(repeating: 2, count: 30), pin: "017284")!
        let purse = await ChineseLocalProtocol.read(kinds: [.suzhou], suzhouPIN: access) { command in
            switch command[1] {
            case 0xA4: authenticated = false; return (Data(), 0x90, 0)
            case 0xB0: return (info, 0x90, 0)
            case 0x5C: return authenticated ? (Data([0, 0, 1, 244]), 0x90, 0) : (Data(), 0x69, 0x82)
            case 0x20:
                attempts += 1
                check(command.hexString == "0020000003017284", "Suzhou PIN encoding")
                authenticated = status == 0x9000
                return (Data(), UInt8(status >> 8), UInt8(truncatingIfNeeded: status))
            case 0xB2 where authenticated && command[2] == 1: return (suzhouFare, 0x90, 0)
            default: return (Data(), 0x6A, 0x83)
            }
        }
        check(attempts == (sameCard ? 1 : 0) && purse?.records.count == (authenticated ? 1 : 0), "Verify only the requested card once")
        check(purse?.balanceMinor == (authenticated ? 500 : nil), "Suzhou verified balance")
        if status == 0x6983 { check(purse?.balanceAccess == "Wallet PIN blocked", "Blocked PIN status") }
    }
    // Follow both ISO response procedures and keep commands strictly read-only.
    var correction = false; var continuation = false
    let shenzhen = (fixture["cards"] as! [[String: Any]])[0]
    let result = await ChineseLocalProtocol.read { command in
        if command[1] == 0xA4 {
            let name = Data(command.dropFirst(5).dropLast()).hexString
            return (Data(), name == shenzhen["aid"] as! String ? 0x90 : 0x6A, name == shenzhen["aid"] as! String ? 0 : 0x82)
        }
        if command[1] == 0x5C {
            if !correction { correction = true; return (Data(), 0x6C, 4) }
            continuation = true; return (Data([0, 0]), 0x61, 2)
        }
        if command[1] == 0xC0 && continuation { return (Data([4, 0xD2]), 0x90, 0) }
        if command[1] == 0xB0 { return (Data(hexString: shenzhen["info"] as! String), 0x90, 0) }
        return (Data(), 0x6A, 0x83)
    }
    check(result?.balanceMinor == 1234 && correction && continuation, "6C/61 balance response")
    let beijing = (fixture["cards"] as! [[String: Any]])[2]
    var selectedFile = ""
    let fallback = await ChineseLocalProtocol.read { command in
        if command[1] == 0xA4 {
            let name = Data(command.dropFirst(5).dropLast()).hexString
            if command[2] == 4 && name == "4F43" { selectedFile = "app"; return (Data(), 0x90, 0) }
            if command[2] == 0 && name == "1001" { selectedFile = "purse"; return (Data(), 0x90, 0) }
            if command[2] == 0 && name == "3F00" { selectedFile = "mf"; return (Data(), 0x90, 0) }
            if command[2] == 8 && name == "10010018" { selectedFile = "log"; return (Data(), 0x90, 0) }
        }
        if command[1] == 0x5C && selectedFile == "purse" { return (Data(hexString: "000004D2"), 0x90, 0) }
        if command[1] == 0xB0 && command[2] == 0x84 && selectedFile == "mf" { return (Data(hexString: beijing["info"] as! String), 0x90, 0) }
        if command[1] == 0xB2 && command[2] == 1 && command[3] == 4 && selectedFile == "log" { return (Data(hexString: histories[0]["hex"] as! String), 0x90, 0) }
        return (Data(), 0x6A, 0x82)
    }
    check(fallback?.serial == beijing["serial"] as? String && fallback?.balanceMinor == 1234 && fallback?.records.count == 1, "Beijing MF/purse DF/log path fallback")
    let invalidStatus = await ChineseLocalProtocol.read { _ in (Data(), 0x90, 1) }
    check(invalidStatus == nil, "Non-9000 success accepted")
    try await testChineseLocalByFileID(fixture: fixture, histories: histories)
    try await testChineseLocalBesideCityUnion(fixture: fixture, histories: histories)
    try await testLingnanPass(fixture: fixture, histories: histories)
    try await testChineseLocalBesideMacauPass(fixture: fixture, histories: histories)
    try await testChineseLocalDetailsAsTripReader(fixture: fixture)
    print("PASS: China local balances, histories, identities, persistence and APDU procedures")
}
/// Cards that know their files only by ID: details in the master file or in DF 1001.
@MainActor func testChineseLocalByFileID(fixture: [String: Any], histories: [[String: Any]]) async throws {
    let cards = fixture["cards"] as! [[String: Any]]
    let shenzhen = cards[0], beijing = cards[2]
    func read(master: String? = nil, purse: String? = nil, fci: String = "", names: Set<String> = [],
              kinds: [ChineseLocalProtocol.Kind] = ChineseLocalProtocol.Kind.allCases) async -> (ChineseLocalProtocol.Result?, [String]) {
        var file = ""; var commands: [String] = []
        let ok: (UInt8, UInt8) = (0x90, 0), missing = (Data(), UInt8(0x6A), UInt8(0x82))
        let result = await ChineseLocalProtocol.read(kinds: kinds) { command in
            commands.append(command.hexString)
            switch command.hexString {
            case "00A40000023F0000": file = "mf"; return (Data(), ok.0, ok.1)
            case "00A4000002100100" where file == "mf": file = "purse"; return (Data(hexString: fci), ok.0, ok.1)
            case "00B0840000" where file == "mf" && master != nil: return (Data(hexString: master!), ok.0, ok.1)
            case "00B0950000" where file == "purse" && purse != nil: return (Data(hexString: purse!), ok.0, ok.1)
            case "805C000204" where file == "purse": return (Data(hexString: "000004D2"), ok.0, ok.1)
            case "00B201C417" where file == "purse": return (Data(hexString: histories[0]["hex"] as! String), ok.0, ok.1)
            default:
                guard command[1] == 0xA4, command[2] == 4, names.contains(Data(command.dropFirst(5).dropLast()).hexString) else { return missing }
                file = "named"; return (Data(), ok.0, ok.1)
            }
        }
        return (result, commands)
    }
    let generic = "00000000000000000000" + "01234567890123456789" + "20240101" + "20301231" + "0000"
    let szt = shenzhen["info"] as! String
    let old = await read(master: beijing["info"] as? String).0
    check(old?.kind == .beijing && old?.serial == beijing["serial"] as? String && old?.aid == "1001"
          && old?.balanceMinor == 1234 && old?.records.count == 1, "Beijing purse by file ID")
    let named = await read(purse: szt, fci: "6F0984075041592E535A54").0
    check(named?.kind == .shenzhen && named?.serial == shenzhen["serial"] as? String, "Shenzhen purse named by its DF")
    let behindName = await read(purse: szt, names: ["5041592E535A54"]).0
    check(behindName?.kind == .shenzhen, "Shenzhen purse reached only through DF 1001")
    let (unnamed, commands) = await read(purse: generic)
    check(unnamed?.kind == .unnamed && unnamed?.serial == "01234567890123456789" && unnamed?.kind.city == nil, "Unnamed purse guessed to be a city's")
    check(commands.allSatisfy { ["A4", "B0", "B2", "5C"].contains($0.dropFirst(2).prefix(2)) }, "Unexpected command by file ID")
    let bare = await read().0, undated = await read(purse: String(repeating: "00", count: 30)).0
    check(bare == nil && undated == nil, "Purse without details accepted")
    for name in ["A000000632010105", "A00000000386980701", "B0C4C3C5CDA8C7AEB0FC", "D156000015B9ABB9B2D3A6D3C3", "4150312E5748435443"] {
        let other = await read(purse: generic, names: [name]).0
        check(other == nil, "File ID read beside \(name)")
    }
    let (builtIn, selected) = await read(purse: generic, kinds: [.shenzhen, .wuhan, .lingnan, .suzhou])
    check(builtIn == nil && !selected.contains("00A40000023F0000"), "Core NFC selected a file ID")
    check(ChineseLocalProtocol.shenzhenFeliCaBalanceMinor(Data(hexString: "000002A3000000000000000000000000")) == 3250
          && ChineseLocalProtocol.shenzhenFeliCaBalanceMinor(Data(count: 16)) == nil
          && ChineseLocalProtocol.shenzhenFeliCaBalanceMinor(Data(repeating: 0xFF, count: 16)) == nil, "Older Shenzhen Tong purse")
}

/// Trip Reader 1.7.17 layouts: Shenzhen Tong SFI 1A expiry and stations, Lingnan Pass record cities.
@MainActor func testChineseLocalDetailsAsTripReader(fixture: [String: Any]) async throws {
    let shenzhen = (fixture["cards"] as! [[String: Any]])[0], szt = shenzhen["aid"] as! String
    let card = NFCISO7816Tag(); card.available = [szt]; card.balances = [szt: Data(hexString: "000004D2")]
    card.binaryFiles = [szt: [shenzhen["sfi"] as! Int: Data(hexString: shenzhen["info"] as! String),
                              0x1A: Data(hexString: "0000000020351231")]]
    let read = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date())
    check(read.resultFields.contains { $0.title == "Issue Date" && $0.value == "2025-01-01" }
          && read.resultFields.contains { $0.title == "Expiry Date" && $0.value == "2035-12-31" }, "Shenzhen SFI 1A expiry")

    func record(type: String, terminal: String) -> Data { Data(hexString: "0123000000000000FA" + type + terminal + "20260715083041") }
    let metro = ChineseLocalDecoder.decodeRecord(data: record(type: "09", terminal: "000040011000"), family: "Shenzhen Tong")
    check(metro?.location == "深圳市 • 福田口岸" && metro?.category == .train, "Shenzhen station \(metro?.location ?? "nil")")
    let topUp = ChineseLocalDecoder.decodeRecord(data: record(type: "02", terminal: "000040011000"), family: "Shenzhen Tong")
    check(topUp?.location == "深圳市 • Terminal 000040011000" && topUp?.category == .topUp, "Shenzhen top-up became a station")
    let lingnan: [(String, String?)] = [("881101020304", "佛山市 • Terminal 881101020304"), ("010200000000", "广州市 • Terminal 010200000000"),
                                        ("010203000000", "广东省 • Terminal 010203000000"), ("990000000000", nil)]
    for (terminal, location) in lingnan {
        let tx = ChineseLocalDecoder.decodeRecord(data: record(type: "06", terminal: terminal), family: "Lingnan Pass")
        check(tx != nil && tx?.location == location && tx?.category == .payment, "Lingnan record city \(terminal)")
    }
    check(ChineseLocalDecoder.decodeRecord(data: record(type: "06", terminal: "010200000000"))?.location == nil, "Record city without a card kind")
    print("PASS: China local Trip Reader details")
}

/// City Union / T-Union are read first (as in 2.5.2); a local application is added afterwards.
@MainActor func testChineseLocalBesideCityUnion(fixture: [String: Any], histories: [[String: Any]]) async throws {
    let cu = CityUnionDecoder.applicationAID, tu = TUnionDecoder.applicationAID
    let cards = fixture["cards"] as! [[String: Any]]
    let localAIDs = Set(cards.map { $0["aid"] as! String } + ["50424F43"])
    // A City Union-only card on Core NFC: only the Info.plist names are tried, and nothing else is accepted.
    var names: [String] = []
    let none = await ChineseLocalProtocol.read(kinds: [.shenzhen, .wuhan]) { command in
        guard command[1] == 0xA4, command[2] == 4 else { return (Data(), 0x6A, 0x82) }
        let name = Data(command.dropFirst(5).prefix(Int(command[4]))).hexString
        names.append(name)
        return (Data(), name == cu ? 0x90 : 0x6A, name == cu ? 0 : 0x82)
    }
    check(none == nil && names == ["5041592E535A54", "4150312E5748435443"], "City Union-only card read as local")
    check(!names.contains("4F43") && !names.contains("50424F43"), "Core NFC selected an unlisted Beijing name")

    // Built-in reads never select OC/PBOC, so a Beijing card is for external readers only.
    let beijing = cards[2], beijingAID = beijing["aid"] as! String
    let builtIn = NFCISO7816Tag(); builtIn.selectsUnlistedApplications = false
    builtIn.available = [beijingAID]; builtIn.balances = [beijingAID: Data(hexString: "800004D2")]
    builtIn.binaryFiles = [beijingAID: [beijing["sfi"] as! Int: Data(hexString: beijing["info"] as! String)]]
    do { _ = try await ChineseLocalDecoder.decode(tag: .iso7816(builtIn), scannedAt: Date()); preconditionFailure("Core NFC read Beijing") }
    catch NFCTestError.unsupportedCard { }
    check(!builtIn.selectedAIDs.contains("4F43") && !builtIn.selectedAIDs.contains("50424F43"), "Core NFC selected an unlisted Beijing name")

    var infoCU = Data(repeating: 0, count: 30); infoCU.replaceSubrange(2..<4, with: Data(hexString: "2000")); infoCU[19] = 1
    var infoTU = infoCU; infoTU.replaceSubrange(2..<4, with: Data(hexString: "2900"))
    infoTU.replaceSubrange(10..<20, with: Data(hexString: "03100000000000000001"))

    // (a) City Union only: read by the City Union reader; the local reader afterwards changes nothing.
    let cityUnion = NFCISO7816Tag(); cityUnion.selectsUnlistedApplications = false
    cityUnion.available = [cu]; cityUnion.info = [cu: infoCU]
    let primary = try await ChineseTransitDecoder.decode(tag: .iso7816(cityUnion), scannedAt: Date())
    check(primary.applications?.count == 1 && primary.applications?[0].isCityUnion == true, "City Union-only card not read")
    check(!cityUnion.selectedAIDs.contains(where: { localAIDs.contains($0) }), "Local SELECT before the City Union read")
    let readCount = cityUnion.selectedAIDs.count
    let kept = await ChineseLocalDecoder.addingLocalApplication(to: primary, tag: .iso7816(cityUnion))
    check(kept.applications == primary.applications && kept.balanceText == primary.balanceText
          && kept.selectedAID == cu && kept.resultFields.map(\.title) == primary.resultFields.map(\.title), "Local reader changed a City Union result")
    check(Array(cityUnion.selectedAIDs.dropFirst(readCount)) == ["5041592E535A54", "4150312E5748435443", "5041592E41505059", "5041592E5449434C", "535558494E2E4444463031"],
          "Unexpected local SELECTs on Core NFC")

    // (b) Shenzhen Tong beside City Union and T-Union: all three views, T-Union stays primary.
    let shenzhen = cards[0], szt = shenzhen["aid"] as! String
    let dual = NFCISO7816Tag(); dual.selectsUnlistedApplications = false
    dual.available = [cu, tu, szt]; dual.info = [cu: infoCU, tu: infoTU]
    dual.balances = [szt: Data(hexString: "800004D2")]
    dual.binaryFiles = [szt: [shenzhen["sfi"] as! Int: Data(hexString: shenzhen["info"] as! String)]]
    dual.files = [szt: [24: histories.prefix(2).map { Data(hexString: $0["hex"] as! String) }]]
    let mainland = try await ChineseTransitDecoder.decode(tag: .iso7816(dual), scannedAt: Date())
    let both = await ChineseLocalDecoder.addingLocalApplication(to: mainland, tag: .iso7816(dual))
    let apps = both.applications ?? []
    check(apps.count == 3 && apps.filter(\.isCityUnion).count == 1 && apps.filter(\.isTUnion).count == 1, "City Union / T-Union view lost")
    check(apps.contains { $0.cardFamily == "Shenzhen Tong" && $0.selectedAID == szt && $0.records.count == 2 && $0.balanceText == "CNY 12.34" },
          "Local view lost beside City Union / T-Union")
    check(both.selectedAID == tu && both.cardFamily == mainland.cardFamily && both.realSerialNumber == mainland.realSerialNumber
          && both.balanceText == mainland.balanceText, "Local application replaced the T-Union primary")
    check(both.resultFields.filter { $0.title.hasPrefix("City Union · ") }.count == mainland.resultFields.filter { $0.title.hasPrefix("City Union · ") }.count,
          "City Union fields duplicated")
    check(both.resultFields.contains { $0.title == "Shenzhen Tong · Card Number" && $0.value == shenzhen["serial"] as! String }, "Local fields missing")
    check(!dual.selectedAIDs.contains("4F43") && !dual.selectedAIDs.contains("50424F43"), "Core NFC selected an unlisted Beijing name")
    let stored = try JSONDecoder().decode([TransitApplication].self, from: JSONEncoder().encode(apps))
    check(stored == apps, "Combined local application lost in storage")
    print("PASS: City Union read first; local application added beside City Union / T-Union")
}

/// Lingnan Pass: details in PAY.APPY, purse and history in PAY.TICL; pairs with Octopus like T-Union.
@MainActor func testLingnanPass(fixture: [String: Any], histories: [[String: Any]]) async throws {
    let ticl = "5041592E5449434C", appy = "5041592E41505059", tu = TUnionDecoder.applicationAID
    // A real PAY.TICL SELECT reply (flutter_nfc_kit issue #32). Its 9F0C is not the card details file.
    let ticlFCI = Data(hexString: "6f3484085041592e5449434ca5289f0801029f0c21ffffffffffffffff000000000000000000000000000000002019082400000186a0")
    let lingnan = (fixture["cards"] as! [[String: Any]])[3]
    let info = Data(hexString: lingnan["info"] as! String)
    let proprietary = Data([0xA5, UInt8(info.count + 3), 0x9F, 0x0C, UInt8(info.count)]) + info
    let appyFCI = Data([0x6F, UInt8(10 + proprietary.count), 0x84, 0x08]) + Data(hexString: appy) + proprietary
    let records = histories.prefix(3).map { Data(hexString: $0["hex"] as! String) }

    // (a) A Lingnan-only card on Core NFC: details from PAY.APPY's FCI, purse and history from PAY.TICL.
    let card = NFCISO7816Tag(); card.selectsUnlistedApplications = false; card.initialSelectedAID = appy
    card.available = [appy, ticl]; card.selectReplies = [appy: appyFCI, ticl: ticlFCI]
    card.balances = [ticl: Data(hexString: "00000BB8")]
    card.files = [ticl: [24: records]]
    let read = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date())
    check(read.cardFamily == "Lingnan Pass" && read.selectedAID == ticl && read.region == lingnan["issuer"] as? String, "Lingnan identity")
    check(read.resultFields.contains { $0.title == "Brand" && $0.value == lingnan["issuer"] as? String }
          && read.resultFields.contains { $0.title == "Issuing City" && $0.value == lingnan["city"] as? String }, "Lingnan member card")
    check(read.balanceText == "CNY 30", "Lingnan balance \(read.balanceText ?? "nil")")
    check(read.realSerialNumber == "5123456789", "Lingnan card number")
    // Bytes 20-23 hold a date-like decoy: Trip Reader reads only the expiry, at bytes 27-30.
    check(!read.resultFields.contains { $0.title == "Issue Date" }
          && read.resultFields.contains { $0.title == "Expiry Date" && $0.value == lingnan["expiry"] as? String }, "Lingnan dates")
    check(read.rawTransactions.count == 3 && read.applications?.count == 1 && read.applications![0].isLingnan
          && read.applications![0].records.allSatisfy { $0.sfi == 0x18 && $0.kind == .transaction }, "Lingnan history")
    check(Array(card.selectedAIDs.prefix(4)) == ["5041592E535A54", "4150312E5748435443", appy, ticl], "Lingnan SELECT order \(card.selectedAIDs)")
    check(!card.selectedAIDs.contains("4F43") && !card.selectedAIDs.contains("50424F43"), "Core NFC selected an unlisted Beijing name")
    check(read.rawSections.first?.fields.contains { $0.value == appy } == true
          && read.rawSections.first?.fields.contains { $0.value == appyFCI.hexString } == true, "PAY.APPY selection not kept for diagnostics")
    check(!card.commands.contains { $0.instructionCode == 0xA4 && $0.p1Parameter == 0 }, "Lingnan read selected the master file")
    check(card.commands.allSatisfy { [UInt8(0xA4), 0xB0, 0xB2, 0x5C].contains($0.instructionCode) }, "Unexpected APDU")
    let stored = try JSONDecoder().decode([TransitApplication].self, from: JSONEncoder().encode(read.applications!))
    check(stored == read.applications, "Lingnan backup lost source records")

    // (a2) The full SFI 15 details are preferred over the FCI copy.
    var guangzhou = info; guangzhou[49] = 0x01; guangzhou.replaceSubrange(11..<16, with: Data(hexString: "5100000001"))
    let full = NFCISO7816Tag(); full.selectsUnlistedApplications = false; full.initialSelectedAID = appy
    full.available = [appy, ticl]; full.selectReplies = [appy: appyFCI, ticl: ticlFCI]
    full.binaryFiles = [appy: [0x15: guangzhou]]; full.balances = [ticl: Data(hexString: "00000BB8")]
    let preferred = try await ChineseLocalDecoder.decode(tag: .iso7816(full), scannedAt: Date())
    check(preferred.realSerialNumber == "5100000001" && preferred.region == "羊城通"
          && preferred.resultFields.contains { $0.title == "Issuing City" && $0.value == "广州市" }, "PAY.APPY SFI 15 not preferred")

    // (b) The real PAY.TICL reply alone: balance read, its FCI bytes are not taken as card number or dates.
    let ticlOnly = NFCISO7816Tag(); ticlOnly.selectsUnlistedApplications = false; ticlOnly.initialSelectedAID = ticl
    ticlOnly.available = [ticl]; ticlOnly.selectReplies = [ticl: ticlFCI]
    ticlOnly.balances = [ticl: Data(hexString: "000186A0")]
    let plain = try await ChineseLocalDecoder.decode(tag: .iso7816(ticlOnly), scannedAt: Date())
    check(plain.cardFamily == "Lingnan Pass" && plain.selectedAID == ticl && plain.balanceText == "CNY 1000", "PAY.TICL-only card")
    check(plain.realSerialNumber == nil && !plain.resultFields.contains { $0.title == "Issue Date" || $0.title == "Expiry Date" },
          "PAY.TICL FCI misread as card details")
    ticlOnly.failBalances = true
    do { _ = try await ChineseLocalDecoder.decode(tag: .iso7816(ticlOnly), scannedAt: Date()); preconditionFailure("Lingnan read without a balance") }
    catch NFCTestError.unsupportedCard { }

    // (c) T-Union with Lingnan Pass on one card: T-Union is read first and stays primary.
    var infoTU = Data(repeating: 0, count: 30); infoTU.replaceSubrange(2..<4, with: Data(hexString: "2900")); infoTU[19] = 1
    infoTU.replaceSubrange(10..<20, with: Data(hexString: "03100000000000000001"))
    let both = NFCISO7816Tag(); both.selectsUnlistedApplications = false; both.initialSelectedAID = tu
    both.available = [tu, appy, ticl]; both.info = [tu: infoTU]; both.selectReplies = [appy: appyFCI, ticl: ticlFCI]
    both.balances = [ticl: Data(hexString: "00000BB8")]; both.files = [ticl: [24: records]]
    let mainland = try await ChineseTransitDecoder.decode(tag: .iso7816(both), scannedAt: Date())
    check(!both.selectedAIDs.prefix(both.selectedAIDs.firstIndex(of: "5041592E535A54") ?? both.selectedAIDs.count).contains(appy),
          "Lingnan SELECT before the T-Union read")
    let withLocal = await ChineseLocalDecoder.addingLocalApplication(to: mainland, tag: .iso7816(both))
    check(withLocal.applications?.count == 2 && withLocal.applications!.contains(where: \.isTUnion)
          && withLocal.applications!.contains(where: \.isLingnan), "T-Union + Lingnan views")
    check(withLocal.selectedAID == tu && withLocal.balanceText == mainland.balanceText && withLocal.cardFamily == mainland.cardFamily,
          "Lingnan replaced the T-Union primary")

    // (d) 岭南通·八达通: Lingnan Pass beside Octopus becomes one card with two views, in either order.
    let octopus = snapshot(nil, serial: nil, balance: "HKD 50", records: [record(Data(repeating: 1, count: 16), sfi: 0)])
    var rated = octopus
    rated.exchangeRate = OctopusExchangeRate(rate: "0.839", validUntil: nil)
    rated.applications = [TransitApplication(snapshot: rated, records: octopus.applications![0].records)]
    for pair in [[read, octopus], [rated, read]] {
        let reader = NFCTransitReader(); reader.startScanning()
        let session = reader.session!
        reader.accept(pair[0], session: session)
        check(reader.isScanning && reader.latestSnapshot == nil, "Lingnan / Octopus did not check the other interface")
        check(session.pollingOption == (pair[0].technology == "FeliCa" ? [.iso14443] : [.iso18092]), "Wrong companion protocol polled")
        reader.accept(pair[1], session: session)
        let combined = reader.latestSnapshot
        check(!reader.isScanning && combined?.applications?.count == 2, "Octopus + Lingnan not combined")
        check(combined?.cardFamily == "Octopus + Lingnan Pass" && combined?.balanceText == "HKD 50", "Octopus + Lingnan family or HKD balance")
        check(combined?.balanceDetail?.contains("Lingnan Pass: CNY 30") == true, "Lingnan balance missing from the combined card")
        // The separate Lingnan purse is never shown as the CN¥ side of an Octopus – T-Union card.
        check(DualCurrencyBalance(applications: combined?.applications)?.yuanBalance == nil, "Lingnan purse shown as a CN¥ balance")
        let wallet = Wallet(); wallet.upsert(snapshot: combined!); wallet.upsert(snapshot: read)
        check(wallet.cards.count == 1 && wallet.cards[0].applications?.count == 2, "Lingnan rescan split the Octopus card")
    }
    // A Shenzhen Tong read does not pair with Octopus (unchanged).
    check(!TransitApplication(snapshot: snapshot("5041592E535A54", serial: "1")).isLingnan, "Shenzhen counted as Lingnan")
    print("PASS: Lingnan Pass only, PAY.TICL reply, beside T-Union and beside Octopus")
}

/// Macau Pass co-branded cards: the local purse (Lingnan Pass, Shenzhen Tong) is added after the Macau read; Macau stays primary.
@MainActor func testChineseLocalBesideMacauPass(fixture: [String: Any], histories: [[String: Any]]) async throws {
    let macauAID = "B0C4C3C5CDA8C7AEB0FC", tu = TUnionDecoder.applicationAID
    let ticl = "5041592E5449434C", appy = "5041592E41505059"
    let cards = fixture["cards"] as! [[String: Any]]
    let lingnan = cards[3], shenzhen = cards[0], szt = shenzhen["aid"] as! String
    let info = Data(hexString: lingnan["info"] as! String)
    let proprietary = Data([0xA5, UInt8(info.count + 3), 0x9F, 0x0C, UInt8(info.count)]) + info
    let appyFCI = Data([0x6F, UInt8(10 + proprietary.count), 0x84, 0x08]) + Data(hexString: appy) + proprietary
    let records = histories.prefix(2).map { Data(hexString: $0["hex"] as! String) }
    // What MacauPassDecoder returns (its own fixture covers the read itself).
    var macau = TransitCardSnapshot(technology: "ISO7816", cardFamily: "Macau Pass", identifierLabel: "Application Serial",
        identifierValue: "12ABCDEF", rawIdentifierValue: "01020304", pmm: nil, systemCode: nil, selectedAID: macauAID,
        balanceText: "MOP 113.40", balanceDetail: "Stored-value balance excluding the MOP 10 reserve.", realSerialNumber: "12ABCDEF",
        region: "Macau", resultFields: [ResultField(title: "Brand", value: "Macau Pass")], rawSections: [],
        rawTransactions: [], rawTransitHistory: [], scannedAt: Date(timeIntervalSince1970: 100))
    macau.applications = [TransitApplication(snapshot: macau, cityCode: "0446", records: [])]

    // (a) 澳门通 with Lingnan Pass: both purses, Macau primary and its MOP balance shown.
    let card = NFCISO7816Tag(); card.selectsUnlistedApplications = false; card.initialSelectedAID = macauAID
    card.available = [macauAID, appy, ticl]; card.selectReplies = [appy: appyFCI]
    card.balances = [ticl: Data(hexString: "00000BB8")]; card.files = [ticl: [24: records]]
    let both = await ChineseLocalDecoder.addingLocalApplication(to: macau, tag: .iso7816(card))
    let apps = both.applications ?? []
    check(apps.count == 2 && apps.filter(\.isMacauPass).count == 1 && apps.filter(\.isLingnan).count == 1, "Macau + Lingnan views")
    check(both.selectedAID == macauAID && both.cardFamily == "Macau Pass" && both.balanceText == "MOP 113.40"
          && both.realSerialNumber == "12ABCDEF", "Lingnan replaced the Macau primary")
    check(TransitApplication.primary(in: apps)?.isMacauPass == true, "Macau not primary")
    check(both.balanceDetail?.contains("Lingnan Pass: CNY 30") == true && both.balanceDetail?.contains("Macau Pass: MOP 113.40") == true,
          "Both purses not listed \(both.balanceDetail ?? "nil")")
    check(both.resultFields.contains { $0.title == "Lingnan Pass · Card Number" && $0.value == "5123456789" }, "Lingnan fields missing")
    check(!card.selectedAIDs.contains("4F43") && !card.selectedAIDs.contains("50424F43"), "Core NFC selected an unlisted Beijing name")
    // One physical card: a later Macau-only or Lingnan-only scan updates the same wallet card.
    let lingnanOnly = try await ChineseLocalDecoder.decode(tag: .iso7816(card), scannedAt: Date(timeIntervalSince1970: 200))
    let wallet = Wallet(); wallet.upsert(snapshot: both); wallet.upsert(snapshot: macau); wallet.upsert(snapshot: lingnanOnly)
    check(wallet.cards.count == 1 && wallet.cards[0].applications?.count == 2, "Macau + Lingnan rescans split the wallet card")
    let stored = try JSONDecoder().decode([TransitApplication].self, from: JSONEncoder().encode(apps))
    check(stored == apps, "Macau + Lingnan lost in storage")

    // (b) Macau Pass with T-Union and Shenzhen Tong: three separate purses, one wallet card, no duplicate T-Union view.
    var infoTU = Data(repeating: 0, count: 30); infoTU.replaceSubrange(2..<4, with: Data(hexString: "2900")); infoTU[19] = 1
    infoTU.replaceSubrange(10..<20, with: Data(hexString: "03100000000000000001"))
    let triple = NFCISO7816Tag(); triple.selectsUnlistedApplications = false; triple.initialSelectedAID = tu
    triple.available = [macauAID, tu, szt]; triple.info = [tu: infoTU]
    triple.balances = [szt: Data(hexString: "800004D2")]
    triple.binaryFiles = [szt: [shenzhen["sfi"] as! Int: Data(hexString: shenzhen["info"] as! String)]]
    triple.files = [szt: [24: records]]
    let tunion = try await ChineseTransitDecoder.decode(tag: .iso7816(triple), scannedAt: Date(timeIntervalSince1970: 100))
    let macauTU = TransitCardSnapshot.combining([macau, tunion])!
    let all = await ChineseLocalDecoder.addingLocalApplication(to: macauTU, tag: .iso7816(triple))
    let tripleApps = all.applications ?? []
    check(tripleApps.count == 3 && tripleApps.filter(\.isMacauPass).count == 1 && tripleApps.filter(\.isTUnion).count == 1
          && tripleApps.filter { $0.selectedAID == szt }.count == 1, "Macau + T-Union + Shenzhen views \(tripleApps.map(\.id))")
    check(all.selectedAID == macauAID && all.balanceText == "MOP 113.40" && all.cardFamily == "Macau Pass", "Shenzhen replaced the Macau primary")
    check(all.resultFields.filter { $0.title.hasPrefix("T-Union · ") }.count == macauTU.resultFields.filter { $0.title.hasPrefix("T-Union · ") }.count,
          "T-Union fields duplicated")
    check(all.resultFields.contains { $0.title == "Shenzhen Tong · Card Number" }, "Shenzhen fields missing")
    let tripleWallet = Wallet(); tripleWallet.upsert(snapshot: all); tripleWallet.upsert(snapshot: macauTU)
    check(tripleWallet.cards.count == 1 && tripleWallet.cards[0].applications?.count == 3, "Macau + T-Union + Shenzhen split the wallet card")

    // (c) A Macau card without a local purse is unchanged.
    let plain = NFCISO7816Tag(); plain.selectsUnlistedApplications = false; plain.initialSelectedAID = macauAID; plain.available = [macauAID]
    let unchanged = await ChineseLocalDecoder.addingLocalApplication(to: macau, tag: .iso7816(plain))
    check(unchanged.applications == macau.applications && unchanged.balanceText == macau.balanceText
          && unchanged.resultFields.map(\.title) == macau.resultFields.map(\.title), "Local reader changed a Macau-only result")
    print("PASS: local purse added beside Macau Pass (Lingnan, T-Union + Shenzhen); Macau stays primary")
}
