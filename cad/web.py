"""Export the assembled model as GLB plus pose metadata for the GitHub Pages 3D viewer.

Run from the repository root:  cad/.venv/bin/python -m cad.web   (writes site/model.glb, site/model.json)
"""
import json
from pathlib import Path

import trimesh
from trimesh.visual.material import PBRMaterial

from cad.camx_mini import P
from cad.camx_mini.assembly import PRINTED, components, frame_of, frames, parts
from cad.camx_mini.layout import X_CAM, Z_TILT
from cad.render import LOOK, camera_cosmetics, mesh_of

OUT = Path(__file__).resolve().parent.parent / "site"
SHELL_PARTS = ["base_shell", "turret", "cradle", "pivot_pin", "bottom_plate"]  # see-through in X-ray mode


def frame(name):
    """Viewer group: base (fixed), turret (pans) or tilt (pans and tilts)."""
    if name in ("lens", "lens_ring"):
        return "tilt"
    group = frame_of(name)
    return "base" if group == "pinion" else group


def material(name):
    colour, specular, _ = LOOK[name]
    h = colour.lstrip("#")
    srgb = [int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)]
    # glTF base colours are linear; LOOK holds sRGB hex.
    rgba = [c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4 for c in srgb] + [1.0]
    return PBRMaterial(name=name, baseColorFactor=rgba, metallicFactor=0.0, roughnessFactor=1.0 - 0.6 * specular)


def main():
    shapes = {**parts(0, 0), **components(0, 0)}
    shapes = {k: v for k, v in shapes.items() if not k.endswith("keepout")}
    shapes.update(camera_cosmetics(frames(0, 0)["tilt"]))
    scene = trimesh.Scene()
    for name, shape in shapes.items():
        mesh = mesh_of(shape, 0.08)
        mesh.visual = trimesh.visual.TextureVisuals(material=material(name))
        scene.add_geometry(mesh, node_name=name, geom_name=name)
    OUT.mkdir(exist_ok=True)
    (OUT / "model.glb").write_bytes(scene.export(file_type="glb"))
    meta = {
        "name": P["name"],
        "units": "mm",
        "up": "z",
        "groups": {name: frame(name) for name in shapes},
        "printed": list(PRINTED),
        "shell": SHELL_PARTS,
        "tilt_axis": {"origin": [X_CAM, 0.0, Z_TILT], "direction": [-1.0, 0.0, 0.0]},
        "pan_deg": [P["pan"]["minimum"], P["pan"]["maximum"]],
        "tilt_deg": [P["tilt"]["minimum"], P["tilt"]["maximum"]],
    }
    (OUT / "model.json").write_text(json.dumps(meta, indent=2))
    print(f"wrote {OUT / 'model.glb'} ({(OUT / 'model.glb').stat().st_size // 1024} KB)")


if __name__ == "__main__":
    main()
