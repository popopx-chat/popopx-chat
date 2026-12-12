package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessJson
import chat.popopx.common.business.PopopxJsonException
import chat.popopx.common.business.PopopxJsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// Byte-level agreement with Python's canonical form is the whole trust chain: the gateway signs
// `json.dumps(sort_keys=True, separators=(",",":"), ensure_ascii=False)` and the client re-serialises
// the received body before handing it to Ed25519. Every expected byte string below was produced by
// the service suite's own `commerce.ed25519.canonical_json`, not by this parser.

class PopopxBusinessJsonTest {
  private fun canonical(text: String): ByteArray =
    PopopxBusinessJson.canonicalBytes(PopopxBusinessJson.parse(text))

  @Test
  fun canonicalOutputMatchesThePythonSigner() {
    // Vector A: sorted keys, integers kept bare.
    val a = """
      {"schema":"popopx.business.card.v1","issued_at_ms":1700000000000,"fields":{"qty":3,"name":"Mug"},
       "card_type":"merchant_profile","card_id":"bcard_00","actions":[]}
    """.trimIndent()
    assertEquals(
      "{\"actions\":[],\"card_id\":\"bcard_00\",\"card_type\":\"merchant_profile\"," +
        "\"fields\":{\"name\":\"Mug\",\"qty\":3},\"issued_at_ms\":1700000000000," +
        "\"schema\":\"popopx.business.card.v1\"}",
      canonical(a).decodeToString(),
    )

    // Vector B: empty key, raw UTF-8, and Python's short escape forms.
    val b = """{"note":"quote\" back\\slash\ttab\nline","display_name":"某某茶馆 ☕","":"empty"}"""
    assertTrue(
      unhex(
        "7b22223a22656d707479222c22646973706c61795f6e616d65223a22e69f90e69f90e88cb6e9a6862" +
          "0e29895222c226e6f7465223a2271756f74655c22206261636b5c5c736c6173685c747461625c6e" +
          "6c696e65227d",
      ).contentEquals(canonical(b)),
      canonical(b).decodeToString(),
    )

    // Vector C: floats keep their literal spelling (Python's wire form), exponent digits and sign included.
    val c = """{"tiny":0.001,"neg":-7,"int":100,"frac":1.5,"float":1.0,"expo":1.5e-07,"big":1e+20}"""
    assertEquals(
      "{\"big\":1e+20,\"expo\":1.5e-07,\"float\":1.0,\"frac\":1.5,\"int\":100,\"neg\":-7,\"tiny\":0.001}",
      canonical(c).decodeToString(),
    )

    // Vector D: keys sort by CODE POINT — U+FFFD sorts before U+1F600, which UTF-16 order gets wrong.
    val d = "{\"😀\":2,\"\uFFFD\":1,\"ä\":6,\"b\":3,\"a\":5,\"A\":4}"
    assertTrue(
      unhex("7b2241223a342c2261223a352c2262223a332c22c3a4223a362c22efbfbd223a312c22f09f9880223a327d")
        .contentEquals(canonical(d)),
      canonical(d).decodeToString(),
    )

    // Vector E: controls arrive escaped (raw controls are invalid JSON text) and re-emit as
    // lower-case \u00xx; DEL and above pass through raw.
    val e = "{\"c\":\"\\u0001\\u001F\\u007f\"}"
    assertTrue(unhex("7b2263223a225c75303030315c75303031667f227d").contentEquals(canonical(e)), canonical(e).decodeToString())
  }

  @Test
  fun canonicalTextRoundTripsLosslessly() {
    for (text in listOf(
      "{}",
      "[]",
      "{\"a\":[1,2.5,true,false,null]}",
      "{\"n\":\"\\u0000\\u001f\\\"\\\\\"}",
    )) {
      val first = canonical(text)
      val second = canonical(first.decodeToString())
      assertTrue(first.contentEquals(second), text)
    }
    // decodeText is the same bytes as a string — the client re-emits subtrees for signing.
    val tree = PopopxBusinessJson.parse("{\"b\":1,\"a\":2}")
    assertEquals("{\"a\":2,\"b\":1}", PopopxBusinessJson.decodeText(tree))
  }

  @Test
  fun malformedDocumentsAreRefusedWhole() {
    val malformed = listOf(
      "",
      "   ",
      "{}x",
      "{\"a\":1,}",
      "{\"a\":01}",
      "{\"a\":1.}",
      "{\"a\":1e}",
      "{\"a\":-}",
      "{\"a\":\"\\q\"}",
      "{\"a\":\"\\ud800\"}", // lone high surrogate
      "{\"a\":\"\\udc00\"}", // lone low surrogate
      "{\"a\":\"\\ud800\\ud800\"}",
      "{\"a\":\"raw\u0001control\"}",
      "{\"a\":1,\"a\":2}", // duplicate key would verify under "last one wins"
      "[".repeat(66) + "]".repeat(66),
      "{\"a\":\"unterminated}",
    )
    for (text in malformed) {
      assertFailsWith<PopopxJsonException>(text) { PopopxBusinessJson.parse(text) }
    }
  }

  @Test
  fun numberLiteralsArePreservedVerbatim() {
    val tree = PopopxBusinessJson.parse("{\"v\":1.0}") as PopopxJsonValue.Obj
    assertEquals("1.0", (tree.find("v") as PopopxJsonValue.Number).raw)
    assertEquals(1.0, PopopxBusinessJson.doubleAt(tree.find("v")))
    val expo = PopopxBusinessJson.parse("{\"v\":1.5e-07}") as PopopxJsonValue.Obj
    assertEquals("1.5e-07", (expo.find("v") as PopopxJsonValue.Number).raw)
  }
}
