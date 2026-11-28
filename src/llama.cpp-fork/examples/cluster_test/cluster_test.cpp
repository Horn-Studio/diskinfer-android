#include "llama.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <string>
#include <vector>

#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#include <dbghelp.h>
#pragma comment(lib, "dbghelp.lib")
static void print_stack(int) {
    void * frames[64];
    const USHORT n = CaptureStackBackTrace(0, 64, frames, nullptr);
    HANDLE process = GetCurrentProcess();
    SymInitialize(process, nullptr, TRUE);
    std::fprintf(stderr, "--- abort stack ---\n");
    for (USHORT i = 0; i < n; ++i) {
        char buf[sizeof(SYMBOL_INFO) + 256] = {};
        SYMBOL_INFO * sym = reinterpret_cast<SYMBOL_INFO *>(buf);
        sym->SizeOfStruct = sizeof(SYMBOL_INFO);
        sym->MaxNameLen = 255;
        DWORD64 disp = 0;
        if (SymFromAddr(process, (DWORD64) frames[i], &disp, sym)) {
            std::fprintf(stderr, "%02d %s +0x%llx\n", i, sym->Name, (unsigned long long) disp);
        } else {
            std::fprintf(stderr, "%02d %p\n", i, frames[i]);
        }
    }
    std::fflush(stderr);
    std::_Exit(99);
}
#endif

static void set_env(const char * name, const char * value) {
#ifdef _WIN32
    _putenv_s(name, value);
#else
    setenv(name, value, 1);
#endif
}

static void unset_env(const char * name) {
#ifdef _WIN32
    _putenv_s(name, "");
#else
    unsetenv(name);
#endif
}

static std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text) {
    std::vector<llama_token> tokens(text.size() + 8);
    int n = llama_tokenize(vocab, text.data(), (int32_t) text.size(),
                           tokens.data(), (int32_t) tokens.size(), true, true);
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(vocab, text.data(), (int32_t) text.size(),
                           tokens.data(), (int32_t) tokens.size(), true, true);
    }
    tokens.resize(n);
    return tokens;
}

static llama_context * make_ctx(llama_model * model, bool embeddings) {
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx       = 512;
    cp.n_batch     = 512;
    cp.n_ubatch    = 512;
    cp.embeddings  = embeddings;
    cp.n_threads   = 4;
    return llama_init_from_model(model, cp);
}

int main(int argc, char ** argv) {
#ifdef _WIN32
    std::signal(SIGABRT, print_stack);
#endif
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s model.gguf [split_layer]\n", argv[0]);
        return 1;
    }
    const char * model_path = argv[1];
    const int split = argc > 2 ? std::atoi(argv[2]) : 0;

    llama_backend_init();

    llama_model_params mp = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(model_path, mp);
    if (!model) { std::fprintf(stderr, "load failed\n"); return 2; }
    const llama_vocab * vocab = llama_model_get_vocab(model);
    const int n_layer = llama_model_n_layer(model);
    const int n_embd  = llama_model_n_embd(model);
    std::printf("model: layers=%d n_embd=%d split=%d\n", n_layer, n_embd, split);

    std::vector<llama_token> prompt = tokenize(vocab, "Hello, my name is");
    const int n_tok = (int) prompt.size();
    const int split_layer = split > 0 ? std::min(split, n_layer - 1) : n_layer / 2;
    std::printf("prompt tokens=%d split=%d worker=[0,%d] master=[%d,%d]\n",
                n_tok, split_layer, split_layer, split_layer + 1, n_layer - 1);

    // 1) full reference
    unset_env("LLAMA_CLUSTER_LAYER_START");
    unset_env("LLAMA_CLUSTER_LAYER_END");
    llama_context * full = make_ctx(model, false);
    llama_batch fb = llama_batch_init(n_tok, 0, 1);
    for (int i = 0; i < n_tok; ++i) {
        fb.token[i] = prompt[i];
        fb.pos[i] = i;
        fb.n_seq_id[i] = 1;
        fb.seq_id[i][0] = 0;
        fb.logits[i] = 1;
    }
    fb.n_tokens = n_tok;
    std::fprintf(stderr, "before full decode\n"); std::fflush(stderr);
    if (llama_decode(full, fb) != 0) { std::fprintf(stderr, "full decode failed\n"); return 3; }
    llama_synchronize(full);
    std::fprintf(stderr, "after full decode\n"); std::fflush(stderr);
    std::vector<float> ref(llama_vocab_n_tokens(vocab));
    std::memcpy(ref.data(), llama_get_logits_ith(full, n_tok - 1), ref.size() * sizeof(float));
    llama_batch_free(fb);

    // 1b) full model with embeddings output, to isolate embedding extraction
    {
        unset_env("LLAMA_CLUSTER_LAYER_START");
        unset_env("LLAMA_CLUSTER_LAYER_END");
        llama_context * ectx = make_ctx(model, true);
        llama_batch eb = llama_batch_init(n_tok, 0, 1);
        for (int i = 0; i < n_tok; ++i) {
            eb.token[i] = prompt[i];
            eb.pos[i] = i;
            eb.n_seq_id[i] = 1;
            eb.seq_id[i][0] = 0;
            eb.logits[i] = 1;
        }
        eb.n_tokens = n_tok;
        std::fprintf(stderr, "before full embeddings decode\n"); std::fflush(stderr);
        if (llama_decode(ectx, eb) != 0) { std::fprintf(stderr, "full embeddings decode failed\n"); return 30; }
        std::fprintf(stderr, "after full embeddings decode, emb0=%p\n", (void*) llama_get_embeddings_ith(ectx, 0)); std::fflush(stderr);
        llama_batch_free(eb);
        llama_free(ectx);
    }

    // 1c) full model, capture the residual at the split boundary
    std::vector<float> full_hidden;
    {
        unset_env("LLAMA_CLUSTER_LAYER_START");
        unset_env("LLAMA_CLUSTER_LAYER_END");
        set_env("LLAMA_CLUSTER_CAPTURE_LAYER", std::to_string(split_layer).c_str());
        llama_context * cctx = make_ctx(model, true);
        llama_batch cb = llama_batch_init(n_tok, 0, 1);
        for (int i = 0; i < n_tok; ++i) {
            cb.token[i] = prompt[i];
            cb.pos[i] = i;
            cb.n_seq_id[i] = 1;
            cb.seq_id[i][0] = 0;
            cb.logits[i] = 1;
        }
        cb.n_tokens = n_tok;
        if (llama_decode(cctx, cb) != 0) { std::fprintf(stderr, "capture decode failed\n"); return 31; }
        llama_synchronize(cctx);
        full_hidden.resize((size_t) n_tok * n_embd);
        for (int i = 0; i < n_tok; ++i) {
            const float * e = llama_get_embeddings_ith(cctx, i);
            if (!e) { std::fprintf(stderr, "no capture hidden at %d\n", i); return 32; }
            std::memcpy(full_hidden.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
        }
        llama_batch_free(cb);
        llama_free(cctx);
    }

    std::vector<float> full_hidden_end;
    {
        unset_env("LLAMA_CLUSTER_LAYER_START");
        unset_env("LLAMA_CLUSTER_LAYER_END");
        set_env("LLAMA_CLUSTER_CAPTURE_LAYER", "-1");
        llama_context * cctx = make_ctx(model, true);
        llama_batch cb = llama_batch_init(n_tok, 0, 1);
        for (int i = 0; i < n_tok; ++i) {
            cb.token[i] = prompt[i]; cb.pos[i] = i; cb.n_seq_id[i] = 1; cb.seq_id[i][0] = 0; cb.logits[i] = 1;
        }
        cb.n_tokens = n_tok;
        if (llama_decode(cctx, cb) != 0) { std::fprintf(stderr, "end capture decode failed\n"); return 33; }
        llama_synchronize(cctx);
        full_hidden_end.resize((size_t) n_tok * n_embd);
        for (int i = 0; i < n_tok; ++i) {
            const float * e = llama_get_embeddings_ith(cctx, i);
            if (!e) { std::fprintf(stderr, "no end capture at %d\n", i); return 34; }
            std::memcpy(full_hidden_end.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
        }
        llama_batch_free(cb);
        llama_free(cctx);
    }

    std::vector<float> full_hidden_11;
    {
        unset_env("LLAMA_CLUSTER_LAYER_START");
        unset_env("LLAMA_CLUSTER_LAYER_END");
        set_env("LLAMA_CLUSTER_CAPTURE_LAYER", std::to_string(split_layer + 1).c_str());
        llama_context * cctx = make_ctx(model, true);
        llama_batch cb = llama_batch_init(n_tok, 0, 1);
        for (int i = 0; i < n_tok; ++i) {
            cb.token[i] = prompt[i]; cb.pos[i] = i; cb.n_seq_id[i] = 1; cb.seq_id[i][0] = 0; cb.logits[i] = 1;
        }
        cb.n_tokens = n_tok;
        if (llama_decode(cctx, cb) != 0) { std::fprintf(stderr, "11 capture decode failed\n"); return 36; }
        llama_synchronize(cctx);
        full_hidden_11.resize((size_t) n_tok * n_embd);
        for (int i = 0; i < n_tok; ++i) {
            const float * e = llama_get_embeddings_ith(cctx, i);
            if (!e) { std::fprintf(stderr, "no 11 capture at %d\n", i); return 37; }
            std::memcpy(full_hidden_11.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
        }
        llama_batch_free(cb); llama_free(cctx);
    }

    // 2) prefix worker: token input, hidden output
    set_env("LLAMA_CLUSTER_LAYER_START", "0");
    set_env("LLAMA_CLUSTER_LAYER_END", std::to_string(split_layer).c_str());
    llama_context * worker = make_ctx(model, true);
    llama_batch wb = llama_batch_init(n_tok, 0, 1);
    for (int i = 0; i < n_tok; ++i) {
        wb.token[i] = prompt[i];
        wb.pos[i] = i;
        wb.n_seq_id[i] = 1;
        wb.seq_id[i][0] = 0;
        wb.logits[i] = 1;
    }
    wb.n_tokens = n_tok;
    std::fprintf(stderr, "before worker decode\n"); std::fflush(stderr);
    if (llama_decode(worker, wb) != 0) { std::fprintf(stderr, "worker decode failed\n"); return 4; }
    std::fprintf(stderr, "after worker decode\n"); std::fflush(stderr);
    llama_synchronize(worker);
    std::vector<float> hidden((size_t) n_tok * n_embd);
    std::fprintf(stderr, "before hidden copy\n"); std::fflush(stderr);
    for (int i = 0; i < n_tok; ++i) {
        const float * e = llama_get_embeddings_ith(worker, i);
        if (!e) { std::fprintf(stderr, "no hidden at %d\n", i); return 5; }
        std::memcpy(hidden.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
    }
    llama_batch_free(wb);
    if (!full_hidden.empty()) {
        float hmax = 0.0f;
        double hsum = 0.0;
        for (size_t i = 0; i < hidden.size(); ++i) {
            const float d = std::fabs(hidden[i] - full_hidden[i]);
            hmax = std::max(hmax, d);
            hsum += d;
        }
        std::fprintf(stderr, "hidden diff: max_abs=%.6f mean_abs=%.8f\n", hmax, hsum / hidden.size());
        std::fflush(stderr);
    }

    // 3) suffix master: hidden input, logits output
    set_env("LLAMA_CLUSTER_LAYER_START", std::to_string(split_layer + 1).c_str());
    set_env("LLAMA_CLUSTER_LAYER_END", std::to_string(n_layer - 1).c_str());
    set_env("LLAMA_CLUSTER_CAPTURE_LAYER", std::to_string(n_layer - 1).c_str());
    set_env("LLAMA_CLUSTER_NO_EMBED_SCALE", "1");
    std::fprintf(stderr, "before master ctx\n"); std::fflush(stderr);
    llama_context * master = make_ctx(model, true);
    std::fprintf(stderr, "after master ctx\n"); std::fflush(stderr);
    // Embedding batches use [t, y, x, z] positions per token for M-RoPE models.
    const int n_pos = 4;
    llama_batch mb = llama_batch_init(n_tok * n_pos, n_embd, 1);
    for (int i = 0; i < n_tok; ++i) {
        std::memcpy(mb.embd + (size_t) i * n_embd, hidden.data() + (size_t) i * n_embd,
                    (size_t) n_embd * sizeof(float));
        for (int j = 0; j < n_pos; ++j) {
            mb.pos[(size_t) j * n_tok + i] = i;
        }
        mb.n_seq_id[i] = 1;
        mb.seq_id[i][0] = 0;
        mb.logits[i] = 1;
    }
    mb.n_tokens = n_tok;
    std::fprintf(stderr, "before master decode\n"); std::fflush(stderr);
    if (llama_decode(master, mb) != 0) { std::fprintf(stderr, "master decode failed\n"); return 6; }
    std::fprintf(stderr, "after master decode\n"); std::fflush(stderr);
    llama_synchronize(master);

    if (!full_hidden_11.empty()) {
        float emax = 0.0f; double esum = 0.0;
        for (int i = 0; i < n_tok; ++i) {
            const float * e = llama_get_embeddings_ith(master, i);
            if (!e) { std::fprintf(stderr, "no master 11 capture at %d\n", i); return 35; }
            for (int j = 0; j < n_embd; ++j) {
                const float d = std::fabs(e[j] - hidden[(size_t)i*n_embd + j]);
                emax = std::max(emax, d); esum += d;
            }
        }
        std::fprintf(stderr, "master initial hidden diff: max_abs=%.6f mean_abs=%.8f\n", emax, esum / (n_tok*n_embd));
        const float * e0 = llama_get_embeddings_ith(master, 0);
        if (e0) {
            std::fprintf(stderr, "hidden[0..3]=%.4f %.4f %.4f %.4f  master[0..3]=%.4f %.4f %.4f %.4f\n",
                hidden[0], hidden[1], hidden[2], hidden[3], e0[0], e0[1], e0[2], e0[3]);
        }
    }

    const float * out = llama_get_logits_ith(master, n_tok - 1);
    if (!out) { std::fprintf(stderr, "no master logits\n"); return 7; }
    float max_abs = 0.0f;
    double sum_abs = 0.0;
    for (int i = 0; i < (int) ref.size(); ++i) {
        const float d = std::fabs(out[i] - ref[i]);
        max_abs = std::max(max_abs, d);
        sum_abs += d;
    }
    std::printf("logits: max_abs=%.6f mean_abs=%.8f\n", max_abs, sum_abs / ref.size());
    std::printf(max_abs < 0.02f ? "PIPELINE_OK\n" : "PIPELINE_MISMATCH\n");

    llama_batch_free(mb);
    llama_free(master);
    llama_free(worker);
    llama_free(full);
    llama_model_free(model);
    llama_backend_free();
    return max_abs < 0.02f ? 0 : 10;
}
