#include "backend.h"
#include <Jolt/Jolt.h>
#include <Jolt/Core/Factory.h>
#include <Jolt/Core/JobSystemSingleThreaded.h>
#include <Jolt/Core/TempAllocator.h>
#include <Jolt/Physics/Body/BodyCreationSettings.h>
#include <Jolt/Physics/Collision/BroadPhase/BroadPhaseLayerInterfaceTable.h>
#include <Jolt/Physics/Collision/BroadPhase/ObjectVsBroadPhaseLayerFilterTable.h>
#include <Jolt/Physics/Collision/CastResult.h>
#include <Jolt/Physics/Collision/ObjectLayerPairFilterTable.h>
#include <Jolt/Physics/Collision/RayCast.h>
#include <Jolt/Physics/Collision/Shape/ConvexHullShape.h>
#include <Jolt/Physics/Collision/Shape/MeshShape.h>
#include <Jolt/Physics/Collision/Shape/OffsetCenterOfMassShape.h>
#include <Jolt/Physics/Collision/Shape/SphereShape.h>
#include <Jolt/Physics/Constraints/ConstraintPart/ContactConstraintPart.h>
#include <Jolt/Physics/PhysicsSystem.h>
#include <Jolt/RegisterTypes.h>
#include <cmath>
#include <mutex>

using namespace JPH;
namespace {
constexpr ObjectLayer fixed = 0, moving = 1;
struct Runtime {
    Runtime() {
        RegisterDefaultAllocator();
        Factory::sInstance = new Factory;
        RegisterTypes();
    }
    ~Runtime() {
        UnregisterTypes();
        delete Factory::sInstance;
        Factory::sInstance = nullptr;
    }
};
void init_runtime() { static Runtime runtime; }
Vec3 vec(NvjVec v) { return Vec3(v.x, v.y, v.z); }
NvjVec lanes(Vec3Arg v) { return {v.GetX(), v.GetY(), v.GetZ()}; }
bool finite(NvjVec v) { return std::isfinite(v.x) && std::isfinite(v.y) && std::isfinite(v.z); }
bool material(float f, float r) { return std::isfinite(f) && f >= 0 && r >= 0 && r <= 1; }

// Reuse one unregistered body. Its centered sphere only supplies inertial
// properties; it never participates in a Jolt world, collision or queries.
struct FlightScratch {
    std::mutex mutex;
    BroadPhaseLayerInterfaceTable layers{1, 1};
    BodyManager bodies;
    Body *body;

    FlightScratch() {
        layers.MapObjectToBroadPhaseLayer(0, BroadPhaseLayer(0));
        bodies.Init(1, 1, layers);
        BodyCreationSettings settings(new SphereShape(1), RVec3::sZero(), Quat::sIdentity(),
                                      EMotionType::Dynamic, 0);
        body = bodies.AllocateBody(settings);
    }
    ~FlightScratch() { bodies.FreeBody(body); }
};

// Keep well outside any game-space values but reject inputs that could overflow
// Jolt's squared lengths (including the sum of velocity and gravity * dt).
constexpr float flight_limit = 1.0e15f;
bool bounded(float x) { return std::abs(x) <= flight_limit; }
bool bounded(NvjVec v) { return bounded(v.x) && bounded(v.y) && bounded(v.z); }
}

int nvj_free_step_v1(NvjFlight *m) {
    if (!m || !(m->dt > 0 && m->dt <= .1f) || !bounded(m->pose.p) || !bounded(m->linear)
        || !bounded(m->angular) || !bounded(m->gravity) || !(m->linear_drag >= 0)
        || !(m->angular_drag >= 0) || !bounded(m->linear_drag) || !bounded(m->angular_drag)
        || !(m->max_linear > 0) || !bounded(m->max_linear) || !(m->max_angular > 0)
        || !bounded(m->max_angular) || m->max_angular * m->dt >= JPH_PI) return 0;
    auto q = Quat(m->pose.qx, m->pose.qy, m->pose.qz, m->pose.qw);
    if (!(std::abs(q.LengthSq() - 1) <= 1.0e-3f)) return 0;

    init_runtime();
    static FlightScratch scratch;
    std::lock_guard lock(scratch.mutex);
    Body &body = *scratch.body;
    body.SetPositionAndRotationInternal(RVec3(vec(m->pose.p)), q.Normalized(), false);
    auto *props = body.GetMotionProperties();
    props->SetLinearDamping(m->linear_drag);
    props->SetAngularDamping(m->angular_drag);
    const auto linear = vec(m->linear), angular = vec(m->angular);
    // Set the incoming velocities verbatim; cap only after applying forces/drag.
    props->SetMaxLinearVelocity(JPH::max(m->max_linear, linear.Length()));
    props->SetMaxAngularVelocity(JPH::max(m->max_angular, angular.Length()));
    props->SetLinearVelocity(linear);
    props->SetAngularVelocity(angular);
    props->SetMaxLinearVelocity(m->max_linear);
    props->SetMaxAngularVelocity(m->max_angular);
    props->ApplyForceTorqueAndDragInternal(body.GetRotation(), vec(m->gravity), m->dt);
    body.AddRotationStep(props->GetAngularVelocity() * m->dt);
    body.AddPositionStep(props->GetLinearVelocity() * m->dt);

    const auto p = body.GetCenterOfMassPosition();
    q = body.GetRotation();
    m->pose = {{float(p.GetX()), float(p.GetY()), float(p.GetZ())}, q.GetX(), q.GetY(), q.GetZ(), q.GetW()};
    m->linear = lanes(props->GetLinearVelocity());
    m->angular = lanes(props->GetAngularVelocity());
    return 1;
}

int nvj_fixed_impact_v1(const NvjImpact *m, NvjImpactResult *out) {
    if (!m || !out || !bounded(m->arm) || !bounded(m->linear) || !bounded(m->angular)
        || !bounded(m->inverse_inertia[0]) || !bounded(m->inverse_inertia[1]) || !bounded(m->inverse_inertia[2])
        || !(m->inverse_mass > 0) || !bounded(m->inverse_mass) || !material(m->friction, m->restitution)
        || !bounded(m->friction) || !(m->max_impulse > 0 && std::isfinite(m->max_impulse))
        || !(m->separating_velocity < 0 && bounded(m->separating_velocity))) return 0;
    Vec3 n = vec(m->normal);
    if (!(std::abs(n.LengthSq() - 1) <= 1.0e-3f)) return 0;
    n = n.Normalized();
    const Vec3 arm = vec(m->arm);
    const Mat44 inertia(Vec4(vec(m->inverse_inertia[0]), 0), Vec4(vec(m->inverse_inertia[1]), 0),
                        Vec4(vec(m->inverse_inertia[2]), 0), Vec4(0, 0, 0, 1));
    Vec3 v = vec(m->linear), w = vec(m->angular);
    const float speed = (v + w.Cross(arm)).Dot(n);
    // A stale measurement or non-closing contact stays with the guest solver.
    if (!(speed < 0) || speed - m->separating_velocity > 1.0e-4f) return 0;
    const Vec3 t1 = n.GetNormalizedPerpendicular(), t2 = n.Cross(t1);
    const Vec3 zero = Vec3::sZero();
    const Mat44 no_inertia = Mat44::sZero();
    using Part = ContactConstraintPart<EMotionType::Static, EMotionType::Dynamic>;
    Part normal{}, friction1{}, friction2{};
    normal.CalculateConstraintProperties(0, no_inertia, zero, m->inverse_mass, inertia, arm, n,
                                         m->restitution * speed);
    friction1.CalculateConstraintProperties(0, no_inertia, zero, m->inverse_mass, inertia, arm, t1);
    friction2.CalculateConstraintProperties(0, no_inertia, zero, m->inverse_mass, inertia, arm, t2);
    if (!normal.IsActive() || !friction1.IsActive() || !friction2.IsActive()) return 0;

    Vec3 fixed_v = zero, fixed_w = zero;
    for (int i = 0; i < 8; ++i) {
        float impulse = normal.SolveVelocityConstraintGetTotalLambda(fixed_v, fixed_w, v, w, n);
        // Leave impulse limits and their callbacks entirely to Havok.
        if (!std::isfinite(impulse) || impulse >= m->max_impulse) return 0;
        normal.SolveVelocityConstraintApplyLambda(fixed_v, fixed_w, v, w, 0, m->inverse_mass, n,
                                                  JPH::max(0.0f, impulse));
        // Same circular Coulomb bound as Jolt's multi-point contact manager.
        float a = friction1.SolveVelocityConstraintGetTotalLambda(fixed_v, fixed_w, v, w, t1);
        float b = friction2.SolveVelocityConstraintGetTotalLambda(fixed_v, fixed_w, v, w, t2);
        float length = std::hypot(a, b), limit = m->friction * normal.GetTotalLambda();
        if (!std::isfinite(length) || !std::isfinite(limit)) return 0;
        if (length > limit) {
            a *= limit / length;
            b *= limit / length;
        }
        friction1.SolveVelocityConstraintApplyLambda(fixed_v, fixed_w, v, w, 0, m->inverse_mass, t1, a);
        friction2.SolveVelocityConstraintApplyLambda(fixed_v, fixed_w, v, w, 0, m->inverse_mass, t2, b);
    }
    float impulse = normal.GetTotalLambda();
    if (!(impulse > 0) || !bounded(lanes(v)) || !bounded(lanes(w))) return 0;
    *out = {lanes(v), lanes(w), impulse};
    return 1;
}

struct NvjWorld {
    BroadPhaseLayerInterfaceTable broad{2, 2};
    ObjectLayerPairFilterTable pairs{2};
    ObjectVsBroadPhaseLayerFilterTable filter;
    TempAllocatorMalloc temp;
    JobSystemSingleThreaded jobs{cMaxPhysicsJobs};
    PhysicsSystem system;

    // Build the static/moving tables before the derived broad-phase filter snapshots them.
    const ObjectLayerPairFilterTable &init_layers() {
        broad.MapObjectToBroadPhaseLayer(fixed, BroadPhaseLayer(0));
        broad.MapObjectToBroadPhaseLayer(moving, BroadPhaseLayer(1));
        pairs.EnableCollision(fixed, moving);
        pairs.EnableCollision(moving, moving);
        return pairs;
    }
    NvjWorld() : filter(broad, 2, init_layers(), 2) {
        system.Init(4096, 0, 8192, 8192, broad, filter, pairs);
        system.SetGravity(Vec3(0, 0, -9.81f));
    }
    bool has(uint32_t id) const {
        return !(id & BodyID::cBroadPhaseBit) && system.GetBodyLockInterfaceNoLock().TryGetBody(BodyID(id));
    }
};

NvjWorld *nvj_create() {
    init_runtime();
    return new NvjWorld;
}
void nvj_destroy(NvjWorld *w) { delete w; }

namespace {
// A unit quaternion within the same tolerance the flight bridge accepts; false otherwise.
bool placement(const NvjPose *pose, RVec3 &position, Quat &rotation) {
    if (!pose || !finite(pose->p)) return false;
    const Quat q(pose->qx, pose->qy, pose->qz, pose->qw);
    if (!std::isfinite(q.LengthSq()) || !(std::abs(q.LengthSq() - 1) <= 1.0e-3f)) return false;
    position = RVec3(vec(pose->p));
    rotation = q.Normalized();
    return true;
}
}

uint32_t nvj_add_mesh(NvjWorld *w, const NvjVec *v, uint32_t nv, const uint32_t *ix,
                      uint32_t nt, NvjVec p, float f, float r) {
    const NvjPose pose = {p, 0, 0, 0, 1};
    return nvj_add_mesh_v2(w, v, nv, ix, nt, &pose, f, r, 0);
}

uint32_t nvj_add_mesh_v2(NvjWorld *w, const NvjVec *v, uint32_t nv, const uint32_t *ix,
                         uint32_t nt, const NvjPose *pose, float f, float r, uint64_t owner) {
    RVec3 position;
    Quat rotation;
    if (!w || !v || !ix || nv < 3 || nv > 1000000 || !nt || nt > 1000000 || !material(f, r)
        || !placement(pose, position, rotation))
        return NVJ_INVALID_BODY;
    VertexList vertices;
    IndexedTriangleList triangles;
    vertices.reserve(nv);
    triangles.reserve(2 * nt);
    for (uint32_t i = 0; i < nv; ++i) {
        if (!finite(v[i])) return NVJ_INVALID_BODY;
        vertices.emplace_back(v[i].x, v[i].y, v[i].z);
    }
    for (uint32_t i = 0; i < nt; ++i, ix += 3) {
        if (ix[0] >= nv || ix[1] >= nv || ix[2] >= nv) return NVJ_INVALID_BODY;
        // Packed FNV collision is not consistently wound (even the two faces of
        // OffRmFloor01 oppose one another). Jolt simulation/CCD uses front faces.
        triangles.emplace_back(ix[0], ix[1], ix[2], 0);
        triangles.emplace_back(ix[0], ix[2], ix[1], 0);
    }
    auto shape = MeshShapeSettings(std::move(vertices), std::move(triangles)).Create();
    if (shape.HasError()) return NVJ_INVALID_BODY;
    BodyCreationSettings body(shape.Get(), position, rotation, EMotionType::Static, fixed);
    body.mFriction = f;
    body.mRestitution = r;
    body.mUserData = owner;
    return w->system.GetBodyInterface().CreateAndAddBody(body, EActivation::DontActivate).GetIndexAndSequenceNumber();
}

uint32_t nvj_add_hull(NvjWorld *w, const NvjVec *v, uint32_t n, NvjVec p, const NvjBody *b) {
    const NvjPose pose = {p, 0, 0, 0, 1};
    return nvj_add_hull_v2(w, v, n, &pose, b, 0);
}

uint32_t nvj_add_hull_v2(NvjWorld *w, const NvjVec *v, uint32_t n, const NvjPose *pose,
                         const NvjBody *b, uint64_t owner) {
    RVec3 position;
    Quat rotation;
    if (!w || !v || !b || n < 4 || n > 65536 || !placement(pose, position, rotation)
        || !finite(b->center) || !finite(b->inertia_diagonal)
        || !(b->mass > 0) || !std::isfinite(b->mass) || !material(b->friction, b->restitution)
        || !std::isfinite(b->linear_damping) || !(b->linear_damping >= 0)
        || !std::isfinite(b->angular_damping) || !(b->angular_damping >= 0)
        || vec(b->inertia_diagonal).ReduceMin() <= 0) return NVJ_INVALID_BODY;
    Array<Vec3> points;
    points.reserve(n);
    for (uint32_t i = 0; i < n; ++i) {
        if (!finite(v[i])) return NVJ_INVALID_BODY;
        points.push_back(vec(v[i]));
    }
    auto hull = ConvexHullShapeSettings(points, 0).Create(); // authored core; no Havok skin yet
    if (hull.HasError()) return NVJ_INVALID_BODY;
    const Shape *core = hull.Get();
    ShapeRefC shape = new OffsetCenterOfMassShape(core, vec(b->center) - core->GetCenterOfMass());
    BodyCreationSettings body(shape, position, rotation, EMotionType::Dynamic, moving);
    body.mUserData = owner;
    body.mMotionQuality = EMotionQuality::LinearCast;
    body.mFriction = b->friction;
    body.mRestitution = b->restitution;
    body.mLinearDamping = b->linear_damping;
    body.mAngularDamping = b->angular_damping;
    body.mOverrideMassProperties = EOverrideMassProperties::MassAndInertiaProvided;
    body.mMassPropertiesOverride.mMass = b->mass;
    body.mMassPropertiesOverride.mInertia = Mat44::sScale(vec(b->inertia_diagonal));
    return w->system.GetBodyInterface().CreateAndAddBody(body, EActivation::Activate).GetIndexAndSequenceNumber();
}

int nvj_owner(const NvjWorld *w, uint32_t id, uint64_t *owner) {
    if (!w || !owner || !w->has(id)) return 0;
    *owner = w->system.GetBodyLockInterfaceNoLock().TryGetBody(BodyID(id))->GetUserData();
    return 1;
}
int nvj_ray(const NvjWorld *w, NvjVec origin, NvjVec delta, NvjHit *out) {
    if (!w || !out || !finite(origin) || !finite(delta) || vec(delta).IsNearZero()) return 0;
    RayCastResult hit;
    if (!w->system.GetNarrowPhaseQuery().CastRay(RRayCast(RVec3(vec(origin)), vec(delta)), hit)) return 0;
    *out = {hit.mBodyID.GetIndexAndSequenceNumber(), hit.mFraction};
    return 1;
}
int nvj_step(NvjWorld *w, float dt) {
    return w && dt > 0 && dt <= 0.1f && w->system.Update(dt, 1, &w->temp, &w->jobs) == EPhysicsUpdateError::None;
}
int nvj_pose(const NvjWorld *w, uint32_t id, NvjPose *out, int *awake) {
    if (!w || !out || !awake || !w->has(id)) return 0;
    const auto &bodies = w->system.GetBodyInterface();
    RVec3 p;
    Quat q;
    bodies.GetPositionAndRotation(BodyID(id), p, q);
    *out = {{float(p.GetX()), float(p.GetY()), float(p.GetZ())}, q.GetX(), q.GetY(), q.GetZ(), q.GetW()};
    *awake = bodies.IsActive(BodyID(id));
    return 1;
}
int nvj_remove(NvjWorld *w, uint32_t id) {
    if (!w || !w->has(id)) return 0;
    auto &bodies = w->system.GetBodyInterface();
    bodies.RemoveBody(BodyID(id));
    bodies.DestroyBody(BodyID(id));
    return 1;
}
