// engine.cpp: model loading, single turn inference, cancellation, live stats
//
// the heavy lifting is the same llama.cpp sequence the old single-turn TUI used:
// tokenize, prefill in ubatches, sample a token, feed it back, repeat. what is
// new is that everything is observable (live_state) and that two front ends
// share it: the TUI and the HTTP API.

#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#endif
#include "engine.h"

#include "i18n.h"

#include "llama-disk.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <clocale>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <stdexcept>
#include <thread>

#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <psapi.h>
#pragma comment(lib, "psapi.lib")
#else
#include <sys/stat.h>
#endif

namespace diskui {

static void cluster_set_env(const char * name, const char * value) {
#ifdef _WIN32
    _putenv_s(name, value);
#else
    setenv(name, value, 1);
#endif
}

namespace {

// resident set size of this process right now (0 when the platform has no /proc)
unsigned long long rss_bytes() {
#if defined(_WIN32)
    PROCESS_MEMORY_COUNTERS pmc;
    if (GetProcessMemoryInfo(GetCurrentProcess(), &pmc, sizeof(pmc))) {
        return (unsigned long long) pmc.WorkingSetSize;
    }
    return 0;
#else
    FILE * f = fopen("/proc/self/status", "r");
    if (f == nullptr) {
        return 0;
    }
    char line[256];
    unsigned long long kb = 0;
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (strncmp(line, "VmRSS:", 6) == 0) {
            kb = strtoull(line + 6, nullptr, 10);
            break;
        }
    }
    fclose(f);
    return kb * 1024ull;
#endif
}

// peak resident set size of this process (0 when the platform cannot report it)
unsigned long long rss_hwm_bytes() {
#if defined(_WIN32)
    PROCESS_MEMORY_COUNTERS pmc;
    if (GetProcessMemoryInfo(GetCurrentProcess(), &pmc, sizeof(pmc))) {
        return (unsigned long long) pmc.PeakWorkingSetSize;
    }
    return 0;
#else
    FILE * f = fopen("/proc/self/status", "r");
    if (f == nullptr) {
        return 0;
    }
    char line[256];
    unsigned long long kb = 0;
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (strncmp(line, "VmHWM:", 6) == 0) {
            kb = strtoull(line + 6, nullptr, 10);
            break;
        }
    }
    fclose(f);
    return kb * 1024ull;
#endif
}

// MemAvailable in bytes (0 when unknown)
unsigned long long mem_available_bytes() {
#if defined(_WIN32)
    MEMORYSTATUSEX ms;
    ms.dwLength = sizeof(ms);
    if (GlobalMemoryStatusEx(&ms)) {
        return (unsigned long long) ms.ullAvailPhys;
    }
    return 0;
#else
    FILE * f = fopen("/proc/meminfo", "r");
    if (f == nullptr) {
        return 0;
    }
    char line[256];
    unsigned long long kb = 0;
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (strncmp(line, "MemAvailable:", 13) == 0) {
            kb = strtoull(line + 13, nullptr, 10);
            break;
        }
    }
    fclose(f);
    return kb * 1024ull;
#endif
}

// split GGUF: `<stem>-00001-of-0000N.gguf`; the cache/direct-io heuristic must
// look at the whole shard set, not only the shard that was opened first
static unsigned long long file_bytes(const std::string & path);

static bool parse_split_name(const std::string & name, std::string & prefix, int & idx, int & count) {
    if (name.size() < 18 || name.compare(name.size() - 5, 5, ".gguf") != 0) {
        return false;
    }
    const std::string body = name.substr(0, name.size() - 5);
    const size_t of = body.rfind("-of-");
    if (of == std::string::npos || of < 6) {
        return false;
    }
    const size_t dash = of - 6;
    if (dash == 0 || body[dash] != '-') {
        return false;
    }
    const std::string idxs = body.substr(dash + 1, 5);
    const std::string cnts = body.substr(of + 4, 5);
    for (char c : idxs) if (c < '0' || c > '9') return false;
    for (char c : cnts) if (c < '0' || c > '9') return false;
    prefix = body.substr(0, dash);
    idx    = std::atoi(idxs.c_str());
    count  = std::atoi(cnts.c_str());
    return idx >= 1 && count >= idx && count <= 99999;
}

static unsigned long long model_total_bytes(const std::string & path) {
    const unsigned long long single = file_bytes(path);
    const size_t slash = path.find_last_of("/\\");
    const std::string dir  = slash == std::string::npos ? std::string() : path.substr(0, slash + 1);
    const std::string name = slash == std::string::npos ? path : path.substr(slash + 1);
    std::string prefix;
    int idx = 0, count = 0;
    if (!parse_split_name(name, prefix, idx, count) || count <= 1) {
        return single;
    }
    unsigned long long total = 0;
    for (int i = 1; i <= count; ++i) {
        char buf[4096];
        snprintf(buf, sizeof(buf), "%s%s-%05d-of-%05d.gguf", dir.c_str(), prefix.c_str(), i, count);
        total += file_bytes(buf);
    }
    return total > 0 ? total : single;
}

unsigned long long file_bytes(const std::string & path) {
#if defined(_WIN32)
    HANDLE h = CreateFileA(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                           OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        return 0;
    }
    LARGE_INTEGER sz;
    unsigned long long out = 0;
    if (GetFileSizeEx(h, &sz) && sz.QuadPart > 0) {
        out = (unsigned long long) sz.QuadPart;
    }
    CloseHandle(h);
    return out;
#else
    struct stat st;
    if (stat(path.c_str(), &st) != 0 || st.st_size < 0) {
        return 0;
    }
    return (unsigned long long) st.st_size;
#endif
}

} // namespace

// ------------------------------------------------------------------ small utils

int64_t now_us() {
    return (int64_t) ggml_time_us();
}

std::string human_bytes(unsigned long long n) {
    char buf[64];
    if (n >= (1ull << 30)) {
        snprintf(buf, sizeof(buf), "%.2f GiB", (double) n / (double) (1ull << 30));
    } else if (n >= (1ull << 20)) {
        snprintf(buf, sizeof(buf), "%.1f MiB", (double) n / (double) (1ull << 20));
    } else if (n >= (1ull << 10)) {
        snprintf(buf, sizeof(buf), "%.1f KiB", (double) n / (double) (1ull << 10));
    } else {
        snprintf(buf, sizeof(buf), "%llu B", n);
    }
    return buf;
}

std::string fmt_seconds(double s) {
    char buf[32];
    if (s < 60.0) {
        snprintf(buf, sizeof(buf), "%.1fs", s);
    } else {
        const int m = (int) (s / 60.0);
        snprintf(buf, sizeof(buf), "%d:%04.1f", m, s - 60.0 * m);
    }
    return buf;
}

namespace {

void set_env(const char * k, const char * v) {
#if defined(_WIN32)
    _putenv_s(k, v);
#else
    setenv(k, v, 1);
#endif
}

void set_env_default(const char * k, const char * v) {
    if (getenv(k) == nullptr) {
        set_env(k, v);
    }
}

void unset_env(const char * k) {
#if defined(_WIN32)
    _putenv_s(k, "");   // empty value removes the variable from the CRT environment
#else
    unsetenv(k);
#endif
}

bool ends_with(const std::string & s, const char * suffix) {
    const size_t n = strlen(suffix);
    return s.size() >= n && s.compare(s.size() - n, n, suffix) == 0;
}

std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text) {
    int n = -llama_tokenize(vocab, text.data(), (int32_t) text.size(), nullptr, 0, true, true);
    if (n <= 0) {
        return {};
    }
    std::vector<llama_token> toks((size_t) n);
    if (llama_tokenize(vocab, text.data(), (int32_t) text.size(), toks.data(), toks.size(), true, true) < 0) {
        return {};
    }
    return toks;
}

std::string token_piece(const llama_vocab * vocab, llama_token id) {
    char buf[256];
    const int n = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, true);
    if (n <= 0) {
        return std::string();
    }
    return std::string(buf, (size_t) n);
}

// internal finish reason -> localised text for the [gen] log line
const char * finish_text(const std::string & f) {
    if (f == "length")    return i18n::tr("eng.finish_length");
    if (f == "cancelled") return i18n::tr("eng.finish_cancelled");
    if (f == "error")     return i18n::tr("eng.finish_error");
    return i18n::tr("eng.finish_stop");
}

// apply the model's chat template to a conversation. models whose template keeps
// a thinking block (qwen3 style) get it closed so the answer starts right away.
// raw role: content transcript (used when the app turns the chat template off)
std::string format_plain_chat(const std::vector<chat_message> & msgs) {
    std::string prompt;
    for (const auto & m : msgs) {
        prompt += m.role;
        prompt += ": ";
        prompt += m.content;
        prompt += "\n";
    }
    prompt += "assistant: ";
    return prompt;
}

std::string format_chat(const llama_model * model, const std::vector<chat_message> & msgs,
                        bool enable_thinking = true) {
    const char * tmpl = llama_model_chat_template(model, nullptr);

    // a model trained with the qwen3 style soft switch stops emitting its
    // thinking block when the last user message ends with /no_think
    std::vector<chat_message> eff = msgs;
    if (!enable_thinking) {
        for (auto it = eff.rbegin(); it != eff.rend(); ++it) {
            if (it->role == "user") {
                it->content += " /no_think";
                break;
            }
        }
    }

    std::string prompt;
    bool templated = false;

    if (tmpl != nullptr) {
        std::vector<llama_chat_message> cmsgs;
        cmsgs.reserve(eff.size());
        for (const auto & m : eff) {
            cmsgs.push_back(llama_chat_message{ m.role.c_str(), m.content.c_str() });
        }
        if (!cmsgs.empty()) {
            const int32_t need = llama_chat_apply_template(tmpl, cmsgs.data(), cmsgs.size(), true, nullptr, 0);
            if (need > 0) {
                std::string buf((size_t) need, '\0');
                const int32_t n = llama_chat_apply_template(tmpl, cmsgs.data(), cmsgs.size(), true,
                                                            buf.data(), (int32_t) buf.size());
                if (n > 0) {
                    buf.resize((size_t) n);
                    prompt    = buf;
                    templated = true;
                }
            }
        }
    }

    if (!templated) {
        // no usable template: a plain role: content transcript still works for
        // instruct-style checkpoints and keeps the API usable
        prompt.clear();
        for (const auto & m : eff) {
            prompt += m.role;
            prompt += ": ";
            prompt += m.content;
            prompt += "\n";
        }
        prompt += "assistant: ";
        return prompt;
    }

    if (std::strstr(tmpl, "think") != nullptr && ends_with(prompt, "assistant\n")) {
        prompt += "<think>\n\n</think>\n\n";
    }
    return prompt;
}

} // namespace

// --------------------------------------------------------------------- engine

engine::engine() {
    std::setlocale(LC_NUMERIC, "C");
    // remember the launcher / --arena value so the TUI can switch back to "auto"
    if (const char * v = getenv("LLAMA_DISK_STREAM_MB")) {
        m_env_stream_orig     = v;
        m_env_stream_orig_set = true;
    }
    llama_backend_init();
}

engine::~engine() {
    unload();
    llama_backend_free();
}

engine & engine::get() {
    static engine e;
    return e;
}

void engine::set_log_sink(std::function<void(const std::string &)> sink) {
    std::lock_guard<std::mutex> lk(m_log_mtx);
    m_log_sink = std::move(sink);
}

void engine::log(const std::string & line) {
    std::function<void(const std::string &)> sink;
    {
        std::lock_guard<std::mutex> lk(m_log_mtx);
        sink = m_log_sink;
    }
    if (sink) {
        sink(line);
    }
}

// ---- slot ------------------------------------------------------------------

bool engine::acquire(owner who, const std::string & label) {
    if (!m_slot.try_lock()) {
        return false;
    }
    m_owner.store((int) who);
    {
        std::lock_guard<std::mutex> lk(m_owner_mtx);
        m_owner_label = label;
    }
    return true;
}

void engine::release() {
    m_owner.store((int) owner::none);
    {
        std::lock_guard<std::mutex> lk(m_owner_mtx);
        m_owner_label.clear();
    }
    m_slot.unlock();
}

bool engine::busy() const {
    if (m_slot.try_lock()) {
        m_slot.unlock();
        return false;
    }
    return true;
}

owner engine::busy_owner() const {
    if (!busy()) {
        return owner::none;
    }
    return (owner) m_owner.load();
}

std::string engine::busy_label() const {
    std::lock_guard<std::mutex> lk(m_owner_mtx);
    return m_owner_label;
}

// ---- cancel ----------------------------------------------------------------

void engine::request_cancel() {
    m_cancel.store(true);
}

void engine::clear_cancel() {
    m_cancel.store(false);
}

bool engine::cancel_requested() const {
    return m_cancel.load();
}

// ---- model -----------------------------------------------------------------

bool engine::load(const std::string & path, bool moe, std::string & err, int arena_mb) {
    unload();

    const bool odirect_user = getenv("LLAMA_DISK_ODIRECT") != nullptr;
    const unsigned long long rss_before = rss_bytes();

    // defaults for the disk streaming layer, the caller can override any of them
    set_env_default("LLAMA_DISK_ODIRECT",   "1");
    set_env_default("LLAMA_DISK_MLOCK",     "1");
    set_env_default("LLAMA_DISK_PREFETCH",  "0");
    set_env_default("LLAMA_DISK_WINDOW",    "0");
    set_env_default("LLAMA_DISK_OUT_CHUNK", "0");
    set_env_default("GGML_CPU_DISABLE_FUSION", "1");

    // the TUI can override the arena size per load; 0 means keep the value the
    // launcher / --arena put into the environment (auto)
    m_arena_mb = arena_mb > 0 ? arena_mb : 0;
    if (m_arena_mb > 0) {
        char abuf[32];
        snprintf(abuf, sizeof(abuf), "%d", m_arena_mb);
        set_env("LLAMA_DISK_STREAM_MB", abuf);
    } else if (m_env_stream_orig_set) {
        set_env("LLAMA_DISK_STREAM_MB", m_env_stream_orig.c_str());
    } else {
        unset_env("LLAMA_DISK_STREAM_MB");
    }

    // the MoE fast path reads its switch before the model is registered, so it
    // has to be set here and not at generation time
    set_env("LLAMA_DISK_MOE", moe ? "1" : "0");

    // check the file before handing it to the loader: a bad path would crash
    // inside llama.cpp's error path instead of reporting anything useful
    FILE * f = fopen(path.c_str(), "rb");
    if (f == nullptr) {
        err = i18n::trf("eng.cannot_open_fmt", path.c_str());
        return false;
    }
    char magic[4] = { 0, 0, 0, 0 };
    const size_t n = fread(magic, 1, 4, f);
    fclose(f);
    if (n != 4 || memcmp(magic, "GGUF", 4) != 0) {
        err = i18n::trf("eng.not_gguf_fmt", path.c_str());
        return false;
    }

    // read path: buffered reads let the page cache absorb the repeated full-model scans
    // (once the model is warm nothing touches the flash any more, which is both much
    // faster and much easier on the storage); direct io avoids filling the RAM when the
    // model does not fit anyway. LLAMA_DISK_ODIRECT=0/1 in the environment overrides this.
    if (!odirect_user) {
        const unsigned long long avail = mem_available_bytes();
        const unsigned long long fsize = model_total_bytes(path);
        const bool cache = fsize > 0 && avail > 0 && fsize <= avail * 45 / 100;
        set_env("LLAMA_DISK_ODIRECT", cache ? "0" : "1");
        log(cache ? i18n::trf("eng.cache_on_fmt", human_bytes(fsize).c_str(), human_bytes(avail).c_str())
                  : i18n::trf("eng.cache_off_fmt", human_bytes(fsize).c_str(), human_bytes(avail).c_str()));
    }

    const int64_t t0 = now_us();
    log(i18n::trf("eng.load_path_fmt", path.c_str()));
    log(i18n::tr(moe ? "eng.moe_on" : "eng.moe_off"));

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;

    // extra model shards: LLAMA_DISK_EXTRA_SHARDS="path1;path2" lists additional GGUFs
    // (a PLE-only table, or this device's PLE row slice) that are loaded together with -m.
    // the list is handed to llama_model_load_from_splits(), which also turns on the
    // loader's explicit-splits mode, so the loader does not try to derive the shard set
    // from the file names on disk (the other shards may not be present on this device)
    std::vector<std::string> extra_shards;
    if (const char * env_extra = getenv("LLAMA_DISK_EXTRA_SHARDS")) {
        const std::string list(env_extra);
        size_t pos = 0;
        while (pos <= list.size()) {
            const size_t sep = list.find(';', pos);
            const size_t end = sep == std::string::npos ? list.size() : sep;
            const size_t b = list.find_first_not_of(" \t\r\n", pos);
            if (b != std::string::npos && b < end) {
                size_t e = list.find_last_not_of(" \t\r\n", end == 0 ? 0 : end - 1);
                if (e == std::string::npos || e >= end) {
                    e = end - 1;
                }
                extra_shards.push_back(list.substr(b, e - b + 1));
            }
            if (sep == std::string::npos) {
                break;
            }
            pos = sep + 1;
        }
    }

    llama_model * model = nullptr;
    try {
        if (extra_shards.empty()) {
            model = llama_model_load_from_file(path.c_str(), mp);
        } else {
            // tell the loader that this ordered list is authoritative
            set_env("LLAMA_MODEL_EXPLICIT_SPLITS", "1");
            std::vector<const char *> paths;
            paths.reserve(extra_shards.size() + 1);
            paths.push_back(path.c_str());
            std::string log_line = path;
            for (const auto & shard : extra_shards) {
                paths.push_back(shard.c_str());
                log_line += "; " + shard;
            }
            log(std::string("[load] explicit splits, ") + std::to_string(paths.size()) + " files: " + log_line);
            model = llama_model_load_from_splits(paths.data(), paths.size(), mp);
        }
    } catch (const std::exception & e) {
        err = i18n::trf("eng.load_threw_fmt", e.what());
    } catch (...) {
        err = i18n::tr("eng.load_threw");
    }
    if (model == nullptr) {
        if (err.empty()) {
            err = i18n::tr("eng.load_failed");
        }
        return false;
    }

    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        m_model       = model;
        m_vocab       = llama_model_get_vocab(model);
        m_path        = path;
        m_n_ctx_train = (int) llama_model_n_ctx_train(model);
        m_n_layer     = (int) llama_model_n_layer(model);
        m_moe_loaded  = moe;
        m_base_rss    = rss_bytes();
        m_model_ram   = m_base_rss > rss_before ? m_base_rss - rss_before : 0;
        m_mem_cache   = mem_estimate();
        m_mem_cache_ctx = -1;
        m_mem_cache_ub  = -1;
        m_mem_cache_model = nullptr;
    }

    llama_disk::llama_disk_stats s;
    llama_disk::get_stats(&s);

    // on some platforms (windows) the arena is committed during the load, so the RSS delta
    // already contains it; strip it from the model-metadata figure in that case. on
    // linux/android the arena pages are lazy, so the delta is the metadata/tokenizer size
    if (s.arena_bytes > 0 && m_model_ram > s.arena_bytes + (8ull << 20)) {
        m_model_ram -= s.arena_bytes;
    }

    char desc[512] = { 0 };
    llama_model_desc(model, desc, sizeof(desc));
    log(i18n::trf("eng.ready_fmt", fmt_seconds((now_us() - t0) / 1e6).c_str(), desc));
    log(i18n::trf("eng.info_fmt", m_n_ctx_train, m_n_layer.load(),
                  (int) llama_vocab_n_tokens(m_vocab),
                  human_bytes(s.arena_bytes).c_str(), s.direct_io,
                  llama_disk::enabled() ? i18n::tr("common.on") : i18n::tr("common.off")));
    return true;
}

void engine::unload() {
    llama_model * model = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model       = m_model;
        m_model     = nullptr;
        m_vocab     = nullptr;
        m_path.clear();
        m_n_ctx_train = 0;
        m_n_layer     = 0;
        m_moe_loaded  = false;
    }
    if (model != nullptr) {
        llama_model_free(model);   // also calls llama_disk::cleanup()
    }
}

bool engine::loaded() const {
    std::lock_guard<std::mutex> lk(m_model_mtx);
    return m_model != nullptr;
}

bool engine::loaded_with_moe() const {
    return m_moe_loaded.load();
}

const std::string & engine::path() const {
    return m_path;   // stable: only the main thread loads/unloads
}

std::string engine::basename() const {
    std::string p = m_path;
    const size_t slash = p.find_last_of("/\\");
    return slash == std::string::npos ? p : p.substr(slash + 1);
}

std::string engine::desc() const {
    std::lock_guard<std::mutex> lk(m_model_mtx);
    if (m_model == nullptr) {
        return i18n::tr("eng.no_model");
    }
    char buf[512] = { 0 };
    llama_model_desc(m_model, buf, sizeof(buf));
    return buf;
}

int engine::n_ctx_train() const {
    return m_n_ctx_train;
}

int engine::n_layer() const {
    return m_n_layer.load();
}

int engine::requested_arena_mb() const {
    return m_arena_mb;
}

unsigned long long engine::model_ram() const {
    return m_model_ram;
}

void engine::set_llama_logger(llama_logger_t cb, void * ud) {
    m_llama_logger    = cb;
    m_llama_logger_ud = ud;
    llama_log_set(cb, ud);
}

// the size lines llama.cpp prints while a context is created are the exact numbers for
// KV cache / recurrent state / graph compute buffer; parse them out of a throw-away
// context and cache the result per (model, n_ctx, n_ubatch)
mem_estimate engine::probe_memory(int n_ctx, int n_ubatch,
                                 ggml_type kv_type_k, ggml_type kv_type_v,
                                 int flash_attn) {
    mem_estimate e;

    llama_model * model = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
        if (m_mem_cache.ok && m_mem_cache_model == model &&
                m_mem_cache_ctx == n_ctx && m_mem_cache_ub == n_ubatch &&
                m_mem_cache_kv_k == kv_type_k && m_mem_cache_kv_v == kv_type_v &&
                m_mem_cache_fa == flash_attn) {
            return m_mem_cache;
        }
    }
    if (model == nullptr) {
        e.err = "no model loaded";
        return e;
    }

    n_ctx    = std::max(n_ctx, 4);
    n_ubatch = std::max(n_ubatch, 1);

    std::vector<std::string> lines;
    static auto capture_cb = [](enum ggml_log_level, const char * text, void * ud) {
        if (text != nullptr) {
            static_cast<std::vector<std::string> *>(ud)->push_back(text);
        }
    };
    llama_log_set(capture_cb, &lines);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx    = (uint32_t) n_ctx;
    cp.n_batch  = (uint32_t) n_ubatch;
    cp.n_ubatch = (uint32_t) n_ubatch;
    cp.type_k   = kv_type_k;
    cp.type_v   = kv_type_v;
    cp.flash_attn_type = flash_attn < 0 ? LLAMA_FLASH_ATTN_TYPE_AUTO
                       : (flash_attn > 0 ? LLAMA_FLASH_ATTN_TYPE_ENABLED
                                         : LLAMA_FLASH_ATTN_TYPE_DISABLED);
    cp.n_threads = 4;
    cp.no_perf   = true;
    llama_context * ctx = llama_init_from_model(model, cp);

    llama_log_set(m_llama_logger, m_llama_logger_ud);

    if (ctx == nullptr) {
        e.err = "context creation failed";
        return e;
    }
    llama_free(ctx);

    auto parse_size = [&lines](const char * needle) -> unsigned long long {
        for (const auto & l : lines) {
            const char * p = strstr(l.c_str(), needle);
            if (p == nullptr) {
                continue;
            }
            p = strchr(p, '=');
            if (p == nullptr) {
                continue;
            }
            const double mib = atof(p + 1);
            if (mib > 0.0) {
                return (unsigned long long) (mib * 1024.0 * 1024.0);
            }
        }
        return 0;
    };

    e.kv        = parse_size("llama_kv_cache: size =");
    e.recurrent = parse_size("llama_memory_recurrent: size =");
    e.compute   = parse_size("CPU compute buffer size =");
    if (e.compute == 0) {
        e.compute = parse_size("CPU compute buffer size is");
    }

    llama_disk::llama_disk_stats ds;
    llama_disk::get_stats(&ds);

    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        e.model  = m_model_ram;
        e.arena  = ds.arena_bytes;
        e.base_rss = m_base_rss > 0 ? m_base_rss : rss_bytes();
    }

    const int n_vocab = m_vocab != nullptr ? (int) llama_vocab_n_tokens(m_vocab) : 0;
    const int n_embd  = (int) llama_model_n_embd(model);

    // prefill batches hold the token ids / embeddings and one logits row per output token
    e.scratch = (unsigned long long) n_ubatch * (unsigned long long) n_embd * 4ull
              + (unsigned long long) n_vocab * 4ull
              + (2ull << 20);

    // the arena is allocated but only touched as the weights are streamed: at most the
    // whole arena (or the whole model, whichever is smaller) becomes resident
    const unsigned long long arena_used = ds.registered_bytes > 0
        ? std::min<unsigned long long>(ds.arena_bytes, ds.registered_bytes)
        : ds.arena_bytes;
    e.resident = e.model + e.kv + e.recurrent + arena_used;
    e.peak     = e.resident + e.compute + e.scratch;

    e.ok = true;

    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        m_mem_cache       = e;
        m_mem_cache_ctx   = n_ctx;
        m_mem_cache_ub    = n_ubatch;
        m_mem_cache_kv_k  = kv_type_k;
        m_mem_cache_kv_v  = kv_type_v;
        m_mem_cache_fa    = flash_attn;
        m_mem_cache_model = model;
        // the monitor reads the last known run parameters; a probe is exactly the
        // parameter set the next run will use, so publish it here as well
        m_last_n_ctx = n_ctx;
        m_last_kv_k  = (int) kv_type_k;
        m_last_kv_v  = (int) kv_type_v;
    }
    return e;
}

bool engine::has_chat_template() const {
    std::lock_guard<std::mutex> lk(m_model_mtx);
    if (m_model == nullptr) {
        return false;
    }
    return llama_model_chat_template(m_model, nullptr) != nullptr;
}

int engine::chat_template_extra_tokens() {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
        vocab = m_vocab;
    }
    if (model == nullptr || vocab == nullptr || llama_model_chat_template(model, nullptr) == nullptr) {
        return -1;
    }

    const std::vector<chat_message> one = { { "user", "hi" } };
    const std::string templated = format_chat(model, one, true);
    const std::string bare      = "hi";

    const std::vector<llama_token> a = tokenize(vocab, templated);
    const std::vector<llama_token> b = tokenize(vocab, bare);
    if (a.empty() || b.empty()) {
        return -1;
    }
    const int extra = (int) a.size() - (int) b.size();
    return extra > 0 ? extra : 0;
}

// ---- live state ------------------------------------------------------------

std::string engine::memory_json() {
    llama_model * model = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
    }

    const unsigned long long rss = rss_bytes();
    const unsigned long long hwm = rss_hwm_bytes();

    llama_disk::llama_disk_stats ds{};
    llama_disk::get_stats(&ds);

    const int n_ctx    = m_last_n_ctx.load();
    const int kv_k     = m_last_kv_k.load();
    const int kv_v     = m_last_kv_v.load();

    int n_layer = 0, n_embd = 0, n_head = 0, n_head_kv = 0;
    if (model != nullptr) {
        n_layer    = llama_model_n_layer(model);
        n_embd     = llama_model_n_embd(model);
        n_head     = llama_model_n_head(model);
        n_head_kv  = llama_model_n_head_kv(model);
    }
    const int head_dim = n_head > 0 ? n_embd / n_head : 0;

    // KV cache estimate: ctx * layers * (K + V) * kv_heads * head_dim * type size.
    // Hybrid models (some layers are recurrent) overestimate here; when a probe
    // for the same parameters is cached its measured value is used instead.
    auto type_sizef = [] (ggml_type t) -> double {
        const int blck = ggml_blck_size(t);
        return blck > 0 ? (double) ggml_type_size(t) / (double) blck : 0.0;
    };
    const double sz_k = model != nullptr ? type_sizef((ggml_type) kv_k) : 0.0;
    const double sz_v = model != nullptr ? type_sizef((ggml_type) kv_v) : 0.0;
    unsigned long long kv_est = 0;
    if (n_ctx > 0 && n_layer > 0 && head_dim > 0) {
        kv_est = (unsigned long long) ((double) n_ctx * (double) n_layer *
                                       (double) n_head_kv * (double) head_dim * (sz_k + sz_v));
    }

    bool probe_ok = false;
    unsigned long long p_kv = 0, p_recurrent = 0, p_compute = 0, p_scratch = 0, p_base = 0;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        if (m_mem_cache.ok && m_mem_cache_model == model &&
                m_mem_cache_ctx == n_ctx &&
                m_mem_cache_kv_k == (ggml_type) kv_k && m_mem_cache_kv_v == (ggml_type) kv_v) {
            probe_ok   = true;
            p_kv       = m_mem_cache.kv;
            p_recurrent = m_mem_cache.recurrent;
            p_compute  = m_mem_cache.compute;
            p_scratch  = m_mem_cache.scratch;
            p_base     = m_mem_cache.base_rss;
        }
    }
    const unsigned long long kv_out = probe_ok ? p_kv : kv_est;

    const size_t lm_start   = llama_load_mem_rss_kb(LLAMA_LOAD_MEM_START);
    const size_t lm_loader  = llama_load_mem_rss_kb(LLAMA_LOAD_MEM_LOADER);
    const size_t lm_vocab   = llama_load_mem_rss_kb(LLAMA_LOAD_MEM_VOCAB);
    const size_t lm_tensors = llama_load_mem_rss_kb(LLAMA_LOAD_MEM_TENSORS);
    auto delta = [](size_t hi, size_t lo) -> size_t { return hi >= lo ? hi - lo : 0; };

    char buf[2048];
    snprintf(buf, sizeof(buf),
        "{\"ok\":%d,\"rss_kb\":%llu,\"hwm_kb\":%llu,"
        "\"arena_kb\":%llu,\"registered_kb\":%llu,\"tiny\":%d,"
        "\"n_ctx\":%d,\"n_layer\":%d,\"n_embd\":%d,\"n_head\":%d,\"n_head_kv\":%d,"
        "\"kv_type_k\":\"%s\",\"kv_type_v\":\"%s\",\"kv_kb\":%llu,\"kv_is_estimate\":%d,"
        "\"active\":%d,"
        "\"disk\":{\"read_bytes\":%llu,\"read_ops\":%llu,\"io_us\":%llu},"
        "\"load\":{\"start_kb\":%llu,\"loader_kb\":%llu,\"vocab_kb\":%llu,\"tensors_kb\":%llu,"
        "\"meta_kb\":%llu,\"vocab_delta_kb\":%llu,\"tensors_delta_kb\":%llu},"
        "\"probe\":{\"ok\":%d,\"kv_kb\":%llu,\"recurrent_kb\":%llu,\"compute_kb\":%llu,"
        "\"scratch_kb\":%llu,\"base_rss_kb\":%llu}}",
        model != nullptr ? 1 : 0,
        (unsigned long long) rss / 1024, (unsigned long long) hwm / 1024,
        (unsigned long long) ds.arena_bytes / 1024,
        (unsigned long long) ds.registered_bytes / 1024,
        ds.tiny,
        n_ctx, n_layer, n_embd, n_head, n_head_kv,
        ggml_type_name((ggml_type) kv_k), ggml_type_name((ggml_type) kv_v),
        (unsigned long long) kv_out / 1024, probe_ok ? 0 : 1,
        busy() ? 1 : 0,
        (unsigned long long) ds.bytes, (unsigned long long) ds.loads,
        (unsigned long long) ds.io_us,
        (unsigned long long) lm_start, (unsigned long long) lm_loader,
        (unsigned long long) lm_vocab, (unsigned long long) lm_tensors,
        (unsigned long long) delta(lm_loader, lm_start),
        (unsigned long long) delta(lm_vocab, lm_loader),
        (unsigned long long) delta(lm_tensors, lm_vocab),
        probe_ok ? 1 : 0,
        p_kv / 1024, p_recurrent / 1024, p_compute / 1024, p_scratch / 1024, p_base / 1024);
    return std::string(buf);
}

live_state engine::snapshot() const {
    std::lock_guard<std::mutex> lk(m_live_mtx);
    return m_live;
}

void engine::live_begin(owner who, const std::string & label, int total) {
    std::lock_guard<std::mutex> lk(m_live_mtx);
    m_live = live_state();
    m_live.active   = true;
    m_live.who      = who;
    m_live.who_label = label;
    m_live.total    = total;
    m_live.n_prompt = total;
    m_live.n_layer  = m_n_layer.load();
    m_live.moe      = m_moe_loaded.load() ? 1 : 0;
    m_live.phase    = 2;
    m_run_t0   = now_us();
    m_io_acc   = 0.0;
    m_cmp_acc  = 0.0;
}

void engine::live_end() {
    std::lock_guard<std::mutex> lk(m_live_mtx);
    m_live.active = false;
    m_live.who    = owner::none;
    m_live.phase  = 0;
}

void engine::live_phase(int phase, int done, int total, const std::string & piece) {
    std::lock_guard<std::mutex> lk(m_live_mtx);
    m_live.phase = phase;
    m_live.done  = done;
    m_live.total = total;
    if (!piece.empty()) {
        m_live.piece = piece;
    }
    m_live.io_s  = m_io_acc;
    m_live.cmp_s = m_cmp_acc;
}

// ---- generation ------------------------------------------------------------

void engine::set_cluster_master(const std::string & host, int port, int split) {
    m_cluster_master = true;
    m_cluster_host   = host;
    m_cluster_port   = port;
    m_cluster_split  = split;
}

int engine::run_cluster_worker(int port, int start_layer, int end_layer,
                               const std::string & next_host, int next_port,
                               ggml_type kv_type_k, ggml_type kv_type_v, int flash_attn) {
    llama_model * model = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
    }
    if (model == nullptr) return 2;
    const int n_layer = m_n_layer.load();
    const int n_embd  = llama_model_n_embd(model);
    if (end_layer < 0) end_layer = n_layer - 1;
    start_layer = std::max(0, std::min(start_layer, n_layer - 1));
    end_layer   = std::max(start_layer, std::min(end_layer, n_layer - 1));

    cluster_set_env("LLAMA_CLUSTER_LAYER_START", std::to_string(start_layer).c_str());
    cluster_set_env("LLAMA_CLUSTER_LAYER_END", std::to_string(end_layer).c_str());
    cluster_set_env("LLAMA_CLUSTER_NO_EMBED_SCALE", "1");

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx            = 4096;
    cp.n_batch          = 512;
    cp.n_ubatch         = 512;
    cp.type_k           = kv_type_k;
    cp.type_v           = kv_type_v;
    cp.flash_attn_type  = flash_attn < 0 ? LLAMA_FLASH_ATTN_TYPE_AUTO
                        : (flash_attn > 0 ? LLAMA_FLASH_ATTN_TYPE_ENABLED
                                          : LLAMA_FLASH_ATTN_TYPE_DISABLED);
    cp.embeddings       = true;
    const unsigned hw_threads = std::thread::hardware_concurrency();
    const int worker_threads = (int) std::max(1u, std::min(4u, hw_threads == 0 ? 2u : hw_threads));
    cp.n_threads        = worker_threads;
    cp.n_threads_batch  = worker_threads;
    cp.no_perf          = true;
    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) return 3;

    if (!m_cluster_link.listen_worker(port, end_layer, n_embd, n_layer)) {
        log("[cluster] worker listen failed on port " + std::to_string(port));
        llama_free(ctx);
        return 4;
    }
    log("[cluster] worker listening on 0.0.0.0:" + std::to_string(port) +
        " layers " + std::to_string(start_layer) + ".." + std::to_string(end_layer));

    cluster_link next_link;
    if (!next_host.empty() && next_port > 0) {
        bool connected = false;
        for (int attempt = 0; attempt < 120 && !connected; ++attempt) {
            if (next_link.connect_master(next_host, next_port)) {
                connected = true;
            } else {
                std::this_thread::sleep_for(std::chrono::milliseconds(500));
            }
        }
        if (!connected) {
            log("[cluster] next worker connect failed " + next_host + ":" + std::to_string(next_port));
            llama_free(ctx);
            return 7;
        }
        log("[cluster] next worker connected " + next_host + ":" + std::to_string(next_port));
    }

    if (!m_cluster_link.accept_worker("worker")) {
        log("[cluster] worker accept failed");
        llama_free(ctx);
        return 5;
    }
    log("[cluster] upstream connected; worker ready");

    const llama_vocab * vocab = m_vocab;
    std::vector<float> hidden;
    bool ok = true;
    long long worker_tokens = 0;

    auto decode_embd = [&](const std::vector<float> & embd,
                           const std::vector<int32_t> & pos,
                           std::vector<float> & out) -> bool {
        const int n = (int) pos.size();
        if (n <= 0 || embd.size() != (size_t) n * (size_t) n_embd) return false;
        llama_batch b = llama_batch_init(n * 4, n_embd, 1);
        for (int i = 0; i < n; ++i) {
            std::memcpy(b.embd + (size_t) i * n_embd,
                        embd.data() + (size_t) i * n_embd,
                        (size_t) n_embd * sizeof(float));
            for (int j = 0; j < 4; ++j) {
                b.pos[(size_t) j * n + i] = pos[(size_t) i];
            }
            b.n_seq_id[i] = 1;
            b.seq_id[i][0] = 0;
            b.logits[i] = (i == n - 1) ? 1 : 0;
        }
        b.n_tokens = n;
        const int rc = llama_decode(ctx, b);
        llama_batch_free(b);
        if (rc != 0) return false;
        llama_synchronize(ctx);
        out.resize((size_t) n * n_embd);
        for (int i = 0; i < n; ++i) {
            const float * e = llama_get_embeddings_ith(ctx, i);
            if (!e) return false;
            std::memcpy(out.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
        }
        return true;
    };

    auto relay = [&](const std::vector<float> & in, int n, const std::vector<int32_t> & pos,
                     std::vector<float> & out) -> bool {
        if (!next_link.connected()) {
            out = in;
            return true;
        }
        if (n > 1) return next_link.prefill_embd(in, pos, out);
        return next_link.token_embd(in, pos.empty() ? 0 : pos[0], out);
    };

    auto send_hidden = [&](const std::vector<float> & h, int n) -> bool {
        if (!m_cluster_link.send_line("H " + std::to_string(n))) return false;
        return m_cluster_link.send_raw(h.data(), h.size() * sizeof(float));
    };

    while (ok) {
        const std::string line = m_cluster_link.recv_line();
        if (line.empty() || line == "Q") break;

        if (start_layer == 0 && line.rfind("P ", 0) == 0) {
            const int n = std::atoi(line.c_str() + 2);
            if (n <= 0 || n > 4096) { ok = false; break; }
            std::vector<llama_token> toks((size_t) n);
            std::vector<int32_t> pos((size_t) n);
            if (!m_cluster_link.recv_raw(toks.data(), toks.size() * sizeof(llama_token))) break;
            if (!m_cluster_link.recv_raw(pos.data(), pos.size() * sizeof(int32_t))) break;
            llama_batch b = llama_batch_init(n, 0, 1);
            for (int i = 0; i < n; ++i) {
                b.token[i] = toks[(size_t) i];
                b.pos[i] = pos[(size_t) i];
                b.n_seq_id[i] = 1;
                b.seq_id[i][0] = 0;
                b.logits[i] = 1;
            }
            b.n_tokens = n;
            const int rc = llama_decode(ctx, b);
            llama_batch_free(b);
            if (rc != 0) { ok = false; break; }
            llama_synchronize(ctx);
            hidden.resize((size_t) n * n_embd);
            for (int i = 0; i < n; ++i) {
                const float * e = llama_get_embeddings_ith(ctx, i);
                if (!e) { ok = false; break; }
                std::memcpy(hidden.data() + (size_t) i * n_embd, e, (size_t) n_embd * sizeof(float));
            }
            if (!ok) break;
            std::vector<float> final_hidden;
            if (!relay(hidden, n, pos, final_hidden)) { ok = false; break; }
            if (!send_hidden(final_hidden, n)) break;
            log("[cluster] worker prefill " + std::to_string(n) + " tokens, layers " +
                std::to_string(start_layer) + ".." + std::to_string(end_layer));
            {
                std::lock_guard<std::mutex> lk(m_live_mtx);
                m_live.active = true;
                m_live.phase  = 2;
                m_live.done   = n;
                m_live.total  = n;
                m_live.layer  = end_layer;
                m_live.n_layer = n_layer;
            }
        } else if (start_layer == 0 && line.rfind("T ", 0) == 0) {
            int tok = 0, p = 0;
            if (std::sscanf(line.c_str() + 2, "%d %d", &tok, &p) != 2) { ok = false; break; }
            llama_batch b = llama_batch_init(1, 0, 1);
            b.token[0] = tok; b.pos[0] = p; b.n_seq_id[0] = 1; b.seq_id[0][0] = 0; b.logits[0] = 1;
            b.n_tokens = 1;
            const int rc = llama_decode(ctx, b);
            llama_batch_free(b);
            if (rc != 0) { ok = false; break; }
            llama_synchronize(ctx);
            const float * e = llama_get_embeddings_ith(ctx, 0);
            if (!e) { ok = false; break; }
            std::vector<float> local(e, e + n_embd);
            std::vector<float> final_hidden;
            std::vector<int32_t> pos{p};
            if (!relay(local, 1, pos, final_hidden)) { ok = false; break; }
            if (!send_hidden(final_hidden, 1)) break;
            worker_tokens++;
            log("[cluster] worker token #" + std::to_string(worker_tokens) + " layer=" + std::to_string(end_layer));
            {
                std::lock_guard<std::mutex> lk(m_live_mtx);
                m_live.active = true;
                m_live.phase  = 3;
                m_live.done  += 1;
                m_live.n_layer = n_layer;
                std::string piece;
                char buf[64] = {};
                const int np = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, true);
                if (np > 0) piece.assign(buf, np);
                m_live.piece = piece;
                m_live.answer += piece;
            }
        } else if (line.rfind("E ", 0) == 0) {
            const int n = std::atoi(line.c_str() + 2);
            if (n <= 0 || n > 4096) { ok = false; break; }
            std::vector<float> embd((size_t) n * n_embd);
            std::vector<int32_t> pos((size_t) n);
            if (!m_cluster_link.recv_raw(embd.data(), embd.size() * sizeof(float))) break;
            if (!m_cluster_link.recv_raw(pos.data(), pos.size() * sizeof(int32_t))) break;
            std::vector<float> local;
            if (!decode_embd(embd, pos, local)) { ok = false; break; }
            std::vector<float> final_hidden;
            if (!relay(local, n, pos, final_hidden)) { ok = false; break; }
            if (!send_hidden(final_hidden, n)) break;
            log("[cluster] worker hidden prefill " + std::to_string(n) + " tokens, layers " +
                std::to_string(start_layer) + ".." + std::to_string(end_layer));
        } else if (line.rfind("X ", 0) == 0) {
            const int p = std::atoi(line.c_str() + 2);
            std::vector<float> embd((size_t) n_embd);
            if (!m_cluster_link.recv_raw(embd.data(), embd.size() * sizeof(float))) break;
            std::vector<int32_t> pos{(int32_t) p};
            std::vector<float> local;
            if (!decode_embd(embd, pos, local)) { ok = false; break; }
            std::vector<float> final_hidden;
            if (!relay(local, 1, pos, final_hidden)) { ok = false; break; }
            if (!send_hidden(final_hidden, 1)) break;
            worker_tokens++;
            log("[cluster] worker hidden token #" + std::to_string(worker_tokens) +
                " layer=" + std::to_string(end_layer));
        }
    }
    log("[cluster] worker connection closed");
    next_link.close();
    m_cluster_link.close();
    llama_free(ctx);
    return ok ? 0 : 6;
}

gen_result engine::generate_chat(const std::vector<chat_message> & msgs, const gen_params & gp) {
    llama_model * model = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
    }
    if (model == nullptr) {
        gen_result r;
        r.finish = "error";
        r.error  = "no model loaded";
        return r;
    }
    return generate_impl(gp.use_chat_template ? format_chat(model, msgs, gp.enable_thinking) : format_plain_chat(msgs), gp);
}

gen_result engine::generate_raw(const std::string & prompt, const gen_params & gp) {
    return generate_impl(prompt, gp);
}

gen_result engine::generate_impl(const std::string & prompt_text, const gen_params & gp) {
    gen_result res;

    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    {
        std::lock_guard<std::mutex> lk(m_model_mtx);
        model = m_model;
        vocab = m_vocab;
    }
    if (model == nullptr || vocab == nullptr) {
        res.finish = "error";
        res.error  = "no model loaded";
        return res;
    }

    clear_cancel();

    std::vector<llama_token> toks = tokenize(vocab, prompt_text);
    if (toks.empty()) {
        res.finish = "error";
        res.error  = "failed to tokenize the prompt";
        return res;
    }
    res.n_prompt = (int) toks.size();

    int n_ctx = std::max(gp.n_ctx, 4);
    if (gp.auto_fit_ctx) {
        const int want = (int) toks.size() + gp.n_predict + 8;
        n_ctx = std::max(n_ctx, want);
    }
    const int n_ctx_train = m_n_ctx_train;
    if (n_ctx_train > 0) {
        n_ctx = std::min(n_ctx, n_ctx_train);
    }

    // the prompt has to leave at least one slot for the first generated token
    if ((int) toks.size() + 1 > n_ctx) {
        const int keep = n_ctx - 1;
        if (keep < 1) {
            res.finish = "error";
            res.error  = "context is too small for this prompt";
            return res;
        }
        log(i18n::trf("eng.warn_prompt_trim_fmt", (int) toks.size(), n_ctx, keep));
        toks.erase(toks.begin(), toks.end() - keep);
        res.n_prompt = (int) toks.size();
    }

    int n_predict = gp.n_predict;
    if (n_predict < 1) {
        n_predict = 1;
    }
    if ((int) toks.size() + n_predict > n_ctx) {
        n_predict = n_ctx - (int) toks.size();
        if (n_predict < 1) {
            n_predict = 1;
        }
        log(i18n::trf("eng.warn_npredict_fmt", n_ctx, n_predict));
    }

    if (m_cluster_master) {
        cluster_set_env("LLAMA_CLUSTER_LAYER_START", std::to_string(m_cluster_split + 1).c_str());
        cluster_set_env("LLAMA_CLUSTER_LAYER_END", "9999");
        cluster_set_env("LLAMA_CLUSTER_NO_EMBED_SCALE", "1");
    }

    // one context per run: cheap, and it lets the TUI change n_ctx without
    // reloading a multi-gigabyte model
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx            = (uint32_t) n_ctx;
    cp.n_batch          = (uint32_t) std::max(gp.n_ubatch, 1);
    cp.n_ubatch         = (uint32_t) std::max(gp.n_ubatch, 1);
    cp.type_k           = gp.kv_type_k;
    cp.type_v           = gp.kv_type_v;
    cp.flash_attn_type  = gp.flash_attn < 0 ? LLAMA_FLASH_ATTN_TYPE_AUTO
                        : (gp.flash_attn > 0 ? LLAMA_FLASH_ATTN_TYPE_ENABLED
                                             : LLAMA_FLASH_ATTN_TYPE_DISABLED);
    cp.n_threads        = (uint32_t) std::max(gp.n_threads, 1);
    cp.n_threads_batch  = (uint32_t) std::max(gp.n_threads, 1);
    cp.no_perf          = false;
    cp.embeddings       = cp.embeddings || m_cluster_master;

    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        res.finish = "error";
        res.error  = "failed to create a llama_context";
        return res;
    }
    m_last_n_ctx = n_ctx;
    m_last_kv_k  = (int) gp.kv_type_k;
    m_last_kv_v  = (int) gp.kv_type_v;

    if (m_cluster_master && !m_cluster_link.connected()) {
        if (!m_cluster_link.connect_master(m_cluster_host, m_cluster_port)) {
            res.finish = "error";
            res.error  = "failed to connect cluster worker " + m_cluster_host + ":" + std::to_string(m_cluster_port);
            llama_free(ctx);
            return res;
        }
        log("[cluster] worker connected: n_embd=" + std::to_string(m_cluster_link.n_embd()) +
            " split=" + std::to_string(m_cluster_link.split()));
    }
    const int cluster_n_embd = llama_model_n_embd(model);
    auto decode_cluster_hidden = [&](const std::vector<float> & hidden, int n_tok, int start_pos) -> int {
        llama_batch hb = llama_batch_init(n_tok * 4, cluster_n_embd, 1);
        for (int i = 0; i < n_tok; ++i) {
            std::memcpy(hb.embd + (size_t) i * cluster_n_embd,
                        hidden.data() + (size_t) i * cluster_n_embd,
                        (size_t) cluster_n_embd * sizeof(float));
            for (int j = 0; j < 4; ++j) {
                hb.pos[(size_t) j * n_tok + i] = start_pos + i;
            }
            hb.n_seq_id[i] = 1;
            hb.seq_id[i][0] = 0;
            hb.logits[i] = (i == n_tok - 1) ? 1 : 0;
        }
        hb.n_tokens = n_tok;
        const int rc = llama_decode(ctx, hb);
        llama_batch_free(hb);
        return rc;
    };

    // cooperative abort: checked by the CPU backend between graph nodes, so a
    // cancel takes effect inside a decode instead of only between decodes
    llama_set_abort_callback(ctx, [](void * ud) -> bool {
        return static_cast<engine *>(ud)->cancel_requested();
    }, this);

    const llama_memory_t mem = llama_get_memory(ctx);
    llama_memory_clear(mem, true);

    const owner who = (owner) m_owner.load();
    std::string owner_label;
    {
        std::lock_guard<std::mutex> lk(m_owner_mtx);
        owner_label = m_owner_label;
    }
    live_begin(who, owner_label, res.n_prompt);

    std::string text;
    std::string finish = "length";
    (void) 0;
    int    n_past = 0;
    int    n_gen  = 0;

    llama_batch batch = llama_batch_init(std::max(gp.n_ubatch, 1), 0, 1);
    llama_sampler * smpl = nullptr;

    auto cleanup = [&]() {
        if (smpl != nullptr) {
            llama_sampler_free(smpl);
        }
        llama_batch_free(batch);
        llama_free(ctx);
    };

    // ---- prefill
    const int64_t t_pp0 = now_us();
    bool failed = false;
    bool cancel = false;

    // The disk layer only knows the layer it is currently streaming while a
    // decode is running; sample it from a small side thread so the UI can show
    // the real prefill layer instead of the final "all layers done" value.
    {
        std::lock_guard<std::mutex> lk(m_live_mtx);
        m_live.layer = -1;
    }
    std::atomic<bool> pp_mon_alive{true};
    std::thread pp_mon([this, &pp_mon_alive]() {
        while (pp_mon_alive.load(std::memory_order_relaxed)) {
            llama_disk::llama_disk_stats st;
            llama_disk::get_stats(&st);
            if (st.layer >= 0) {
                std::lock_guard<std::mutex> lk(m_live_mtx);
                m_live.layer   = st.layer;
                // report the model's real layer count, not "highest layer seen
                // so far"; otherwise the UI always shows x/x instead of x/24
                const int total = m_n_layer.load();
                m_live.n_layer = total > 0 ? total : (st.n_layer > 0 ? st.n_layer : m_live.n_layer);
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(4));
        }
    });

    for (int i = 0; i < (int) toks.size(); i += gp.n_ubatch) {
        if (cancel_requested()) {
            cancel = true;
            break;
        }
        const int n = std::min(gp.n_ubatch, (int) toks.size() - i);
        batch.n_tokens = n;
        for (int j = 0; j < n; ++j) {
            batch.token[j]     = toks[(size_t) (i + j)];
            batch.pos[j]       = (llama_pos) (i + j);
            batch.n_seq_id[j]  = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j]    = (i + j == (int) toks.size() - 1) ? 1 : 0;
        }

        llama_disk::llama_disk_stats s0, s1;
        llama_disk::get_stats(&s0);
        const int64_t t0 = now_us();
        live_phase(2, i + 1, (int) toks.size(), token_piece(vocab, toks[(size_t) i]));
        int rc = 0;
        if (m_cluster_master) {
            std::vector<llama_token> chunk(toks.begin() + i, toks.begin() + i + n);
            std::vector<int32_t> pos((size_t) n);
            for (int j = 0; j < n; ++j) pos[(size_t) j] = i + j;
            std::vector<float> hidden;
            if (!m_cluster_link.prefill(chunk, pos, hidden)) {
                rc = -1;
            } else {
                rc = decode_cluster_hidden(hidden, n, i);
            }
        } else {
            rc = llama_decode(ctx, batch);
        }
        const int64_t t1 = now_us();
        llama_disk::get_stats(&s1);
        if (rc != 0) {
            if (cancel_requested()) {
                // the abort callback made llama_decode bail out: that is a cancel,
                // not a failure
                cancel = true;
            } else {
                res.error  = "prefill decode failed at token " + std::to_string(i);
                res.finish = "error";
                failed = true;
            }
            break;
        }
        if (s1.ple_failures > s0.ple_failures) {
            // a PLE row could not be fetched from another device: the ubatch was computed
            // with zeroed rows, so the result must not be handed to the caller as valid
            res.error  = "PLE remote row fetch failed during prefill";
            res.finish = "error";
            failed = true;
            break;
        }
        const double io_s  = (s1.io_us - s0.io_us) / 1e6;
        const double tot_s = (t1 - t0) / 1e6;
        m_io_acc  += io_s;
        m_cmp_acc += std::max(0.0, tot_s - io_s);
        live_phase(2, i + n, (int) toks.size(), token_piece(vocab, toks[(size_t) (i + n - 1)]));
        {
            std::lock_guard<std::mutex> lk(m_live_mtx);
            m_live.io_s    = m_io_acc;
            m_live.cmp_s   = m_cmp_acc;
            m_live.layer   = s1.layer;
            m_live.n_layer = s1.n_layer;
        }

        log(i18n::trf("eng.pp_fmt", i + n, (int) toks.size(), io_s,
                      std::max(0.0, tot_s - io_s),
                      token_piece(vocab, toks[(size_t) (i + n - 1)]).c_str()));
        n_past = i + n;
    }

    const double pp_s = (now_us() - t_pp0) / 1e6;
    if (cancel || failed) {
        pp_mon_alive.store(false, std::memory_order_relaxed);
        if (pp_mon.joinable()) pp_mon.join();
        res.ok     = false;
        res.finish = cancel ? "cancelled" : "error";
        if (cancel) {
            res.error = "";
            log(i18n::tr("eng.cancel_prefill"));
        }
        {
            std::lock_guard<std::mutex> lk(m_live_mtx);
            m_live.pp_s  = pp_s;
            m_live.io_s  = m_io_acc;
            m_live.cmp_s = m_cmp_acc;
        }
        live_end();
        cleanup();
        return res;
    }

    {
        std::lock_guard<std::mutex> lk(m_live_mtx);
        m_live.pp_s  = pp_s;
        m_live.io_s  = m_io_acc;
        m_live.cmp_s = m_cmp_acc;
    }
    log(i18n::trf("eng.pp_done_fmt", res.n_prompt, fmt_seconds(pp_s).c_str(),
                  res.n_prompt > 0 ? pp_s / res.n_prompt : 0.0,
                  fmt_seconds(m_io_acc).c_str()));

    // ---- sampler
    {
        auto sparams = llama_sampler_chain_default_params();
        smpl = llama_sampler_chain_init(sparams);
        if (gp.temp <= 0.0f) {
            llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
        } else {
            llama_sampler_chain_add(smpl, llama_sampler_init_top_k(gp.top_k));
            llama_sampler_chain_add(smpl, llama_sampler_init_top_p(gp.top_p, 1));
            if (gp.repeat_penalty != 1.0f || gp.frequency_penalty != 0.0f ||
                gp.presence_penalty != 0.0f) {
                llama_sampler_chain_add(
                    smpl, llama_sampler_init_penalties((int32_t) llama_vocab_n_tokens(vocab),
                                                       gp.repeat_last_n, gp.repeat_penalty,
                                                       gp.frequency_penalty, gp.presence_penalty));
            }
            llama_sampler_chain_add(smpl, llama_sampler_init_temp(gp.temp));
            llama_sampler_chain_add(
                smpl, llama_sampler_init_dist(gp.seed >= 0 ? (uint32_t) gp.seed : LLAMA_DEFAULT_SEED));
        }
    }

    // ---- generation
    const int64_t t_gen0 = now_us();
    for (int step = 0; step < n_predict; ++step) {
        if (cancel_requested()) {
            finish = "cancelled";
            break;
        }
        if (n_past + 1 >= n_ctx) {
            finish = "length";
            break;
        }

        const llama_token tok = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) {
            finish = "stop";
            break;
        }

        const std::string piece = token_piece(vocab, tok);
        text += piece;

        batch.n_tokens = 1;
        batch.token[0]     = tok;
        batch.pos[0]       = (llama_pos) n_past;
        batch.n_seq_id[0]  = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0]    = 1;
        const int gen_pos = n_past;
        n_past++;
        n_gen++;
        llama_disk::hot_tick();

        llama_disk::llama_disk_stats s0, s1;
        llama_disk::get_stats(&s0);
        llama_disk::reset_layer();
        const int64_t t0 = now_us();
        {
            std::lock_guard<std::mutex> lk(m_live_mtx);
            m_live.phase = 3;
            m_live.layer = -1;
            m_live.done  = n_gen;
            m_live.total = n_predict;
            m_live.piece = piece;
            m_live.answer = text;
            m_live.n_gen  = n_gen;
        }
        int rc = 0;
        if (m_cluster_master) {
            std::vector<float> hidden;
            if (!m_cluster_link.token(tok, gen_pos, hidden)) {
                rc = -1;
            } else {
                rc = decode_cluster_hidden(hidden, 1, gen_pos);
            }
        } else {
            rc = llama_decode(ctx, batch);
        }
        const int64_t t1 = now_us();
        llama_disk::get_stats(&s1);
        if (rc != 0) {
            if (cancel_requested()) {
                finish = "cancelled";
            } else {
                res.error = "decode failed at token " + std::to_string(n_gen);
                finish    = "error";
                failed    = true;
            }
            break;
        }
        if (s1.ple_failures > s0.ple_failures) {
            // see the prefill loop: a zeroed PLE row makes the result invalid
            res.error = "PLE remote row fetch failed during generation";
            finish    = "error";
            failed    = true;
            break;
        }
        const double io_s  = (s1.io_us - s0.io_us) / 1e6;
        const double tot_s = (t1 - t0) / 1e6;
        m_io_acc  += io_s;
        m_cmp_acc += std::max(0.0, tot_s - io_s);
        {
            std::lock_guard<std::mutex> lk(m_live_mtx);
            m_live.io_s  = m_io_acc;
            m_live.cmp_s = m_cmp_acc;
            m_live.layer = s1.layer;
            m_live.n_layer = s1.n_layer;
            m_live.loads     = s1.loads;
            m_live.bytes     = s1.bytes;
            m_live.evictions = s1.evictions;
#if defined(DISKUI_HAVE_MOE_STATS)
            m_live.moe              = s1.moe;
            m_live.moe_nodes        = s1.moe_nodes;
            m_live.moe_experts      = s1.moe_experts;
            m_live.moe_expert_bytes = s1.moe_expert_bytes;
#endif
        }

        if (who == owner::tui) {
            log(i18n::trf("eng.gen_line_fmt", n_gen, io_s,
                          std::max(0.0, tot_s - io_s), tot_s, piece.c_str()));
        }
    }

    const double gen_s = (now_us() - t_gen0) / 1e6;

    res.ok       = !failed;
    res.text     = text;
    res.finish   = failed ? "error" : finish;
    res.n_gen    = n_gen;
    res.pp_s     = pp_s;
    res.gen_s    = gen_s;

    {
        std::lock_guard<std::mutex> lk(m_live_mtx);
        m_live.answer = text;
        m_live.n_gen  = n_gen;
        m_live.gen_s  = gen_s;
        m_live.pp_s   = pp_s;
        m_live.io_s   = m_io_acc;
        m_live.cmp_s  = m_cmp_acc;
    }

    pp_mon_alive.store(false, std::memory_order_relaxed);
    if (pp_mon.joinable()) pp_mon.join();

    if (finish == "cancelled") {
        // one clean line for a user cancel, no decode error noise
        log(i18n::trf("eng.cancel_gen_fmt", n_gen));
    } else {
        log(i18n::trf("eng.gen_done_fmt", n_gen, fmt_seconds(gen_s).c_str(),
                      gen_s > 0.0 ? n_gen / gen_s : 0.0, finish_text(res.finish),
                      fmt_seconds(m_io_acc).c_str(), fmt_seconds(m_cmp_acc).c_str()));
    }

    if (getenv("LLAMA_DISK_TRACE_TENSORS") != nullptr) {
        llama_disk::dump_tensor_stats(30);
    }
    {
        // one summary line for the PLE row split, so the device logs show how many rows
        // came from the local slice and how many were fetched from the other devices
        llama_disk::llama_disk_stats st;
        llama_disk::get_stats(&st);
        if (st.ple) {
            char buf[512];
            snprintf(buf, sizeof(buf),
                     "PLE row split: local_rows=%llu remote_rows=%llu remote_bytes=%llu "
                     "fetches=%llu served_rows=%llu retries=%llu failures=%llu",
                     st.ple_local_rows, st.ple_remote_rows, st.ple_remote_bytes,
                     st.ple_fetches, st.ple_served_rows, st.ple_retries, st.ple_failures);
            log(buf);
        }
    }
    if (getenv("LLAMA_DISK_HOT_MB") != nullptr) {
        llama_disk::llama_disk_stats hs;
        llama_disk::get_stats(&hs);
        fprintf(stderr, "llama-disk[hot]: tokens=%llu epochs=%llu hits=%llu misses=%llu saved=%.2f MiB used=%.2f MiB budget=%.0f MiB\n",
                (unsigned long long) hs.hot_tokens,
                (unsigned long long) hs.hot_epochs,
                (unsigned long long) hs.hot_hits,
                (unsigned long long) hs.hot_misses,
                hs.hot_saved_bytes / 1048576.0,
                hs.hot_used_bytes / 1048576.0,
                hs.hot_budget_bytes / 1048576.0);
    }

    live_end();
    cleanup();
    return res;
}

} // namespace diskui
