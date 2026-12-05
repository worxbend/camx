"""Export print-oriented STEP/STL per printed part, the assembly STEP and validation.json.

Run from the repository root:  cad/.venv/bin/python -m cad.export
"""
import json
import re
from pathlib import Path

from build123d import Compound, export_step

from cad.camx_mini import P
from cad.camx_mini import cable, checks
from cad.camx_mini.assembly import PRINT_NOTE, PRINTED, components, parts, print_oriented
from cad.camx_mini.layout import RATIO

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "exports"
STL_TOL = (0.03, 0.15)
STEP_STAMP = "2000-01-01T00:00:00"


def rounded(value, digits=3):
    """Round floats so platform-level float noise does not change the committed report."""
    if isinstance(value, float):
        return round(value, digits)
    if isinstance(value, dict):
        return {k: rounded(v, digits) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [rounded(v, digits) for v in value]
    return value


def write_step(shape, path):
    """Export STEP with a fixed header timestamp so unchanged geometry gives identical files."""
    export_step(shape, path)
    text = path.read_text()
    path.write_text(re.sub(r"(FILE_NAME\('[^']*',)'[^']*'", rf"\1'{STEP_STAMP}'", text, count=1))


def export_parts():
    from cad.camx_mini.mesh import to_trimesh
    (OUT / "step").mkdir(parents=True, exist_ok=True)
    (OUT / "stl").mkdir(parents=True, exist_ok=True)
    report = checks.printed_report()
    for name in PRINTED:
        shape = print_oriented(name)
        write_step(shape, OUT / "step" / f"{name}.step")
        mesh = to_trimesh(shape, *STL_TOL)
        mesh.export(OUT / "stl" / f"{name}.stl")
        report[name].update(stl_watertight=bool(mesh.is_watertight),
                            stl_bytes=(OUT / "stl" / f"{name}.stl").stat().st_size,
                            orientation=PRINT_NOTE[name])
        print(f"{name:15s} {report[name]['volume_mm3']:9.0f} mm3  print size "
              + " x ".join(f"{v:.1f}" for v in report[name]["print_size"]))
    return report


def export_assembly():
    children = []
    for name, shape in {**parts(0, 0), **components(0, 0)}.items():
        if name.endswith("keepout"):
            continue
        shape.label = name
        children.append(shape)
    write_step(Compound(children=children, label="camx-mini"), OUT / "camx-mini-assembly.step")


def main():
    report = export_parts()
    export_assembly()
    worst = checks.interference()
    over = {k: v for k, v in worst.items() if v[0] >= 1.0 and k not in checks.PRESS_FITS}
    max_probe = max((v for pan in checks.PANS for tilt in checks.TILTS
                     for v in checks.bore_probe(pan, tilt).values()), default=0.0)
    paths = cable.stored_paths()
    validation = {
        "name": P["name"],
        "envelope_at_rest": checks.envelope(0, 0),
        "targets": {"footprint_max": [92, 92], "height_max": 135},
        "printed_parts": report,
        "pan": {"ratio": RATIO, "half_steps_per_rev": RATIO * P["motor"]["half_steps_per_rev"],
                "range_deg": [P["pan"]["minimum"], P["pan"]["maximum"]], **checks.gear_geometry()},
        "tilt": {"ratio": 1, "half_steps_per_rev": P["motor"]["half_steps_per_rev"],
                 "range_deg": [P["tilt"]["minimum"], P["tilt"]["maximum"]],
                 "mechanical_range_deg": [P["tilt"]["minimum"], P["tilt"]["mechanical_maximum"]]},
        "gear_mesh_clearance_mm": {f"{d:+.1f}": checks.mesh_clearance(d) for d in (-0.2, 0.0, 0.2)},
        "camera_cable": {"bend_radius_min": min(cable.min_bend_radius(p) for p in paths.values()),
                         "free_length_mm": {t: cable.free_length(p) for t, p in sorted(paths.items())},
                         "max_rear_extent_y": checks.rear_extent(), "usable_tilt_deg": checks.CABLE_TILTS},
        "cradle_insertion": dict(zip(("overlap_mm3", "slide_needed"), checks.cradle_insertion(checks.arm_gap())),
                                 arm_gap=checks.arm_gap()),
        "clip": dict(zip(("lift_overlap_mm3", "push_on_overlap_mm3"), checks.clip_fit())),
        "bore_probe": {"diameter": checks.PROBE_D, "poses": "all sweep poses",
                       "max_intersection_mm3": max_probe},
        "holes": [{"name": n, "nominal": d, "undersize_probe_mm3": a, "oversize_probe_mm3": b}
                  for n, d, a, b in checks.holes()],
        "interference": {
            "poses": {"pan_deg": checks.PANS, "tilt_deg": checks.TILTS},
            "limit_mm3": 1.0,
            "pairs_with_overlapping_bounds": len(worst),
            "failing_pairs": {k: v[0] for k, v in over.items()},
            "press_fits_mm3": {k: worst[k][0] for k in checks.PRESS_FITS},
            "worst": sorted(([k, round(v[0], 4), v[1], v[2]] for k, v in worst.items()),
                            key=lambda r: -r[1])[:12],
        },
    }
    (OUT / "validation.json").write_text(json.dumps(rounded(validation), indent=2))
    env = validation["envelope_at_rest"]
    print(f"envelope {env['width_x']:.1f} x {env['depth_y']:.1f} x {env['height']:.1f} mm, "
          f"failing interference pairs: {len(over)}")
    leaky = [n for n, r in report.items() if not r["stl_watertight"]]
    if over or leaky:
        raise SystemExit(f"interference above 1 mm^3: {over}; STL not watertight: {leaky}")


if __name__ == "__main__":
    main()
