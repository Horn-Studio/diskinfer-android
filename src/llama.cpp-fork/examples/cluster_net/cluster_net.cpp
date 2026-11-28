#include "llama.h"

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#define NOMINMAX
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "ws2_32.lib")
using sock_t = SOCKET;
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
using sock_t = int;
#endif

static void net_init() {
#ifdef _WIN32
    WSADATA d;
    WSAStartup(MAKEWORD(2, 2), &d);
#endif
}

static void net_done() {
#ifdef _WIN32
    WSACleanup();
#endif
}

static bool send_all(sock_t s, const void * data, size_t size) {
    const char * p = (const char *) data;
    while (size > 0) {
        const int n = (int) send(s, p, (int) size, 0);
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

static bool recv_all(sock_t s, void * data, size_t size) {
    char * p = (char *) data;
    while (size > 0) {
        const int n = (int) recv(s, p, (int) size, 0);
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

static std::string recv_line(sock_t s) {
    std::string line;
    char c;
    while (recv_all(s, &c, 1)) {
        if (c == '\n') break;
        line.push_back(c);
    }
    return line;
}

static bool send_line(sock_t s, const std::string & line) {
    const std::string msg = line + "\n";
    return send_all(s, msg.data(), msg.size());
}

static void set_env(const char * name, const char * value) {
#ifdef _WIN32
    _putenv_s(name, value);
#else
    setenv(name, value, 1);
#endif
}

static std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text) {
    int n = llama_tokenize(vocab, text.data(), (int32_t) text.size(), nullptr, 0, true, true);
    if (n < 0) n = -n;
    std::vector<llama_token> tokens(n);
    const int m = llama_tokenize(vocab, text.data(), (int32_t) text.size(), tokens.data(), n, true, true);
    if (m > 0) tokens.resize(m);
    return tokens;
}

static llama_context * make_ctx(llama_model * model, int n_ctx) {
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx      = n_ctx;
    cp.n_batch    = n_ctx;
    cp.n_ubatch   = n_ctx;
    cp.embeddings = true;
    cp.n_threads  = 4;
    return llama_init_from_model(model, cp);
}

static bool decode_tokens(llama_context * ctx, const std::vector<llama_token> & toks,
                          const std::vector<int32_t> & pos, int n_embd,
                          std::vector<float> & hidden) {
    llama_batch b = llama_batch_init((int32_t) toks.size(), 0, 1);
    for (size_t i = 0; i < toks.size(); ++i) {
        b.token[i] = toks[i];
        b.pos[i] = pos[i];
        b.n_seq_id[i] = 1;
        b.seq_id[i][0] = 0;
        b.logits[i] = 1;
    }
    b.n_tokens = (int32_t) toks.size();
    const bool ok = llama_decode(ctx, b) == 0;
    if (ok) {
        llama_synchronize(ctx);
        hidden.resize(toks.size() * (size_t) n_embd);
        for (size_t i = 0; i < toks.size(); ++i) {
            const float * e = llama_get_embeddings_ith(ctx, (int32_t) i);
            if (!e) return false;
            std::memcpy(hidden.data() + i * (size_t) n_embd, e, (size_t) n_embd * sizeof(float));
        }
    }
    llama_batch_free(b);
    return ok;
}

static bool decode_hidden(llama_context * ctx, const std::vector<float> & hidden,
                          const std::vector<int32_t> & pos, int n_embd, int n_tok,
                          std::vector<float> * logits) {
    const int n_pos = 4;
    llama_batch b = llama_batch_init(n_tok * n_pos, n_embd, 1);
    for (int i = 0; i < n_tok; ++i) {
        std::memcpy(b.embd + (size_t) i * n_embd, hidden.data() + (size_t) i * n_embd,
                    (size_t) n_embd * sizeof(float));
        for (int j = 0; j < n_pos; ++j) {
            b.pos[(size_t) j * n_tok + i] = pos[(size_t) i];
        }
        b.n_seq_id[i] = 1;
        b.seq_id[i][0] = 0;
        b.logits[i] = 1;
    }
    b.n_tokens = n_tok;
    const bool ok = llama_decode(ctx, b) == 0;
    if (ok && logits) {
        llama_synchronize(ctx);
        const float * out = llama_get_logits_ith(ctx, n_tok - 1);
        if (!out) return false;
        logits->assign(out, out + llama_vocab_n_tokens(llama_model_get_vocab(llama_get_model(ctx))));
    }
    llama_batch_free(b);
    return ok;
}

static int argmax(const std::vector<float> & v) {
    return (int) (std::max_element(v.begin(), v.end()) - v.begin());
}

static int run_worker(const char * model_path, int split, int port) {
    set_env("LLAMA_CLUSTER_LAYER_START", "0");
    set_env("LLAMA_CLUSTER_LAYER_END", std::to_string(split).c_str());
    llama_model_params mp = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(model_path, mp);
    if (!model) return 2;
    const int n_embd = llama_model_n_embd(model);
    const int n_layer = llama_model_n_layer(model);
    llama_context * ctx = make_ctx(model, 512);
    if (!ctx) return 3;

    sock_t srv = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, (const char *) &one, sizeof(one));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons((unsigned short) port);
    if (bind(srv, (sockaddr *) &addr, sizeof(addr)) != 0) return 4;
    listen(srv, 1);
    std::fprintf(stderr, "worker listening port=%d range=0..%d n_layer=%d n_embd=%d\\n", port, split, n_layer, n_embd);
    sock_t cli = accept(srv, nullptr, nullptr);
    if (cli == (sock_t) -1) return 5;
    std::fprintf(stderr, "worker accepted\\n");

    send_line(cli, "OK " + std::to_string(n_embd) + " " + std::to_string(n_layer) + " " + std::to_string(split));
    while (true) {
        std::string line = recv_line(cli);
        if (line.empty()) break;
        if (line == "Q") break;
        if (line.rfind("P ", 0) == 0) {
            const int n = std::atoi(line.c_str() + 2);
            std::vector<llama_token> toks(n);
            std::vector<int32_t> pos(n);
            if (!recv_all(cli, toks.data(), sizeof(llama_token) * n)) break;
            if (!recv_all(cli, pos.data(), sizeof(int32_t) * n)) break;
            std::vector<float> hidden;
            if (!decode_tokens(ctx, toks, pos, n_embd, hidden)) break;
            const std::string h = "H " + std::to_string(n) + "\\n";
            send_line(cli, h.substr(0, h.size() - 1));
            send_all(cli, hidden.data(), hidden.size() * sizeof(float));
        } else if (line.rfind("T ", 0) == 0) {
            int tok = 0, p = 0;
            std::sscanf(line.c_str() + 2, "%d %d", &tok, &p);
            std::vector<float> hidden;
            if (!decode_tokens(ctx, { (llama_token) tok }, { p }, n_embd, hidden)) break;
            send_line(cli, "H 1");
            send_all(cli, hidden.data(), hidden.size() * sizeof(float));
        }
    }
    std::fprintf(stderr, "worker done\\n");
#ifdef _WIN32
    closesocket(cli); closesocket(srv);
#else
    close(cli); close(srv);
#endif
    llama_free(ctx);
    llama_model_free(model);
    return 0;
}

static int connect_to(const char * host, int port) {
    sock_t s = socket(AF_INET, SOCK_STREAM, 0);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons((unsigned short) port);
    inet_pton(AF_INET, host, &addr.sin_addr);
    if (connect(s, (sockaddr *) &addr, sizeof(addr)) != 0) return -1;
    return (int) s;
}

static int run_master(const char * model_path, int split, const char * host, int port, int max_tokens) {
    set_env("LLAMA_CLUSTER_LAYER_START", std::to_string(split + 1).c_str());
    set_env("LLAMA_CLUSTER_LAYER_END", "9999");
    set_env("LLAMA_CLUSTER_NO_EMBED_SCALE", "1");
    llama_model_params mp = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(model_path, mp);
    if (!model) return 2;
    const int n_embd = llama_model_n_embd(model);
    const int n_layer = llama_model_n_layer(model);
    const llama_vocab * vocab = llama_model_get_vocab(model);
    llama_context * ctx = make_ctx(model, 512);
    if (!ctx) return 3;

    const int fd = connect_to(host, port);
    if (fd < 0) { std::fprintf(stderr, "connect failed\\n"); return 4; }
    sock_t s = (sock_t) fd;
    std::string hello = recv_line(s);
    std::fprintf(stderr, "master hello: %s\\n", hello.c_str());

    std::vector<llama_token> prompt = tokenize(vocab, "Hello, my name is");
    std::vector<int32_t> prompt_pos(prompt.size());
    for (size_t i = 0; i < prompt.size(); ++i) prompt_pos[i] = (int32_t) i;
    send_line(s, "P " + std::to_string(prompt.size()));
    send_all(s, prompt.data(), prompt.size() * sizeof(llama_token));
    send_all(s, prompt_pos.data(), prompt_pos.size() * sizeof(int32_t));
    std::string hline = recv_line(s);
    int hn = std::atoi(hline.c_str() + 2);
    std::vector<float> hidden((size_t) hn * n_embd);
    recv_all(s, hidden.data(), hidden.size() * sizeof(float));
    std::fprintf(stderr, "master prompt hidden: %d x %d\\n", hn, n_embd);

    std::vector<float> logits;
    if (!decode_hidden(ctx, hidden, prompt_pos, n_embd, hn, &logits)) { std::fprintf(stderr, "master prompt decode failed\\n"); return 5; }
    llama_token tok = argmax(logits);
    std::string text;
    for (int step = 0; step < max_tokens; ++step) {
        char buf[64] = {};
        const int np = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, true);
        if (np > 0) text.append(buf, np);
        std::fprintf(stderr, "token[%d]=%d piece=%s\\n", step, tok, buf);
        if (tok == llama_vocab_eos(vocab)) break;
        const int pos = (int) prompt.size() + step;
        send_line(s, "T " + std::to_string(tok) + " " + std::to_string(pos));
        hline = recv_line(s);
        hn = std::atoi(hline.c_str() + 2);
        hidden.resize((size_t) hn * n_embd);
        recv_all(s, hidden.data(), hidden.size() * sizeof(float));
        if (!decode_hidden(ctx, hidden, { pos }, n_embd, 1, &logits)) { std::fprintf(stderr, "master gen decode failed\\n"); return 6; }
        tok = argmax(logits);
    }
    std::printf("GENERATED: %s\\n", text.c_str());
    send_line(s, "Q");
#ifdef _WIN32
    closesocket(s);
#else
    close(s);
#endif
    llama_free(ctx);
    llama_model_free(model);
    return 0;
}

int main(int argc, char ** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s worker model.gguf split port | master model.gguf split host port [max_tokens]\\n", argv[0]);
        return 1;
    }
    net_init();
    llama_backend_init();
    int rc = 1;
    const std::string mode = argv[1];
    if (mode == "worker" && argc >= 5) {
        rc = run_worker(argv[2], std::atoi(argv[3]), std::atoi(argv[4]));
    } else if (mode == "master" && argc >= 6) {
        rc = run_master(argv[2], std::atoi(argv[3]), argv[4], std::atoi(argv[5]), argc > 6 ? std::atoi(argv[6]) : 16);
    } else {
        std::fprintf(stderr, "bad args\\n");
    }
    llama_backend_free();
    net_done();
    return rc;
}
