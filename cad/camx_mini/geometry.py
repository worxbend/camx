"""Small construction helpers. Box/cylinder z arguments are bottom faces."""
from build123d import Align, Box, Cylinder, Edge, Face, Pos, Rot, Wire, extrude

BOTTOM = (Align.CENTER, Align.CENTER, Align.MIN)


def box(w, d, h, x=0, y=0, z=0):
    return Pos(x, y, z) * Box(w, d, h, align=BOTTOM)


def cyl(d, h, x=0, y=0, z=0):
    return Pos(x, y, z) * Cylinder(d / 2, h, align=BOTTOM)


def tube(od, bore, h, x=0, y=0, z=0):
    return cyl(od, h, x, y, z) - cyl(bore, h + 2, x, y, z - 1)


def along_x(shape, x=0, y=0, z=0):
    """Turn a +Z-built shape so its axis runs +X, then move its base to (x, y, z)."""
    return Pos(x, y, z) * Rot(0, 90, 0) * shape


def xcyl(d, length, x, y, z):
    return along_x(cyl(d, length), x, y, z)


def double_d(d, flats, h, x=0, y=0, z=0):
    """28BYJ-48 style shaft section: round with two flats facing +-X."""
    return cyl(d, h, x, y, z) & box(flats, d + 1, h, x, y, z)


def teardrop_x(d, length, x, y, z):
    """Horizontal hole along +X: circle with a 45 deg roof so it prints without support."""
    r = d / 2
    k = r * 0.7071
    p1, p2, apex = (0, k, k), (0, -k, k), (0, 0, r * 1.4142)
    wire = Wire([Edge.make_three_point_arc(p1, (0, 0, -r), p2), Edge.make_line(p2, apex), Edge.make_line(apex, p1)])
    return Pos(x, y, z) * extrude(Face(wire), length, dir=(1, 0, 0))
