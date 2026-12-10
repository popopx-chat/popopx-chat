package chat.popopx.app.localai

import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxHealthTrendFacts
import chat.popopx.common.localai.PopopxHealthTrends
import chat.popopx.common.localai.PopopxLocalAIEngineState
import chat.popopx.common.localai.PopopxLocalAIPolicy
import chat.popopx.common.localai.PopopxLocalAIRouter
import chat.popopx.common.localai.PopopxLocalAITier
import chat.popopx.common.localai.PopopxLocalAIUnavailableReason
import chat.popopx.common.localai.PopopxLocalAIPrompts
import chat.popopx.common.localai.PopopxLocalTextEngine
import chat.popopx.common.localai.PopopxMacNodeLane
import chat.popopx.common.localai.PopopxMemorySnapshot
import chat.popopx.common.localai.PopopxMnnCatalog
import chat.popopx.common.localai.PopopxMnnCatalogError
import chat.popopx.common.localai.PopopxMnnCatalogFailure
import chat.popopx.common.localai.PopopxMnnCatalogVerifier
import chat.popopx.common.localai.PopopxMnnDownloadFailureKind
import chat.popopx.common.localai.PopopxMnnDownloadResult
import chat.popopx.common.localai.PopopxMnnEngine
import chat.popopx.common.localai.PopopxMnnError
import chat.popopx.common.localai.PopopxMnnFailure
import chat.popopx.common.localai.PopopxMnnFileEntry
import chat.popopx.common.localai.PopopxMnnFileTransport
import chat.popopx.common.localai.PopopxMnnLlmConfig
import chat.popopx.common.localai.PopopxMnnMemory
import chat.popopx.common.localai.PopopxMnnModelManager
import chat.popopx.common.localai.PopopxMnnNativeBridge
import chat.popopx.common.localai.PopopxMnnSealer
import chat.popopx.common.localai.PopopxMnnSealFailure
import chat.popopx.common.localai.PopopxMnnSecrets
import chat.popopx.common.localai.popopxMnnModelUpToDate
import chat.popopx.common.platform.settings
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The desktop battery for the local-inference lane: policy parsing, the rank-ordered router's
 * degradation, the OOM circuit breaker, the signed catalog's refusals, the PPXMNN1 seal, the
 * install/remove/purge lifecycle (against a test-signed catalog with tiny synthetic files, so no
 * network and no gigabytes are involved), the engine state machine over a fake bridge, and the
 * deterministic halves of the two business features.
 *
 * The install tests sign their own envelope with a freshly generated Ed25519 key: the manager's
 * pin is a constructor parameter precisely so the whole machinery can be exercised without
 * holding the production seed, which lives outside the repo.
 */
internal class PopopxLocalAITest {

  // MARK: Policy

  @Test
  fun policyParseFallsBackToAuto() {
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse(null))
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse(""))
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse("  auto  "))
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse("junk"))
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse("preferred:apple_on_device"))
    assertEquals(PopopxLocalAIPolicy.Auto, PopopxLocalAIPolicy.parse("preferred:"))
  }

  @Test
  fun policyStorageRoundTrips() {
    val cases = listOf(
      PopopxLocalAIPolicy.Auto,
      PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode),
      PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice),
      PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback),
    )
    for (policy in cases) {
      assertEquals(policy, PopopxLocalAIPolicy.parse(policy.storageValue))
    }
  }

  @Test
  fun policyStartRankCollapsesVacantAppleRank() {
    assertEquals(2, PopopxLocalAIPolicy.Auto.startRank)
    assertEquals(2, PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode).startRank)
    assertEquals(2, PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice).startRank)
    assertEquals(3, PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback).startRank)
  }

  // MARK: Router

  @Test
  fun routerDegradesFromModelToNull() {
    val engine = FakeEngine(PopopxLocalAITier.MnnOnDevice, PopopxLocalAIEngineState.Ready(), null)
    val router = PopopxLocalAIRouter({ listOf(engine) }, FakeMacLane(live = false), { PopopxLocalAIPolicy.Auto })
    assertNull(router.complete("hello"))
    engine.answer = "polished answer"
    assertEquals("polished answer", router.complete("hello"))
    engine.answer = "   "
    assertNull(router.complete("hello"), "blank answers count as no answer")
    assertNull(router.complete("   "))
  }

  @Test
  fun routerDropsAnEngineWhoseAnswerIsOnlyThinking() {
    // The one-sided ladder: an engine that only reasoned counts as no answer, never as text.
    val engine = FakeEngine(
      PopopxLocalAITier.MnnOnDevice,
      PopopxLocalAIEngineState.Ready(),
      "<think>Okay, let's see. The user wants a reply.",
    )
    val router = PopopxLocalAIRouter(
      { listOf(engine) }, FakeMacLane(live = false),
      { PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice) }
    )
    assertNull(router.complete("hello"))
  }

  @Test
  fun routerReturnsOnlyTheCleanedBody() {
    val engine = FakeEngine(
      PopopxLocalAITier.MnnOnDevice,
      PopopxLocalAIEngineState.Ready(),
      "<think>The user wants a greeting.</think>\n你好！很高兴收到你的消息。",
    )
    val router = PopopxLocalAIRouter(
      { listOf(engine) }, FakeMacLane(live = false),
      { PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice) }
    )
    assertEquals("你好！很高兴收到你的消息。", router.complete("hello"))
  }

  @Test
  fun theLocalPromptsForbidThinkingOutput() {
    val digest = PopopxLocalAIPrompts.chatDigest("alice: 明天见", "zh-Hans")
    assertTrue("Do not reason out loud" in digest, "the digest prompt lost its thinking guard")
    val facts = PopopxHealthTrendFacts(7, 7, 6, 5, 8_000, 4, 430, -2, 62, 1, "2026-12-10")
    val trends = PopopxLocalAIPrompts.healthTrends(facts, "zh-Hans")
    assertTrue("Do not reason out loud" in trends, "the health prompt lost its thinking guard")
  }

  @Test
  fun routerSkipsUnreadyEngineAndPinnedRulesSkipsModel() {
    val engine = FakeEngine(
      PopopxLocalAITier.MnnOnDevice,
      PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.NO_MODEL),
      "answer"
    )
    val auto = PopopxLocalAIRouter({ listOf(engine) }, FakeMacLane(live = false), { PopopxLocalAIPolicy.Auto })
    assertNull(auto.complete("hello"))
    engine.stateValue = PopopxLocalAIEngineState.Ready()
    val pinnedRules = PopopxLocalAIRouter(
      { listOf(engine) }, FakeMacLane(live = false),
      { PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback) }
    )
    assertNull(pinnedRules.complete("hello"), "a ready model must not answer when the user pinned rules")
  }

  @Test
  fun routerPinnedMnnNeverFallsBackToMac() {
    val lane = FakeMacLane(live = true)
    val engine = FakeEngine(
      PopopxLocalAITier.MnnOnDevice,
      PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.LOW_MEMORY),
      null
    )
    val router = PopopxLocalAIRouter(
      { listOf(engine) }, lane,
      { PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice) }
    )
    assertNull(router.complete("hello"), "a silent forward to the Mac is not a fallback")
    assertTrue(lane.dispatched.isEmpty())
  }

  @Test
  fun routerReportsAllTiersWithSelection() {
    val engine = FakeEngine(PopopxLocalAITier.MnnOnDevice, PopopxLocalAIEngineState.Ready(), "x")
    val router = PopopxLocalAIRouter(
      { listOf(engine) }, FakeMacLane(live = true),
      { PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice) }
    )
    val rows = router.reports()
    assertEquals(
      listOf(PopopxLocalAITier.MacNode, PopopxLocalAITier.MnnOnDevice, PopopxLocalAITier.RulesFallback),
      rows.map { it.tier }
    )
    assertEquals(listOf(false, true, false), rows.map { it.selected })
    assertIs<PopopxLocalAIEngineState.Ready>(rows[0].state)
    assertIs<PopopxLocalAIEngineState.Ready>(rows[2].state, "the rules tier always answers")
    val offline = PopopxLocalAIRouter(
      { emptyList() }, FakeMacLane(live = false),
      { PopopxLocalAIPolicy.Auto }
    ).reports()
    assertIs<PopopxLocalAIEngineState.Unavailable>(offline[0].state)
    assertEquals(
      PopopxLocalAIUnavailableReason.NO_MODEL,
      (offline[0].state as PopopxLocalAIEngineState.Unavailable).reason
    )
  }

  // MARK: Memory circuit breaker

  @Test
  fun memoryRecommendationFollowsInstalledRam() {
    val gib = PopopxMemorySnapshot.GIB
    val small = 1_800_000_000L
    val large = 2_500_000_000L
    assertTrue(PopopxMnnMemory.isRecommended(large, PopopxMemorySnapshot.unknown))
    assertTrue(PopopxMnnMemory.isRecommended(large, PopopxMemorySnapshot(3 * gib, gib, false)).not())
    assertTrue(PopopxMnnMemory.isRecommended(small, PopopxMemorySnapshot(3 * gib, gib, false)))
    assertTrue(PopopxMnnMemory.isRecommended(large, PopopxMemorySnapshot(8 * gib, 4 * gib, false)))
    assertTrue(PopopxMnnMemory.isRecommended(small, PopopxMemorySnapshot(8 * gib, 4 * gib, true)))
    assertTrue(PopopxMnnMemory.isRecommended(large, PopopxMemorySnapshot(8 * gib, 4 * gib, true)).not())
  }

  @Test
  fun memoryAllowsLoadEnforcesHeadroom() {
    val gib = PopopxMemorySnapshot.GIB
    val model = 1_800_000_000L
    assertTrue(PopopxMnnMemory.allowsLoad(model, PopopxMemorySnapshot.unknown))
    assertTrue(PopopxMnnMemory.allowsLoad(model, PopopxMemorySnapshot(8 * gib, 0, false)), "unmeasurable free RAM cannot gate")
    assertFalse(PopopxMnnMemory.allowsLoad(model, PopopxMemorySnapshot(3 * gib, model, false)))
    assertTrue(PopopxMnnMemory.allowsLoad(model, PopopxMemorySnapshot(8 * gib, model + PopopxMnnMemory.LOAD_HEADROOM_BYTES, false)))
  }

  // MARK: Signed catalog

  @Test
  fun realSignedCatalogVerifies() {
    val models = PopopxMnnCatalogVerifier().verify().getOrThrow()
    assertEquals(setOf("mnn-pocket-0.3b", "qwen3-1.7b-4bit", "qwen3-4b-4bit"), models.map { it.id }.toSet())
    for (model in models) {
      assertTrue(model.files.isNotEmpty())
      assertTrue(model.totalBytes > 0)
      for (file in model.files) {
        assertEquals(64, file.sha256.length)
        assertTrue(file.url.startsWith("https://"))
      }
    }
  }

  @Test
  fun catalogRefusesTamperedPayload() {
    val json = PopopxMnnCatalog.envelopeJson
    val marker = "\"payload\":\""
    val index = json.indexOf(marker) + marker.length
    val replacement = if (json[index] == 'A') 'B' else 'A'
    val tampered = json.substring(0, index) + replacement + json.substring(index + 1)
    val failure = assertFailsWith<PopopxMnnCatalogFailure> {
      PopopxMnnCatalogVerifier().verify(tampered).getOrThrow()
    }
    assertEquals(PopopxMnnCatalogError.INVALID_SIGNATURE, failure.error)
  }

  @Test
  fun catalogRefusesForeignKeyIdAndGarbage() {
    val swapped = PopopxMnnCatalog.envelopeJson.replaceFirst("mnn-catalog-v1", "mnn-catalog-v9")
    val keyFailure = assertFailsWith<PopopxMnnCatalogFailure> {
      PopopxMnnCatalogVerifier().verify(swapped).getOrThrow()
    }
    assertEquals(PopopxMnnCatalogError.UNSUPPORTED_KEY, keyFailure.error)
    val garbage = assertFailsWith<PopopxMnnCatalogFailure> {
      PopopxMnnCatalogVerifier().verify("not an envelope").getOrThrow()
    }
    assertEquals(PopopxMnnCatalogError.MALFORMED_ENVELOPE, garbage.error)
  }

  // MARK: Seal

  @Test
  fun sealRoundTripsAcrossChunks() {
    withTempDir { dir ->
      val plainBytes = randomBytes(150_000)
      val plain = File(dir, "plain.bin").apply { writeBytes(plainBytes) }
      val sealed = File(dir, "plain.bin.ppxseal")
      val sealer = PopopxMnnSealer(randomBytes(32), chunkBytes = 64 * 1024)
      val reported = mutableListOf<Long>()
      assertEquals(150_000L, sealer.sealToFile(plain, sealed, "m|plain.bin") { reported += it })
      assertEquals(150_000L, reported.last())
      assertTrue(sealed.readBytes().copyOf(7).contentEquals("PPXMNN1".toByteArray()))
      val opened = File(dir, "opened.bin")
      assertEquals(150_000L, sealer.openToFile(sealed, opened, "m|plain.bin"))
      assertTrue(opened.readBytes().contentEquals(plainBytes))
      assertFalse(sealed.readBytes().contentEquals(plainBytes), "the sealed file must not hold the plaintext")
    }
  }

  @Test
  fun sealRoundTripsEmptyFile() {
    withTempDir { dir ->
      val plain = File(dir, "empty.bin").apply { writeBytes(ByteArray(0)) }
      val sealed = File(dir, "empty.bin.ppxseal")
      val sealer = PopopxMnnSealer(randomBytes(32), chunkBytes = 4096)
      assertEquals(0L, sealer.sealToFile(plain, sealed, "m|empty.bin"))
      val opened = File(dir, "opened.bin")
      assertEquals(0L, sealer.openToFile(sealed, opened, "m|empty.bin"))
      assertEquals(0L, opened.length())
    }
  }

  @Test
  fun sealRefusesTamperedBytesAndForeignAAD() {
    withTempDir { dir ->
      val plain = File(dir, "plain.bin").apply { writeBytes(randomBytes(5000)) }
      val sealed = File(dir, "plain.bin.ppxseal")
      val sealer = PopopxMnnSealer(randomBytes(32), chunkBytes = 4096)
      sealer.sealToFile(plain, sealed, "m|plain.bin")

      val bytes = sealed.readBytes()
      val chunkStart = 7 + 4 + 4 + 8 + 8
      val ciphertextStart = chunkStart + 4 + 12
      bytes[ciphertextStart + 3] = (bytes[ciphertextStart + 3].toInt() xor 0x40).toByte()
      val tampered = File(dir, "tampered.ppxseal").apply { writeBytes(bytes) }
      assertFailsWith<PopopxMnnSealFailure> {
        sealer.openToFile(tampered, File(dir, "out1.bin"), "m|plain.bin")
      }

      val foreign = File(dir, "foreign.ppxseal").apply { writeBytes(sealed.readBytes()) }
      assertFailsWith<PopopxMnnSealFailure> {
        sealer.openToFile(foreign, File(dir, "out2.bin"), "other|plain.bin")
      }
    }
  }

  // MARK: Install / remove / purge

  @Test
  fun installSealsVerifiesAndCommitsManifestLast() {
    withTempDir { dir ->
      val transport = FixtureTransport(TestCatalog.contents)
      val manager = testManager(dir, TestCatalog.envelope(), transport)
      val entry = manager.catalog().getOrThrow().single()
      val progress = mutableListOf<Double>()
      val record = manager.install(entry) { progress += it }
      assertEquals(TestCatalog.MODEL_ID, record.id)
      assertEquals(TestCatalog.fileA.size + TestCatalog.fileB.size, record.totalBytes.toInt())
      assertEquals(1.0, progress.last())
      assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })

      assertTrue(File(dir, "installed.json").isFile)
      val modelDir = File(dir, "models/${TestCatalog.MODEL_ID}")
      assertTrue(File(modelDir, "config.json.ppxseal").isFile)
      assertTrue(File(modelDir, "tokenizer.mtok.ppxseal").isFile)
      assertFalse(File(modelDir, "config.json").exists(), "plain bytes must never sit in the model dir")
      assertEquals(mapOf(TestCatalog.MODEL_ID to record), manager.installed())
      assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("staging-") })

      val work = manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(work.absolutePath.startsWith(dir.absolutePath))
      assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA))
      assertTrue(File(work, "tokenizer.mtok").readBytes().contentEquals(TestCatalog.fileB))
      assertTrue(manager.hasWorkingDirectory)
      manager.releaseWorkingDirectory()
      assertFalse(manager.hasWorkingDirectory)
      assertFalse(work.exists())
    }
  }

  @Test
  fun installRefusesDigestMismatch() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents, FixtureTransport.Mode.WRONG_BYTES))
      val entry = manager.catalog().getOrThrow().single()
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(entry) }
      assertEquals(PopopxMnnError.DIGEST_MISMATCH, failure.error)
      assertTrue(manager.installed().isEmpty())
      assertFalse(File(dir, "installed.json").exists())
      assertFalse(File(dir, "models/${TestCatalog.MODEL_ID}").exists())
    }
  }

  @Test
  fun installRefusesSizeMismatchAndDownloadFailure() {
    withTempDir { dir ->
      val short = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents, FixtureTransport.Mode.WRONG_SIZE))
      val entry = short.catalog().getOrThrow().single()
      assertEquals(PopopxMnnError.SIZE_MISMATCH, assertFailsWith<PopopxMnnFailure> { short.install(entry) }.error)

      // Round F: a transport that cannot connect now carries NETWORK, so the row can say "network
      // timeout, retry" instead of the old catch-all DOWNLOAD_FAILED.
      val dead = testManager(dir, TestCatalog.envelope(), FixtureTransport(emptyMap(), FixtureTransport.Mode.FAIL))
      assertEquals(PopopxMnnError.DOWNLOAD_NETWORK, assertFailsWith<PopopxMnnFailure> { dead.install(entry) }.error)
      assertFalse(File(dir, "installed.json").exists())
    }
  }

  // MARK: Source fallback (Round F)

  @Test
  fun installFallsBackToTheMirrorWhenThePrimaryHostIsUnreachable() {
    withTempDir { dir ->
      val files = TestCatalog.huggingFaceFiles()
      // Only the mirror answers: both primary URLs are absent from the contents map.
      val transport = FixtureTransport(
        mapOf(
          TestCatalog.MIRROR_A to TestCatalog.fileA,
          TestCatalog.MIRROR_B to TestCatalog.fileB,
        )
      )
      val manager = testManager(dir, TestCatalog.envelope(TestCatalog.manifest(files)), transport)
      val record = manager.install(manager.catalog().getOrThrow().single())
      assertEquals(TestCatalog.MODEL_ID, record.id)
      assertEquals(
        listOf(TestCatalog.URL_A_HF, TestCatalog.MIRROR_A, TestCatalog.URL_B_HF, TestCatalog.MIRROR_B),
        transport.requested,
        "each file must try the primary first and only then the mirror",
      )
      val work = manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA))
      assertTrue(File(work, "tokenizer.mtok").readBytes().contentEquals(TestCatalog.fileB))
    }
  }

  @Test
  fun installFallsBackToTheMirrorWhenThePrimaryServesCorruptBytes() {
    withTempDir { dir ->
      val files = TestCatalog.huggingFaceFiles()
      val transport = FixtureTransport(
        mapOf(
          TestCatalog.URL_A_HF to TestCatalog.fileA,
          TestCatalog.URL_B_HF to TestCatalog.fileB,
          TestCatalog.MIRROR_A to TestCatalog.fileA,
          TestCatalog.MIRROR_B to TestCatalog.fileB,
        ),
        modesByUrl = mapOf(
          TestCatalog.URL_A_HF to FixtureTransport.Mode.WRONG_BYTES,
          TestCatalog.URL_B_HF to FixtureTransport.Mode.WRONG_BYTES,
        ),
      )
      val manager = testManager(dir, TestCatalog.envelope(TestCatalog.manifest(files)), transport)
      manager.install(manager.catalog().getOrThrow().single())
      assertEquals(
        listOf(TestCatalog.URL_A_HF, TestCatalog.MIRROR_A, TestCatalog.URL_B_HF, TestCatalog.MIRROR_B),
        transport.requested,
        "a digest-failing primary must be judged on its own bytes and then replaced by the mirror",
      )
      val work = manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA), "only mirror bytes may be sealed")
    }
  }

  @Test
  fun installKeepsTheTypedFailureAfterEverySourceFailsAndRetrySucceeds() {
    withTempDir { dir ->
      val files = TestCatalog.huggingFaceFiles()
      val envelope = TestCatalog.envelope(TestCatalog.manifest(files))
      val entry = testManager(dir, envelope, FixtureTransport(emptyMap())).catalog().getOrThrow().single()

      val dead = testManager(dir, envelope, FixtureTransport(emptyMap()))
      val failure = assertFailsWith<PopopxMnnFailure> { dead.install(entry) }
      assertEquals(
        PopopxMnnError.DOWNLOAD_NETWORK, failure.error,
        "the last source's failure class must survive to the UI, not collapse into a generic reset",
      )
      assertFalse(File(dir, "installed.json").exists())

      // The retry the row now offers: the same install, once the network answers again.
      val alive = testManager(
        dir, envelope,
        FixtureTransport(mapOf(TestCatalog.URL_A_HF to TestCatalog.fileA, TestCatalog.URL_B_HF to TestCatalog.fileB)),
      )
      assertEquals(TestCatalog.MODEL_ID, alive.install(entry).id)
    }
  }

  // MARK: Route policy vs. model downloads (FIX_LOCAL_MODEL_DOWNLOAD_BLOCKED_IN_LOCAL_TIER_MODE)

  @Test
  fun aPinnedOnDeviceTierNeverBlocksTheModelDownloadOrItsMirrorFallback() {
    // The field repro: with 首选层级 = 优先 MNN 端侧, a download tap failed before any byte left
    // the phone, as if the inference route guard had intercepted a model-asset fetch. The tier
    // policy only decides who answers chat; the models list must stay downloadable in every
    // tier — downloading the package is what makes the pinned tier usable at all.
    val hadPolicyKey = settings.hasKey(PopopxAIRuntime.POLICY_KEY)
    val previous = PopopxAIRuntime.policy()
    try {
      PopopxAIRuntime.setPolicy(PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice))
      assertEquals(
        PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MnnOnDevice),
        PopopxAIRuntime.policy(),
        "the pinned tier must actually be live while the download runs",
      )
      withTempDir { dir ->
        val files = TestCatalog.huggingFaceFiles()
        // Only the mirror answers: the walk must still start and fall back while the tier is pinned.
        val transport = FixtureTransport(
          mapOf(TestCatalog.MIRROR_A to TestCatalog.fileA, TestCatalog.MIRROR_B to TestCatalog.fileB)
        )
        val manager = testManager(dir, TestCatalog.envelope(TestCatalog.manifest(files)), transport)
        val record = manager.install(manager.catalog().getOrThrow().single())
        assertEquals(TestCatalog.MODEL_ID, record.id)
        assertEquals(
          listOf(TestCatalog.URL_A_HF, TestCatalog.MIRROR_A, TestCatalog.URL_B_HF, TestCatalog.MIRROR_B),
          transport.requested,
          "the pinned tier must not intercept the fetch: primary first, then the mirror fallback",
        )
        val work = manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
        assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA))
        assertTrue(File(work, "tokenizer.mtok").readBytes().contentEquals(TestCatalog.fileB))
      }
    } finally {
      if (hadPolicyKey) {
        PopopxAIRuntime.setPolicy(previous)
      } else {
        settings.remove(PopopxAIRuntime.POLICY_KEY)
      }
    }
  }

  @Test
  fun installDistinguishesHttpErrorsFromNetworkFailures() {
    withTempDir { dir ->
      val manager = testManager(
        dir, TestCatalog.envelope(TestCatalog.manifest(TestCatalog.huggingFaceFiles())),
        FixtureTransport(emptyMap(), FixtureTransport.Mode.HTTP),
      )
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(manager.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.DOWNLOAD_HTTP, failure.error)
    }
  }

  @Test
  fun installReportsDigestMismatchWhenEverySourceServesCorruptBytes() {
    withTempDir { dir ->
      val files = TestCatalog.huggingFaceFiles()
      val manager = testManager(
        dir, TestCatalog.envelope(TestCatalog.manifest(files)),
        FixtureTransport(
          mapOf(
            TestCatalog.URL_A_HF to TestCatalog.fileA,
            TestCatalog.URL_B_HF to TestCatalog.fileB,
            TestCatalog.MIRROR_A to TestCatalog.fileA,
            TestCatalog.MIRROR_B to TestCatalog.fileB,
          ),
          FixtureTransport.Mode.WRONG_BYTES,
        ),
      )
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(manager.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.DIGEST_MISMATCH, failure.error)
      assertFalse(File(dir, "installed.json").exists())
    }
  }

  // MARK: Typed reasons, storage gate, upgrade state (Round G)

  @Test
  fun installReportsWriteFailureAsItsOwnReason() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents, FixtureTransport.Mode.WRITE))
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(manager.catalog().getOrThrow().single()) }
      assertEquals(
        PopopxMnnError.WRITE_FAILED, failure.error,
        "a local disk failure must reach the row as its own reason, not as a network timeout",
      )
      assertFalse(File(dir, "installed.json").exists())
    }
  }

  @Test
  fun installStopsBeforeAnyDownloadWhenStorageIsShort() {
    withTempDir { dir ->
      val root = object : File(dir, "full-root") {
        override fun getUsableSpace(): Long = 1L
      }
      val transport = FixtureTransport(TestCatalog.contents)
      val manager = testManager(root, TestCatalog.envelope(), transport)
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(manager.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.NOT_ENOUGH_SPACE, failure.error)
      assertTrue(transport.requested.isEmpty(), "the space gate must decide before any byte is requested")
    }
  }

  @Test
  fun upToDateComparesTheSealedFileSetWithTheCatalogEntry() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      val entry = manager.catalog().getOrThrow().single()
      val record = manager.install(entry)
      assertTrue(popopxMnnModelUpToDate(record, entry), "the sealed record must equal the entry it came from")
      val changedDigest = entry.copy(
        files = entry.files.map { if (it.path == "config.json") it.copy(sha256 = "ab".repeat(32)) else it },
      )
      assertFalse(popopxMnnModelUpToDate(record, changedDigest), "a changed digest is a different version")
      val changedSize = entry.copy(files = entry.files.map { it.copy(bytes = it.bytes + 1) })
      assertFalse(popopxMnnModelUpToDate(record, changedSize), "a changed size is a different version")
      assertFalse(popopxMnnModelUpToDate(record.copy(id = "other-model"), entry))
      assertFalse(popopxMnnModelUpToDate(record.copy(files = record.files.drop(1)), entry))
    }
  }

  @Test
  fun failedUpgradeLeavesTheInstalledModelIntact() {
    withTempDir { dir ->
      val envelope = TestCatalog.envelope()
      // Both managers must share the seal key — the second one reads the first one's sealed bytes.
      val key = randomBytes(32)
      val installed = testManager(dir, envelope, FixtureTransport(TestCatalog.contents), keyOverride = key)
      val entry = installed.catalog().getOrThrow().single()
      installed.install(entry)

      // The same catalog, but every source now serves corrupt bytes: the upgrade must fail...
      val failing = testManager(
        dir, envelope,
        FixtureTransport(TestCatalog.contents, FixtureTransport.Mode.WRONG_BYTES),
        keyOverride = key,
      )
      assertEquals(
        PopopxMnnError.DIGEST_MISMATCH,
        assertFailsWith<PopopxMnnFailure> { failing.install(entry) }.error,
      )
      // ...and the previously sealed model must still be there, decryptable, with no seal debris.
      assertEquals(TestCatalog.MODEL_ID, failing.installedModel(TestCatalog.MODEL_ID)?.id)
      val work = failing.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA))
      assertTrue(
        File(dir, "models").listFiles().orEmpty().none { it.name.contains(".staging-") || it.name.contains(".backup-") },
        "a failed replacement must not leave debris beside the intact model",
      )
    }
  }

  @Test
  fun installRefusesEntryThatDiffersFromTheSignedCatalog() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      val entry = manager.catalog().getOrThrow().single().copy(displayName = "Republished")
      assertEquals(PopopxMnnError.CATALOG_UNAVAILABLE, assertFailsWith<PopopxMnnFailure> { manager.install(entry) }.error)
    }
  }

  @Test
  fun installRefusesPathTraversal() {
    withTempDir { dir ->
      val escapeUrl = "https://xftp1.example.invalid/model/escape.bin"
      val files = listOf(PopopxMnnFileEntry("../escape.bin", TestCatalog.fileA.size.toLong(), sha256Hex(TestCatalog.fileA), escapeUrl))
      val envelope = TestCatalog.envelope(TestCatalog.manifest(files))
      val manager = testManager(dir, envelope, FixtureTransport(mapOf(escapeUrl to TestCatalog.fileA)))
      val entry = manager.catalog().getOrThrow().single()
      assertEquals(PopopxMnnError.INVALID_PATH, assertFailsWith<PopopxMnnFailure> { manager.install(entry) }.error)
      assertFalse(File(dir.parentFile, "escape.bin").exists())
    }
  }

  @Test
  fun removeIsIdempotentAndErasesWorkingCopy() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      val entry = manager.catalog().getOrThrow().single()
      manager.install(entry)
      val work = manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(work.exists())
      manager.remove(TestCatalog.MODEL_ID)
      assertFalse(work.exists(), "removing a loaded model must not leave decrypted weights behind")
      assertFalse(manager.hasWorkingDirectory)
      assertFalse(File(dir, "models/${TestCatalog.MODEL_ID}").exists())
      assertTrue(manager.installed().isEmpty())
      manager.remove(TestCatalog.MODEL_ID)
      assertTrue(manager.installed().isEmpty())
    }
  }

  @Test
  fun purgeErasesEverythingAndBurnsTheKey() {
    withTempDir { dir ->
      val keyring = TestKeyring()
      val transport = FixtureTransport(TestCatalog.contents)
      val manager = PopopxMnnModelManager(
        rootDirectory = dir,
        secrets = keyring,
        transport = transport,
        envelopeJson = { TestCatalog.envelope() },
        verifier = PopopxMnnCatalogVerifier(TestCatalog.KEY_ID, TestCatalog.publicKeyBase64),
        chunkBytes = 1024,
      )
      val entry = manager.catalog().getOrThrow().single()
      manager.install(entry)
      manager.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      manager.purge()
      assertEquals(1, keyring.burns)
      assertNull(keyring.key)
      assertFalse(dir.exists())
      assertFalse(manager.hasWorkingDirectory)
      val failure = assertFailsWith<PopopxMnnFailure> { manager.install(entry) }
      assertEquals(PopopxMnnError.KEY_UNAVAILABLE, failure.error)
    }
  }

  // MARK: Upgrade (install over an installed model)

  @Test
  fun upgradeReinstallReplacesSealedBytesAndManifest() {
    withTempDir { dir ->
      val keystore = randomBytes(32)
      val v1 = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents), keyOverride = keystore)
      v1.install(v1.catalog().getOrThrow().single())

      val fileA2 = ByteArray(2048) { (it * 13 + 5).toByte() }
      val v2Entries = listOf(
        PopopxMnnFileEntry("config.json", fileA2.size.toLong(), sha256Hex(fileA2), TestCatalog.URL_A),
        PopopxMnnFileEntry(
          "tokenizer.mtok", TestCatalog.fileB.size.toLong(), sha256Hex(TestCatalog.fileB), TestCatalog.URL_B
        ),
      )
      val v2 = testManager(
        dir,
        TestCatalog.envelope(TestCatalog.manifest(v2Entries)),
        FixtureTransport(mapOf(TestCatalog.URL_A to fileA2, TestCatalog.URL_B to TestCatalog.fileB)),
        keyOverride = keystore,
        now = { 2_000L },
      )
      v2.install(v2.catalog().getOrThrow().single())

      val record = assertNotNull(v2.installedModel(TestCatalog.MODEL_ID))
      assertEquals(2_000L, record.sealedAtMs, "the manifest must record the upgrade")
      assertEquals(sha256Hex(fileA2), record.files.first { it.path == "config.json" }.sha256)
      val work = v2.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(
        File(work, "config.json").readBytes().contentEquals(fileA2),
        "the working copy must decrypt the upgraded bytes, not the v1 bytes",
      )
    }
  }

  @Test
  fun failedUpgradeKeepsTheInstalledModelIntact() {
    withTempDir { dir ->
      val keystore = randomBytes(32)
      val v1 = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents), keyOverride = keystore)
      v1.install(v1.catalog().getOrThrow().single())

      // A v2 manifest whose digest does not match the bytes the transport delivers. The digest
      // gate must refuse BEFORE the sealed directory is touched, so the v1 model stays installed
      // and decryptable — a failed upgrade never costs the working model.
      val fileA2 = ByteArray(2048) { (it * 13 + 5).toByte() }
      val v2Entries = listOf(
        PopopxMnnFileEntry("config.json", fileA2.size.toLong(), sha256Hex(fileA2), TestCatalog.URL_A),
        PopopxMnnFileEntry(
          "tokenizer.mtok", TestCatalog.fileB.size.toLong(), sha256Hex(TestCatalog.fileB), TestCatalog.URL_B
        ),
      )
      val v2 = testManager(
        dir,
        TestCatalog.envelope(TestCatalog.manifest(v2Entries)),
        FixtureTransport(TestCatalog.contents),
        keyOverride = keystore,
        now = { 2_000L },
      )
      val failure = assertFailsWith<PopopxMnnFailure> { v2.install(v2.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.DIGEST_MISMATCH, failure.error)
      assertEquals(1_000L, assertNotNull(v2.installedModel(TestCatalog.MODEL_ID)).sealedAtMs)
      val work = v2.prepareWorkingDirectory(TestCatalog.MODEL_ID)
      assertTrue(File(work, "config.json").readBytes().contentEquals(TestCatalog.fileA))
    }
  }

  // MARK: MNN 3.6.2 LlmConfig construction

  @Test
  fun mnnConfigKeepsADirectoryTrailingSlash() {
    assertEquals("/data/models/qwen3-1.7b/", PopopxMnnLlmConfig.normalizedDirectory("/data/models/qwen3-1.7b"))
    assertEquals("/data/models/qwen3-1.7b/", PopopxMnnLlmConfig.normalizedDirectory("/data/models/qwen3-1.7b/"))
    assertEquals("", PopopxMnnLlmConfig.normalizedDirectory(""))
  }

  @Test
  fun mnnConfigPicksMtokOnlyWhenTheModelCarriesIt() {
    withTempDir { dir ->
      val directory = PopopxMnnLlmConfig.normalizedDirectory(dir.absolutePath)
      assertEquals("tokenizer.txt", PopopxMnnLlmConfig.tokenizerFile(directory))
      File(dir, "tokenizer.mtok").writeBytes(ByteArray(8))
      assertEquals("tokenizer.mtok", PopopxMnnLlmConfig.tokenizerFile(directory))
      assertEquals(
        """{"tokenizer_file":"tokenizer.mtok","backend_type":"vulkan","jinja":{"context":{"enable_thinking":false}}}""",
        PopopxMnnLlmConfig.configJson(directory, "vulkan"),
      )
    }
  }

  @Test
  fun mnnConfigTriesHardwareBackendsBeforeCpu() {
    assertEquals(listOf("vulkan", "opencl", "cpu"), PopopxMnnLlmConfig.BACKENDS)
  }

  // MARK: Engine state machine

  @Test
  fun engineReportsDormantAndNoModelHonestly() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      val dormant = PopopxMnnEngine(manager, FakeBridge(available = false), { PopopxMemorySnapshot.unknown })
      assertEquals(
        PopopxLocalAIUnavailableReason.DORMANT_BRIDGE,
        (dormant.state() as PopopxLocalAIEngineState.Unavailable).reason
      )
      assertNull(dormant.complete("hello"))
      val empty = PopopxMnnEngine(manager, FakeBridge(), { PopopxMemorySnapshot.unknown })
      assertEquals(
        PopopxLocalAIUnavailableReason.NO_MODEL,
        (empty.state() as PopopxLocalAIEngineState.Unavailable).reason
      )
      assertNull(empty.complete("hello"))
    }
  }

  @Test
  fun engineLoadsOnceGeneratesAndReleases() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      manager.install(manager.catalog().getOrThrow().single())
      val bridge = FakeBridge(answer = "on-device answer")
      val engine = PopopxMnnEngine(manager, bridge, { PopopxMemorySnapshot.unknown })
      assertIs<PopopxLocalAIEngineState.Ready>(engine.state())
      assertEquals("on-device answer", engine.complete("prompt"))
      assertEquals("on-device answer", engine.complete("again"))
      assertEquals(1, bridge.loads, "the working copy loads once, not per turn")
      assertTrue(manager.hasWorkingDirectory)
      assertIs<PopopxLocalAIEngineState.Ready>(engine.state())
      assertEquals(TestCatalog.MODEL_ID, (engine.state() as PopopxLocalAIEngineState.Ready).note)
      engine.resetConversation()
      assertEquals(1, bridge.resets)
      engine.release()
      assertTrue(bridge.releases >= 1)
      assertFalse(manager.hasWorkingDirectory)
    }
  }

  @Test
  fun engineRefusesOnLowMemoryWithoutTouchingTheBridge() {
    withTempDir { dir ->
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents))
      manager.install(manager.catalog().getOrThrow().single())
      val bridge = FakeBridge()
      val hostileMemory = { PopopxMemorySnapshot(PopopxMemorySnapshot.GIB * 3, 64L * 1024 * 1024, false) }
      val engine = PopopxMnnEngine(manager, bridge, hostileMemory)
      assertEquals(
        PopopxLocalAIUnavailableReason.LOW_MEMORY,
        (engine.state() as PopopxLocalAIEngineState.Unavailable).reason
      )
      assertNull(engine.complete("hello"))
      assertEquals(0, bridge.loads)
    }
  }

  @Test
  fun engineLoadFailureStopsPromisingAndReinstallClearsIt() {
    withTempDir { dir ->
      var now = 1_000L
      val manager = testManager(dir, TestCatalog.envelope(), FixtureTransport(TestCatalog.contents), now = { now })
      val entry = manager.catalog().getOrThrow().single()
      manager.install(entry)
      val bridge = FakeBridge(loadResult = false)
      val engine = PopopxMnnEngine(manager, bridge, { PopopxMemorySnapshot.unknown })
      assertNull(engine.complete("hello"))
      assertEquals(1, bridge.loads)
      assertNull(engine.complete("hello"))
      assertEquals(1, bridge.loads, "a proved-broken load is not retried every turn")
      assertEquals(
        PopopxLocalAIUnavailableReason.LOAD_FAILED,
        (engine.state() as PopopxLocalAIEngineState.Unavailable).reason
      )
      assertFalse(manager.hasWorkingDirectory, "a failed load must not leave a decrypted copy")

      manager.remove(TestCatalog.MODEL_ID)
      now = 2_000L
      manager.install(entry)
      bridge.loadResult = true
      assertIs<PopopxLocalAIEngineState.Ready>(engine.state(), "a fresh install clears the failure latch")
      assertEquals("model answer", engine.complete("hello"))
    }
  }

  // MARK: Health trends facts

  @Test
  fun trendsNeedTwoSampledDaysInsideTheWindow() {
    assertNull(PopopxHealthTrends.facts(emptyList()))
    assertNull(PopopxHealthTrends.facts(listOf(brief("2026-12-07", steps = 1000))))
    assertNull(PopopxHealthTrends.facts(listOf(brief("not-a-date", steps = 1000), brief("2026-02-30", steps = 1000))))
    val fortyDaysAgo = PopopxHealthTrends.facts(
      listOf(brief("2026-10-01", steps = 100), brief("2026-10-20", steps = 200))
    )
    assertNull(fortyDaysAgo, "days outside one 7-day window cannot average together")
  }

  @Test
  fun trendsAverageWindowAndDeltas() {
    val briefs = mutableListOf<PopopxHealthBrief>()
    for (day in 1..7) briefs += brief("2026-12-0$day", steps = 2000, sleep = 420, hr = 60)
    for (day in 24..30) briefs += brief("2026-11-$day", steps = 1000, sleep = 480, hr = 62)
    val facts = assertNotNull(PopopxHealthTrends.facts(briefs))
    assertEquals(7, facts.windowDays)
    assertEquals(7, facts.sampledDays)
    assertEquals(7, facts.previousSampledDays)
    assertEquals("2026-12-07", facts.latestDate)
    assertEquals(2000, facts.avgSteps)
    assertEquals(100, facts.stepsDeltaPct)
    assertEquals(420, facts.avgSleepMinutes)
    assertEquals(-12, facts.sleepDeltaPct)
    assertEquals(60, facts.avgRestingHrBpm)
    assertEquals(-3, facts.hrDeltaPct)
  }

  @Test
  fun trendsDeltasNeedARepresentativePreviousWindow() {
    val briefs = mutableListOf<PopopxHealthBrief>()
    for (day in 1..7) briefs += brief("2026-12-0$day", steps = 2000)
    briefs += brief("2026-11-30", steps = 1000)
    val facts = assertNotNull(PopopxHealthTrends.facts(briefs))
    assertEquals(1, facts.previousSampledDays)
    assertNull(facts.stepsDeltaPct)
    assertNull(facts.sleepDeltaPct)
    assertEquals(2000, facts.avgSteps)
  }

  @Test
  fun trendsNewestImportWinsForTheSameDay() {
    val briefs = mutableListOf<PopopxHealthBrief>()
    for (day in 1..7) briefs += brief("2026-12-0$day", steps = 2000)
    briefs += brief("2026-12-07", steps = 9000, imported = 10)
    briefs += brief("2026-12-07", steps = 3000, imported = 20)
    val facts = assertNotNull(PopopxHealthTrends.facts(briefs))
    assertEquals((2000 * 6 + 3000) / 7, facts.avgSteps)
  }

  // MARK: Prompts and the deterministic digest

  @Test
  fun extractiveDigestIsDeterministicAndBounded() {
    assertEquals(emptyList(), PopopxLocalAIPrompts.extractiveDigest(emptyList()))
    assertEquals(emptyList(), PopopxLocalAIPrompts.extractiveDigest(listOf("   ", "")))
    val lines = (1..20).map { "line $it" }
    val first = PopopxLocalAIPrompts.extractiveDigest(lines)
    val second = PopopxLocalAIPrompts.extractiveDigest(lines)
    assertEquals(first, second)
    assertEquals(5, first.size)
    assertTrue(first.all { it in lines })
    val long = "x".repeat(300)
    val truncated = PopopxLocalAIPrompts.extractiveDigest(listOf(long)).single()
    assertTrue(truncated.length <= 120)
    assertTrue(truncated.endsWith("…"))
  }

  @Test
  fun promptsCarryFactsAndPinTheOutputLanguage() {
    val facts = sampleFacts()
    val zh = PopopxLocalAIPrompts.healthTrends(facts, "zh-Hans-CN")
    assertTrue(zh.contains("Average daily steps: 2000"))
    assertTrue(zh.contains("Steps vs the previous week: +100%"))
    assertTrue(zh.contains("Chinese (Simplified)"))
    val english = PopopxLocalAIPrompts.chatDigest("hello transcript", "en-US")
    assertTrue(english.contains("hello transcript"))
    assertTrue(english.contains("\"English\""))
    val oversized = "X".repeat(1000) + "y".repeat(6500)
    val digest = PopopxLocalAIPrompts.chatDigest(oversized, "pt-BR")
    assertTrue(digest.endsWith("y".repeat(6000)), "the transcript truncates to the newest 6000 characters")
    assertTrue(digest.contains("Portuguese (Brazil)"))
  }

  @Test
  fun macDispatchPayloadIsFactsNotLedger() {
    val payload = PopopxAIRuntime.healthTrendsPayload(sampleFacts())
    assertTrue(payload.contains("\"kind\":\"health_trends\""))
    assertTrue(payload.contains("\"windowDays\":7"))
    assertTrue(payload.contains("\"sampledDays\":7"))
    assertTrue(payload.contains("\"avgSteps\":2000"))
    assertTrue(payload.contains("\"latestDate\":\"2026-12-07\""))
    assertFalse(payload.contains("hrDeltaPct"), "null facts are omitted, not sent as null")
  }

  // MARK: Fixtures

  private fun brief(date: String, steps: Int? = null, sleep: Int? = null, hr: Int? = null, imported: Long = 0L) =
    PopopxHealthBrief(date = date, steps = steps, restingHrBpm = hr, sleepMinutes = sleep, importedAtMs = imported)

  private fun sampleFacts() = PopopxHealthTrendFacts(
    windowDays = 7,
    previousDays = 7,
    previousSampledDays = 7,
    sampledDays = 7,
    avgSteps = 2000,
    stepsDeltaPct = 100,
    avgSleepMinutes = 420,
    sleepDeltaPct = -12,
    avgRestingHrBpm = 60,
    hrDeltaPct = null,
    latestDate = "2026-12-07",
  )

  private fun testManager(
    root: File,
    envelope: String,
    transport: PopopxMnnFileTransport,
    secrets: PopopxMnnSecrets = TestKeyring(),
    keyOverride: ByteArray? = randomBytes(32),
    now: () -> Long = { 1_000L },
  ) = PopopxMnnModelManager(
    rootDirectory = root,
    secrets = secrets,
    transport = transport,
    envelopeJson = { envelope },
    verifier = PopopxMnnCatalogVerifier(TestCatalog.KEY_ID, TestCatalog.publicKeyBase64),
    chunkBytes = 1024,
    nowMs = now,
    keyOverride = keyOverride,
  )

  private fun <T> withTempDir(block: (File) -> T): T {
    val dir = Files.createTempDirectory("popopx-localai-test").toFile()
    try {
      return block(dir)
    } finally {
      dir.deleteRecursively()
    }
  }

  private class FakeEngine(
    override val tier: PopopxLocalAITier,
    var stateValue: PopopxLocalAIEngineState,
    var answer: String?,
  ) : PopopxLocalTextEngine {
    override fun state(): PopopxLocalAIEngineState = stateValue
    override fun complete(prompt: String, maxTokens: Int): String? = answer
  }

  private class FakeMacLane(var live: Boolean) : PopopxMacNodeLane {
    val dispatched = mutableListOf<String>()
    override fun isLive(): Boolean = live
    override suspend fun dispatch(payload: String): Boolean {
      dispatched += payload
      return live
    }
  }

  private class FakeBridge(
    override var available: Boolean = true,
    var loadResult: Boolean = true,
    var answer: String? = "model answer",
  ) : PopopxMnnNativeBridge {
    var loads = 0
    var releases = 0
    var resets = 0
    override fun load(modelDirectory: String): Boolean {
      loads += 1
      return loadResult
    }
    override fun generate(prompt: String, maxTokens: Int): String? = answer
    override fun reset() {
      resets += 1
    }
    override fun release() {
      releases += 1
    }
  }

  private class TestKeyring : PopopxMnnSecrets {
    var key: ByteArray? = randomBytes(32)
    var burns = 0
    override fun acquireKey(): ByteArray? = key
    override fun burnKey() {
      burns += 1
      key = null
    }
  }

  private class FixtureTransport(
    private val contents: Map<String, ByteArray>,
    private val mode: Mode = Mode.OK,
    private val modesByUrl: Map<String, Mode> = emptyMap(),
  ) : PopopxMnnFileTransport {
    enum class Mode { OK, WRONG_SIZE, WRONG_BYTES, FAIL, HTTP, WRITE }

    /** Every URL the manager asked for, in order — the source-walk record. */
    val requested = mutableListOf<String>()

    override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): PopopxMnnDownloadResult {
      requested += url
      when (modesByUrl[url] ?: mode) {
        Mode.FAIL -> return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.NETWORK)
        Mode.HTTP -> return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.HTTP)
        Mode.WRITE -> return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.WRITE)
        else -> {}
      }
      val data = contents[url] ?: return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.NETWORK)
      val bytes = when (modesByUrl[url] ?: mode) {
        Mode.WRONG_SIZE -> data.copyOf((data.size - 10).coerceAtLeast(0))
        Mode.WRONG_BYTES -> data.copyOf().also { it[0] = (it[0].toInt() xor 0x55).toByte() }
        else -> data
      }
      destination.parentFile?.mkdirs()
      destination.writeBytes(bytes)
      onProgress(bytes.size.toLong())
      return PopopxMnnDownloadResult.Downloaded
    }
  }

  private object TestCatalog {
    const val KEY_ID = "mnn-catalog-test-v1"
    const val MODEL_ID = "test-model"
    const val URL_A = "https://xftp1.example.invalid/model/config.json"
    const val URL_B = "https://xftp1.example.invalid/model/tokenizer.mtok"

    // Round F fixtures: the same files under a Hugging Face primary and its mirror twin, so the
    // fallback walk can be exercised host-for-host without touching the network.
    const val URL_A_HF = "https://huggingface.co/taobao-mnn/Test-Model/resolve/main/config.json"
    const val URL_B_HF = "https://huggingface.co/taobao-mnn/Test-Model/resolve/main/tokenizer.mtok"
    const val MIRROR_A = "https://hf-mirror.com/taobao-mnn/Test-Model/resolve/main/config.json"
    const val MIRROR_B = "https://hf-mirror.com/taobao-mnn/Test-Model/resolve/main/tokenizer.mtok"

    private val keyPair = ed25519KeyPair()
    val publicKeyBase64: String = base64Encode(keyPair.second)
    val fileA: ByteArray = ByteArray(2048) { (it * 31 + 7).toByte() }
    val fileB: ByteArray = ByteArray(700) { (it * 17 + 3).toByte() }
    val contents: Map<String, ByteArray> = mapOf(URL_A to fileA, URL_B to fileB)

    fun huggingFaceFiles(): List<PopopxMnnFileEntry> = listOf(
      PopopxMnnFileEntry("config.json", fileA.size.toLong(), sha256Hex(fileA), URL_A_HF),
      PopopxMnnFileEntry("tokenizer.mtok", fileB.size.toLong(), sha256Hex(fileB), URL_B_HF),
    )

    private val baseFiles = listOf(
      PopopxMnnFileEntry("config.json", fileA.size.toLong(), sha256Hex(fileA), URL_A),
      PopopxMnnFileEntry("tokenizer.mtok", fileB.size.toLong(), sha256Hex(fileB), URL_B),
    )

    fun manifest(files: List<PopopxMnnFileEntry> = baseFiles): String {
      val filesJson = files.joinToString(",") { file ->
        """{"path":"${file.path}","bytes":${file.bytes},"sha256":"${file.sha256}","url":"${file.url}"}"""
      }
      return """{"version":1,"generatedAtMs":1796619540115,"models":[{""" +
        """"id":"$MODEL_ID","displayName":"Test Model","license":"Apache-2.0",""" +
        """"parametersBillion":1.7,"quantization":"HQ 4-bit","contextLength":4096,"files":[$filesJson]}]}"""
    }

    fun envelope(manifestJson: String = manifest()): String {
      val payload = manifestJson.encodeToByteArray()
      val signature = ed25519Sign(keyPair.first, payload)
      checkNotNull(signature) { "test signing failed" }
      return """{"keyId":"$KEY_ID","payload":"${base64Encode(payload)}","sig":"${base64Encode(signature)}"}"""
    }
  }
}
