import Foundation

/// Independent implementation of public PBOC wire facts; see docs/decoding/china-local.md.
enum ChineseLocalProtocol {
    struct SuzhouPIN {
        let cardInfo: Data
        let digits: Data

        init?(cardInfo: Data, pin: String) {
            guard cardInfo.count == 30, pin.utf8.count == 6, pin.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
            self.cardInfo = cardInfo
            self.digits = ChineseLocalProtocol.unhex(pin)
        }
    }
    @TaskLocal static var suzhouPIN: SuzhouPIN?
    enum Kind: String, CaseIterable {
        // Specific names before Beijing's generic short ones.
        case shenzhen, wuhan, lingnan, suzhou, beijing
        /// A purse found by file ID whose application gives no name that identifies the issuer.
        case unnamed
        var aids: [String] {
            switch self {
            case .shenzhen: return ["5041592E535A54"] // PAY.SZT
            case .wuhan: return ["4150312E5748435443"] // AP1.WHCTC
            // The purse is PAY.TICL; PAY.APPY holds the card details (and is tried for the purse when TICL is absent).
            case .lingnan: return [Self.lingnanPurseAID, Self.lingnanInfoAID]
            case .suzhou: return ["535558494E2E4444463031"]
            case .beijing: return ["4F43", "50424F43"] // OC / PBOC (external readers on iOS)
            case .unnamed: return []
            }
        }
        static let lingnanPurseAID = "5041592E5449434C" // PAY.TICL
        static let lingnanInfoAID = "5041592E41505059" // PAY.APPY
        var family: String {
            switch self {
            case .shenzhen: return "Shenzhen Tong"; case .wuhan: return "Wuhan Tong"
            case .lingnan: return "Lingnan Pass"; case .beijing: return "Beijing Yikatong"
            case .suzhou: return "Suzhou Citizen Card"; case .unnamed: return "Mainland Transit Card"
            }
        }
        var city: String? {
            switch self { case .shenzhen: return "Shenzhen"; case .wuhan: return "Wuhan"; case .lingnan: return "Guangzhou"; case .suzhou: return "Suzhou"; case .beijing: return "Beijing"; case .unnamed: return nil }
        }
        static func from(family: String) -> Kind? { allCases.first { $0.family.lowercased() == family.lowercased() } }
    }
    /// The standard purse directory (DF 1001 of the master file), reported as the AID of a purse read there.
    static let purseDF = "1001"
    /// Applications with their own readers (T-Union, City Union, Macau Pass, Tianfu Tong). On such a card DF 1001 is not another purse.
    private static let otherPurses = ["A000000632010105", "A00000000386980701", "B0C4C3C5CDA8C7AEB0FC", "D156000015B9ABB9B2D3A6D3C3"]
    /// Lingnan Pass member cards by issuer code (byte 49 of the PAY.APPY details), with their issuing city.
    /// Codes and names as Trip Reader shows them; see docs/decoding/china-local.md.
    static let lingnanIssuers: [Int: (card: String, city: String)] = [
        1: ("羊城通", "广州市"), 17: ("广佛通", "佛山市"), 48: ("红海通", "汕尾市"), 53: ("五邑通", "江门市"),
        64: ("肇庆通", "肇庆市"), 72: ("惠州通", "惠州市"), 80: ("湛江通", "湛江市"), 82: ("韶州通", "韶关市"),
        83: ("河源通", "河源市"), 84: ("漠江通", "阳江市"), 85: ("广达通", "清远市"), 86: ("茂名通", "茂名市"),
        87: ("嘉应通", "梅州市"), 89: ("榕江通", "揭阳市"), 96: ("云浮通", "云浮市"), 97: ("潮州通", "潮州市"),
    ]
    /// The city of a Lingnan Pass ledger record, from the leading terminal bytes 10-12.
    static func lingnanRecordCity(_ bytes: Data) -> String? {
        guard bytes.count == 23 else { return nil }
        let bytes = Array(bytes)
        switch bytes[10] {
        case 0x01: return bytes[12] == 0 ? "广州市" : "广东省"
        case 0x88: return lingnanIssuers[Int(bytes[11])]?.city
        default: return nil
        }
    }
    struct File { let sfi: Int; let data: Data }
    struct Record { let number: Int; let data: Data }
    struct Result {
        let kind: Kind; let aid: String; let selection: Data; let balance: Data?; let balanceMinor: Int64?
        let serial: String?; let issueDate: String?; let expiryDate: String?
        let files: [File]; let records: [Record]
        /// Another application of the card that supplied its details (Lingnan Pass: PAY.APPY).
        var infoAID: String? = nil; var infoSelection: Data? = nil
        /// Lingnan Pass issuer code; `lingnanIssuers` names the known ones.
        var issuer: Int? = nil
        var balanceAccess: String? = nil
    }
    struct History {
        let date: Date; let amountMinor: Int64?; let type: UInt8; let terminal: String; let counter: Int
    }
    static func balanceMinor(_ bytes: Data) -> Int64? {
        guard bytes.count == 4, !bytes.allSatisfy({ $0 == 255 }) else { return nil }
        // Bit 31 is a flag. The remaining 31 bits are signed (overdrafts exist).
        let value = uint(bytes) & 0x7FFFFFFF
        return value & 0x40000000 == 0 ? value : value - 0x80000000
    }
    /// Fen from an older Shenzhen Tong purse block: tenths of a yuan, stored 350 above the balance as Octopus once did.
    static func shenzhenFeliCaBalanceMinor(_ block: Data) -> Int64? {
        guard block.count == 16 else { return nil }
        let stored = block.prefix(4).reduce(Int64(0)) { ($0 << 8) | Int64($1) }
        // Outside any purse limit, the block holds something else.
        return (1...100_000).contains(stored) ? (stored - 350) * 10 : nil
    }
    static func history(_ bytes: Data, kind: Kind? = nil) -> History? {
        let amountOffset = kind == .suzhou ? 6 : 5
        guard bytes.count == 23, let date = bcdDate(Data(bytes.suffix(7))),
              uint(bytes.subdata(in: amountOffset..<9)) <= Int32.max else { return nil }
        let type = bytes[9]; let amount = uint(bytes.subdata(in: amountOffset..<9))
        return History(date: date, amountMinor: type == 2 ? amount : [UInt8(6), 9].contains(type) ? -amount : nil,
                       type: type, terminal: hex(bytes.subdata(in: 10..<16)), counter: Int(uint(Data(bytes.prefix(2)))))
    }
    /// Readable application name for the debug log ("PAY.TICL"); AIDs are public, not card data.
    static func name(_ aid: String) -> String {
        let bytes = unhex(aid)
        guard bytes.allSatisfy({ (0x20..<0x7F).contains($0) }) else { return aid }
        return String(decoding: bytes, as: UTF8.self) + " (" + aid + ")"
    }
    /// Core NFC can select only the Info.plist AIDs, so built-in reads pass [.shenzhen, .wuhan, .lingnan].
    /// `log` receives the applications tried and their status words (never card data).
    static func read(kinds: [Kind] = Kind.allCases, log: ((String) -> Void)? = nil, suzhouPIN: SuzhouPIN? = nil,
                     exchange: (Data) async throws -> (Data, UInt8, UInt8)) async -> Result? {
        var lastStatus: UInt16?
        var status: String { lastStatus.map { String(format: "SW %04X", $0) } ?? "no reply" }
        func command(_ request: Data) async -> Data? {
            var current = request; var output = Data(); var corrected = false
            for _ in 0..<16 {
                let reply: (Data, UInt8, UInt8)
                do { reply = try await exchange(current) } catch { lastStatus = nil; return nil }
                let (body, sw1, sw2) = reply
                lastStatus = UInt16(sw1) << 8 | UInt16(sw2)
                if sw1 == 0x6C, !corrected {
                    current[current.count - 1] = sw2; corrected = true; continue
                }
                guard (sw1 == 0x90 && sw2 == 0) || sw1 == 0x61, output.count + body.count <= 2048 else { return nil }
                output += body
                if sw1 == 0x90 { return output }
                current = Data([0, 0xC0, 0, 0, sw2]); corrected = false
            }
            return nil
        }
        func select(_ aid: String) async -> Data? {
            let name = unhex(aid)
            return await command(Data([0, 0xA4, 4, 0, UInt8(name.count)]) + name + Data([0]))
        }
        /// Ledger records from the current application, or `first` if its record 1 was already read.
        func ledger(_ recordP2: UInt8, first: Data?) async -> [Record] {
            var records: [Record] = []
            for number in 1...30 {
                let payload = number == 1 ? first : await command(Data([0, 0xB2, UInt8(number), recordP2, 23]))
                guard let bytes = payload, bytes.count == 23, !bytes.allSatisfy({ $0 == 0 || $0 == 255 }) else { break }
                records.append(Record(number: number, data: bytes))
            }
            return records
        }
        var named: Kind?
        /// The purse of a card that answers by file ID rather than by application name: master file
        /// 3F00, then DF 1001. Beijing cards keep their details in the master file.
        func readByFileID() async -> Result? {
            guard named == nil || named == .shenzhen || named == .beijing else { return nil }
            for aid in otherPurses where await select(aid) != nil { return nil }
            if await command(Data([0, 0xA4, 0, 0, 2, 0x3F, 0, 0])) == nil {
                guard await select("315041592E5359532E4444463031") != nil else {
                    log?("Purse by file ID: master file \(status)")
                    return nil
                }
            }
            func file(_ sfi: Int) async -> Data? { await command(Data([0, 0xB0, UInt8(0x80 | sfi), 0, 0])) }
            func complete(_ details: (serial: String?, issue: String?, expiry: String?)) -> Bool {
                details.serial != nil && details.issue != nil && details.expiry != nil
            }
            let beijingInfo = await file(4)
            let beijing = metadata(kind: .beijing, info: beijingInfo, serialFile: nil, validityFile: nil, selection: Data())
            guard let selection = await command(Data([0, 0xA4, 0, 0, 2, 0x10, 1, 0])) else {
                log?("Purse by file ID: DF 1001 \(status)")
                return nil
            }
            let dfName = tlv(0x84, in: selection).map(hex)
            let kind: Kind = complete(beijing) ? .beijing
                : named == .shenzhen || dfName.map(Kind.shenzhen.aids.contains) == true ? .shenzhen : .unnamed
            let info = kind == .beijing ? beijingInfo : await file(0x15)
            let details = kind == .beijing ? beijing
                : metadata(kind: kind, info: info, serialFile: nil, validityFile: nil, selection: selection)
            log?("Purse by file ID: DF 1001 named \(dfName.map(name) ?? "nothing"); details " + (complete(details) ? "complete" : "incomplete"))
            // DF 1001 is common to many PBOC cards, so an unnamed one needs a complete details file.
            guard kind != .unnamed || complete(details),
                  let balance = await command(Data([0x80, 0x5C, 0, 2, 4])), let minor = balanceMinor(balance) else { return nil }
            var first = await command(Data([0, 0xB2, 1, 0xC4, 23]))
            if first == nil { first = await command(Data([0, 0xB2, 1, 0xC4, 0])) }
            let records = await ledger(0xC4, first: first)
            log?("\(kind.family): read by file ID; \(records.count) record(s)")
            return Result(kind: kind, aid: purseDF, selection: selection, balance: balance, balanceMinor: minor,
                          serial: details.serial, issueDate: details.issue, expiryDate: details.expiry,
                          files: info.map { [File(sfi: kind == .beijing ? 4 : 0x15, data: $0)] } ?? [], records: records)
        }
        for kind in kinds {
            // Lingnan Pass keeps its details in PAY.APPY: SFI 15 (Trip Reader reads all 70 bytes), else the
            // shorter FCI tag 9F0C copy that NFSee reads.
            var lingnanInfo: (selection: Data, info: Data?)?
            if kind == .lingnan {
                if let fci = await select(Kind.lingnanInfoAID) {
                    var info = await command(Data([0, 0xB0, 0x95, 0, 0]))
                    if info == nil { info = tlv(0x9F0C, in: fci) }
                    log?("\(kind.family): SELECT \(name(Kind.lingnanInfoAID)) \(status); details " + (info == nil ? "not readable" : "read (\(info!.count) bytes)"))
                    lingnanInfo = (fci, info)
                } else {
                    log?("\(kind.family): SELECT \(name(Kind.lingnanInfoAID)) \(status)")
                }
            }
            for aid in kind.aids {
                if kind == .lingnan, aid == Kind.lingnanInfoAID, lingnanInfo == nil { continue } // Already tried above.
                guard let selection = await select(aid) else {
                    log?("\(kind.family): SELECT \(name(aid)) \(status)")
                    continue
                }
                if named == nil { named = kind }
                var usesPurseDF = false
                let suzhouInfo = kind == .suzhou ? await command(Data([0, 0xB0, 0x95, 0, 0])) : nil
                var balanceCommand = Data([0x80, 0x5C, 0, kind == .suzhou ? 1 : 2, 4])
                var balance = await command(balanceCommand)
                if kind == .suzhou, lastStatus == 0x6A86 {
                    balanceCommand[3] = 2
                    balance = await command(balanceCommand)
                }
                var balanceAccess: String?
                if kind == .suzhou, lastStatus == 0x6982 {
                    balanceAccess = "Wallet PIN required"
                    if let suzhouPIN, suzhouInfo == suzhouPIN.cardInfo {
                        let verification = try? await exchange(Data([0, 0x20, 0, 0, 3]) + suzhouPIN.digits)
                        switch (verification?.1, verification?.2) {
                        case (0x90, 0):
                            balanceAccess = nil
                            balance = await command(balanceCommand)
                        case (0x69, 0x83), (0x63, 0xC0): balanceAccess = "Wallet PIN blocked"
                        default: balanceAccess = "Wallet PIN verification failed"
                        }
                    }
                }
                if balance == nil, kind == .beijing,
                   await command(Data([0, 0xA4, 0, 0, 2, 0x10, 1, 0])) != nil {
                    usesPurseDF = true
                    balance = await command(Data([0x80, 0x5C, 0, 2, 4]))
                }
                let minor = balance.flatMap(balanceMinor)
                guard minor != nil || kind == .suzhou else {
                    log?("\(kind.family): SELECT \(name(aid)) SW 9000; GET BALANCE " + (balance == nil ? status : "not a balance (\(balance!.count) bytes)"))
                    continue
                }
                func file(_ sfi: Int) async -> Data? {
                    _ = await select(aid)
                    if let bytes = await command(Data([0, 0xB0, UInt8(0x80 | sfi), 0, 0])) { return bytes }
                    // Some generations expose the same file by path rather than SFI.
                    for path in [Data([0x10, 1, 0, UInt8(sfi)]), Data([0, UInt8(sfi)])] {
                        _ = await select(aid)
                        if await command(Data([0, 0xA4, 8, 0, UInt8(path.count)]) + path + Data([0])) != nil,
                           let bytes = await command(Data([0, 0xB0, 0, 0, 0])) { return bytes }
                    }
                    if kind != .shenzhen, kind != .lingnan,
                       await command(Data([0, 0xA4, 0, 0, 2, 0x3F, 0, 0])) != nil {
                        return await command(Data([0, 0xB0, UInt8(0x80 | sfi), 0, 0]))
                    }
                    return nil
                }
                let infoSFI = kind == .beijing ? 4 : kind == .wuhan ? 5 : 0x15
                var files: [File] = []
                var info = kind == .lingnan ? lingnanInfo?.info : nil
                if kind == .suzhou { info = suzhouInfo }
                else if info == nil { info = await file(infoSFI) }
                if kind == .suzhou, minor == nil {
                    guard let info, info.count == 30, info.contains(where: { $0 != 0 && $0 != 0xFF }) else { continue }
                }
                if let info { files.append(File(sfi: infoSFI, data: info)) }
                let serialFile = kind == .wuhan ? await file(10) : nil
                if let serialFile { files.append(File(sfi: 10, data: serialFile)) }
                let validityFile = kind == .shenzhen ? await file(0x1A) : nil
                if let validityFile { files.append(File(sfi: 0x1A, data: validityFile)) }
                let metadata = metadata(kind: kind, info: info, serialFile: serialFile, validityFile: validityFile, selection: selection)
                // A generic short PBOC name alone is not evidence of a Beijing card.
                if kind == .beijing && (metadata.serial == nil || metadata.issue == nil || metadata.expiry == nil) { continue }
                if kind != .suzhou { _ = await select(aid) }
                if usesPurseDF { _ = await command(Data([0, 0xA4, 0, 0, 2, 0x10, 1, 0])) }
                var recordP2: UInt8 = 0xC4
                var firstRecord = await command(Data([0, 0xB2, 1, recordP2, 23]))
                if firstRecord == nil, kind != .suzhou {
                    for path in [Data([0x10, 1, 0, 0x18]), Data([0, 0x18])] {
                        _ = await select(aid)
                        if await command(Data([0, 0xA4, 8, 0, UInt8(path.count)]) + path + Data([0])) != nil {
                            recordP2 = 4
                            firstRecord = await command(Data([0, 0xB2, 1, recordP2, 23]))
                            if firstRecord != nil { break }
                        }
                    }
                }
                let records = await ledger(recordP2, first: firstRecord)
                log?("\(kind.family): read from \(name(aid)); \(records.count) record(s)"
                     + (metadata.serial == nil ? ", no card number" : "") + (info == nil ? ", no details file" : ""))
                var result = Result(kind: kind, aid: aid, selection: selection, balance: minor == nil ? nil : balance, balanceMinor: minor,
                                    serial: metadata.serial, issueDate: metadata.issue, expiryDate: metadata.expiry,
                                    files: files, records: records)
                result.balanceAccess = balanceAccess
                if kind == .lingnan, aid != Kind.lingnanInfoAID, let lingnanInfo {
                    result.infoAID = Kind.lingnanInfoAID; result.infoSelection = lingnanInfo.selection
                }
                if kind == .lingnan, let info, info.count > 49 { result.issuer = Int(info[info.startIndex + 49]) }
                return result
            }
        }
        return kinds.contains(.unnamed) ? await readByFileID() : nil
    }
    private static func metadata(kind: Kind, info: Data?, serialFile: Data?, validityFile: Data?,
                                 selection: Data) -> (serial: String?, issue: String?, expiry: String?) {
        let info = info ?? (kind == .shenzhen ? tlv(0x8C, in: selection) : nil)
        func date(_ offset: Int, in file: Data?) -> String? {
            guard let file, file.count >= offset + 4 else { return nil }
            let bytes = Data(file.dropFirst(offset).prefix(4))
            guard bcdDate(bytes + Data([0, 0, 0])) != nil else { return nil }
            let text = hex(bytes)
            return "\(text.prefix(4))-\(text.dropFirst(4).prefix(2))-\(text.suffix(2))"
        }
        var serial: String?
        switch kind {
        case .suzhou:
            if let info, info.count == 30 {
                let number = info.subdata(in: 10..<20)
                if validSerial(number), number.allSatisfy({ $0 >> 4 < 10 && $0 & 15 < 10 }) { serial = hex(number) }
            }
        case .shenzhen:
            if let info, info.count >= 20 {
                let bytes = info.subdata(in: 16..<20)
                if validSerial(bytes) {
                    let value = uint(Data(bytes.reversed())); let digits = String(value).compactMap(\.wholeNumberValue).reduce(0, +)
                    serial = "\(value)(\((10 - digits % 10) % 10))"
                }
            }
        case .wuhan: if let serialFile, serialFile.count >= 5, validSerial(Data(serialFile.prefix(5))) { serial = hex(Data(serialFile.prefix(5))) }
        case .beijing: if let info, info.count >= 32, validSerial(Data(info.prefix(8))) { serial = hex(Data(info.prefix(8))) }
        case .unnamed:
            // The whole card-number field; how an unknown issuer prints it is not known.
            if let info, info.count >= 28, validSerial(info.subdata(in: 10..<20)) { serial = hex(info.subdata(in: 10..<20)) }
        case .lingnan:
            // Card number: bytes 11-15 of the details (NFSee, Trip Reader).
            if let info, info.count >= 16 {
                let bytes = info.subdata(in: 11..<16)
                if validSerial(bytes) { serial = hex(bytes) }
            }
        }
        // Trip Reader reads only an expiry date for Lingnan Pass, at bytes 27-30.
        if kind == .lingnan { return (serial, nil, date(27, in: info)) }
        let issue = date(kind == .beijing ? 24 : 20, in: info)
        // Trip Reader takes the Shenzhen Tong expiry from SFI 1A bytes 4-7 when the card has that file.
        let expiry = (kind == .shenzhen ? date(4, in: validityFile) : nil) ?? date(kind == .beijing ? 28 : kind == .wuhan ? 16 : 24, in: info)
        guard issue == nil || expiry == nil || issue! <= expiry! else { return (serial, nil, nil) }
        return (serial, issue, expiry)
    }
    private static func validSerial(_ bytes: Data) -> Bool { bytes.contains { $0 != 0 } && bytes.contains { $0 != 255 } }
    private static func bcdDate(_ bytes: Data) -> Date? {
        guard bytes.count == 7, bytes.allSatisfy({ $0 >> 4 < 10 && $0 & 15 < 10 }) else { return nil }
        let text = hex(bytes); guard let year = Int(text.prefix(4)), (1900...2200).contains(year) else { return nil }
        let formatter = DateFormatter(); formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.calendar = Calendar(identifier: .gregorian); formatter.timeZone = TimeZone(identifier: "Asia/Shanghai")
        formatter.dateFormat = "yyyyMMddHHmmss"; formatter.isLenient = false
        guard let date = formatter.date(from: text), formatter.string(from: date) == text else { return nil }
        return date
    }
    /// `wanted` is the whole tag: 0x8C, or 0x9F0C for a two-byte tag.
    private static func tlv(_ wanted: Int, in bytes: Data, depth: Int = 0) -> Data? {
        guard depth < 8 else { return nil }
        let bytes = Array(bytes); var position = 0
        while position + 2 <= bytes.count {
            let first = bytes[position]; position += 1
            var tag = Int(first)
            if first & 31 == 31 {
                repeat {
                    guard position < bytes.count, tag <= 0xFFFFFF else { return nil }
                    tag = (tag << 8) | Int(bytes[position]); position += 1
                } while bytes[position - 1] & 128 != 0
            }
            guard position < bytes.count else { return nil }
            var length = Int(bytes[position]); position += 1
            if length & 128 != 0 {
                let count = length & 127; guard (1...2).contains(count), position + count <= bytes.count else { return nil }
                length = Int(uint(Data(bytes[position..<position + count]))); position += count
            }
            guard position + length <= bytes.count else { return nil }
            let body = Data(bytes[position..<position + length]); position += length
            if tag == wanted { return body }
            if first & 32 != 0, let found = tlv(wanted, in: body, depth: depth + 1) { return found }
        }
        return nil
    }
    private static func uint(_ bytes: Data) -> Int64 { bytes.reduce(0) { ($0 << 8) | Int64($1) } }
    private static func hex(_ bytes: Data) -> String { bytes.map { String(format: "%02X", $0) }.joined() }
    private static func unhex(_ text: String) -> Data {
        let chars = Array(text)
        return Data(stride(from: 0, to: chars.count, by: 2).map { UInt8(String(chars[$0...$0 + 1]), radix: 16)! })
    }
}
