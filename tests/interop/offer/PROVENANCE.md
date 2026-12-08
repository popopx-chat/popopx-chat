# Vendored offer corpus — provenance

Byte-identical copy of the Embedded Offer interoperability corpus, taken on
2026-12-08 for Round I-C2-B. iOS executes these vectors; it never regenerates,
edits or re-signs them.

| Field | Value |
|---|---|
| Source repo | `popopx-embedded` (`/Users/elliot/popopx-chat/popopx-embedded` at copy time) |
| Source path | `tests/interop/offer/` (untracked working-tree files at copy time) |
| Checkout HEAD at copy | `31ed6e5b4caa82ef756908c2b6186c5bba4f91bb` (`round-i-b1-identity-eligibility`) |
| Manifest `embedded_commit` | `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11` (generation commit; the only offer-path delta to 31ed6e5 is the +12-line eligibility gate) |
| `offer-vectors.json` SHA-256 | `278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1` |
| `manifest.json` SHA-256 | `cd6787d7a8082cb05565c74f9e685ddc876b7af6249fc0d5bd45118f876eb914` |
| Counts | 47 vectors = 8 positive + 39 negative = 44 core-executable + 3 transport-declared |

Copied verbatim: `offer-vectors.json`, `manifest.json`, `README.md`.
Not copied: the generator/probe tooling (`offer_vector_gen.c`, `offer_probe.c`,
`verify_offer_vectors.py`, `run_offer_vector_gen.sh`, `verify-offer-vectors.sh`,
`check-offer-contract-ready.sh`) — it stays in the Embedded repo because
regeneration is an Embedded-side act. The README describes it.

`PopopxPECSOfferTests` pins both digests and the commit at runtime and executes
every `executable_in_core` vector; the three transport-declared rows
(`negative_trailing_nul`, `negative_gatt_read_failed`,
`negative_gatt_disconnected`) are never counted as executed.
