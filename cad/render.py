"""Studio-style PNG renders of CAMX Mini (numpy z-buffer rasteriser, saved with matplotlib).

Run from the repository root:  cad/.venv/bin/python -m cad.render
"""
from pathlib import Path

import matplotlib
import numpy as np
import trimesh
from build123d import Box, Pos
from scipy.ndimage import gaussian_filter

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402


from cad.camx_mini import P  # noqa: E402
from cad.camx_mini.assembly import components, parts  # noqa: E402
from cad.camx_mini.layout import R_OUT, X_CAM, Z_TILT  # noqa: E402
from cad.camx_mini.mesh import to_trimesh  # noqa: E402

OUT = Path(__file__).resolve().parent.parent / "docs" / "images"
S = P["style"]
SHELL, GRAPHITE, ACCENT, CAMERA = S["shell"], S["graphite"], S["accent"], S["camera"]
LOOK = {  # part -> (colour, specular strength, shininess)
    "base_shell": (SHELL, 0.18, 30), "bottom_plate": (GRAPHITE, 0.1, 20), "turret": (SHELL, 0.18, 30),
    "cradle": (SHELL, 0.18, 30), "pod_cap": (ACCENT, 0.9, 50), "pivot_pin": (SHELL, 0.18, 30),
    "spindle": ("#9a9da3", 0.3, 40), "retaining_clip": ("#9a9da3", 0.3, 40), "pan_pinion": ("#d8d4cc", 0.3, 40),
    "camera": (CAMERA, 0.5, 90), "lens": ("#0b0c0e", 0.9, 160), "lens_ring": ("#55585e", 0.7, 90),
    "pan_motor": ("#7f8aa0", 0.3, 40), "tilt_motor": ("#7f8aa0", 0.3, 40),
    "driver_lower": ("#3f7a5a", 0.2, 30), "driver_upper": ("#3f7a5a", 0.2, 30),
    "esp32": ("#2a2c33", 0.3, 40), "usb_c_board": ("#4a4f5a", 0.3, 40), "camera_cable": ("#2b2c30", 0.4, 60),
    "screws_base": ("#b8bcc2", 0.6, 80), "screws_tilt": ("#b8bcc2", 0.6, 80),
}
# section cut faces: one distinct colour per part so neighbouring parts stay apart
CUT = {"base_shell": "#de8f4e", "bottom_plate": "#8a5a44", "spindle": "#4f86c6", "retaining_clip": "#e0b43c",
       "pan_pinion": "#6aa86a", "turret": "#b9504a", "pod_cap": "#e3a857", "pivot_pin": "#9b6fc0",
       "cradle": "#3f9e9a", "camera": "#55585e"}


def rgb(h):
    h = h.lstrip("#")
    return np.array([int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)])


def mesh_of(shape, tol=0.06):
    return trimesh.graph.smooth_shade(to_trimesh(shape, tol, 0.2), angle=np.radians(35))


def camera_cosmetics(frame):
    """Lens and bezel ring on the camera front, for the renders only."""
    from build123d import Cylinder, Rot
    cam = P["camera"]
    y = -cam["depth"] / 2
    lens = Pos(0, y, 4) * Rot(90, 0, 0) * Cylinder(6.5, 0.6)
    ring = Pos(0, y, 4) * Rot(90, 0, 0) * (Cylinder(9.5, 0.4) - Cylinder(6.6, 1))
    return {"lens": frame * lens, "lens_ring": frame * ring}


class Camera:
    def __init__(self, azim, elev, target, dist, fov_deg, size):
        a, e = np.radians(azim), np.radians(elev)
        fwd = -np.array([np.cos(e) * np.sin(a), -np.cos(e) * np.cos(a), np.sin(e)])
        self.pos = np.asarray(target) - fwd * dist
        right = np.cross(fwd, [0, 0, 1])
        right /= np.linalg.norm(right)
        up = np.cross(right, fwd)
        self.R = np.stack([right, up, fwd])
        self.w, self.h = size
        self.f = 0.5 * self.h / np.tan(np.radians(fov_deg) / 2)

    def project(self, pts):
        c = (pts - self.pos) @ self.R.T
        z = c[:, 2]
        return np.stack([self.w / 2 + self.f * c[:, 0] / z, self.h / 2 - self.f * c[:, 1] / z, z], 1)


def rasterise(cam, items):
    """items: list of (vertices, faces, normals, material id). Returns depth, normal, id, world buffers."""
    H, W = cam.h, cam.w
    depth = np.full((H, W), np.inf)
    nbuf = np.zeros((H, W, 3))
    ibuf = np.full((H, W), -1, int)
    wbuf = np.zeros((H, W, 3))
    for v, f, n, mid in items:
        s = cam.project(v)
        tri = s[f]
        area = (tri[:, 1, 0] - tri[:, 0, 0]) * (tri[:, 2, 1] - tri[:, 0, 1]) - \
               (tri[:, 2, 0] - tri[:, 0, 0]) * (tri[:, 1, 1] - tri[:, 0, 1])
        keep = (area < -1e-9) & (tri[:, :, 2].min(1) > 1)
        for t_idx in np.nonzero(keep)[0]:
            (x0, y0, z0), (x1, y1, z1), (x2, y2, z2) = tri[t_idx]
            xa, xb = int(max(min(x0, x1, x2), 0)), int(min(max(x0, x1, x2) + 1, W))
            ya, yb = int(max(min(y0, y1, y2), 0)), int(min(max(y0, y1, y2) + 1, H))
            if xa >= xb or ya >= yb:
                continue
            gx, gy = np.meshgrid(np.arange(xa, xb) + 0.5, np.arange(ya, yb) + 0.5)
            ar = area[t_idx]
            w0 = ((x1 - gx) * (y2 - gy) - (x2 - gx) * (y1 - gy)) / ar
            w1 = ((x2 - gx) * (y0 - gy) - (x0 - gx) * (y2 - gy)) / ar
            w2 = 1 - w0 - w1
            inside = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6)
            if not inside.any():
                continue
            z = w0 * z0 + w1 * z1 + w2 * z2
            sub = depth[ya:yb, xa:xb]
            m = inside & (z < sub)
            if not m.any():
                continue
            sub[m] = z[m]
            ibuf[ya:yb, xa:xb][m] = mid
            vi = f[t_idx]
            nn = w0[..., None] * n[vi[0]] + w1[..., None] * n[vi[1]] + w2[..., None] * n[vi[2]]
            nbuf[ya:yb, xa:xb][m] = nn[m]
            ww = w0[..., None] * v[vi[0]] + w1[..., None] * v[vi[1]] + w2[..., None] * v[vi[2]]
            wbuf[ya:yb, xa:xb][m] = ww[m]
    return depth, nbuf, ibuf, wbuf


def shade(cam, depth, nbuf, ibuf, wbuf, mats, shadow):
    H, W = ibuf.shape
    yy = np.linspace(0, 1, H)[:, None, None]
    img = (1 - yy) * rgb("#f6f5f2") + yy * rgb("#e2e0db") + np.zeros((H, W, 3))
    img *= 1 - 0.32 * shadow[..., None]
    hit = ibuf >= 0
    n = nbuf[hit]
    n /= np.linalg.norm(n, axis=1, keepdims=True) + 1e-12
    view = cam.pos - wbuf[hit]
    view /= np.linalg.norm(view, axis=1, keepdims=True)
    flip = (n * view).sum(1) < 0
    n[flip] *= -1
    col = np.array([m[0] for m in mats])[ibuf[hit]]
    ks = np.array([m[1] for m in mats])[ibuf[hit]]
    sh = np.array([m[2] for m in mats])[ibuf[hit]]
    lights = [(np.array([0.55, -0.7, 0.75]), 0.62), (np.array([-0.9, -0.4, 0.35]), 0.22),
              (np.array([0.2, 0.9, 0.5]), 0.30), (np.array([-0.3, 0.8, -0.45]), 0.16)]
    sky = 0.5 + 0.5 * n[:, 2]
    light = 0.24 * (0.7 + 0.3 * sky)[:, None]
    spec = np.zeros(len(n))
    for d, k in lights:
        d = d / np.linalg.norm(d)
        wrap = np.clip(((n @ d) + 0.25) / 1.25, 0, 1)
        light = light + (k * wrap)[:, None]
        h = d + view
        h /= np.linalg.norm(h, axis=1, keepdims=True)
        spec += k * np.clip((n * h).sum(1), 0, 1) ** sh
    fres = (1 - np.clip((n * view).sum(1), 0, 1)) ** 4
    c = col * light + (ks * spec)[:, None] + (0.10 * fres)[:, None]
    # depth-based ambient occlusion: darken pixels that sit behind their neighbourhood
    d = np.where(hit, depth, np.nanmax(depth[hit]) + 50)
    ao = np.clip((d - gaussian_filter(d, 6)) / 6.0, 0, 1)
    c *= (1 - 0.35 * ao[hit])[:, None]
    img[hit] = np.clip(c, 0, 1)
    # thin silhouette/crease lines for a crisp product look
    edge = (np.abs(gaussian_filter(d, 0.8) - d) > 1.2) & hit
    img[edge] *= 0.82
    return img


def ground_shadow(cam, radius, ss):
    ang = np.linspace(0, 2 * np.pi, 96)
    ring = np.stack([radius * np.cos(ang), radius * np.sin(ang), np.zeros_like(ang)], 1)
    v = np.vstack([[0, 0, 0.0], ring])
    f = np.array([[0, i + 1, (i + 1) % 96 + 1] for i in range(96)])
    _, _, ib, _ = rasterise(cam, [(v, f[:, ::-1], np.tile([0, 0, 1.0], (len(v), 1)), 0),
                                  (v, f, np.tile([0, 0, 1.0], (len(v), 1)), 0)])
    return gaussian_filter((ib >= 0).astype(float), 10 * ss)


def render(shapes, path, azim, elev, target, dist, fov=24, size=(1400, 1050), ss=2, cut=None):
    cam = Camera(azim, elev, target, dist, fov, (size[0] * ss, size[1] * ss))
    items, mats = [], []
    for name, shape in shapes.items():
        m = mesh_of(shape)
        colour, ks, shin = LOOK.get(name, (SHELL, 0.2, 30))
        mats.append((rgb(colour), ks, shin))
        mid = len(mats) - 1
        if cut is None:
            items.append((m.vertices, m.faces, m.vertex_normals, mid))
            continue
        on_cut = (np.abs(m.triangles_center[:, 1] - cut) < 1e-3) & (np.abs(m.face_normals[:, 1]) > 0.99)
        mats.append((rgb(CUT.get(name, "#8d8f94")), 0.02, 10))
        for sel, idx in ((~on_cut, mid), (on_cut, len(mats) - 1)):
            if sel.any():
                items.append((m.vertices, m.faces[sel], m.vertex_normals, idx))
    depth, nbuf, ibuf, wbuf = rasterise(cam, items)
    img = shade(cam, depth, nbuf, ibuf, wbuf, mats, ground_shadow(cam, R_OUT + 3, ss))
    img = img.reshape(size[1], ss, size[0], ss, 3).mean((1, 3))
    path.parent.mkdir(parents=True, exist_ok=True)
    plt.imsave(path, img)
    print(f"wrote {path} ({path.stat().st_size // 1024} KB)")


def scene(pan, tilt, inside=False):
    shapes = dict(parts(pan, tilt))
    comps = components(pan, tilt)
    shapes["camera"] = comps["camera"]
    from cad.camx_mini.assembly import frames
    shapes.update(camera_cosmetics(frames(pan, tilt)["tilt"]))
    if "camera_cable_keepout" in comps:  # drawn at its keep-out size along the computed path
        shapes["camera_cable"] = comps["camera_cable_keepout"]
    if inside:
        shapes.update({k: v for k, v in comps.items() if k != "camera" and not k.endswith("keepout")})
    return shapes


def exploded():
    pose = scene(0, 0, inside=True)
    for k in ("camera_cable", "screws_base", "screws_tilt"):
        pose.pop(k)
    lift = {"bottom_plate": -74, "driver_lower": -48, "esp32": -48, "usb_c_board": -48, "driver_upper": -30,
            "pan_motor": -20, "spindle": 20, "retaining_clip": 36, "pan_pinion": 10, "turret": 52,
            "pod_cap": 52, "pivot_pin": 52, "tilt_motor": 52, "cradle": 86, "camera": 120, "lens": 120,
            "lens_ring": 120}
    side = {"pod_cap": 52, "tilt_motor": 30, "pivot_pin": -22, "pan_motor": 28}
    return {k: Pos(side.get(k, 0), 0, lift.get(k, 0)) * v for k, v in pose.items()}


def section():
    half = Pos(0, -100, 0) * Box(400, 200, 400)
    shapes = scene(0, 0, inside=True)
    return {k: v - half for k, v in shapes.items() if (v - half).volume > 1e-3}


def main():
    zc = Z_TILT * 0.6
    render(scene(-18, 10), OUT / "hero.png", azim=35, elev=17, target=(X_CAM * 0.2, 0, zc), dist=450)
    render(scene(0, 0), OUT / "front.png", azim=0, elev=4, target=(0, 0, zc), dist=430)
    render(scene(0, 0), OUT / "side.png", azim=90, elev=4, target=(0, 0, zc), dist=430)
    render(scene(0, 20), OUT / "rear.png", azim=215, elev=-20, target=(0, 0, zc), dist=450)
    render(exploded(), OUT / "exploded.png", azim=35, elev=14, target=(8, 0, 92), dist=880, size=(1050, 1400))
    render(section(), OUT / "section.png", azim=0, elev=0, target=(0, 0, zc), dist=430, cut=0.0)


if __name__ == "__main__":
    main()
