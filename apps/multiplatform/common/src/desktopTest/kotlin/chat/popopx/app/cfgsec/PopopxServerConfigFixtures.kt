package chat.popopx.app.cfgsec

import chat.popopx.common.cfgsec.PopopxServerConfigTrust
import chat.popopx.common.cfgsec.PopopxServerConfigWire
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.model.ServerProtocol
import chat.popopx.common.model.SMPProxyMode
import chat.popopx.common.model.SMPServerSummary
import chat.popopx.common.model.ServerSessions
import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.cfgsec.PopopxOfficialJoin
import chat.popopx.common.cfgsec.PopopxServerConfigTransport
import chat.popopx.common.cfgsec.PopopxServerConfigSignalHandler
import chat.popopx.common.cfgsec.PopopxServerConfigStore
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.Contact
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupProfile
import chat.popopx.common.model.LocalProfile
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.delay
import java.util.Properties

// Real frames, minted by the repository's own generator (`scripts/ios/server-config-mint.swift`) on 2026-12-03,
// plus the doubles the handler test drives its state machine with.
//
// The tokens are the only hard evidence this round that Kotlin and Swift agree about the wire: each was signed
// outside this suite by the same code path the operator uses, so an assertion that one of them decodes proves the
// framing, the deflate container, the body grammar and the signature domain against bytes this repository did not
// write. The bodies are also what the assertions below quote, so a fixture that stopped matching its own
// compressed bytes would fail rather than drift.
//
// Re-minted with `.example.invalid` hosts: the signed body lives inside the deflate segment, so a host name there
// is invisible to a source scan and would leak from the compressed bytes alone. Every host the grammar admits
// sits in the plain text above the payload, and the payload still exercises each roster kind.
//
// The signing key is a locally generated throwaway seed, never the operator key, which is why the trust anchor is
// injected: `PopopxServerConfigWire.decodeConfigFrame` takes a caller-supplied key list exactly so a fixture can
// travel the whole pipeline. Production always uses the pinned root.

/** The public half of the fixture key, as the generator reported it. */
internal const val FIXTURE_KEY_HEX =
  "066f9e2fe6a7c0906c584ac79f9d85923c31de70c0878ec40d0ddb89890f4f60"

/** The key id the generator derived for it, and which every fixture body carries as `kid`. */
internal const val FIXTURE_KEY_ID = "k-3cefe359c4"

/** The instant the generator stamped these frames (the full frame's; the other two differ by a second). */
internal const val ISSUED_AT = 1796281241L

/** Every fixture shares one expiry: 2026-12-10T07:00:29Z. */
internal const val EXPIRES_AT = 1796886029L

/** A `now` inside the validity window, used by every decode that is expected to succeed. */
internal const val NOW = 1796282000L

internal val FIXTURE_KEYS: List<ByteArray> = listOf(PopopxServerConfigTrust.decodeKeyHex(FIXTURE_KEY_HEX)!!)

/** One SMP server, `ack: off`, `pol.ms: 1` — the smallest frame the grammar admits. */
internal const val MINIMAL_FRAME =
  "::popopx_sys::SERVER_CFG_V1::POPOPXCFG1-eNolj81uwjAQhN9lzylynGDsHEOlHkHqoUKIg3HXwoqdXzekQbw7S3LaT7Ozo9kHjFCkCQzYLbNyv1BA9ZEZtJhtlckhAawNibMidDqSb6cElynPGO2mdhWkFIwrSgoknM_Q3YI5lodeTsKOSrdXnv8xfvpC3w3u81vP3bwP5X742d5huUrTDU46tB43rh61pyaXSwKTje9AojraFXr0-n9FZ3CFtvFQPECbiqo21lJmGJaX3B2KTDDq2jckvCFGMguWS8aezxfux0tS.kH6YyS2uRf8vlFCCk21VFdV2VW8NSmbZs8-0gzag8nm7XC6qOsmfouCnTbPkEnUGyNu6w-cOzCqhgllzApASAg"

/** Two SMP, one XFTP, one notification, one relay, one TURN entry, `ack: on`, `pol.ms: 5`, generation 7. */
internal const val FULL_FRAME =
  "::popopx_sys::SERVER_CFG_V1::POPOPXCFG1-eNptkl9zqjAQxb9LXi92QkQgzNyHq_iPamkvLVadjoMYBCUBAQV1_O5dqG_1KWc2e35zstkrOiFDllDODsjQJLSPNshA-1bbZwFrd6ivIAkx4UPxQkFGXgH9GlWJLhMFjKxKfwq6rmJCgcShsFyiQ8j9166d6ZUanKiXrolyxGQ-ZPEhj0zHuxwuPd7t5bNOiRqXLD-xyuNpzJ4icfJiSPIlLZHtWHj10W2P6Vj7j7eyv0gWbhGrk6GZ7ILJ7mPudmy5ELPN9M4hvzlfEqqC4icYZ4yP8_HZwVOXhPnF6j8fSJ-rw_Al_LSqi2xrVkGrXrqv317blIdAUQQNrx8_v6dB3wy11dmpBh1lPYu6zBvZDmaOjqeDXkZFP3_louaB63G-jMXeuQE2SvvVBFmmtjw591rrjWP5qZsk5nxF3dPIdM0yKyPO9NVRJGJxwtsGGfkMgFcEX4aKYyZyYIR3_QAP41GUtoSKrO7xUygdQcHn6hhTQqjhB9sWacvK2oO7eic-F4q64-LN_MfdGFulGQ4s-Q8ZvZTTv3XgZjXu7hskSpMYGVfk-XswJwJaeI6MDkQtYf0IxjCHBBkqnEUR10IB9-32DSl20RE.UOMBQwtWrBW3K73O4W0JaqRMxtTU6aiIwYgpDOXzZrqntqgZg4w3cr2HMY-C2FhRi6nQBMNeqcfBp7sAZkHpAA"

/** Generation 12 from the same key, one new SMP host — the rotation case. */
internal const val ROTATED_FRAME =
  "::popopx_sys::SERVER_CFG_V1::POPOPXCFG1-eNptkE1vgkAQhv_LnMEsC64sxxqKYmnT9MMmxgOBQQgsYNkoYPzvHeTa0z55M--Tmb3BBTzLgA7P9HIDyiIFD0rTTjBDeykTBwzAOqFwlIRFrGlwJQV3LW5TE_t2DlxXMC5JpSg4HCD98ht9ukbdu8yXJzOw5GZI_fXzUzT4pdx_mruXYD9G9UYweLQse4F9rNoKF0V9iSva5Hg0oM_0LFSIattthw8WffO8G0N_d-a-EkH-mv-E_Wi9rUIt-3VbTjtPNedfYa0z8hH8YhUPMxYJztA2FXg3iJOSLm6yjEyqe3xRcQXPFoxRr6FgAq1pWDDHZex-_wPY_2JP.hW20yOrBiy0NClHnpDBcRdV8EKBKve9CEg7jZkji1jRZdTT0036OcxCYID_dwarJQPffG_jgs-30qrb6ktm1BQ"

/**
 * Why the ceiling matters more here than anywhere else in the suite: the full frame is 730 characters, and the
 * signalling kinds this app also carries refuse anything over their own payload ceiling. A fixture that came in
 * under the limit would not have proven the two ceilings are different rules.
 */
internal const val FULL_FRAME_CHARACTERS = 738

/**
 * The addresses the handler builds from those bodies: the signature carries the unpadded 43-character
 * fingerprint, and `padded` offers the 44-character spelling first, which is what the shipped presets and iOS
 * both use. Quoted here rather than re-derived so a test that asserts a row was installed names the row.
 */
internal const val SMP11_URI = "smp://qhmcPBOr8x6fv9apb24u02YGelqsiDSazqzCmBCsW5w=@smp11.example.invalid"
internal const val SMP12_URI = "smp://OSJ0_UB3I9I7R0g1cZoZVtl6LGDojfLjUYV5O1tnWdM=@smp12.example.invalid"
internal const val SMP13_URI = "smp://dUEotgwMsQ9h5g-G19HydECFBMyEk9WT-KLGWzMnH60=@smp13.example.invalid"

internal const val FULL_BODY_HASH = "d5f33f6ba33491b7"
internal const val FULL_ACK = "::popopx_sys::SERVER_CFG_ACK::7::$FULL_BODY_HASH"

// MARK: - Test doubles

/** A settings bag that touches nothing outside the process; see `PopopxEcoFixtures` for why. */
internal fun cfgSettings(): Settings = PropertiesSettings(Properties()) { }

internal fun cfgStore(defaults: Settings = cfgSettings()): PopopxServerConfigStore =
  PopopxServerConfigStore(defaults)

/**
 * A handler whose every outside effect is recorded, and whose two unreachable dependencies are replaced: the
 * decoder trusts the fixture key instead of the pinned root, and the placement answer stands in for the core's
 * `chatParseServer`. Both are the shapes production takes — the key list is the only difference a fixture can
 * legitimately have, and the placement here is what the core returns for a self-hosted address in a table that
 * has no operator.
 */
internal fun cfgHandler(
  store: PopopxServerConfigStore,
  transport: CfgTransportDouble,
  /** Both clocks are pinned so a window's two looks and an install-window timeout are all reachable. */
  now: () -> Long = { NOW },
  keys: List<ByteArray> = FIXTURE_KEYS,
  placement: (String, List<UserOperatorServers>) -> Pair<ServerProtocol, ServerOperator?>? =
    { _, _ -> ServerProtocol.SMP to null },
  /**
   * The operator links the bootstrap roster derives rows from. Empty by default: a fixture that offers no
   * link gets the pre-bootstrap behaviour, which is what every test written before the roster existed expects.
   */
  operatorLinks: () -> List<String> = { emptyList() },
  log: (String) -> Unit = { },
): PopopxServerConfigSignalHandler =
  PopopxServerConfigSignalHandler(
    store = store,
    transport = transport,
    decode = { text, at -> PopopxServerConfigWire.decodeConfigFrame(text, at, keys) },
    placement = placement,
    operatorLinks = operatorLinks,
    now = now,
    wait = { _ -> delay(0) },
    applicationActive = { transport.applicationActive },
    log = log,
  )

/** One row of a server table, in the shape the core returns. */
internal fun cfgUserServer(uri: String, preset: Boolean = false, tested: Boolean? = null): UserServer =
  UserServer(
    remoteHostId = null,
    serverId = null,
    server = uri,
    preset = preset,
    tested = tested,
    enabled = true,
    deleted = false,
  )

/**
 * A table with no operator, which is what `UserOperatorServers.operator` being nullable allows and what the
 * merge rule needs: `mergedServers` places a row in the group whose operator id matches the parsed one, and a
 * null operator is the group a self-hosted address lands in.
 */
internal fun cfgTable(vararg smpUris: String): List<UserOperatorServers> =
  listOf(
    UserOperatorServers(
      operator = null,
      smpServers = smpUris.map { cfgUserServer(it) },
      xftpServers = emptyList(),
    )
  )

/** A session row, since `judge` reads the counters rather than the wrapper. */
internal fun cfgSummary(server: String, connected: Int = 0, errors: Int = 0): SMPServerSummary =
  SMPServerSummary(
    smpServer = server,
    known = true,
    sessions = ServerSessions(ssConnected = connected, ssErrors = errors, ssConnecting = 0),
  )

/**
 * Every effect the handler is allowed to have, recorded instead of performed.
 *
 * The knobs are per-test rather than a scripted program because the interesting assertions are all of the form
 * "given this answer, nothing else happened": a refused snapshot write, a rejected replacement, a silent receipt.
 */
internal class CfgTransportDouble(
  var userId: Long? = 1L,
  var table: List<UserOperatorServers> = cfgTable("smp://aaaa@legacy.example.invalid"),
  var validationErrors: Int = 0,
  var replaces: Boolean = true,
  var resetsStats: Boolean = true,
  var sends: Boolean = true,
  var deletes: Boolean = true,
  var silences: Boolean = true,
  var rows: List<SMPServerSummary> = emptyList(),
  /** Null is "the test did not run", which is a different answer from "it failed". */
  var directTest: Boolean? = null,
  var applicationActive: Boolean = true,
  var joins: List<PopopxOfficialJoinOutcome> = emptyList(),
  /**
   * Addresses whose plan answers "already joined", with the conversation each names — the ids the answer must
   * carry since an already-joined row is one the caller has to silence and record.
   */
  var alreadyJoined: Map<String, Pair<ChatType, Long>> = emptyMap(),
  /** The model the backfill reads; empty by default, which is the pre-backfill behaviour every older test expects. */
  var chatInfos: List<ChatInfo> = emptyList(),
  /**
   * The user's configured proxy mode. Applying an override does not change it, exactly as in production, where
   * the pref is only ever read and the override lives in the session config.
   */
  var configuredProxyMode: SMPProxyMode? = SMPProxyMode.Unknown,
  var proxyModeApplies: Boolean = true,
) : PopopxServerConfigTransport {
  val replacedTables = mutableListOf<List<UserOperatorServers>>()
  val sentTexts = mutableListOf<String>()
  val deletedRows = mutableListOf<Triple<ChatType, Long, Long>>()
  val silencedChats = mutableListOf<Pair<ChatType, Long>>()
  val joinedURIs = mutableListOf<String>()
  /** Ordering evidence across different recordings; the bootstrap must ask before the first join. */
  val events = mutableListOf<String>()
  var serverTableReads = 0
  var statsResets = 0
  val appliedProxyModes = mutableListOf<SMPProxyMode>()

  /** Only used by the address-building tests; the URI grammar is what is under test, not the core's parser. */
  var acceptServerUri: (String) -> Boolean = { uri ->
    uri.startsWith("${ServerProtocol.SMP.name.lowercase()}://") && uri.contains("@") && uri.length > 12
  }

  override suspend fun signedInUserId(): Long? = userId

  override suspend fun serverTable(): List<UserOperatorServers>? {
    serverTableReads += 1
    return table
  }

  override suspend fun replaceTable(servers: List<UserOperatorServers>): Boolean {
    replacedTables.add(servers)
    if (replaces) table = servers
    return replaces
  }

  override suspend fun validationErrorCount(servers: List<UserOperatorServers>): Int = validationErrors

  override suspend fun resetSessionStats(): Boolean {
    if (resetsStats) statsResets += 1
    return resetsStats
  }

  override suspend fun serverRows(): List<SMPServerSummary> = rows

  override suspend fun directTest(uri: String): Boolean? = directTest

  override fun acceptsServerUri(uri: String): Boolean = acceptServerUri(uri)

  override suspend fun sendText(chatType: ChatType, chatApiId: Long, text: String): Boolean {
    if (sends) sentTexts.add(text)
    return sends
  }

  override suspend fun deleteRow(chatType: ChatType, chatApiId: Long, itemId: Long): Boolean {
    if (deletes) deletedRows.add(Triple(chatType, chatApiId, itemId))
    return deletes
  }

  override suspend fun silenceChat(chatType: ChatType, chatApiId: Long): Boolean {
    // Recorded whatever the answer is, so a test can tell "never attempted" from "attempted and refused" — the
    // distinction the seeding rule depends on.
    silencedChats.add(chatType to chatApiId)
    return silences
  }

  override suspend fun joinOfficial(uri: String): PopopxOfficialJoin {
    events.add("join")
    joinedURIs.add(uri)
    alreadyJoined[uri]?.let { (chatType, chatApiId) -> return PopopxOfficialJoin.AlreadyJoined(chatType, chatApiId) }
    val outcome = joins.firstOrNull { it.uri == uri } ?: return PopopxOfficialJoin.Failed
    return PopopxOfficialJoin.Joined(outcome.chatType, outcome.chatApiId)
  }

  override suspend fun localChatInfos(): List<ChatInfo> = chatInfos

  override suspend fun smpProxyMode(): SMPProxyMode? = configuredProxyMode

  override suspend fun applySMPProxyMode(mode: SMPProxyMode): Boolean {
    events.add("proxy")
    appliedProxyModes.add(mode)
    return proxyModeApplies
  }
}

/** What the transport answers for one official address. */
internal class PopopxOfficialJoinOutcome(val uri: String, val chatType: ChatType, val chatApiId: Long)

/**
 * Both conversations the seeding flow asks for: the channel is a group link (`/g#`) and the service account is a
 * direct one (`/a#`), which is the distinction that decides whether a receipt is ever owed.
 */
internal fun cfgJoin(channelApiId: Long = 11L, botApiId: Long = 12L): List<PopopxOfficialJoinOutcome> = listOf(
  PopopxOfficialJoinOutcome(PopopxOfficialConfigLinks.CHANNEL_URI, ChatType.Group, channelApiId),
  PopopxOfficialJoinOutcome(PopopxOfficialConfigLinks.BOT_URI, ChatType.Direct, botApiId),
)

/** A direct conversation drawn under [name] — the shape the config-service contact row has on a device. */
internal fun cfgDirectChatInfo(id: Long, name: String = "POPOPX Config Service"): ChatInfo {
  val profile = LocalProfile.sampleData.copy(profileId = id, displayName = name, fullName = name)
  return ChatInfo.Direct(Contact.sampleData.copy(contactId = id, localDisplayName = name, profile = profile))
}

/** The channel group as the list draws it: "popopx-sys-cfg / POPOPX System Config" on the device. */
internal fun cfgGroupChatInfo(
  id: Long,
  displayName: String = "popopx-sys-cfg",
  fullName: String = "POPOPX System Config",
): ChatInfo =
  ChatInfo.Group(
    GroupInfo.sampleData.copy(
      groupId = id,
      localDisplayName = displayName,
      localAlias = "",
      groupProfile = GroupProfile.sampleData.copy(displayName = displayName, fullName = fullName),
    ),
    groupChatScope = null,
  )
