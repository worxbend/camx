#pragma once
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include "version.hpp"

// LAN discovery beacon: one flat JSON datagram broadcast to 255.255.255.255:47800 every second.
// The receiver takes the device IP from the datagram source address. No secrets are included.
namespace camx::discovery {
inline constexpr uint16_t port = 47800;
inline constexpr uint32_t intervalMs = 1000;
inline constexpr size_t maxSize = 256;

// Writes the beacon for a 6-byte MAC into out. Returns its length, or 0 if it does not fit.
inline size_t writeBeacon(const uint8_t (&mac)[6], uint16_t httpPort, char *out, size_t capacity) {
    const int n = snprintf(out, capacity,
                           "{\"camx\":1,\"model\":\"CAMX Mini\",\"name\":\"camx-mini\","
                           "\"id\":\"%02x%02x%02x%02x%02x%02x\",\"fw\":\"camx-mini-" CAMX_FIRMWARE_VERSION "\","
                           "\"api\":1,\"api_minor\":1,\"http\":%u}",
                           mac[0], mac[1], mac[2], mac[3], mac[4], mac[5],
                           static_cast<unsigned>(httpPort));
    return n > 0 && static_cast<size_t>(n) < capacity && static_cast<size_t>(n) < maxSize
               ? static_cast<size_t>(n)
               : 0;
}
} // namespace camx::discovery
