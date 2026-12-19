// Standalone test; not linked into the server.
#include "sse_utf8.h"

#include <cassert>
#include <cstddef>
#include <vector>

using diskui::api::sse_prefix_bytes;
using std::size_t;

int main() {
    const std::vector<std::string> chars = {
        "A", "\xc2\xa2", "\xe4\xb8\xad", "\xf0\x9f\x98\x80", "\n", "\xf4\x8f\xbf\xbf"
    };
    std::string source;
    std::vector<size_t> ends;
    for (const auto & ch : chars) {
        source += ch;
        ends.push_back(source.size());
    }
    // Vary both the live polling boundary and the point at which the worker
    // completes. Check that a polling pause never consumes an incomplete suffix.
    for (size_t first = 0; first <= source.size(); ++first) {
        for (size_t second = first; second <= source.size(); ++second) {
            std::string sent;
            for (const auto available : {first, first, second}) {
                const auto delta = source.substr(sent.size(), available - sent.size());
                sent += delta.substr(0, sse_prefix_bytes(delta, false));
                size_t expected = 0;
                for (const auto end : ends) if (end <= available) expected = end;
                assert(sent == source.substr(0, expected));
            }
            const auto tail = source.substr(sent.size());
            sent += tail.substr(0, sse_prefix_bytes(tail, true));
            assert(sent == source);
        }
    }
    assert(sse_prefix_bytes("a\xf0\x9f\x98", false) == 1);
    assert(sse_prefix_bytes("a\xf0\x9f\x98", true) == 4);
    assert(sse_prefix_bytes("\xe0\x80", false) == 2);
    assert(sse_prefix_bytes("\x80\x80\x80\x80\x80", false) == 5);
    assert(sse_prefix_bytes("\xe4Z", false) == 2);
}
