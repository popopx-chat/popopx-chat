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
    // The vendored archive is the CPU+Metal build, but the published model configs carry no
    // backend_type and LlmConfig defaults to cpu; request Metal before load() builds the
    // executor. Ops the Metal backend lacks fall back per-op to CPU inside MNN.
    llm->set_config(R"({"backend_type":"metal"})");
    llm->load();
    _llm = std::shared_ptr<MNN::Transformer::Llm>(llm);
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
