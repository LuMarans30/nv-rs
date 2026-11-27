"""Drop a real FalloutNV convex clutter NIF on a packed collision mesh in native Jolt."""
import argparse
import ctypes as C
import io
import math
import subprocess
import time

# PyFFI 2.2.3 still uses the pre-3.8 timer name during schema initialization.
if not hasattr(time, "clock"):
    time.clock = time.perf_counter
from pyffi.formats.nif import NifFormat as Nif

M = 0.1  # metres per Havok unit, NOT metres per NiAVObject unit
BAD_ID = 0xFFFFFFFF


class Vec(C.Structure):
    _fields_ = [(axis, C.c_float) for axis in "xyz"]


class Pose(C.Structure):
    _fields_ = [("p", Vec)] + [(axis, C.c_float) for axis in ("qx", "qy", "qz", "qw")]


class Body(C.Structure):
    _fields_ = [(key, C.c_float) for key in ("mass", "friction", "restitution", "linear", "angular")]
    _fields_ += [("center", Vec), ("inertia", Vec)]


class Hit(C.Structure):
    _fields_ = [("body", C.c_uint32), ("fraction", C.c_float)]


def backend(path):
    lib = C.CDLL(str(path))
    world, u32, f, ptr = C.c_void_p, C.c_uint32, C.c_float, C.POINTER
    for name, result, args in [
        ("create", world, []), ("destroy", None, [world]),
        ("add_mesh", u32, [world, ptr(Vec), u32, ptr(u32), u32, Vec, f, f]),
        ("add_hull", u32, [world, ptr(Vec), u32, Vec, ptr(Body)]),
        ("ray", C.c_int, [world, Vec, Vec, ptr(Hit)]), ("step", C.c_int, [world, f]),
        ("pose", C.c_int, [world, u32, ptr(Pose), ptr(C.c_int)]),
        ("remove", C.c_int, [world, u32]),
    ]:
        fn = getattr(lib, "nvj_" + name)
        fn.argtypes, fn.restype = args, result
    return lib


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def read_body(member, archive, path):
    data = Nif.Data()
    data.read(io.BytesIO(subprocess.check_output([member, archive, path])))
    require((data.version, data.user_version, data.user_version_2) == (0x14020007, 11, 34),
            f"{path}: unsupported NIF version")
    require(len(data.roots) == 1 and isinstance(data.roots[0], Nif.NiAVObject), f"{path}: expected one scene root")
    root = data.roots[0]
    bodies = [b for b in data.blocks if isinstance(b, Nif.bhkRigidBody)]
    require(len(bodies) == 1 and type(root.collision_object) is Nif.bhkCollisionObject
            and bodies[0] is root.collision_object.body, f"{path}: expected one root collision body")
    b = bodies[0]
    # An ordinary bhkRigidBody follows its node; its serialized translation is NOT a child transform.
    identity = [[1, 0, 0], [0, 1, 0], [0, 0, 1]]
    require(type(b) is Nif.bhkRigidBody and not b.num_constraints and root.scale == 1
            and root.translation.as_tuple() == (0, 0, 0) and root.rotation.as_list() == identity,
            f"{path}: transformed body, constraint or nonidentity root not supported")
    return b


def metres(v):
    return Vec(v.x * M, v.y * M, v.z * M)


def points(data):
    return (Vec * len(data))(*(metres(v) for v in data))


def static_mesh(b):
    require(b.mass == 0 and b.motion_system == 7, "expected a fixed body")
    shape = b.shape.shape if type(b.shape) is Nif.bhkMoppBvTreeShape else b.shape
    require(type(shape) is Nif.bhkPackedNiTriStripsShape, f"unsupported static shape: {type(shape).__name__}")
    require(shape.scale.as_tuple() == (1, 1, 1), "scaled packed mesh not supported")
    data = shape.data
    require(data and data.num_sub_shapes == 1 and data.sub_shapes[0].havok_col_filter.layer == 1,
            "expected a single static collision subshape")
    verts = points(data.vertices)
    indices = (C.c_uint32 * (3 * len(data.triangles)))(*(index for t in data.triangles
               for index in (t.triangle.v_1, t.triangle.v_2, t.triangle.v_3)))
    return verts, indices


def clutter(b):
    require(type(b.shape) is Nif.bhkConvexVerticesShape, f"unsupported dynamic shape: {type(b.shape).__name__}")
    require(b.motion_system == 4 and b.mass > 0, "expected a dynamic box-inertia clutter body")
    inertia = b.inertia.as_list()
    require(all(inertia[i][j] == 0 for i in range(3) for j in range(3) if i != j),
            "non-diagonal inertia not supported")
    props = Body(b.mass, b.friction, b.restitution, b.linear_damping, b.angular_damping,
                 metres(b.center), Vec(*(inertia[i][i] * M * M for i in range(3))))
    return points(b.shape.vertices), props


def simulate(lib, w, support, item):
    vs, ix = static_mesh(support)
    hull, props = clutter(item)
    fixed = lib.nvj_add_mesh(w, vs, len(vs), ix, len(ix) // 3, Vec(), support.friction, support.restitution)
    require(fixed != BAD_ID, "Jolt rejected the mesh")
    print(f"Static mesh: {len(vs)} vertices, {len(ix) // 3} triangles; clutter: {len(hull)} hull vertices")
    # Ask Jolt for a supporting surface. Do not replace missing triangles with a floor.
    x, y = ((min(getattr(v, k) for v in vs) + max(getattr(v, k) for v in vs)) / 2 for k in "xy")
    top = max(v.z for v in vs) + 2
    distance = top - min(v.z for v in vs) + 1
    hit = Hit()
    require(lib.nvj_ray(w, Vec(x, y, top), Vec(0, 0, -distance), C.byref(hit)) and hit.body == fixed,
            "no supporting triangle under mesh centre")
    surface = top - distance * hit.fraction
    spawn = Vec(x, y, surface + 1 - min(v.z for v in hull))
    dynamic = lib.nvj_add_hull(w, hull, len(hull), spawn, C.byref(props))
    require(dynamic != BAD_ID, "Jolt rejected the hull or its mass properties")
    pose, awake = Pose(), C.c_int()
    for step in range(1, 601):
        require(lib.nvj_step(w, 1 / 60), "world step failed")
        require(lib.nvj_pose(w, dynamic, C.byref(pose), C.byref(awake)), "lost clutter body")
        require(math.isfinite(pose.p.z) and pose.p.z > surface - 1, "clutter fell through support")
        if not awake.value:
            break
    require(not awake.value and pose.p.z < spawn.z - 0.5, "clutter did not fall and go to sleep")
    origin = Vec(pose.p.x, pose.p.y, top)
    delta = Vec(0, 0, -distance)
    require(lib.nvj_ray(w, origin, delta, C.byref(hit)) and hit.body == dynamic, "ray missed settled clutter")
    print(f"Asleep at step {step}; surface Z {surface:.4f} m, object origin Z {pose.p.z:.4f} m")
    require(lib.nvj_remove(w, dynamic) and not lib.nvj_pose(w, dynamic, C.byref(pose), C.byref(awake)),
            "removed body ID still resolves")
    require(lib.nvj_ray(w, origin, delta, C.byref(hit)) and hit.body == fixed, "ray did not recover support")
    require(lib.nvj_remove(w, fixed) and not lib.nvj_ray(w, origin, delta, C.byref(hit)), "mesh survived unload")
    print("Ray: clutter -> supporting mesh -> miss after unload")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", help="Fallout - Meshes.bsa")
    parser.add_argument("--member", required=True, help="path to the crates/bsa member example")
    parser.add_argument("--lib", required=True, help="path to the native nv-jolt library")
    parser.add_argument("--static", default="meshes/furniture/table01.nif")
    parser.add_argument("--clutter", default="meshes/clutter/cafeteria/coffeemug01.nif")
    args = parser.parse_args()
    support, item = (read_body(args.member, args.archive, name) for name in (args.static, args.clutter))
    lib = backend(args.lib)
    world = lib.nvj_create()
    try:
        simulate(lib, world, support, item)
    finally:
        lib.nvj_destroy(world)


if __name__ == "__main__":
    main()
