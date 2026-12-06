#pragma once
// Firmware version, reported in the status JSON, the discovery beacon and the boot banner.
// A macro so it joins the JSON format literals at compile time. API stays v1, api_minor 1.
// 1.3.0: CORS for browser clients. 1.2.0: stepping on core 1 (no Wi-Fi timing faults), OTA updates. 1.1.0: first CAMX Mini port.
#define CAMX_FIRMWARE_VERSION "1.3.0"
