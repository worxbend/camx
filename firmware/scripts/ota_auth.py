"""Pass API_TOKEN from the ignored credentials.h to espota as the OTA password.

espota makes the camera connect back to this computer, so it uses a fixed port (HOST_PORT) that a
host firewall can allow. PlatformIO's default --debug flag is dropped: espota prints its options,
password included, in debug mode.
"""
import re
from pathlib import Path

Import("env")  # noqa: F821 (PlatformIO SCons global)

HOST_PORT = 3233

credentials = Path(env.subst("$PROJECT_DIR")) / "include" / "credentials.h"  # noqa: F821
match = re.search(r'API_TOKEN\[\]\s*=\s*"([^"]+)"', credentials.read_text()) if credentials.exists() else None
if not match:
    raise SystemExit("OTA needs API_TOKEN in firmware/include/credentials.h (the token the camera runs with)")
# The platform's list is ["--debug", "--progress", "-i", "$UPLOAD_PORT"]; this is it without --debug.
env.Replace(UPLOADERFLAGS=["--progress", "-i", "$UPLOAD_PORT", "--auth=" + match.group(1),  # noqa: F821
                           f"--host_port={HOST_PORT}"])
