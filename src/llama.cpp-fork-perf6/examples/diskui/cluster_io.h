#pragma once

#include "llama.h"

#include <cstdint>
#include <string>
#include <vector>

namespace diskui {

bool net_startup();
void net_cleanup();

class cluster_link {
public:
    cluster_link() = default;
    ~cluster_link();

    bool connect_master(const std::string & host, int port);
    bool listen_worker(int port, int split, int n_embd, int n_layer);
    bool accept_worker(const std::string & model_desc);

    bool prefill(const std::vector<llama_token> & toks,
                 const std::vector<int32_t> & pos,
                 std::vector<float> & hidden);

    bool token(llama_token tok, int pos, std::vector<float> & hidden);

    // pipeline relay: send a residual hidden state to the next worker
    bool prefill_embd(const std::vector<float> & embd,
                      const std::vector<int32_t> & pos,
                      std::vector<float> & hidden);
    bool token_embd(const std::vector<float> & embd, int pos, std::vector<float> & hidden);

    void close();

    bool connected() const { return fd_ >= 0; }
    int  n_embd() const { return n_embd_; }
    int  n_layer() const { return n_layer_; }
    int  split() const { return split_; }

    // worker side helpers
    std::string recv_line();
    bool send_line(const std::string & line);
    bool recv_raw(void * data, size_t size);
    bool send_raw(const void * data, size_t size);

private:
    bool send_all(const void * data, size_t size);
    bool recv_all(void * data, size_t size);

    long long fd_ = -1;
    int n_embd_ = 0;
    int n_layer_ = 0;
    int split_ = 0;
};

} // namespace diskui
