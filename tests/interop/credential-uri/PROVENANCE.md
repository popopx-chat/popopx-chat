# Credential-URI corpus — provenance

Generated (not vendored) by this repo's generator against a freshly built
Embedded C Core. Unlike the offer corpus, regeneration lives here because
Round I-C2-B authored these vectors alongside the Swift pipeline they pin;
`scripts/interop/gen-cred-uri-fixtures.sh` rebuilds the oracle out of tree
and replaces **only** `tests/interop/credential-uri/`.

| Field | Value |
|---|---|
| Generator | `scripts/interop/cred_uri_gen.c` |
| Regenerate with | `./scripts/interop/gen-cred-uri-fixtures.sh [embedded-dir]` |
| Embedded checkout | `popopx-embedded` HEAD `1ecd14e44bca445886cb927f1d76bdc41e12631e` at generation time |
| Contract baseline | `31ed6e5b4caa82ef756908c2b6186c5bba4f91bb` (`round-i-b1-identity-eligibility`) — the `1ecd14e` parent; `git diff 31ed6e5 1ecd14e -- core include` is empty |
| Oracle archive | out-of-tree `libpecs.a`, `ZERO_AR_DATE=1`, SHA-256 `479ba9855e41f36c1c02e7ea8b933e2cbf3a0b666032b5440c34d6b9fe0862ad` — identical at both commits (measured in two runs) |
| `credential-uri-vectors.json` SHA-256 | `dddb45ebfaec2b1fa85efaaf5b874694baf07ba422029996cd1e3f10a3e2773a` |
| `manifest.json` SHA-256 | `d66bb053eab25c7e88d6cf5dc8e59339739063d596a977a7d7ef285ba4e82ab3` |
| Counts | 37 vectors = 10 positive + 27 negative = 36 core-executable + 1 transport-declared (`negative_trailing_nul`) |

## Determinism

Two consecutive regenerations produce byte-identical vectors and manifest
(same SHA-256 pair above). The archive digest is stable only with
`ZERO_AR_DATE=1` — without it `ar` stamps member mtimes into the archive and
every build yields a different `oracle_archive_sha256`, which is why the
script exports it on the `cmake --build` line.

## What the corpus covers

Verdicts were measured by calling the C core — `popopx_pair_cred_uri`,
`popopx_pair_cred_from_uri`, `popopx_credential_verify` — never hand-computed:

- `CREDENTIAL_BYTES` rows: generation bounds (193-byte ceiling → ARG), the
  published URI text for canonical and maximum-label records.
- `URI_BYTES` rows: prefix exactness (version, case, absence), strict base64url
  (length ≡ 1 mod 4 → ARG; decoded need > 193 → BUFFER **before** the
  alphabet; `+`/`=` rejected; permissive tail pad bits accepted per RFC 4648
  §3.5), then structural decode, then verification: anchor, SELF_ISSUED flag
  semantics, Strategy 2 eligibility on issuer **and** subject before the
  signature, Ed25519, and the validity window (`now == not_after` valid;
  zero `not_after` = never expires).
- `SIGNED_CREDENTIAL_BYTES` rows: the same verify ladder entered directly on
  record bytes.
- Transport-declared `negative_trailing_nul`: not executable inside the C core
  (a C string truncates at NUL); the Swift transport frames it as
  `valueInvalid` before the parser is called, so the row carries no core rc.

The canonical 167-byte record is byte-identical to
`tests/interop/credential/valid.bin`; `PopopxPECSCredentialURITests` pins that
cross-corpus equality, both digests, the oracle archive digest and the commit
above at runtime, and executes every `executable_in_core` row.
