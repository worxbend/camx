"""Assembly checks measured on placed solids (not re-read parameters)."""
import pytest

from cad.camx_mini import P, cable, checks
from cad.camx_mini.assembly import components, parts


def test_sweep_covers_required_poses():
    assert checks.TILTS[0] == -30 and checks.TILTS[-1] == 90 and len(checks.TILTS) == 13
    assert checks.PANS == [-170, 0, 170]
    # every usable tilt has a computed camera cable path, and the sweep places it
    assert sorted(cable.stored_paths()) == checks.CABLE_TILTS
    for tilt in checks.CABLE_TILTS:
        assert "camera_cable_keepout" in components(0, tilt)


def test_no_pairwise_interference(interference):
    failing = {k: v for k, v in interference.items() if v[0] >= 1.0 and k not in checks.PRESS_FITS}
    assert not failing, failing


def test_press_fits_really_interfere(interference):
    for pair in checks.PRESS_FITS:
        assert 0.5 < interference[pair][0] < 10.0, (pair, interference[pair])


def test_sweep_actually_compared_moving_pairs(interference):
    # guards against a sweep that silently skips everything
    for pair in ("cradle|turret", "camera|turret", "pan_pinion|turret", "spindle|turret", "camera|cradle",
                 "camera_cable_keepout|turret", "camera_cable_keepout|cradle", "camera|camera_cable_keepout",
                 "screws_base|spindle", "pan_motor|screws_base", "screws_tilt|turret", "retaining_clip|turret"):
        assert pair in interference, pair


def test_gear_center_distance_and_coaxiality():
    g = checks.gear_geometry()
    pan = P["pan"]
    assert g["center_distance"] == pytest.approx(pan["module"] * (pan["ring_teeth"] - pan["pinion_teeth"]) / 2, abs=1e-3)
    assert g["pinion_shaft_offset"] < 1e-3
    assert g["ring_axis_offset"] < 1e-3


@pytest.mark.parametrize("pan", checks.PANS)
def test_spindle_bore_unobstructed(pan):
    for tilt in checks.TILTS:
        hits = checks.bore_probe(pan, tilt)
        assert max(hits.values(), default=0.0) < 1e-3, (tilt, hits)


def test_bore_probe_detects_a_plug():
    from cad.camx_mini.geometry import cyl
    from cad.camx_mini.layout import Z_TOP, Z_UNDER
    probe = cyl(checks.PROBE_D, Z_TOP + 1 - (Z_UNDER - 10), z=Z_UNDER - 10)
    plug = cyl(20, 1, z=Z_TOP - 5)
    assert (probe & plug).volume > 100


def test_footprint_and_height_targets():
    env = checks.envelope(0, 0)
    assert env["width_x"] <= 92.0 + 1e-3
    assert env["depth_y"] <= 92.0 + 1e-3
    assert env["height"] <= 135.0


def test_fastener_holes_match_nominal_diameters():
    for name, d, under, over in checks.holes():
        assert under < 1e-3, f"{name}: hole smaller than {d}"
        assert over > 0.05, f"{name}: hole larger than {d} + 0.3"


def test_camera_is_balanced_on_tilt_axis():
    from cad.camx_mini.assembly import frames, _camera_body
    from cad.camx_mini.layout import X_CAM, Z_TILT
    c = (frames(0, 0)["tilt"] * _camera_body()).center()
    assert abs(c.Y) < 0.5 and abs(c.Z - Z_TILT) < 0.5 and abs(c.X - X_CAM) < 0.5


def test_tilt_shaft_and_journal_share_the_axis():
    from cad.camx_mini.geometry import xcyl
    from cad.camx_mini.layout import U_TIP, X_CAM, Z_TILT
    shaft = components(0, 0)["tilt_motor"] & xcyl(12, 3, X_CAM + U_TIP, 0, Z_TILT)
    c = shaft.center()
    assert abs(c.Y) < 1e-3 and abs(c.Z - Z_TILT) < 1e-3
    # the cradle socket wraps the shaft tip: the cradle must be present around it
    ring = parts(0, 0)["cradle"] & (xcyl(9, 2, X_CAM + U_TIP, 0, Z_TILT) - xcyl(6, 2, X_CAM + U_TIP, 0, Z_TILT))
    assert ring.volume > 10


def test_pod_shell_has_no_breakthrough():
    """Cavities inside the pod (motor bore roof, hub pocket) must not pierce its outer wall."""
    from cad.camx_mini.geometry import xcyl
    from cad.camx_mini.layout import R_POD, U_POD_END, U_POD_IN, X_CAM, Z_POD
    x0, length = X_CAM + U_POD_IN + 2.5, U_POD_END - U_POD_IN - 5
    shell = xcyl(2 * R_POD - 0.1, length, x0, 0, Z_POD) - xcyl(2 * R_POD - 2.0, length + 2, x0 - 1, 0, Z_POD)
    upper = shell & cyl_box_above(Z_POD - 5)
    got = parts(0, 0)["turret"] & upper
    assert got.volume == pytest.approx(upper.volume, rel=1e-3)


def cyl_box_above(z):
    from cad.camx_mini.geometry import box
    return box(400, 400, 200, z=z)


def test_cable_passages_are_free():
    shapes = {**parts(0, 0), **components(0, 0)}
    for keepout in ("cable_keepout", "tilt_lead_keepout", "usb_plug_keepout"):
        for name, s in shapes.items():
            if name.endswith("keepout"):
                continue
            hit = s & shapes[keepout]
            assert hit is None or hit.volume < 1e-3, (keepout, name)


def test_gear_mesh_clear_over_one_tooth_pitch():
    pitch = 360 / P["pan"]["ring_teeth"]
    for i in range(10):
        placed = parts(i * pitch / 10, 0)
        hit = placed["pan_pinion"] & placed["turret"]
        assert hit is None or hit.volume < 1e-3, i


@pytest.mark.parametrize("delta", [-0.2, 0.0, 0.2])
def test_gear_mesh_tolerates_centre_distance_error(delta):
    # the pan motor boss locates to +-0.1 mm; the mesh must stay clear well beyond that
    assert checks.mesh_clearance(delta) > 0.02


def test_cradle_drops_in_without_flexing_the_arm():
    overlap, slide_needed = checks.cradle_insertion(checks.arm_gap())
    assert slide_needed < checks.arm_gap()
    assert overlap < 1e-3
    blocked, _ = checks.cradle_insertion(0.0)
    assert blocked > 1.0  # the check can see a blocked path


def test_clip_pushes_on_and_retains():
    retained, push = checks.clip_fit()
    assert retained > 5.0  # lifting the clip by the land height runs it into the spindle land
    assert push < 1e-3  # pushing it down through the centre opening touches no turret material


def test_camera_cable_paths_respect_bend_radius_and_end_in_the_bore():
    from cad.camx_mini.layout import Z_UNDER
    for tilt, pts in cable.stored_paths().items():
        assert cable.min_bend_radius(pts) >= cable.BEND_R, tilt
        start, direction = cable.exit_pose(tilt)
        assert max(abs(a - b) for a, b in zip(pts[0], start)) < 1e-6, tilt
        end = pts[-1]
        assert abs(end[0]) < 1e-9 and abs(end[1]) < 1e-9 and end[2] > Z_UNDER, tilt


def test_camera_cable_stays_inside_the_base_circle():
    assert checks.rear_extent() <= P["base"]["diameter"] / 2
