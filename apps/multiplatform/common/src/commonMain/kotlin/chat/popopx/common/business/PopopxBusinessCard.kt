package chat.popopx.common.business

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.sha256Hex

/**
 * The client half of `popopx.business.card.v1`: strict decode, Ed25519 verification, and the compliance
 * gate that mirrors the gateway's digital-goods rule (`business/cards.py`).
 *
 * Decode order is the contract:
 *  1. shape — JSON, schema tag, one of the eight card types, bounded ids/labels/actions;
 *  2. compliance — an action endpoint must be a gateway-relative `/api/v1/business/…` path (a card can
 *     never smuggle a payment page from another host), a `catalog_item` whose `fulfillment_type` is
 *     `digital_entitlement` / `ai_compute` must not carry any external payment key anywhere in its fields,
 *     and no `video_content` card may carry one either;
 *  3. signature — sha256(service public key) must equal the link fingerprint, and Ed25519 over the
 *     canonical body (everything except `signature`) must verify under that key.
 *
 * Only a card that passes all three is handed to a renderer. Every refusal carries a machine code the UI
 * localises; no partial card ever renders.
 */
data class PopopxBusinessAction(
  val actionId: String,
  val label: String,
  val endpoint: String,
  val requiresConfirmation: Boolean,
)

data class PopopxBusinessMerchant(
  val serviceId: String,
  val displayName: String,
  val fingerprint: String,
)

class PopopxBusinessCard internal constructor(
  val cardId: String,
  val cardType: String,
  val merchant: PopopxBusinessMerchant,
  val fields: PopopxJsonValue.Obj,
  val actions: List<PopopxBusinessAction>,
  val issuedAtMs: Long,
  internal val verifiedBody: PopopxJsonValue.Obj,
) {
  fun text(name: String): String? = PopopxBusinessJson.textAt(fields.find(name))

  fun long(name: String): Long? = PopopxBusinessJson.longAt(fields.find(name))

  fun double(name: String): Double? = PopopxBusinessJson.doubleAt(fields.find(name))

  fun objectField(name: String): PopopxJsonValue.Obj? = PopopxBusinessJson.objAt(fields.find(name))

  fun arrayField(name: String): PopopxJsonValue.Arr? = PopopxBusinessJson.arrAt(fields.find(name))

  fun bool(name: String): Boolean? = PopopxBusinessJson.boolAt(fields.find(name))

  fun has(name: String): Boolean = fields.find(name) != null

  companion object {
    val CARD_TYPES = setOf(
      "merchant_profile",
      "catalog_item",
      "order_summary",
      "booking_slot",
      "quote_approval",
      "ai_task_progress",
      "after_sales_ticket",
      "video_content",
    )

    private val DIGITAL_FULFILLMENT_TYPES = setOf("digital_entitlement", "ai_compute")
    private val EXTERNAL_PAYMENT_KEYS = setOf(
      "payment_url", "checkout_url", "buy_url", "external_payment_url", "stripe_url",
    )
    const val ACTION_ENDPOINT_PREFIX = "/api/v1/business/"

    /**
     * Decodes and authenticates one card JSON string against the merchant identity learned at connect
     * time: [publicKeyB64Url] is `merchant.service_public_key` from the redeem response, and
     * [expectedFingerprintHex] is the link's `fp` (64 lower-case hex).
     */
    fun decode(
      jsonText: String,
      publicKeyB64Url: String,
      expectedFingerprintHex: String,
    ): PopopxBusinessDecode {
      val root = try {
        PopopxBusinessJson.parse(jsonText)
      } catch (e: PopopxJsonException) {
        return PopopxBusinessDecode.Refused("card_unparseable")
      } as? PopopxJsonValue.Obj ?: return PopopxBusinessDecode.Refused("card_unparseable")

      if (PopopxBusinessJson.textAt(root.find("schema")) != PopopxBusinessSchema.CARD) {
        return PopopxBusinessDecode.Refused("card_schema_mismatch")
      }
      val cardType = PopopxBusinessJson.textAt(root.find("card_type")) ?: return PopopxBusinessDecode.Refused("card_type_unknown")
      if (cardType !in CARD_TYPES) return PopopxBusinessDecode.Refused("card_type_unknown")

      val cardId = PopopxBusinessJson.textAt(root.find("card_id")) ?: return PopopxBusinessDecode.Refused("card_id_invalid")
      if (cardId.isEmpty() || cardId.length > PopopxBusinessLimits.MAXIMUM_CARD_ID_CHARACTERS) {
        return PopopxBusinessDecode.Refused("card_id_invalid")
      }
      val issuedAtMs = PopopxBusinessJson.longAt(root.find("issued_at_ms")) ?: return PopopxBusinessDecode.Refused("card_issued_at_invalid")

      val merchantTree = PopopxBusinessJson.objAt(root.find("merchant")) ?: return PopopxBusinessDecode.Refused("card_merchant_invalid")
      val merchant = PopopxBusinessMerchant(
        serviceId = PopopxBusinessJson.textAt(merchantTree.find("service_id")) ?: "",
        displayName = PopopxBusinessJson.textAt(merchantTree.find("display_name")) ?: "",
        fingerprint = PopopxBusinessJson.textAt(merchantTree.find("fingerprint")) ?: "",
      )
      if (merchant.serviceId.isEmpty() || merchant.displayName.isEmpty() ||
        merchant.displayName.length > PopopxBusinessLimits.MAXIMUM_DISPLAY_NAME_CHARACTERS
      ) {
        return PopopxBusinessDecode.Refused("card_merchant_invalid")
      }

      val fields = PopopxBusinessJson.objAt(root.find("fields")) ?: return PopopxBusinessDecode.Refused("card_fields_invalid")

      val actionTrees = PopopxBusinessJson.arrAt(root.find("actions"))?.items ?: emptyList()
      if (actionTrees.size > PopopxBusinessLimits.MAXIMUM_ACTIONS_PER_CARD) {
        return PopopxBusinessDecode.Refused("card_action_invalid")
      }
      val actions = ArrayList<PopopxBusinessAction>(actionTrees.size)
      for (tree in actionTrees) {
        val action = parseAction(tree) ?: return PopopxBusinessDecode.Refused("card_action_invalid")
        if (actions.any { it.actionId == action.actionId }) return PopopxBusinessDecode.Refused("card_action_invalid")
        actions.add(action)
      }

      // ── compliance gate: the client never offers an external destination ──
      if (cardType == "catalog_item") {
        val fulfillment = PopopxBusinessJson.textAt(fields.find("fulfillment_type")) ?: ""
        if (fulfillment in DIGITAL_FULFILLMENT_TYPES && hasExternalPaymentKey(fields)) {
          return PopopxBusinessDecode.Refused("compliance_external_payment")
        }
      }
      if (cardType == "video_content" && hasExternalPaymentKey(fields)) {
        return PopopxBusinessDecode.Refused("compliance_external_payment")
      }

      // ── authentication chain ──
      val publicKey = base64UrlDecode(publicKeyB64Url) ?: return PopopxBusinessDecode.Refused("card_public_key_invalid")
      if (publicKey.size != 32) return PopopxBusinessDecode.Refused("card_public_key_invalid")
      if (sha256Hex(publicKey) != expectedFingerprintHex) return PopopxBusinessDecode.Refused("card_fingerprint_mismatch")
      if (merchant.fingerprint.lowercase() != expectedFingerprintHex) return PopopxBusinessDecode.Refused("card_fingerprint_mismatch")

      val signatureRaw = PopopxBusinessJson.textAt(root.find("signature")) ?: return PopopxBusinessDecode.Refused("card_signature_invalid")
      if (signatureRaw.length > 128) return PopopxBusinessDecode.Refused("card_signature_invalid")
      val signature = base64UrlDecode(signatureRaw) ?: return PopopxBusinessDecode.Refused("card_signature_invalid")
      if (signature.size != 64) return PopopxBusinessDecode.Refused("card_signature_invalid")

      val body = PopopxJsonValue.Obj(root.members.filter { it.first != "signature" })
      val signed = PopopxBusinessJson.canonicalBytes(body)
      if (!ed25519Verify(publicKey, signed, signature)) {
        return PopopxBusinessDecode.Refused("card_signature_invalid")
      }
      return PopopxBusinessDecode.Verified(
        PopopxBusinessCard(
          cardId = cardId,
          cardType = cardType,
          merchant = merchant,
          fields = fields,
          actions = actions,
          issuedAtMs = issuedAtMs,
          verifiedBody = body,
        )
      )
    }

    private fun parseAction(tree: PopopxJsonValue): PopopxBusinessAction? {
      val obj = tree as? PopopxJsonValue.Obj ?: return null
      val actionId = PopopxBusinessJson.textAt(obj.find("action_id")) ?: return null
      val label = PopopxBusinessJson.textAt(obj.find("label")) ?: return null
      val endpoint = PopopxBusinessJson.textAt(obj.find("endpoint")) ?: return null
      if (actionId.isEmpty() || actionId.length > PopopxBusinessLimits.MAXIMUM_ACTION_ID_CHARACTERS) return null
      if (label.isEmpty() || label.length > PopopxBusinessLimits.MAXIMUM_ACTION_LABEL_CHARACTERS) return null
      if (!endpointAllowed(endpoint)) return null
      return PopopxBusinessAction(
        actionId = actionId,
        label = label,
        endpoint = endpoint,
        requiresConfirmation = PopopxBusinessJson.boolAt(obj.find("requires_confirmation")) ?: false,
      )
    }

    /** A card action may only ever target the merchant gateway's own relative business namespace. */
    fun endpointAllowed(endpoint: String): Boolean {
      if (endpoint.isEmpty() || endpoint.length > PopopxBusinessLimits.MAXIMUM_ENDPOINT_CHARACTERS) return false
      if (!endpoint.startsWith(ACTION_ENDPOINT_PREFIX)) return false
      if (endpoint.contains("://") || endpoint.contains("..") || endpoint.contains('\\')) return false
      return endpoint.all { it.code in 0x21..0x7E }
    }

    private fun hasExternalPaymentKey(fields: PopopxJsonValue): Boolean {
      fun walk(value: PopopxJsonValue): Boolean = when (value) {
        is PopopxJsonValue.Obj -> value.members.any { (name, child) ->
          name.trim().lowercase() in EXTERNAL_PAYMENT_KEYS || walk(child)
        }
        is PopopxJsonValue.Arr -> value.items.any { walk(it) }
        else -> false
      }
      return walk(fields)
    }
  }
}

/** The only two outcomes of [PopopxBusinessCard.decode]; [Refused.code] localises in the UI. */
sealed class PopopxBusinessDecode {
  data class Verified(val card: PopopxBusinessCard) : PopopxBusinessDecode()
  data class Refused(val code: String) : PopopxBusinessDecode()
}
