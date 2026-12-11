# Vendored crates

Third-party crates kept in the repository so that we can change them. The workspace's
`[patch.crates-io]` (root `Cargo.toml`) puts each in place of its crates.io copy; `exclude =
["vendor"]` keeps them out of the workspace, so `cargo fmt --all`, clippy and the workspace tests
leave their code as published.

## wgpu-hal 30.0.1

- Source: the crates.io package `wgpu-hal` 30.0.1 (gfx-rs developers, https://github.com/gfx-rs/wgpu,
  commit 40f4a34ebaf56f9a046231f54125ad046239d3f3, folder `wgpu-hal`), copied from the local cargo
  registry. Left out: the `examples` folder and the packaging files (`Cargo.toml.orig`, `Cargo.lock`,
  `.cargo_vcs_info.json`); git keeps `src/vulkan/descriptor.rs` with LF line ends like every `.rs`.
- Licence: MIT OR Apache-2.0, unchanged (`wgpu-hal/LICENSE.MIT`, `wgpu-hal/LICENSE.APACHE`).
- Why: the Vulkan backend is to make pipelines the way DXVK does (pipeline libraries, fast linking,
  dynamic state, optimised pipelines made in the background), so that a pipeline the game needs for
  the first time no longer stops a frame. wgpu and wgpu-core stay the published 30.0.1.
- Our changes are kept in their own files where possible, with few calls into the published code,
  so that they can be offered upstream (gfx-rs/wgpu #7302) and re-applied on a newer wgpu-hal.
  Every published file we changed says so in its first line.

### Changes

| Change | Files |
| --- | --- |
| Direct3D 12: compiled shaders kept as owned bytes, not as the compiler's blobs, whose reference count is not thread-safe (a use-after-free when several threads make pipelines from one shader with FXC, gfx-rs/wgpu #10547). Backport of upstream #10805, merged 2026-11-11 after 30.0.1 was published. | `src/dx12/mod.rs`, `src/dx12/device.rs`, `src/dx12/shader_compilation.rs` |
| Vulkan: dynamic rendering (`vkCmdBeginRendering`, Vulkan 1.3) in place of render pass and framebuffer objects on Vulkan 1.3 devices; older devices keep render passes. Pipelines are made for their attachment formats (`VkPipelineRenderingCreateInfo`) instead of a compatible render pass, which pipeline libraries need. | new `src/vulkan/dynamic_rendering.rs` and `src/vulkan/extras.rs` (the features our changes enable; `NV_WGPU_DYNAMIC_RENDERING=off` keeps render passes); calls from `src/vulkan/mod.rs`, `adapter.rs`, `command.rs`, `device.rs`; in `command.rs`, `begin_render_pass`'s colour-view and pass-start code moved unchanged into two helpers both paths call |
| Vulkan: render pipelines linked from pipeline libraries (`VK_EXT_graphics_pipeline_library`) without link-time optimisation, the way DXVK makes them: a vertex input, a vertex shader, a pixel shader and an output library, each made once per key and kept; cull mode, front face, depth bias and the depth and stencil tests dynamic (set when a pipeline is bound), so pipelines that differ only in those share one linked pipeline. Shader libraries use layouts of only the sets their stage sees (independent sets); draws bind descriptor sets with the layout's independent-sets variant. A pipeline without a fragment shader links DXVK's empty one. Devices without the extension, and pipelines it cannot make (a fragment shader run per sample on a multisampled target, a layout with a group no draw stage sees, a library the driver refuses), are made whole as before. `NV_WGPU_LIBRARIES=off` makes every pipeline whole; `NV_WGPU_LIBRARIES_TEST_REFUSE` refuses one kind of library, for tests. Translated and altered from DXVK v3.1.1 (zlib licence, its notice in the file). | new `src/vulkan/pipeline_library.rs`; `extras.rs`; calls from `src/vulkan/mod.rs`, `adapter.rs`, `command.rs`, `device.rs` |
| Android arm64 Vulkan: use a process-local loader for the user-selected Turnip HAL, verify its Vulkan driver ID, retry stock on startup failure, and acknowledge the first successful present. Other platforms use the published loader. | new `src/vulkan/android_driver.rs`; `src/vulkan/instance.rs`, `mod.rs` |
| Vulkan: a pipeline the driver refuses is that pipeline's error, not a lost device. Published wgpu-hal maps every result of `vkCreateGraphicsPipelines`, `vkCreateComputePipelines` and `vkCreateRayTracingPipelinesKHR` except running out of memory to `DeviceError::Unexpected`, which wgpu-core turns into a lost device (Mali's r32p1 answers `VK_ERROR_INITIALIZATION_FAILED` for some pipelines). Here `VK_ERROR_INITIALIZATION_FAILED`, `VK_ERROR_UNKNOWN` and `VK_ERROR_INVALID_SHADER_NV` become `PipelineError::Linkage`, which wgpu-core reports as an `Internal` error an error scope catches (`d3d9-wgpu`'s `device::catch`), and a log line; every other result maps as before. Also: releasing a swap chain whose semaphores a `SurfaceTexture` still holds is logged and skips them, where published wgpu-hal panics. **Upstream is doing this too** (gfx-rs/wgpu#11135: the same split for every backend, with `PipelineError::Linkage`'s contract documented, and its logging split out as #11172): when a release carries it, drop all of this and the carry item below. | `src/vulkan/mod.rs` (`map_pipeline_refusal` and its unit tests), `device.rs` (the three pipeline calls), `swapchain/native.rs` |

### Updating to a newer wgpu-hal

Copy the new version's package from the cargo registry over `wgpu-hal` (without `examples`),
re-apply the changes above (the new files as they are, the calls by hand), drop any change upstream
has taken, and move the pins in `crates/d3d9-wgpu/Cargo.toml` to the same version.

Some of our code mirrors published code and must follow it: diff these published functions
between 30.0.1 and the new version, and carry every change into ours.

- `src/vulkan/dynamic_rendering.rs` (`begin_rendering`) mirrors `command.rs`'s `begin_render_pass` and
  `end_render_pass` and `device.rs`'s `make_render_pass` (each attachment's load and store operations
  and layouts). The parts both use are shared helpers in `command.rs` (`color_attachment_view`,
  `pass_prologue`) and `conv.rs` (`make_attachment_key`, `map_attachment_ops`).
- `RenderingFormats` in the same file mirrors the render pass key `create_render_pipeline` makes.
- `map_pipeline_refusal` in `src/vulkan/mod.rs` wraps `map_pipeline_err`: carry any change of that function, and check wgpu-core still turns `PipelineError::Linkage` into an `Internal` error (`create_render_pipeline` and `create_compute_pipeline` in its `device/resource.rs`), which `d3d9-wgpu` catches. Upstream is adding the same split for every backend in gfx-rs/wgpu#11135, so a release that carries it needs none of this: drop the patch and this note, and check `d3d9-wgpu`'s `device::catch` still sees an `Internal` error from a refused pipeline.
- `src/vulkan/pipeline_library.rs`: `DynamicState::new` and the libraries' state mirror the rasterisation,
  depth-stencil, vertex input, blend and multisample state `create_render_pipeline` bakes; its unit
  tests keep a copy of that function's rasterisation and depth-stencil code (`tests::whole`), to be
  compared with the new version's.

After re-vendoring, replay a recording on Vulkan both ways (`NV_WGPU_DYNAMIC_RENDERING=off` takes the
published render pass path) and compare the pictures with the old build's. No CI step builds or tests
`vendor/` on its own (it is out of the workspace): run clippy and the unit tests of our modules on the
crate alone (`cargo clippy` and `cargo test --lib vulkan::pipeline_library`, features `vulkan,dx12`,
with its dev-dependencies left out to build offline), and d3d9-wgpu's frame tests on a Vulkan device
with pipeline libraries.

## winit 0.30.13

- Source: the crates.io package `winit` 0.30.13 (the winit contributors,
  https://github.com/rust-windowing/winit, commit e9809ef54b18499bb4f2cac945719ecc2a61061b), copied
  from the local cargo registry. Left out: the `examples`, `tests`, `docs` and `FEATURES.md` folders
  and files not needed to build, the packaging files (`Cargo.lock`, `Cargo.toml.orig`,
  `.cargo_vcs_info.json`, `.cargo-ok`), and the `[[example]]` and `[[test]]` target declarations
  those folders would have needed. `src/` is unchanged apart from the two files below.
- Licence: Apache-2.0, unchanged (`winit/LICENSE`).
- Why: Android game pads and joysticks arrive as `android_activity` motion events whose axes winit
  0.30 turns into touches and drops. The patch emits `WindowEvent::AxisMotion` for a joystick-class
  source and exposes the Android `InputDevice` id, so `engine-platform`'s Android pad reader
  (`xinput/android.rs`) can feed the game's XInput state and rumble the pad.

### Changes

| Change | Files |
| --- | --- |
| Android: a joystick or game pad motion event's axes are emitted as `WindowEvent::AxisMotion` (the Android axis ids kept) instead of a touch with the axes dropped; `DeviceId`'s Android `InputDevice` id is exposed by `DeviceIdExtAndroid::android_device_id`. | `src/platform/android.rs`, `src/platform_impl/android/mod.rs` |

### Updating to a newer winit

Copy the new version's package over `vendor/winit` (without `examples`, `tests`, `docs`,
`FEATURES.md` and the packaging files), drop the example and test target declarations its
`Cargo.toml` names, and re-apply the two changes above. Keep the same winit version in
`crates/engine-platform/Cargo.toml` and `crates/nv-android/Cargo.toml`.
