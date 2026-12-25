#include "pjdv_style_args.h"
#include <cassert>
#include <iostream>
#include <string>

int main() {
    auto expect = [](std::string input, const std::string& output) {
        std::vector<unsigned char> data(input.begin(), input.end());
        assert(PjdvStyle::addMaterial(data));
        assert(std::string(data.begin(), data.end()) == output);
        assert(PjdvStyle::addMaterial(data));
        assert(std::string(data.begin(), data.end()) == output);
    };
    expect("", "-no_npr\n");
    expect("# -no_npr\r\n-x", "# -no_npr\r\n-x\n-no_npr\n");
    expect("-no_npr2\n", "-no_npr2\n-no_npr\n");
    expect("-x\r\n  -no_npr\t\r\n-y", "-x\r\n  -no_npr\t\r\n-y");
    expect("-x\r-no_npr", "-x\r-no_npr");
    expect("\xef\xbb\xbf-no_npr\n", "\xef\xbb\xbf-no_npr\n");
    std::vector<unsigned char> full(PjdvStyle::MaxArgs, 'a');
    assert(!PjdvStyle::addMaterial(full) && full.size() == PjdvStyle::MaxArgs);
    full.resize(PjdvStyle::MaxArgs - 9);
    assert(PjdvStyle::addMaterial(full) && full.size() == PjdvStyle::MaxArgs);
    assert(PjdvStyle::addMaterial(full));
    std::vector<unsigned char> binary{'-',0,1};
    assert(!PjdvStyle::addMaterial(binary));
    std::vector<unsigned char> large(256*1024+1, 'a');
    assert(!PjdvStyle::addMaterial(large));
    std::cout << "Material merge tests passed\n";
}
