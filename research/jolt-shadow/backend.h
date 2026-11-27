// Local experimental physics ABI. Serialize calls on a given world; Z-up, metres.
#pragma once
#include <stdint.h>
#if defined(_WIN32) && defined(NVJ_BUILD)
#define NVJ_API __declspec(dllexport)
#elif defined(_WIN32)
#define NVJ_API __declspec(dllimport)
#else
#define NVJ_API __attribute__((visibility("default")))
#endif
#ifdef __cplusplus
extern "C" {
#endif

typedef struct NvjWorld NvjWorld;
typedef struct { float x, y, z; } NvjVec;
typedef struct { NvjVec p; float qx, qy, qz, qw; } NvjPose;
typedef struct {
    float mass, friction, restitution, linear_damping, angular_damping;
    NvjVec center, inertia_diagonal; // local COM in metres, diagonal inertia about COM in kg m²
} NvjBody;
typedef struct { uint32_t body; float fraction; } NvjHit;
#define NVJ_INVALID_BODY UINT32_MAX

// Input/output for the live game free-motion bridge (safe to call from worker threads).
// p is the centre of mass, velocities in metres/s and radians/s, gravity in metres/s².
// Returns 1 on success, 0 on rejection. Only pose and velocities change on success.
typedef struct {
    NvjPose pose;
    NvjVec linear, angular, gravity;
    float dt, linear_drag, angular_drag, max_linear, max_angular;
} NvjFlight;
NVJ_API int nvj_free_step_v1(NvjFlight *motion);

// Single-point prop/fixed impact. All vectors are world-space, SI units.
// normal points towards the prop; arm is from its centre of mass to the contact.
// The separating velocity is an earlier measurement (negative when approaching).
// Returns 1 with new prop velocities and normal impulse, or 0 to leave it to Havok.
// Stateless and safe to call from worker threads.
typedef struct {
    NvjVec normal, arm, inverse_inertia[3]; // inertia tensor columns, in 1/(kg m²)
    NvjVec linear, angular;
    float inverse_mass, friction, restitution, max_impulse, separating_velocity;
} NvjImpact;
typedef struct { NvjVec linear, angular; float normal_impulse; } NvjImpactResult;
NVJ_API int nvj_fixed_impact_v1(const NvjImpact *impact, NvjImpactResult *result);

NVJ_API NvjWorld *nvj_create(void);
NVJ_API void nvj_destroy(NvjWorld *world);
// The following copy all input geometry. Failure returns NVJ_INVALID_BODY.
NVJ_API uint32_t nvj_add_mesh(NvjWorld *, const NvjVec *vertices, uint32_t vertex_count,
    const uint32_t *indices, uint32_t triangle_count, NvjVec position, float friction, float restitution);
NVJ_API uint32_t nvj_add_hull(NvjWorld *, const NvjVec *vertices, uint32_t count,
    NvjVec position, const NvjBody *body);
// v2: a placed body. `pose` is the body origin (the same point v1 takes as `position`) and its
// rotation (unit quaternion, else NVJ_INVALID_BODY). `owner` is an opaque 64-bit cookie the
// host chooses, for example to find the live object a body stands for; the backend never
// interprets it and 0 means "none". The v1 calls above are these with an identity rotation
// and owner 0.
NVJ_API uint32_t nvj_add_mesh_v2(NvjWorld *, const NvjVec *vertices, uint32_t vertex_count,
    const uint32_t *indices, uint32_t triangle_count, const NvjPose *pose, float friction,
    float restitution, uint64_t owner);
NVJ_API uint32_t nvj_add_hull_v2(NvjWorld *, const NvjVec *vertices, uint32_t count,
    const NvjPose *pose, const NvjBody *body, uint64_t owner);
// Reads the cookie of a live body. 0 for a null argument, an unknown id or a removed body
// (ids carry a sequence number, so a reused slot never answers for the old id).
NVJ_API int nvj_owner(const NvjWorld *, uint32_t id, uint64_t *owner);
// 0 = failure; ray delta includes the ray length. A miss returns 0.
NVJ_API int nvj_ray(const NvjWorld *, NvjVec origin, NvjVec delta, NvjHit *out);
NVJ_API int nvj_step(NvjWorld *, float seconds);
NVJ_API int nvj_pose(const NvjWorld *, uint32_t id, NvjPose *out, int *awake);
NVJ_API int nvj_remove(NvjWorld *, uint32_t id);
#ifdef __cplusplus
}
#endif
