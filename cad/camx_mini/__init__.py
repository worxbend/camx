"""CAMX Mini parametric CAD. All dimensions come from cad/parameters.json (mm)."""
import json
from pathlib import Path

P = json.loads((Path(__file__).resolve().parent.parent / "parameters.json").read_text())
