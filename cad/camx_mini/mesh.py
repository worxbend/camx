"""Tessellate build123d shapes into trimesh meshes (used for STL export, tests and renders)."""
import numpy as np
import trimesh
from OCP.BRepMesh import BRepMesh_IncrementalMesh


def to_trimesh(shape, tolerance=0.05, angular=0.2):
    # One absolute-deflection mesh pass; build123d's export_stl runs Perform twice and
    # occasionally leaves faces without triangulation on filleted booleans.
    BRepMesh_IncrementalMesh(shape.wrapped, tolerance, False, angular, True)
    verts, faces = shape.tessellate(tolerance, angular)
    return trimesh.Trimesh(np.array([(v.X, v.Y, v.Z) for v in verts]), np.array(faces), process=True)
