// Standalone side of the Havok/Jolt drop test. No game memory or assets are read here.
#include <Jolt/Jolt.h>
#include <Jolt/Core/Factory.h>
#include <Jolt/Core/JobSystemSingleThreaded.h>
#include <Jolt/Core/TempAllocator.h>
#include <Jolt/Physics/Body/BodyCreationSettings.h>
#include <Jolt/Physics/Collision/BroadPhase/BroadPhaseLayerInterfaceTable.h>
#include <Jolt/Physics/Collision/BroadPhase/ObjectVsBroadPhaseLayerFilterTable.h>
#include <Jolt/Physics/Collision/ContactListener.h>
#include <Jolt/Physics/Collision/ObjectLayerPairFilterTable.h>
#include <Jolt/Physics/Collision/Shape/BoxShape.h>
#include <Jolt/Physics/PhysicsSystem.h>
#include <Jolt/RegisterTypes.h>

#include <cmath>
#include <iomanip>
#include <iostream>
#include <limits>
#include <locale>

namespace {
using namespace JPH;

struct Material {
    float friction, restitution;
};

struct Drop {
    int steps;
    float dt, gravity_z, slab_xy, slab_z, box_half, radius, start_z, mass;
    Material slab, box;
    float linear_damping, angular_damping;
};

bool read_drop(Drop &d) {
    if (!(std::cin >> d.steps >> d.dt >> d.gravity_z >> d.slab_xy >> d.slab_z
          >> d.box_half >> d.radius >> d.start_z >> d.mass
          >> d.slab.friction >> d.slab.restitution >> d.box.friction >> d.box.restitution
          >> d.linear_damping >> d.angular_damping))
        return false;
    for (float value : {d.dt, d.gravity_z, d.slab_xy, d.slab_z, d.box_half, d.radius,
                        d.start_z, d.mass, d.slab.friction, d.slab.restitution, d.box.friction,
                        d.box.restitution, d.linear_damping, d.angular_damping})
        if (!std::isfinite(value))
            return false;
    return d.steps > 0 && d.steps <= 10000 && d.dt > 0 && d.gravity_z < 0
        && d.slab_xy > 0 && d.slab_z > 0 && d.box_half > 0 && d.radius >= 0
        && d.start_z > d.box_half + 2 * d.radius && d.mass > 0
        && d.linear_damping >= 0 && d.angular_damping >= 0;
}

struct ContactAdded final : ContactListener {
    bool added = false; // Only one possible pair, stepped on this thread.
    void OnContactAdded(const Body &, const Body &, const ContactManifold &, ContactSettings &) override {
        added = true;
    }
};

bool run(const Drop &d) {
    constexpr ObjectLayer floor_layer = 0, box_layer = 1;
    const BroadPhaseLayer floor_broad(0), box_broad(1);
    BroadPhaseLayerInterfaceTable broad(2, 2);
    broad.MapObjectToBroadPhaseLayer(floor_layer, floor_broad);
    broad.MapObjectToBroadPhaseLayer(box_layer, box_broad);
    ObjectLayerPairFilterTable pairs(2);
    pairs.EnableCollision(floor_layer, box_layer);
    ObjectVsBroadPhaseLayerFilterTable filter(broad, 2, pairs, 2);
    ContactAdded contact;
    PhysicsSystem physics;
    physics.Init(2, 0, 8, 8, broad, filter, pairs);
    physics.SetGravity(Vec3(0, 0, d.gravity_z));
    physics.SetContactListener(&contact);
    auto &bodies = physics.GetBodyInterface();

    // Input lengths and velocities are already in metres and m/s. Havok's half
    // extents describe the box core; Jolt's include the convex radius.
    const Vec3 radius = Vec3::sReplicate(d.radius);
    const Vec3 slab_core(d.slab_xy, d.slab_xy, d.slab_z);
    BodyCreationSettings floor(new BoxShape(slab_core + radius, d.radius), RVec3(0, 0, -d.slab_z),
                               Quat::sIdentity(), EMotionType::Static, floor_layer);
    floor.mFriction = d.slab.friction;
    floor.mRestitution = d.slab.restitution;

    BodyCreationSettings box(new BoxShape(Vec3::sReplicate(d.box_half) + radius, d.radius),
                             RVec3(0, 0, d.start_z), Quat::sIdentity(), EMotionType::Dynamic, box_layer);
    box.mMotionQuality = EMotionQuality::LinearCast;
    box.mFriction = d.box.friction;
    box.mRestitution = d.box.restitution;
    box.mLinearDamping = d.linear_damping;
    box.mAngularDamping = d.angular_damping;
    box.mOverrideMassProperties = EOverrideMassProperties::MassAndInertiaProvided;
    box.mMassPropertiesOverride.mMass = d.mass;
    const float inertia = 2.0f / 3.0f * d.mass * d.box_half * d.box_half;
    box.mMassPropertiesOverride.mInertia = Mat44::sScale(Vec3::sReplicate(inertia));
    if (bodies.CreateAndAddBody(floor, EActivation::DontActivate).IsInvalid())
        return false;
    const BodyID id = bodies.CreateAndAddBody(box, EActivation::Activate);
    if (id.IsInvalid())
        return false;

    TempAllocatorMalloc temp;
    JobSystemSingleThreaded jobs(cMaxPhysicsJobs);
    std::cout << std::setprecision(std::numeric_limits<Real>::max_digits10);
    for (int step = 0; step <= d.steps; ++step) {
        contact.added = false;
        if (step != 0 && physics.Update(d.dt, 1, &temp, &jobs) != EPhysicsUpdateError::None)
            return false;
        const auto p = bodies.GetPosition(id);
        const auto v = bodies.GetLinearVelocity(id);
        const auto up_z = bodies.GetRotation(id).RotateAxisZ().GetZ();
        std::cout << step << '\t' << p.GetX() << '\t' << p.GetY() << '\t' << p.GetZ() << '\t'
                  << v.GetX() << '\t' << v.GetY() << '\t' << v.GetZ() << '\t' << up_z << '\t'
                  << bodies.IsActive(id) << '\t' << contact.added << '\n';
    }
    return bool(std::cout);
}
} // namespace

int main() {
    std::cin.imbue(std::locale::classic());
    std::cout.imbue(std::locale::classic());
    Drop drop;
    if (!read_drop(drop)) {
        std::cerr << "Invalid drop input; see research/jolt-shadow/README.md\n";
        return 2;
    }

    JPH::RegisterDefaultAllocator();
    JPH::Factory factory;
    JPH::Factory::sInstance = &factory;
    JPH::RegisterTypes();
    const bool ok = run(drop);
    JPH::UnregisterTypes();
    JPH::Factory::sInstance = nullptr;
    if (!ok)
        std::cerr << "Jolt drop failed during stepping or trace output\n";
    return ok ? 0 : 1;
}
