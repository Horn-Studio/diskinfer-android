#pragma once

#include <string>

namespace diskui {
namespace api {

// Tokens may split a UTF-8 code point. Keep only a *potentially* incomplete
// suffix (at most 3 bytes) for the next poll. Invalid bytes and a truncated
// final character go through the same replacement policy as non-stream JSON.
inline std::string::size_type sse_prefix_bytes(const std::string & text, bool final) {
    const auto n = text.size();
    if (final || !n) return n;
    auto i = n - 1;
    while (i > 0 && n - i < 4 && (text[i] & 0xc0) == 0x80) --i;
    const auto lead = static_cast<unsigned char>(text[i]);
    if (lead < 0xc2 || lead > 0xf4) return n;
    const unsigned need = lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : 4;
    if (n - i >= need) return n;
    if (i + 1 < n) {
        const auto second = static_cast<unsigned char>(text[i + 1]);
        if ((lead == 0xe0 && second < 0xa0) || (lead == 0xed && second >= 0xa0) ||
            (lead == 0xf0 && second < 0x90) || (lead == 0xf4 && second >= 0x90)) return n;
    }
    return i;
}

} // namespace api
} // namespace diskui
