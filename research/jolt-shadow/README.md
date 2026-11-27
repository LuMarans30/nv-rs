# New Vegas physics experiment: Jolt

There are three ways to try Jolt 5.7.0 (MIT): opt-in free motion and single-contact impacts in the game, a synthetic drop compared to Havok, and a standalone Jolt world with real NIF collision. The standalone probes never change the running game. Jolt is not built by Cargo or included in release packages.

## Try it in the game

Build the native library with the CMake commands below, then from the repository root on Linux:

```sh
cargo build --locked --profile play -p nv-viewer
NV_JOLT_LIBRARY="$PWD/target/jolt-shadow/build/libnv-jolt.so" \
NV_D3D9=wgpu NV_PRESET=fixes target/play/nv-viewer '/path/to/Fallout New Vegas/Data'
```

Use `libnv-jolt.dylib` on macOS or `Release/nv-jolt.dll` with a Visual Studio generator on Windows. Set `NV_JOLT_LIBRARY` only to a library you trust; it runs native code in the viewer process. Unset it for a Havok-only comparison. If the file or the versioned symbol cannot be loaded, the game logs the error and keeps using Havok. Use a throwaway save for the experiment.

Drop an item such as a mug from your inventory. Look for `NV_JOLT_LIBRARY: Jolt advanced live clutter` on stderr: this prints once, only after a step was written back. The earlier `loaded` line alone does not mean any body used Jolt. The hook is limited to sphere/box motions on the Clutter and Props layers on Havok's unconstrained-island path; an item already on the floor or using an unsupported motion may never take it. In flight-only mode, Havok still owns the player, collision shapes, broadphase, contact solving, constraints and sleeping. There is no second live world: Jolt advances the body's pose and velocities, which are copied back with the swept endpoints Havok needs for collision.

Verified on Linux with the GOG 1.4.0.525 executable: enter Doc Mitchell's house (`coc GSDocMitchellHouse` from the main-menu console), run `player.additem 0003406c 1` and `player.drop 0003406c 1`, then close the console. This produced the live-clutter log with real game threads enabled. The coffee mug uses Props; not all loose items use Clutter.

### Experimental first impacts

Rebuild both the library and the viewer, then add **`NV_JOLT_IMPACTS=1`** to the launch command above. The separate switch keeps flight-only runs comparable and lets older libraries still provide free flight. `NV_JOLT_IMPACTS: enabled` means the new symbol loaded. `NV_JOLT_IMPACTS: Jolt resolved a live clutter impact` prints once after the first accepted impulse is written back.

This substitutes Jolt's normal and friction constraint math for Havok's **single-contact initial rebound** against a fixed surface (the `solveSingleContact2` path). Havok still finds the contact, supplies its material coefficients, and runs gameplay callbacks. Jolt does not handle time-of-impact events, persistent contacts, stacking, prop-vs-prop, ragdolls, the player, or world/shape management in this mode. Contacts with modifiers, impulse caps that would be hit, and other declined inputs use Havok. Seeing the flight log alone does not tell you whether a throw qualified for the impact path.

To test both Rust-to-native hooks without booting the game:

```sh
NV_JOLT_LIBRARY="$PWD/target/jolt-shadow/build/libnv-jolt.so" \
cargo test --locked -p host --lib jolt_flight::tests -- --ignored --nocapture
```

The Havok adapters take typed callbacks independent of Jolt. A later Delirium experiment can reuse them without changing the guest-memory handling.

## Compare a synthetic drop

From the repository root (CMake 3.24+, a C++17 compiler, and a supported New Vegas install):

```sh
cmake -S research/jolt-shadow -B target/jolt-shadow/build -DCMAKE_BUILD_TYPE=Release
cmake --build target/jolt-shadow/build --config Release --parallel 4

NV_DATA='/path/to/Fallout New Vegas/Data' \
NV_JOLT_PROBE="$PWD/target/jolt-shadow/build/jolt-drop" \
NV_JOLT_TRACE="$PWD/target/jolt-shadow/drop.tsv" \
cargo test -p engine --test havok_bodies jolt_drop::single_box_drop -- --ignored --nocapture
```

On Windows, set the same variables with `$env:...` in PowerShell. With a Visual Studio generator the probe is `target/jolt-shadow/build/Release/jolt-drop.exe`. `NV_JOLT_TRACE` is optional. CMake fetches and verifies the pinned Jolt source archive on first configuration; it is not vendored or installed by this tool.

This test drops one synthetic box onto one static slab. Neither solver feeds its results into the other. The test steps both engines at 1/60 s through the existing Havok body test harness. It reports the first contact callback, first rebound apex, final height, first sleeping step, and largest height difference across 240 steps. The optional TSV holds the position, velocity, body up vector's Z component, sleep state, and contact-added flag for each sample (step 0 is the initial state). The assertions check that the box hits and comes to rest in both engines, not that their trajectories match.

Both worlds are Z-up. For this fixture one Havok length unit maps to 0.1 m; we apply that scale to lengths, velocity, and gravity. The fixture carries the actual Havok body material and damping values. The Jolt box adds the Havok convex radius to the outer half extent because Jolt's extent already includes that radius. Restitution combining, contact generation, CCD, and sleeping still use each solver's own rules. A contact callback can be speculative; its step is not a continuous time of impact.

## Probe without game files

```sh
printf '%s\n' '240 0.016666668 -9.81 4 0.5 1 0.005 3 10 0.5 0.4 0.5 0.4 0 0.05' \
  | target/jolt-shadow/build/jolt-drop
```

The input is one whitespace-separated row: step count, step seconds, gravity Z, slab XY half extent, slab Z half extent, cube half extent, shared convex radius, cube starting Z, cube mass, slab friction and restitution, cube friction and restitution, cube linear and angular damping. Lengths are in metres; the slab's core top is at Z=0. Output columns are `step x y z vx vy vz up_z awake contact_added` (TSV).

## First local run

| Measurement | New Vegas Havok | Jolt |
|---|---:|---:|
| First contact callback (step) | 37 | 39 |
| First rebound peak (box centre Z) | 1.094 m | 1.317 m |
| Final box centre Z | 1.010 m | 1.010 m |
| First sleep (step) | 86 | 111 |

The height difference was about 0.1 mm before contact and reached 0.307 m during the run. The matching free fall and resting height are a useful scale check, but the bounce is already noticeably different.

## Native backend: real NIF collision

`nv-jolt` is a separate shared library with a small [C interface](backend.h): create a Z-up world, add a static indexed mesh or dynamic hull, take a step, read a pose, cast a ray, and remove bodies. IDs belong to the world that issued them. In this standalone world Jolt is authoritative; there is no Havok fallback. The live hook described above uses the separate `nvj_free_step_v1` symbol and does not load these meshes into the game.

`asset_drop.py` reads two named members of the player's BSA into memory via the `bsa` example and decodes their `bhk*` collision blocks (never the render mesh). It asks Jolt for the height of the support under its centre and drops the clutter one metre above that surface. After the object sleeps, the same ray must hit the clutter, then the supporting mesh after removing the clutter, then nothing after removing the mesh. No extracted game files are needed on disk.

From the repository root, after the CMake build above, on Linux:

```sh
ctest --test-dir target/jolt-shadow/build -C Release --output-on-failure
cargo build --locked -p bsa --example member
python3 -m venv target/jolt-shadow/venv
. target/jolt-shadow/venv/bin/activate
python -m pip install 'setuptools<82' 'PyFFI==2.2.3'
python research/jolt-shadow/asset_drop.py "$NV_DATA/Fallout - Meshes.bsa" \
  --member target/debug/examples/member --lib target/jolt-shadow/build/libnv-jolt.so
```

Set `NV_DATA` in the shell to the installation's `Data` directory. PyFFI is a **research tool only**, tested with Python 3.13. On macOS use `libnv-jolt.dylib`; on Windows point `--lib` to `Release/nv-jolt.dll` and `--member` to `member.exe` (not tested here). The default pair is the coffee mug and `Table01`. To exercise an open, two-triangle floor tile instead, append:

```sh
--static meshes/dungeons/office/room/offrmfloor01.nif --clutter meshes/clutter/office/clipboard01.nif
```

**Findings.** On the local GOG install, the mug slept on the tabletop after 103 steps and the clipboard on the office floor after 61. The floor's two triangles have opposite winding: a downward ray succeeded even when one face failed to support a falling object. The backend currently emits both windings for packed triangles. `packed-floor-unload` tests falling on the backwards face, not just the ray, and checks stale handles after slot reuse. This is an explicit two-sided collision policy, not verified Havok contact parity.

**Placed bodies (ABI v2).** `nvj_add_mesh_v2` and `nvj_add_hull_v2` take a full pose (position and unit-quaternion rotation) and an opaque 64-bit `owner` cookie kept in the Jolt body's user data; `nvj_owner` reads it back for a body id, for example the id a ray hit returns. The backend never interprets the cookie, so what it stands for (a reference, a guest rigid body address) is the host's decision. The v1 calls are the identity placement with owner 0. `placed-bodies` in CTest covers rotated placement, 64-bit cookies, invalid poses and stale ids after slot reuse. This is the part of the cell-population boundary that needs no game files; reading placements from the ESM and mapping them to live references is not done.

**Scope.** The loader accepts a single untransformed root with a plain `bhkRigidBody`; no `bhkRigidBodyT`, compound shape or constraints. For a fixed packed mesh it rebuilds the acceleration tree from triangles (optionally unwrapping MOPP). For a dynamic convex body it uses the authored mass, local centre of mass, diagonal inertia, damping, friction and restitution. Hulls use the authored core points without the Havok convex skin; triangle skin, material-specific callbacks, per-layer filtering, original MOPP welding, and gameplay collision responses are not reproduced. These runs place two assets in isolation, not at their ESM reference placements. For a future contact-solver experiment, the next boundary is to populate a Jolt world from a loaded cell and map its body IDs to live references.
