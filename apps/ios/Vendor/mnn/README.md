# MNN on-device LLM (DORMANT)

Tier 3 of the local inference ladder. The Swift side (`PopopxMNNEngine`, `PopopxMNNModelManager`)
and the Objective-C++ bridge (`POPOPXChat/PopopxMNNBridge.mm`) are complete and tested; the
vendored engine itself is **not** linked in the shipping build. This file is the activation
recipe, written from measurements taken on 2026-12-07, so it can be re-run rather than guessed.

## Why it is dormant

- `mnn_3.6.2_ios_armv82_cpu_metal.zip` (3,639,079 B,
  sha256 `e095b387a85339d3926ba090e2d48fa2303a43f11e1cb3115f91b77174c9b9dd`) ships a static
  `MNN.framework` whose binary is **11,882,016 B and arm64-only** (`lipo -info`: `arm64`), with no
  simulator slice.
- Linking it therefore (a) breaks every simulator test target, and (b) grows the `.ipa` by ~12 MB
  before any model exists — both explicitly out of scope for this round ("零安装包体积膨胀").
- `PopopxMNNBridge.isCompiledIn` returns NO, every bridge call degrades to "not loaded", and the
  ladder skips tier 3. No `MNN::` symbol is named, so the linker never asks for the library.

## Artifact

```
URL    https://github.com/alibaba/MNN/releases/download/3.6.2/mnn_3.6.2_ios_armv82_cpu_metal.zip
Bytes  3639079
SHA256 e095b387a85339d3926ba090e2d48fa2303a43f11e1cb3115f91b77174c9b9dd
```

The zip extracts `MNN.framework/` (device arm64, CPU + Metal) and a header tree whose root
contains `Transformer/llm.hpp` — **not** an `MNN/` directory, while `llm.hpp` includes
`<MNN/expr/Expr.hpp>`. The include layout below creates the expected `MNN/` prefix as a symlink.

## Activation steps (device builds only)

```sh
cd apps/ios
curl -LO https://github.com/alibaba/MNN/releases/download/3.6.2/mnn_3.6.2_ios_armv82_cpu_metal.zip
shasum -a 256 mnn_3.6.2_ios_armv82_cpu_metal.zip      # must equal the digest above
mkdir -p Vendor/mnn && unzip -q mnn_3.6.2_ios_armv82_cpu_metal.zip -d Vendor/mnn
# headers: make <MNN/...> resolve to the extracted include root
ln -s . Vendor/mnn/include/MNN
```

Then, on the **POPOPXChat** target only:

1. `GCC_PREPROCESSOR_DEFINITIONS += POPPX_MNN_ENABLED=1`
2. `LIBRARY_SEARCH_PATHS += $(SRCROOT)/Vendor/mnn/ios/arm64`
3. `OTHER_LDFLAGS += -lMNN -lc++`
4. Link frameworks: `Metal`, `MetalKit`, `Accelerate`, `CoreML`, `CoreGraphics`, `CoreVideo`,
   `Foundation`, `Security`.
5. Because the archive is arm64-only, build and test **device destinations only** while it is
   linked, or replace it with an xcframework that carries a simulator slice. Do not "fix" the
   simulator failure by disabling test targets.

`PopopxMNNBridge.mm` reaches the header as `#import "../Vendor/mnn/include/MNN/Transformer/llm.hpp"`,
so no header-search paths are needed once step 4's layout exists. The framework binary and the
zip stay untracked — add `apps/ios/Vendor/mnn/` (minus this README) to `.git/info/exclude` before
extracting.

Known layout facts the .mm relies on (measured against the 3.6.2 headers):
`MNN::Transformer::Llm::createLLM(const std::string& config_path)` takes the path of the model
directory's **`config.json`** (the one naming `llm.mnn` / `tokenizer.mtok`), `load()`'s return
type differs between export variants (the bridge deliberately does not assert it), `reset()`
drops the KV cache, `response(user, &ostream, nullptr, max_new_tokens)` runs the model's own
chat template, and `Llm::destroy(llm)` frees the session.

## Model catalog (signed)

`PopopxMNNBundledCatalog` embeds a `mnn-catalog-v1` Ed25519 envelope over this manifest
(generatedAtMs `1796619540115`, payload 2,448 B). Pinned public key:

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

Both repos are Apache-2.0 (`license: apache-2.0`; language weights HQQ 4-bit group 64, output
head 8-bit), context 40,960 per the base model configs. There is no `Qwen3-3B-MNN` repository —
the brief's "Qwen3-1.7B or Qwen3-3B" resolved to **1.7B + 4B**, the two sizes taobao-mnn
publishes.

## Storage shape

`Application Support/popopx_models/` holds `installed.json` and `models/<id>/<path>.ppxseal`.
Each sealed file is `PPXMNN1` chunked AES-256-GCM (1 MiB chunks, nonce = 8-byte prefix ‖
u32be(index), AAD = `popopx-mnn-chunk-v1|<model>|<path>|<index>`). The Keychain key is
`popopx.models/weights-key`; Panic Wipe removes the key, every sealed file and any decrypted
working copy.
