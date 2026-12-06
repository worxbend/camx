#include "camx/discovery.hpp"
#include <cstdlib>
#include <iostream>
#include <string>

#define CHECK(x)                                                                                   \
    do {                                                                                           \
        if (!(x)) {                                                                                \
            std::cerr << __FILE__ << ':' << __LINE__ << ": " #x "\n";                              \
            std::exit(1);                                                                          \
        }                                                                                          \
    } while (0)

int main() {
    const uint8_t mac[6] = {0xa1, 0xb2, 0xc3, 0x0d, 0xe5, 0xf6};
    char out[camx::discovery::maxSize];
    const size_t n = camx::discovery::writeBeacon(mac, 80, out, sizeof(out));
    // Exact wire format: the Android app parses these field names.
    CHECK(std::string(out, n) ==
          R"({"camx":1,"model":"CAMX Mini","name":"camx-mini","id":"a1b2c30de5f6",)"
          R"("fw":"camx-mini-1.2.0","api":1,"api_minor":1,"http":80})");
    CHECK(n < camx::discovery::maxSize);
    char tiny[32];
    CHECK(camx::discovery::writeBeacon(mac, 80, tiny, sizeof(tiny)) == 0);
    std::cout << "discovery beacon format and bounds: PASS\n";
}
