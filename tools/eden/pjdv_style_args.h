#pragma once
#include <algorithm>
#include <string_view>
#include <vector>

namespace PjdvStyle {
// Preserve the winning argument file byte for byte. Do not match comments or longer flags.
constexpr size_t MaxArgs = 256 * 1024;
inline bool addMaterial(std::vector<unsigned char>& bytes) {
    if (bytes.size() > MaxArgs || std::find(bytes.begin(), bytes.end(), 0) != bytes.end())
        return false;
    constexpr std::string_view flag = "-no_npr";
    if (!bytes.empty()) {
        std::string_view rest(reinterpret_cast<const char*>(bytes.data()), bytes.size());
        if (rest.starts_with("\xef\xbb\xbf")) rest.remove_prefix(3);
        while (!rest.empty()) {
            const auto end = rest.find_first_of("\r\n");
            auto line = rest.substr(0, end);
            const auto start = line.find_first_not_of(" \t");
            if (start != line.npos &&
                line.substr(start, line.find_last_not_of(" \t") - start + 1) == flag)
                return true;
            if (end == rest.npos) break;
            rest.remove_prefix(end + 1);
        }
        const bool needNewline = bytes.back() != '\n';
        if (bytes.size() + needNewline + flag.size() + 1 > MaxArgs) return false;
        if (needNewline) bytes.push_back('\n');
    }
    bytes.insert(bytes.end(), flag.begin(), flag.end());
    bytes.push_back('\n');
    return true;
}
}
