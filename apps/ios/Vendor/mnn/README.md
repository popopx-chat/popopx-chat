# MNN on-device LLM (LINKED IN DEVICE BUILDS)

Tier 3 of the local inference ladder. The Swift side (`PopopxMNNEngine`, `PopopxMNNModelManager`),
the Objective-C++ bridge (`POPOPXChat/PopopxMNNBridge.mm`) and the vendor wiring below are live in
**device** builds since 2026-12-08; simulator builds keep the dormant stub so the test suite never
links the arm64-only archive. This file is the activation recipe, written from measurements, so it
can be re-run rather than guessed.

## Artifact

```
URL    https://github.com/alibaba/MNN/releases/download/3.6.2/mnn_3.6.2_ios_armv82_cpu_metal.zip
Bytes  3639079
SHA256 e095b387a85339d3926ba090e2d48fa2303a43f11e1cb3115f91b77174c9b9dd
```

The zip extracts `MNN-iOS-CPU-GPU/Static/MNN.framework/` — a static framework whose binary is
**11,882,016 B and arm64-only** (`lipo -info`: `arm64`), no simulator slice. Its headers live in
`Headers/` with `llm/llm.hpp`; there is no separate include root and no `libMNN.a`, so the link
uses `-F …/Static -framework MNN`, not `-lMNN`.

## Activation steps (device builds only)

```sh
cd apps/ios
curl -LO https://github.com/alibaba/MNN/releases/download/3.6.2/mnn_3.6.2_ios_armv82_cpu_metal.zip
shasum -a 256 mnn_3.6.2_ios_armv82_cpu_metal.zip      # must equal the digest above
mkdir -p Vendor/mnn && unzip -q mnn_3.6.2_ios_armv82_cpu_metal.zip -d Vendor/mnn
# headers: <MNN/...> resolves into the framework's Headers/, llm.hpp as Transformer/llm.hpp
mkdir -p Vendor/mnn/include
ln -s ../MNN-iOS-CPU-GPU/Static/MNN.framework/Headers Vendor/mnn/include/MNN
ln -s llm Vendor/mnn/MNN-iOS-CPU-GPU/Static/MNN.framework/Headers/Transformer
```

Then, on the **POPOPXChat** target, all settings are sdk-conditional so simulator builds stay
dormant:

1. `GCC_PREPROCESSOR_DEFINITIONS[sdk=iphoneos*] += POPPX_MNN_ENABLED=1`
2. `HEADER_SEARCH_PATHS[sdk=iphoneos*] += $(PROJECT_DIR)/Vendor/mnn/include`
3. `OTHER_LDFLAGS[sdk=iphoneos*] += -lc++ -F $(PROJECT_DIR)/Vendor/mnn/MNN-iOS-CPU-GPU/Static
   -framework MNN` plus `Metal`, `MetalKit`, `Accelerate`, `CoreML`, `CoreGraphics`, `CoreVideo`,
   `Foundation`, `Security` (transitive needs of the archive).
4. `OTHER_LDFLAGS += -lc++` (all SDKs; the bridge stub still compiles as ObjC++).

`PopopxMNNBridge.mm` reaches the header as `#import "../Vendor/mnn/include/MNN/Transformer/llm.hpp"`;
`llm.hpp`'s `<MNN/expr/Expr.hpp>` resolves through the same `include/` root. The framework binary
and the zip stay untracked — keep `apps/ios/Vendor/mnn/` (minus this README) in
`.git/info/exclude`. Because the archive is arm64-only, device builds link it and simulator builds
compile the stub; do not "fix" the simulator by disabling test targets.

## Runtime backend: CPU, on purpose

`PopopxMNNBridge` pins `{"backend_type":"cpu","jinja":{"context":{"enable_thinking":false}}}`
before `load()`. The jinja arm runs the Qwen3 template's disabled-thinking branch, so the
generation prompt opens an empty think block and the model answers directly — without it the
template never defines `enable_thinking` and the model reasons out loud (measured 2026-12-10:
the English draft reached a contact; `PopopxThinkingStrip` in the router is the second line of
defense). Measured on 2026-12-08 (iPhone17,2,
iOS 27.2.1): with `backend_type=metal`, asking the whisper bar one question loaded the 1.7B model
and the app died with SIGKILL — the jetsam report reads `reason: per-process-limit`, high-water
≈3.5 GB (rpages 218,046 lifetimeMax 221,028). The Metal backend materializes the HQQ 4-bit weights
as fp16 at load (~3.4 GB for 1.7B); the CPU backend keeps them int4 (~1.1 GB resident) and stays
under the limit. The archive's Metal kernels are simply not reachable this way for these weight
files; do not "restore" metal without a weight format that Metal runs natively.

Known layout facts the .mm relies on (measured against the 3.6.2 headers):
`MNN::Transformer::Llm::createLLM(const std::string& config_path)` takes the path of the model
directory's **`config.json`** (the one naming `llm.mnn` / `tokenizer.mtok`), `load()`'s return
type differs between export variants (the bridge deliberately does not assert it), `reset()`
drops the KV cache, `response(user, &ostream, nullptr, max_new_tokens)` runs the model's own
chat template, and `Llm::destroy(llm)` frees the session.

## Measured memory bound (iPhone16,1, 2026-12-10)

Device probes that decrypt the real sealed models and load them in-process (the
`PopopxMNNFourBProbeTests` flag/breadcrumb harness) measured the load returning at
`phys_footprint` 3,516.6 MB against a per-process limit of 3,540.0 MB — three survivals with a
decrypted working copy that predated the probe, one death the moment the same probe started
48 MB heavier. The load costs `weights + 961.5 MB` (mostly the Qwen3 embedding table
materialised as fp16: 151,936 × 2,560 × 2 B ≈ 778 MB) and the first turn then settles ~816 MB
lower. The runtime `use_mmap` option was probed as a lever and is **not** one: three 1.7B runs
measured the load delta at 1,735.0 / 1,838.8 / 1,726.8 MB with `use_mmap` toggled
true/false/false — the option does not change how `llm.mnn` is read at the weights layer, so
the gate does not rely on it.

The 961.5 MB figure is Qwen3-specific. MNN-Pocket-0.3B carries its own measured constant
(`PopopxMNNMemoryGate.pocketOverheadBytes` = 105,837,302 B): the 2026-12-10 device probe
installed, decrypted and loaded the real sealed Pocket in-process and measured `phys_footprint`
405,686,976 B after the decrypt → 685,673,320 B once `load()` returned, so the load costs
weights + 105.8 MB, and the first turn then grew it a further 6.3 MB. Pocket's decrypt showed no
measurable tail of its own (installed→decrypted +49 KB — the ⅗ tail that 1.1 GB Qwen decrypts
leave did not reproduce at this size); the gate still reserves ⅗ × weights as a conservative
carry-over, and the pre-load budget (174.1 MB weights + 105.8 MB overhead + 16 MiB floor +
99.7 MB tail ≈ 401.3 MB) stays inside the 350–450 MB light-tier band. The fit-aware selection
keeps the rung ready — answering with Pocket — when a Qwen3 cannot load.

Three defects the probes uncovered. First, the chunked sealer's I/O retained memory at every
layer: `FileHandle.read(upToCount:)` keeps what it streams (a 1.07 GB read left 1.13 GB
resident, while the same pass with `read(2)` into a reused buffer left 0.5 MB — split-arm
device calibration), so the sealer now reads with `read(2)` into one reusable buffer per file
and writes with `write(2)`. The decrypt still leaves a tail nothing returns: 672.2–673.9 MB on
four fresh-process 1.7B decrypts (≈ ⅗ of the weights), unchanged by per-chunk autorelease
pools, buffer reuse or FileHandle→raw-syscall I/O, anonymous-live — `malloc_zone_pressure_relief`
frees 0 and the pages are not malloc-free-lists (probes H4–H7); the 4B measured 392–540 MB.
`PopopxMNNMemoryGate` therefore prices the tail into the pre-load check
(`tailReserveBytes = ⅗ weights`) and re-checks the load budget after the decrypt, so an
over-budget load is a graceful refusal instead of a jetsam kill. Consequence on this device
class: **the 4B is never runnable** — weights + 961.5 MB + any measured tail already exceeds
the 3,540.0 MB per-process limit — and the 1.7B remains the loadable tier. The second defect:
`releaseSession` double-freed the model (`Llm::destroy` deletes, and a default-deleter
`shared_ptr` deleted again — a SIGSEGV at release with 838 MB free, not jetsam). The third:
the sealer's working copy is swept on launch (`sweepDecryptedWorkingCopies`), so every process
pays the decrypt before it can load anything.

## Model catalog (signed)

`PopopxMNNBundledCatalog` embeds a `mnn-catalog-v1` Ed25519 envelope over this manifest — byte
for byte the Android tree's `PopopxMnnCatalog.envelopeJson` (commit `fab60831f`): envelope
5,041 B, payload 3,677 B, `generatedAtMs` `1796914150982`, envelope SHA-256
`e5cea777093a01bc1f56dc5ee4eaa478563d24cfde94bef008c1717f80086dbe`. Pinned public key:

```
9cH1WrAXEjFL3vbHFaZvhUK7MA50hRWVUh8u6AUbq94=
```

The private seed lives **outside the repository**, in the worktree's git dir
(`popopx-mnn-catalog-seed.txt`, mode 0600). To re-sign after editing digests: build the same
manifest JSON (keys sorted, UTF-8), sign those exact bytes with the seed, and paste the new
envelope into `Shared/Model/Coordination/PopopxMNNBundledCatalog.swift`. The verifier rejects
any payload whose signature does not check, so a typo ships as "catalog invalid", never as a
wrong download.

Measured entries (all digests from the Hugging Face LFS oids, sizes from the tree API):

| repo | file | bytes | sha256 |
| --- | --- | --- | --- |
| taobao-mnn/MNN-Pocket-0.3B-MNN | config.json | 502 | 801311d0461dceffb4fe06f71a38b8ffb9616022626109537d3343ecc747619f |
| | llm_config.json | 3237 | 64e1b9fc5905fc9e91a8b2007c225b70dc82ffb183ecdb4bfc28e01ac42adc45 |
| | llm.mnn | 953112 | d42a7d9c7152b45b2b6805f9a5ab6dd95c485ad718be88ec723087d4f5d71d7c |
| | llm.mnn.weight | 171481330 | c9e0f2950718c057aeb2c20e5b8dd669cd02477c6c355b46d153256a312a248d |
| | tokenizer.mtok | 1710861 | 9f806cad88e8be82e0ca3868903f3528eb1ffcbe4de1437e20549b94fccb4440 |
| taobao-mnn/Qwen3-1.7B-MNN | config.json | 457 | 10d7ed81ce99ca30ffe2058c7c7c97db144d266c418ff0cea4a38d7d90a67c71 |
| | llm_config.json | 4867 | 780169eadf2af9c338b6cb4d9c63dbd36b4822a936abd829c7fcb03d59a1d3e9 |
| | llm.mnn | 1285272 | 5fc641eb7abd8a884e4697ce121bdd8bd70c03bb86215771776a35bcb3b79fed |
| | llm.mnn.weight | 1124274658 | 0c7e119293d3f50ddc88d6854e3da61e44cfab10f696ea05552a6b03e53dfeb0 |
| | tokenizer.mtok | 4111426 | 259f6da772b8c3535a778455f3820f529d8ed8cc8c854d14b799917ed8d319d0 |
| taobao-mnn/Qwen3-4B-MNN | config.json | 407 | 50603741dcb3cd5f2fb9ec3c637c944c116bf1ef2c1340fd339f0d218249b977 |
| | llm_config.json | 4868 | b16a9f9bf8676ade66d9aa460757b0389879310d42f0181b580a7954539e8e67 |
| | llm.mnn | 1337752 | bfab33873bc63f001723f8afb050cfd196598afba2bde4f4a57da55dd287564f |
| | llm.mnn.weight | 2458506930 | bb16914912693ea9df12347880c37e8554a831fcd7031dae2d351762257b340a |
| | tokenizer.mtok | 4111426 | 259f6da772b8c3535a778455f3820f529d8ed8cc8c854d14b799917ed8d319d0 |

All three repos are Apache-2.0 and context 40,960. The Qwen3 rows are HQQ 4-bit group 64
(output head 8-bit); there is no `Qwen3-3B-MNN` repository — the earlier brief's "1.7B or 3B"
resolved to **1.7B + 4B**. The Pocket row (2026-12-10) is the MNN-Pocket-0.3B-MNN QAT export:
arch qwen3, 28 layers, hidden 896, FFN 2,560, 14 heads / 2 KV heads, vocab 65,536, shared
embeddings, INT4 W4A16 group 64, total 174,149,042 B. Its digests were measured by downloading
all five files from the official source (the file list, sizes and sha256 are identical on
`hf-mirror.com` and on ModelScope `MNN/MNN-Pocket-0.3B-MNN`). The signed envelope carries no
per-file mirror list — it is byte-identical to the Android catalog — so the download ladder is
the primary URL plus the client-derived host swap (`huggingface.co` → `hf-mirror.com`, same
path); ModelScope remains only a measurement source, not a signed rung.

## Storage shape

`Application Support/popopx_models/` holds `installed.json` and `models/<id>/<path>.ppxseal`.
Each sealed file is `PPXMNN1` chunked AES-256-GCM (1 MiB chunks, nonce = 8-byte prefix ‖
u32be(index), AAD = `popopx-mnn-chunk-v1|<model>|<path>|<index>`). The Keychain key is
`popopx.models/weights-key`; Panic Wipe removes the key, every sealed file and any decrypted
working copy.
