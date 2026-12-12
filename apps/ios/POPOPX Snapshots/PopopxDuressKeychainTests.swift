//
//  PopopxDuressKeychainTests.swift
//  POPOPX Snapshot
//
// First coverage for the dual-password module's storage layer, added 2026-12-12 after the field report
// "the two codes cannot be saved / the Generate-now button does nothing" on a device build. These assertions
// run against the simulator's real Keychain through `PopopxDuressKeychain` — the behaviour under test is exactly
// the raw SecItem result, so a mocked Keychain would assert nothing. The device-only access-group branch of
// `baseQuery` is compiled out in the simulator; `-DuressKeychainProbe` (DEBUG launch argument) covers that half
// on real hardware.
//

import XCTest
@testable import POPOPX

final class PopopxDuressKeychainTests: XCTestCase {
    private let verifierAccount = "popopx.duress.test.verifier"
    private let phraseAccount = "popopx.duress.test.phrase"

    override func tearDown() {
        PopopxDuressKeychain.delete(verifierAccount)
        PopopxDuressKeychain.delete(phraseAccount)
        super.tearDown()
    }

    private func verifier(_ seed: UInt8) -> PopopxDuressVerifier {
        PopopxDuressVerifier(
            salt: Data(repeating: seed, count: PopopxDuressCrypto.saltBytes),
            hash: Data(repeating: seed &+ 1, count: PopopxDuressCrypto.hashBytes),
            iterations: 1_000
        )
    }

    func testVerifierWriteReadDeleteRoundtrip() {
        let record = verifier(7)
        XCTAssertTrue(PopopxDuressKeychain.write(record, account: verifierAccount))
        XCTAssertEqual(PopopxDuressKeychain.read(verifierAccount), record)
        XCTAssertTrue(PopopxDuressKeychain.delete(verifierAccount))
        XCTAssertNil(PopopxDuressKeychain.read(verifierAccount))
    }

    /// `write` is SecItemDelete-then-SecItemAdd; a second write must replace the record rather than trip over the
    /// duplicate-item status and leave the old value behind.
    func testVerifierWriteReplacesExistingRecord() {
        let first = verifier(1)
        let second = verifier(3)
        XCTAssertTrue(PopopxDuressKeychain.write(first, account: verifierAccount))
        XCTAssertTrue(PopopxDuressKeychain.write(second, account: verifierAccount))
        XCTAssertEqual(PopopxDuressKeychain.read(verifierAccount), second)
    }

    func testPlaintextPhraseRoundtrip() {
        let phrase = PopopxBIP39.englishWords.prefix(12).joined(separator: " ")
        XCTAssertTrue(PopopxDuressKeychain.writeString(phrase, account: phraseAccount))
        XCTAssertEqual(PopopxDuressKeychain.readString(phraseAccount), phrase)
    }

    /// The exact 立即生成 path of the field report: the manager generates a BIP-39 phrase and must land BOTH
    /// records (derived value + viewable plaintext) so `mnemonicConfigured` reads true afterwards. A pre-existing
    /// phrase in the host app is put back afterwards — this test must not charge the "generate" click for data loss.
    @MainActor
    func testGenerateMnemonicStoresBothRecords() async {
        let priorVerifier = PopopxDuressKeychain.read(PopopxDuressKeychain.mnemonicAccount)
        let priorPhrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)

        let manager = PopopxDuressAuthManager.shared
        manager.refreshConfiguration()
        XCTAssertFalse(manager.mnemonicConfigured)

        let words = await manager.generateMnemonic()
        XCTAssertEqual(words?.count, PopopxBIP39.wordCount)

        manager.refreshConfiguration()
        XCTAssertTrue(manager.mnemonicConfigured)
        let expected = PopopxBIP39.normalize((words ?? []).joined(separator: " "))
        XCTAssertEqual(PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount), expected)
        XCTAssertTrue(PopopxBIP39.validate(phrase: expected))

        if let priorVerifier {
            XCTAssertTrue(PopopxDuressKeychain.write(priorVerifier, account: PopopxDuressKeychain.mnemonicAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        }
        if let priorPhrase {
            XCTAssertTrue(PopopxDuressKeychain.writeString(priorPhrase, account: PopopxDuressKeychain.mnemonicPhraseAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        }
        manager.refreshConfiguration()
    }
}

/// The field report "the two codes cannot be saved" arrived with a "cannot write to secure storage" sentence even when the Keychain was healthy:
/// with the master switch off, `setDuressPin` used to throw exactly that, after `setNormalPin` had already written the regular record. The contract
/// after the fix: the refusal names the switch, and it comes before any write.
final class PopopxDuressSetupGuardTests: XCTestCase {
    private func verifier(_ seed: UInt8) -> PopopxDuressVerifier {
        PopopxDuressVerifier(
            salt: Data(repeating: seed, count: PopopxDuressCrypto.saltBytes),
            hash: Data(repeating: seed &+ 1, count: PopopxDuressCrypto.hashBytes),
            iterations: 1_000
        )
    }

    @MainActor
    func testSetDuressPinRefusesWhenSwitchOff() async {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorDuress = PopopxDuressKeychain.read(PopopxDuressKeychain.duressAccount)
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)

        manager.duressEnabled = false
        PopopxDuressKeychain.write(verifier(11), account: PopopxDuressKeychain.normalAccount)
        manager.refreshConfiguration()
        XCTAssertTrue(manager.normalConfigured)

        do {
            try await manager.setDuressPin("123456", confirming: "123456")
            XCTFail("setDuressPin must refuse while the master switch is off")
        } catch let error as PopopxDuressSetupError {
            XCTAssertEqual(error, .duressSwitchOff)
        } catch {
            XCTFail("unexpected error type: \(error)")
        }
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.duressAccount))

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        }
        if let priorDuress {
            XCTAssertTrue(PopopxDuressKeychain.write(priorDuress, account: PopopxDuressKeychain.duressAccount))
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }

    /// The second half-write path of the field report: the page's local gate validates only the two codes, never the confirmation
    /// fields, so a mistyped duress confirmation used to reach `setDuressPin` — after `setNormalPin` had already written the regular
    /// record and generated a phrase. `setBothPins` decides this before the first write; the assertion with teeth is the absence
    /// of all four records afterwards (the old two-call sequence leaves the regular pair behind).
    @MainActor
    func testMismatchedConfirmationWritesNothing() async {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)
        let priorDuress = PopopxDuressKeychain.read(PopopxDuressKeychain.duressAccount)
        let priorMnemonic = PopopxDuressKeychain.read(PopopxDuressKeychain.mnemonicAccount)
        let priorPhrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        manager.duressEnabled = true
        manager.refreshConfiguration()

        do {
            try await manager.setBothPins(
                normal: "135790",
                normalConfirm: "135790",
                duress: "246802",
                duressConfirm: "246801"
            )
            XCTFail("setBothPins must refuse a mistyped duress confirmation")
        } catch let error as PopopxDuressSetupError {
            XCTAssertEqual(error, .pinConfirmMismatch)
        } catch {
            XCTFail("unexpected error type: \(error)")
        }
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.normalAccount))
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.duressAccount))
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.mnemonicAccount))
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.mnemonicPhraseAccount))

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        }
        if let priorDuress {
            XCTAssertTrue(PopopxDuressKeychain.write(priorDuress, account: PopopxDuressKeychain.duressAccount))
        }
        if let priorMnemonic {
            XCTAssertTrue(PopopxDuressKeychain.write(priorMnemonic, account: PopopxDuressKeychain.mnemonicAccount))
        }
        if let priorPhrase {
            XCTAssertTrue(PopopxDuressKeychain.writeString(priorPhrase, account: PopopxDuressKeychain.mnemonicPhraseAccount))
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }

    /// The happy path the device report asked for: two valid, distinct codes really land in the Keychain, and the page's two
    /// status rows have something true to read back (“已设置”). The first write also generates the mnemonic pair along the way
    /// (`setNormalPin`'s documented side effect) — asserted here so the settings page can rely on the card flipping to “已生成.”
    @MainActor
    func testSetBothPinsWritesBothRecords() async throws {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)
        let priorDuress = PopopxDuressKeychain.read(PopopxDuressKeychain.duressAccount)
        let priorMnemonic = PopopxDuressKeychain.read(PopopxDuressKeychain.mnemonicAccount)
        let priorPhrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        manager.duressEnabled = true
        manager.refreshConfiguration()

        let generated = try await manager.setBothPins(
            normal: "135790",
            normalConfirm: "135790",
            duress: "246802",
            duressConfirm: "246802"
        )
        XCTAssertEqual(generated?.count, PopopxBIP39.wordCount)
        XCTAssertTrue(PopopxDuressKeychain.exists(PopopxDuressKeychain.normalAccount))
        XCTAssertTrue(PopopxDuressKeychain.exists(PopopxDuressKeychain.duressAccount))
        manager.refreshConfiguration()
        XCTAssertTrue(manager.normalConfigured)
        XCTAssertTrue(manager.duressConfigured)
        XCTAssertTrue(manager.mnemonicConfigured)

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        }
        if let priorDuress {
            XCTAssertTrue(PopopxDuressKeychain.write(priorDuress, account: PopopxDuressKeychain.duressAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        }
        if let priorMnemonic {
            XCTAssertTrue(PopopxDuressKeychain.write(priorMnemonic, account: PopopxDuressKeychain.mnemonicAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        }
        if let priorPhrase {
            XCTAssertTrue(PopopxDuressKeychain.writeString(priorPhrase, account: PopopxDuressKeychain.mnemonicPhraseAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }

    /// The exact pair from the second device report: with the six-box fields holding `111111` and `222222`, the write must
    /// land in one tap — the report saw "enter 6 digits" while both boxes were full, because the button used to validate
    /// state the SecureFields no longer shared with their display. The page now feeds the two visible strings into the
    /// transaction (confirmation arguments repeat them), so this call is exactly what the button performs.
    @MainActor
    func testSetBothPinsWritesTheFieldReportPair() async throws {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)
        let priorDuress = PopopxDuressKeychain.read(PopopxDuressKeychain.duressAccount)
        let priorMnemonic = PopopxDuressKeychain.read(PopopxDuressKeychain.mnemonicAccount)
        let priorPhrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        manager.duressEnabled = true
        manager.refreshConfiguration()

        let generated = try await manager.setBothPins(
            normal: "111111",
            normalConfirm: "111111",
            duress: "222222",
            duressConfirm: "222222"
        )
        XCTAssertEqual(generated?.count, PopopxBIP39.wordCount)
        XCTAssertTrue(PopopxDuressKeychain.exists(PopopxDuressKeychain.normalAccount))
        XCTAssertTrue(PopopxDuressKeychain.exists(PopopxDuressKeychain.duressAccount))
        manager.refreshConfiguration()
        XCTAssertTrue(manager.normalConfigured)
        XCTAssertTrue(manager.duressConfigured)

        // The returned phrase must actually verify, i.e. the codes really went through the same write path the page uses.
        let phrase = try XCTUnwrap(PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount))
        XCTAssertTrue(PopopxBIP39.validate(phrase: phrase))

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        }
        if let priorDuress {
            XCTAssertTrue(PopopxDuressKeychain.write(priorDuress, account: PopopxDuressKeychain.duressAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        }
        if let priorMnemonic {
            XCTAssertTrue(PopopxDuressKeychain.write(priorMnemonic, account: PopopxDuressKeychain.mnemonicAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        }
        if let priorPhrase {
            XCTAssertTrue(PopopxDuressKeychain.writeString(priorPhrase, account: PopopxDuressKeychain.mnemonicPhraseAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }

    /// Identical codes are refused by the transaction before the first write — the very gate the page now mirrors inline
    /// (`pinDraftRefusal`), with the assertion that it agreed with the manager and nothing reached the Keychain.
    @MainActor
    func testSetBothPinsRejectsIdenticalCodesWritesNothing() async {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)
        let priorDuress = PopopxDuressKeychain.read(PopopxDuressKeychain.duressAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.duressAccount)
        manager.duressEnabled = true
        manager.refreshConfiguration()

        do {
            try await manager.setBothPins(
                normal: "135790",
                normalConfirm: "135790",
                duress: "135790",
                duressConfirm: "135790"
            )
            XCTFail("setBothPins must refuse two identical codes")
        } catch let error as PopopxDuressSetupError {
            XCTAssertEqual(error, .pinsMustDiffer)
        } catch {
            XCTFail("unexpected error type: \(error)")
        }
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.normalAccount))
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.duressAccount))

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        }
        if let priorDuress {
            XCTAssertTrue(PopopxDuressKeychain.write(priorDuress, account: PopopxDuressKeychain.duressAccount))
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }

    /// The mnemonic card's “Generate now” row no longer waits for a normal code (the device report: the tap did nothing because
    /// the row was disabled while none existed). The manager contract behind that row: generation needs no codes and no identity —
    /// it is the first step, not a protected read — and it must leave the codes exactly as it found them.
    @MainActor
    func testGenerateMnemonicWorksWithoutNormalPin() async {
        let manager = PopopxDuressAuthManager.shared
        let priorEnabled = manager.duressEnabled
        let priorNormal = PopopxDuressKeychain.read(PopopxDuressKeychain.normalAccount)
        let priorMnemonic = PopopxDuressKeychain.read(PopopxDuressKeychain.mnemonicAccount)
        let priorPhrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.normalAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        manager.refreshConfiguration()
        XCTAssertFalse(manager.normalConfigured)

        let words = await manager.generateMnemonic()
        XCTAssertEqual(words?.count, PopopxBIP39.wordCount)
        XCTAssertTrue(manager.mnemonicConfigured)
        XCTAssertFalse(PopopxDuressKeychain.exists(PopopxDuressKeychain.normalAccount))
        let phrase = PopopxDuressKeychain.readString(PopopxDuressKeychain.mnemonicPhraseAccount)
        if let phrase { XCTAssertTrue(PopopxBIP39.validate(phrase: phrase)) }

        if let priorNormal {
            XCTAssertTrue(PopopxDuressKeychain.write(priorNormal, account: PopopxDuressKeychain.normalAccount))
        }
        if let priorMnemonic {
            XCTAssertTrue(PopopxDuressKeychain.write(priorMnemonic, account: PopopxDuressKeychain.mnemonicAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicAccount)
        }
        if let priorPhrase {
            XCTAssertTrue(PopopxDuressKeychain.writeString(priorPhrase, account: PopopxDuressKeychain.mnemonicPhraseAccount))
        } else {
            PopopxDuressKeychain.delete(PopopxDuressKeychain.mnemonicPhraseAccount)
        }
        manager.duressEnabled = priorEnabled
        manager.refreshConfiguration()
    }
}
