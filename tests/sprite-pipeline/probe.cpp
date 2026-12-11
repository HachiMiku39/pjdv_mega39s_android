#include "probe.hpp"

int main(int argc, char** argv) {
    if (argc != 3) return 2;
    try {
        Probe probe;
        probe.openDevice();
        probe.compile(argv[1], argv[2]);
        Draw test(probe.gpuHandle, probe.device);
        test.run(probe.graphicsFamily, probe.pass, probe.pipeline, probe.pipelineLayout, probe.vsLayout, probe.psLayout);
    } catch (const std::exception& e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
