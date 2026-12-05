Import("env")
import subprocess
import sys
from pathlib import Path
root = Path(env["PROJECT_DIR"]).parent
subprocess.run([sys.executable, str(root / "tools/contracts/firmware.py"), "--check"], check=True)
