#include "cluster_io.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>

#ifdef _WIN32
#define NOMINMAX
#include <winsock2.h>
#include <ws2tcpip.h>
using native_socket = SOCKET;
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
using native_socket = int;
#endif

namespace diskui {
namespace {
#ifdef _WIN32
constexpr native_socket INVALID_SOCKET_VALUE = INVALID_SOCKET;
#else
constexpr native_socket INVALID_SOCKET_VALUE = -1;
#endif

native_socket as_native(long long fd) { return (native_socket) fd; }
long long as_long(native_socket fd) { return (long long) fd; }

void close_socket(long long fd) {
    if (fd < 0) return;
#ifdef _WIN32
    closesocket(as_native(fd));
#else
    close(as_native(fd));
#endif
}
} // namespace

bool net_startup() {
#ifdef _WIN32
    WSADATA d;
    return WSAStartup(MAKEWORD(2, 2), &d) == 0;
#else
    return true;
#endif
}

void net_cleanup() {
#ifdef _WIN32
    WSACleanup();
#endif
}

cluster_link::~cluster_link() { close(); }

void cluster_link::close() {
    close_socket(fd_);
    fd_ = -1;
}

bool cluster_link::send_all(const void * data, size_t size) {
    const char * p = (const char *) data;
    while (size > 0) {
        const int n = (int) ::send(as_native(fd_), p, (int) size, 0);
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

bool cluster_link::recv_all(void * data, size_t size) {
    char * p = (char *) data;
    while (size > 0) {
        const int n = (int) ::recv(as_native(fd_), p, (int) size, 0);
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

bool cluster_link::send_line(const std::string & line) {
    const std::string msg = line + "\n";
    return send_all(msg.data(), msg.size());
}

std::string cluster_link::recv_line() {
    std::string line;
    char c = 0;
    while (recv_all(&c, 1)) {
        if (c == '\n') break;
        line.push_back(c);
    }
    return line;
}

bool cluster_link::send_raw(const void * data, size_t size) { return send_all(data, size); }
bool cluster_link::recv_raw(void * data, size_t size) { return recv_all(data, size); }

bool cluster_link::connect_master(const std::string & host, int port) {
    static const bool net_ok = net_startup();
    if (!net_ok) return false;
    close();
    auto s = ::socket(AF_INET, SOCK_STREAM, 0);
    if (s == INVALID_SOCKET_VALUE) return false;
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons((unsigned short) port);
    if (inet_pton(AF_INET, host.c_str(), &addr.sin_addr) != 1) {
        close_socket(as_long(s));
        return false;
    }
    if (::connect(s, (sockaddr *) &addr, sizeof(addr)) != 0) {
        close_socket(as_long(s));
        return false;
    }
    fd_ = as_long(s);
    const std::string hello = recv_line();
    std::istringstream in(hello);
    std::string magic;
    in >> magic >> n_embd_ >> n_layer_ >> split_;
    if (magic != "OK" || n_embd_ <= 0 || n_layer_ <= 0) {
        close();
        return false;
    }
    return true;
}

bool cluster_link::listen_worker(int port, int split, int n_embd, int n_layer) {
    static const bool net_ok = net_startup();
    if (!net_ok) return false;
    close();
    auto s = ::socket(AF_INET, SOCK_STREAM, 0);
    if (s == INVALID_SOCKET_VALUE) return false;
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, (const char *) &one, sizeof(one));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons((unsigned short) port);
    if (bind(s, (sockaddr *) &addr, sizeof(addr)) != 0 || listen(s, 1) != 0) {
        close_socket(as_long(s));
        return false;
    }
    split_ = split;
    n_embd_ = n_embd;
    n_layer_ = n_layer;
    fd_ = as_long(s);
    return true;
}

bool cluster_link::accept_worker(const std::string & model_desc) {
    (void) model_desc;
    if (fd_ < 0) return false;
    const auto srv = fd_;
    auto cli = ::accept(as_native(srv), nullptr, nullptr);
    if (cli == INVALID_SOCKET_VALUE) return false;
    close_socket(srv);
    fd_ = as_long(cli);
    char line[256];
    std::snprintf(line, sizeof(line), "OK %d %d %d", n_embd_, n_layer_, split_);
    return send_line(line);
}

bool cluster_link::prefill(const std::vector<llama_token> & toks,
                           const std::vector<int32_t> & pos,
                           std::vector<float> & hidden) {
    if (fd_ < 0 || n_embd_ <= 0) return false;
    if (!send_line("P " + std::to_string(toks.size()))) return false;
    if (!send_all(toks.data(), toks.size() * sizeof(llama_token))) return false;
    if (!send_all(pos.data(), pos.size() * sizeof(int32_t))) return false;
    const std::string h = recv_line();
    int n = 0;
    if (std::sscanf(h.c_str(), "H %d", &n) != 1 || n <= 0) return false;
    hidden.resize((size_t) n * n_embd_);
    return recv_all(hidden.data(), hidden.size() * sizeof(float));
}

bool cluster_link::prefill_embd(const std::vector<float> & embd,
                                const std::vector<int32_t> & pos,
                                std::vector<float> & hidden) {
    if (fd_ < 0 || n_embd_ <= 0) return false;
    const int n = (int) pos.size();
    if (n <= 0 || embd.size() != (size_t) n * (size_t) n_embd_) return false;
    if (!send_line("E " + std::to_string(n))) return false;
    if (!send_all(embd.data(), embd.size() * sizeof(float))) return false;
    if (!send_all(pos.data(), pos.size() * sizeof(int32_t))) return false;
    const std::string h = recv_line();
    int got = 0;
    if (std::sscanf(h.c_str(), "H %d", &got) != 1 || got <= 0) return false;
    hidden.resize((size_t) got * n_embd_);
    return recv_all(hidden.data(), hidden.size() * sizeof(float));
}

bool cluster_link::token_embd(const std::vector<float> & embd, int pos, std::vector<float> & hidden) {
    if (fd_ < 0 || n_embd_ <= 0) return false;
    if (embd.size() != (size_t) n_embd_) return false;
    if (!send_line("X " + std::to_string(pos))) return false;
    if (!send_all(embd.data(), embd.size() * sizeof(float))) return false;
    const std::string h = recv_line();
    int got = 0;
    if (std::sscanf(h.c_str(), "H %d", &got) != 1 || got <= 0) return false;
    hidden.resize((size_t) got * n_embd_);
    return recv_all(hidden.data(), hidden.size() * sizeof(float));
}

bool cluster_link::token(llama_token tok, int pos, std::vector<float> & hidden) {
    if (fd_ < 0 || n_embd_ <= 0) return false;
    if (!send_line("T " + std::to_string(tok) + " " + std::to_string(pos))) return false;
    const std::string h = recv_line();
    int n = 0;
    if (std::sscanf(h.c_str(), "H %d", &n) != 1 || n <= 0) return false;
    hidden.resize((size_t) n * n_embd_);
    return recv_all(hidden.data(), hidden.size() * sizeof(float));
}

} // namespace diskui
