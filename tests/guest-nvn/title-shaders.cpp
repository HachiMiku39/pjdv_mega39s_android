#include "../sprite-pipeline/probe.hpp"
int main(int argc, char **argv) {
    if (argc != 2)
        return 2;
    try {
        struct Case {
            const char *base;
            Material id;
        };
        for (auto trial :
             {Case{"sprite_pctdn", Material::TitleAtlas}, Case{"sprite_pct_movie", Material::TitleMovie},
              Case{"sprite_pct2", Material::TitleTwoUv}}) {
            std::string root = std::string(argv[1]) + "/" + trial.base;
            Probe p;
            p.openDevice(true);
            p.compile((root + "-vs.spv").c_str(), (root + "-ps.spv").c_str(), trial.id);
        }
        std::puts("Title GPU pipelines linked only; draws submitted: 0");
    } catch (const std::exception &e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
