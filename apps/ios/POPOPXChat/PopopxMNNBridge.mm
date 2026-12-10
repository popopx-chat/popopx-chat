//
//  PopopxMNNBridge.mm
//  POPOPXChat
//
//  The Objective-C++ half of tier 3. See the declaration in objc.h for why it is dormant and
//  Vendor/mnn/README.md for the measured activation recipe.
//
//  While POPPX_MNN_ENABLED is undefined the whole file is a stub: no `MNN::` symbol is named,
//  so the linker never looks for the framework and a checkout without Vendor/mnn builds. The
//  quoted `#import` mirrors the Cactus bridge: clang resolves it relative to this file, which
//  is exactly the vendored header, with no HEADER_SEARCH_PATHS edit — and while the flag is
//  off clang never opens the path at all.
//
//  One deliberate weakness, written down instead of hidden: the real `load()` result is not
//  asserted because the published MNN 3.6 signature differs between export variants (some
//  return bool, some void). Activation therefore treats a failed load as "the first response
//  returns nothing", which the Swift engine already degrades on.
//

#import "objc.h"

#if defined(POPPX_MNN_ENABLED) && POPPX_MNN_ENABLED
#import "../Vendor/mnn/include/MNN/Transformer/llm.hpp"
#include <memory>
#include <sstream>
#define POPPX_MNN_COMPILED 1
#else
#define POPPX_MNN_COMPILED 0
#endif

@implementation PopopxMNNBridge {
#if POPPX_MNN_COMPILED
    std::shared_ptr<MNN::Transformer::Llm> _llm;
#endif
    NSString *_lastError;
}

+ (BOOL)isCompiledIn {
    return POPPX_MNN_COMPILED ? YES : NO;
}

- (instancetype)init {
    if ((self = [super init])) {
        _lastError = @"";
    }
    return self;
}

- (BOOL)loadModelAtPath:(NSString *)configPath {
    // CPU is deliberate. The vendored archive is the CPU+Metal build and the 4-bit weight
    // files run natively on CPU, but the Metal backend materializes those int4 weights as
    // fp16 at load: 1.7B alone becomes ~3.4 GB and iOS kills the process at its per-process
    // jetsam limit (measured 2026-12-08: reason per-process-limit, ~3.5 GB high-water).
    // Pinning cpu keeps the weights int4 and the process under the limit.
    //
    // enable_thinking=false is deliberate too: MNN 3.6.2's set_config merges this JSON into
    // llm_config.json's jinja.context and re-applies the chat template, so the Qwen3 template
    // takes its `enable_thinking is defined and enable_thinking is false` branch and opens the
    // generation prompt with an empty think block. Without it the template never defines the
    // variable and the model reasons out loud (measured 2026-12-10 on-device: the English
    // draft reached the contact; the router's strip guard is the second line of defense).
    return [self loadModelAtPath:configPath
                      configJSON:@"{\"backend_type\":\"cpu\",\"jinja\":{\"context\":{\"enable_thinking\":false}}}"];
}

- (BOOL)loadModelAtPath:(NSString *)configPath configJSON:(NSString *)configJSON {
#if POPPX_MNN_COMPILED
    if (configPath.length == 0) {
        _lastError = @"empty model config path";
        return NO;
    }
    if (![[NSFileManager defaultManager] fileExistsAtPath:configPath]) {
        _lastError = [@"model config missing: " stringByAppendingString:configPath];
        return NO;
    }
    [self releaseSession];
    MNN::Transformer::Llm *llm = MNN::Transformer::Llm::createLLM(configPath.UTF8String);
    if (llm == nullptr) {
        _lastError = @"MNN createLLM returned null";
        return NO;
    }
    NSString *runtimeConfig = configJSON.length > 0 ? configJSON : @"{\"backend_type\":\"cpu\"}";
    llm->set_config(runtimeConfig.UTF8String);
    llm->load();
    // Non-owning handle: `Llm::destroy()` is the deleter (it ends in `delete llm`), so a
    // default-deleter shared_ptr would free the object a second time on reset() — measured as
    // a SIGSEGV inside releaseSession at 2.70 GB footprint / 838 MB free (not jetsam).
    _llm = std::shared_ptr<MNN::Transformer::Llm>(llm, [](MNN::Transformer::Llm *) {});
    _lastError = @"";
    return YES;
#else
    _lastError = @"MNN bridge is dormant in this build (POPPX_MNN_ENABLED=0).";
    return NO;
#endif
}

- (BOOL)isLoaded {
#if POPPX_MNN_COMPILED
    return _llm != nullptr;
#else
    return NO;
#endif
}

- (void)reset {
#if POPPX_MNN_COMPILED
    if (_llm) {
        _llm->reset();
    }
#endif
}

- (NSString *)complete:(NSString *)prompt maxNewTokens:(NSInteger)maxNewTokens {
#if POPPX_MNN_COMPILED
    if (_llm == nullptr || prompt.length == 0) {
        return nil;
    }
    std::ostringstream reply;
    _llm->response(std::string(prompt.UTF8String), &reply, nullptr, (int)maxNewTokens);
    NSString *text = [NSString stringWithUTF8String:reply.str().c_str()];
    return text.length > 0 ? text : nil;
#else
    return nil;
#endif
}

- (void)releaseSession {
#if POPPX_MNN_COMPILED
    if (_llm) {
        MNN::Transformer::Llm::destroy(_llm.get());
        _llm.reset();
    }
#endif
    _lastError = _lastError ?: @"";
}

- (void)dealloc {
    [self releaseSession];
}

- (NSString *)lastError {
    return _lastError ?: @"";
}

@end
