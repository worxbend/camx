"""Every printed part is one valid closed solid and fits the A1 mini bed as oriented for print."""
import pytest

from cad.camx_mini import P
from cad.camx_mini.assembly import PRINTED, print_oriented
from cad.camx_mini.mesh import to_trimesh

BED = P["printer"]


@pytest.mark.parametrize("name", list(PRINTED))
def test_single_valid_closed_solid(name):
    shape = print_oriented(name)
    assert shape.is_valid
    assert len(shape.solids()) == 1
    assert shape.volume > 0
    mesh = to_trimesh(shape, 0.05, 0.2)
    assert mesh.is_watertight
    assert mesh.volume == pytest.approx(shape.volume, rel=0.02)


@pytest.mark.parametrize("name", list(PRINTED))
def test_fits_bed_in_print_orientation(name):
    bb = print_oriented(name).bounding_box()
    usable = [BED["bed"][0] - 2 * BED["margin"], BED["bed"][1] - 2 * BED["margin"], BED["bed"][2]]
    assert abs(bb.min.Z) < 1e-6  # sits on the bed
    assert bb.size.X <= usable[0] and bb.size.Y <= usable[1] and bb.size.Z <= usable[2]


@pytest.mark.parametrize("name", list(PRINTED))
def test_stl_size_reasonable(name):
    from cad.export import STL_TOL
    faces = len(to_trimesh(print_oriented(name), *STL_TOL).faces)
    assert 84 + 50 * faces < 3_000_000  # binary STL bytes
