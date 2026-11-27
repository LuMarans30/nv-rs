// Synthetic tests of the same ABI used by the real-asset probe. No installed game required.
#include "backend.h"
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <memory>

#define CHECK(expr) do { if (!(expr)) { std::fprintf(stderr, "line %d: %s\n", __LINE__, #expr); return 1; } } while (0)

int free_flight() {
    static_assert(sizeof(NvjFlight) == 84);
    NvjFlight state = {{{1, 2, 3}, 0, 0, 0, 1}, {3, 0, 0}, {0, 0, 4}, {0, 0, -10},
                       .1f, 2, 5, 10, 1};
    CHECK(!nvj_free_step_v1(nullptr));
    auto invalid = state;
    invalid.dt = 0;
    CHECK(!nvj_free_step_v1(&invalid) && invalid.pose.p.z == 3 && invalid.linear.x == 3);
    invalid = state;
    invalid.pose.qw = std::numeric_limits<float>::quiet_NaN();
    CHECK(!nvj_free_step_v1(&invalid));
    CHECK(nvj_free_step_v1(&state));
    auto near = [](float a, float b) { return std::abs(a - b) < 1.0e-5f; };
    CHECK(near(state.linear.x, 2.4f) && near(state.linear.z, -.8f));
    CHECK(near(state.pose.p.x, 1.24f) && near(state.pose.p.z, 2.92f));
    CHECK(near(state.angular.z, 1) && near(state.pose.qz, std::sin(.05f))
          && near(state.pose.qw, std::cos(.05f)));

    // A second call from a different pose should not retain forces or velocities.
    auto capped = NvjFlight{{{0, 0, 0}, 0, 0, 0, 1}, {10, 0, 0}, {}, {}, .1f, 0, 0, 2, 1};
    CHECK(nvj_free_step_v1(&capped));
    CHECK(near(capped.linear.x, 2) && near(capped.pose.p.x, .2f) && capped.pose.qw == 1);
    return 0;
}

int fixed_impact() {
    static_assert(sizeof(NvjImpact) == 104 && sizeof(NvjImpactResult) == 28);
    NvjImpact in = {{0,0,1}, {0,0,-.5f}, {{1,0,0},{0,1,0},{0,0,1}},
                    {3,0,-4}, {}, .5f, .2f, .5f, 100, -4};
    NvjImpactResult result{};
    auto near = [](float a, float b) { return std::abs(a - b) < 1.0e-5f; };
    CHECK(nvj_fixed_impact_v1(&in, &result));
    CHECK(near(result.normal_impulse, 12) && near(result.linear.z, 2));
    CHECK(near(result.linear.x, 1.8f) && near(result.angular.y, 1.2f));
    // Two tangential directions share one friction circle rather than two per-axis caps.
    in.linear = {3,3,-4};
    CHECK(nvj_fixed_impact_v1(&in, &result));
    CHECK(near(std::hypot(3 - result.linear.x, 3 - result.linear.y), 1.2f));
    in.max_impulse = 10;
    CHECK(!nvj_fixed_impact_v1(&in, &result) && near(result.normal_impulse, 12));
    in.max_impulse = 100;
    in.linear.z = 1;
    CHECK(!nvj_fixed_impact_v1(&in, &result));
    return 0;
}

int placed_bodies() {
    std::unique_ptr<NvjWorld, decltype(&nvj_destroy)> owner(nvj_create(), nvj_destroy);
    auto *w = owner.get();
    auto near = [](float a, float b) { return std::abs(a - b) < 1.0e-4f; };
    const float s = std::sqrt(.5f); // sin and cos of 45 degrees: a 90 degree turn
    const NvjVec tile[] = {{-3,-3,0}, {3,-3,0}, {3,3,0}, {-3,3,0}};
    const uint32_t triangles[] = {0,1,2, 0,3,2};

    // Rejected placements: no pose, a non-unit or non-finite rotation, a non-finite position.
    const NvjPose bad[] = {{{}, 0, 0, 0, 2}, {{}, 0, 0, 0, 0},
                           {{}, 0, 0, 0, std::numeric_limits<float>::quiet_NaN()},
                           {{std::numeric_limits<float>::infinity(), 0, 0}, 0, 0, 0, 1}};
    CHECK(nvj_add_mesh_v2(w, tile, 4, triangles, 2, nullptr, .5f, 0, 1) == NVJ_INVALID_BODY);
    for (const auto &pose : bad)
        CHECK(nvj_add_mesh_v2(w, tile, 4, triangles, 2, &pose, .5f, 0, 1) == NVJ_INVALID_BODY);

    // The tile lies in Z=0. Turned 90 degrees about X and moved to Y=5 it becomes a wall at Y=5.
    // A ray along +Y would run parallel to the unturned tile and miss it.
    const uint64_t wall_cookie = 0x0123456789abcdefull; // above 32 bits, to catch truncation
    const NvjPose wall_pose = {{0, 5, 0}, s, 0, 0, s};
    auto wall = nvj_add_mesh_v2(w, tile, 4, triangles, 2, &wall_pose, .5f, 0, wall_cookie);
    CHECK(wall != NVJ_INVALID_BODY);
    NvjHit hit;
    CHECK(nvj_ray(w, {0, 0, 0}, {0, 10, 0}, &hit) && hit.body == wall && near(hit.fraction, .5f));
    CHECK(!nvj_ray(w, {0, 0, 4}, {0, 10, 0}, &hit)); // above the 6 m tile's turned extent
    uint64_t cookie = 0;
    CHECK(nvj_ray(w, {0, 0, 0}, {0, 10, 0}, &hit) && nvj_owner(w, hit.body, &cookie)
          && cookie == wall_cookie);

    // The v1 call is the identity placement with no owner.
    auto flat = nvj_add_mesh(w, tile, 4, triangles, 2, {0, 0, -1}, .5f, 0);
    CHECK(flat != NVJ_INVALID_BODY && nvj_owner(w, flat, &cookie) && cookie == 0);
    CHECK(nvj_ray(w, {0, 0, 1}, {0, 0, -4}, &hit) && hit.body == flat && near(hit.fraction, .5f));

    // A hull keeps its placed rotation and cookie (read back before any step).
    const NvjVec hull[] = {{-.1f,-.1f,0},{.1f,-.1f,0},{0,.1f,0},{0,0,.2f}};
    const NvjBody props = {1,.5f,0,.1f,.1f, {0,0,.05f}, {.01f,.01f,.01f}};
    const NvjPose hull_pose = {{2, 2, 3}, 0, 0, s, s}; // turned 90 degrees about Z
    auto item = nvj_add_hull_v2(w, hull, 4, &hull_pose, &props, ~0ull);
    CHECK(item != NVJ_INVALID_BODY);
    NvjPose got;
    int awake;
    CHECK(nvj_pose(w, item, &got, &awake));
    CHECK(near(got.p.x, 2) && near(got.p.y, 2) && near(got.p.z, 3));
    CHECK(near(got.qz, s) && near(got.qw, s) && near(got.qx, 0) && near(got.qy, 0));
    CHECK(nvj_owner(w, item, &cookie) && cookie == ~0ull);
    CHECK(nvj_add_hull_v2(w, hull, 4, &bad[0], &props, 7) == NVJ_INVALID_BODY);

    // The placed hull still falls and comes to rest on the v1 floor at Z=-1.
    for (int i = 0; i < 600; ++i) CHECK(nvj_step(w, 1.0f / 60));
    CHECK(nvj_pose(w, item, &got, &awake) && !awake && got.p.z < -.9f && got.p.z > -1.03f);

    // Removed bodies stop answering, and a reused slot carries only its new owner.
    CHECK(!nvj_owner(nullptr, item, &cookie) && !nvj_owner(w, item, nullptr));
    CHECK(nvj_remove(w, item) && !nvj_owner(w, item, &cookie));
    auto next = nvj_add_hull_v2(w, hull, 4, &hull_pose, &props, 42);
    CHECK(next != NVJ_INVALID_BODY && next != item && !nvj_owner(w, item, &cookie));
    CHECK(nvj_owner(w, next, &cookie) && cookie == 42);
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && std::strcmp(argv[1], "free-flight") == 0) return free_flight();
    if (argc == 2 && std::strcmp(argv[1], "fixed-impact") == 0) return fixed_impact();
    if (argc == 2 && std::strcmp(argv[1], "placed-bodies") == 0) return placed_bodies();
    std::unique_ptr<NvjWorld, decltype(&nvj_destroy)> owner(nvj_create(), nvj_destroy);
    auto *w = owner.get();
    const NvjVec floor[] = {{-3,-3,0}, {3,-3,0}, {3,3,0}, {-3,3,0}};
    const uint32_t triangles[] = {0,1,2, 0,3,2}; // deliberately disagree about the normal
    const uint32_t invalid[] = {0,1,4};
    CHECK(nvj_add_mesh(w, floor, 4, invalid, 1, {}, .5f, 0) == NVJ_INVALID_BODY);
    auto slab = nvj_add_mesh(w, floor, 4, triangles, 2, {}, .5f, 0);
    CHECK(slab != NVJ_INVALID_BODY);
    const NvjVec hull[] = {{-.1f,-.1f,0},{.1f,-.1f,0},{0,.1f,0},{0,0,.2f}};
    const NvjBody props = {1,.5f,0,.1f,.1f, {0,0,.05f}, {.01f,.01f,.01f}};
    // Drop onto the clockwise face away from the diagonal; a down ray alone may
    // hit the mesh even when simulation ignores its back face.
    const NvjVec origin = {-1,1,2}, down = {0,0,-4};
    NvjHit hit;
    CHECK(nvj_ray(w, origin, down, &hit) && hit.body == slab && std::abs(hit.fraction - .5f) < 1e-5f);
    auto item = nvj_add_hull(w, hull, 4, {-1,1,1}, &props);
    CHECK(item != NVJ_INVALID_BODY);
    CHECK(!nvj_step(w, 0));
    for (int i = 0; i < 300; ++i) CHECK(nvj_step(w, 1.0f / 60));
    NvjPose pose;
    int awake;
    CHECK(nvj_pose(w, item, &pose, &awake) && !awake && std::abs(pose.p.z) < .03f);
    CHECK(nvj_ray(w, origin, down, &hit) && hit.body == item);
    CHECK(nvj_remove(w, item) && !nvj_remove(w, item));
    auto next = nvj_add_hull(w, hull, 4, {2,1,1}, &props);
    CHECK(next != NVJ_INVALID_BODY && next != item && !nvj_pose(w, item, &pose, &awake));
    CHECK(nvj_ray(w, origin, down, &hit) && hit.body == slab);
    CHECK(nvj_remove(w, slab) && !nvj_ray(w, origin, down, &hit));
    CHECK(nvj_remove(w, next));
}
