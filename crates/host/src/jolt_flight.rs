//! Opt-in Jolt free flight and single-contact prop impacts. Havok still owns the world.

use engine::prelude::*;
use engine::units::havok_sdk::hkprigidmotionutil::{self, FreeMotion, FreePose};
use engine::units::havok_sdk::hkpsimplecollisionresponse::{self, ClutterImpact, ImpactResult};
use libloading::Library;
use std::ffi::c_int;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};

const APPLY_FORCES_AND_STEP: u32 = 0x00d2_8a30;
const SOLVE_SINGLE_CONTACT2: u32 = 0x00d9_ee50;
const METRES_PER_UNIT: f32 = 0.1;

// Match NvjPose and NvjFlight in research/jolt-shadow/backend.h. The C ABI receives only a
// temporary host buffer, never an Engine pointer or a pointer into guest memory.
#[repr(C)]
struct Pose {
    position: [f32; 3],
    rotation: [f32; 4],
}

#[repr(C)]
struct Flight {
    pose: Pose,
    linear: [f32; 3],
    angular: [f32; 3],
    gravity: [f32; 3],
    dt: f32,
    linear_drag: f32,
    angular_drag: f32,
    max_linear: f32,
    max_angular: f32,
}

const _: () = assert!(std::mem::size_of::<Flight>() == 84);

#[repr(C)]
#[derive(Default)]
struct NativeImpactResult {
    linear: [f32; 3],
    angular: [f32; 3],
    normal_impulse: f32,
}

const _: () = assert!(std::mem::size_of::<ClutterImpact>() == 104);
const _: () = assert!(std::mem::size_of::<NativeImpactResult>() == 28);
type Step = unsafe extern "C" fn(*mut Flight) -> c_int;
type Impact = unsafe extern "C" fn(*const ClutterImpact, *mut NativeImpactResult) -> c_int;

struct Backend {
    step: Step,
    impact: Option<Impact>,
    _library: Library,
    reported: AtomicBool,
    impact_reported: AtomicBool,
}

type Slot = OnceLock<Arc<Backend>>;

impl Backend {
    fn load(path: &Path, impacts: bool) -> Result<Self, String> {
        // Resolve a literal path, including a relative one, instead of searching for a DLL name.
        let absolute = path.canonicalize().map_err(|err| err.to_string())?;
        // SAFETY: the user explicitly opts into executing native code from the named library.
        // The versioned symbol from this experiment uses the ABI described by Flight above.
        let library = unsafe { Library::new(absolute) }.map_err(|err| err.to_string())?;
        let step =
            unsafe { library.get::<Step>(b"nvj_free_step_v1\0") }.map_err(|err| err.to_string())?;
        let impact = if impacts {
            // SAFETY: the separate versioned symbol uses the two repr(C) records above.
            match unsafe { library.get::<Impact>(b"nvj_fixed_impact_v1\0") } {
                Ok(symbol) => Some(*symbol),
                Err(err) => {
                    eprintln!("NV_JOLT_IMPACTS: {err}; using Havok for impacts");
                    None
                }
            }
        } else {
            None
        };
        Ok(Self {
            step: *step,
            impact,
            _library: library,
            reported: AtomicBool::new(false),
            impact_reported: AtomicBool::new(false),
        })
    }

    fn advance(&self, motion: FreeMotion) -> Option<FreePose> {
        let mut flight = Flight {
            pose: Pose {
                position: motion.pose.position.map(|v| v * METRES_PER_UNIT),
                rotation: motion.pose.rotation,
            },
            linear: motion.pose.linear.map(|v| v * METRES_PER_UNIT),
            angular: motion.pose.angular,
            gravity: motion
                .gravity_delta
                .map(|v| v * METRES_PER_UNIT / motion.dt),
            dt: motion.dt,
            linear_drag: motion.linear_drag,
            angular_drag: motion.angular_drag,
            max_linear: motion.max_linear * METRES_PER_UNIT,
            // Keep the turn well below a half revolution so the swept endpoints are unambiguous.
            max_angular: motion
                .max_angular
                .min(0.9 * std::f32::consts::PI / motion.dt),
        };
        if !motion.max_angular.is_finite() {
            return None;
        }
        // SAFETY: the symbol came from the held library, and `flight` lives for the call.
        if unsafe { (self.step)(&mut flight) } != 1 {
            return None;
        }
        Some(FreePose {
            position: flight.pose.position.map(|v| v / METRES_PER_UNIT),
            rotation: flight.pose.rotation,
            linear: flight.linear.map(|v| v / METRES_PER_UNIT),
            angular: flight.angular,
        })
    }

    fn respond(&self, mut input: ClutterImpact) -> Option<ImpactResult> {
        let impact = self.impact?;
        input.arm = input.arm.map(|v| v * METRES_PER_UNIT);
        input.linear = input.linear.map(|v| v * METRES_PER_UNIT);
        input.separating_velocity *= METRES_PER_UNIT;
        input.max_impulse *= METRES_PER_UNIT;
        input.inverse_inertia = input
            .inverse_inertia
            .map(|column| column.map(|v| v / METRES_PER_UNIT.powi(2)));
        let mut result = NativeImpactResult::default();
        // SAFETY: both records live for the call; the library stays alive on `self`.
        if unsafe { impact(&input, &mut result) } != 1 {
            return None;
        }
        Some(ImpactResult {
            linear: result.linear.map(|v| v / METRES_PER_UNIT),
            angular: result.angular,
            normal_impulse: result.normal_impulse / METRES_PER_UNIT,
        })
    }
}

pub fn install_if_requested(e: &mut Engine) {
    let Some(path) = std::env::var_os("NV_JOLT_LIBRARY").filter(|path| !path.is_empty()) else {
        return;
    };
    let path = Path::new(&path);
    let impacts = std::env::var("NV_JOLT_IMPACTS").as_deref() == Ok("1");
    match install(e, path, impacts) {
        Ok(contact) => {
            eprintln!(
                "NV_JOLT_LIBRARY: loaded {} (experimental clutter free motion)",
                path.display()
            );
            if contact {
                eprintln!(
                    "NV_JOLT_IMPACTS: enabled (single-contact rebounds against fixed surfaces)"
                );
            }
        }
        Err(err) => eprintln!(
            "NV_JOLT_LIBRARY: could not load {}: {err}; using Havok",
            path.display()
        ),
    }
}

fn install(e: &mut Engine, path: &Path, impacts: bool) -> Result<bool, String> {
    let backend = Backend::load(path, impacts)?;
    let impacts = backend.impact.is_some();
    e.ext_free::<Slot>()
        .set(Arc::new(backend))
        .map_err(|_| "Jolt is already installed for this run".to_owned())?;
    e.register(APPLY_FORCES_AND_STEP, apply_forces_and_step);
    if impacts {
        e.register(SOLVE_SINGLE_CONTACT2, solve_single_contact2);
    }
    Ok(impacts)
}

fn solve_single_contact2(e: &mut Engine, a: &[u32]) -> Ret {
    let backend = e.ext_get::<Slot>().and_then(Slot::get).cloned();
    let accepted = hkpsimplecollisionresponse::solve_clutter_impact(
        e,
        std::array::from_fn(|i| a[i]),
        |input| backend.as_ref()?.respond(input),
    );
    if accepted && backend.is_some_and(|b| !b.impact_reported.swap(true, Ordering::Relaxed)) {
        eprintln!("NV_JOLT_IMPACTS: Jolt resolved a live clutter impact");
    }
    Ret::default()
}

fn apply_forces_and_step(e: &mut Engine, a: &[u32]) -> Ret {
    let [solver, info, gravity, motions] = [a[0], a[1], a[2], a[3]].map(Ptr::new);
    let count = a[4] as i32;
    let offset = a[5];
    // Keep the backend alive independently of the engine borrow while the batch runs.
    let backend = e.ext_get::<Slot>().and_then(Slot::get).cloned();
    let (result, handled) = hkprigidmotionutil::free_motion_batch(
        e,
        solver,
        info,
        gravity,
        motions,
        count,
        offset,
        |motion| backend.as_ref()?.advance(motion),
    );
    if handled > 0 && backend.is_some_and(|b| !b.reported.swap(true, Ordering::Relaxed)) {
        eprintln!("NV_JOLT_LIBRARY: Jolt advanced live clutter");
    }
    Ret {
        eax: result as u32,
        ..Ret::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore = "requires the locally built NV_JOLT_LIBRARY"]
    fn backend_resolves_registered_fixed_impact() {
        let path = std::env::var_os("NV_JOLT_LIBRARY").expect("path to nv-jolt library");
        let mut e = Engine::new();
        assert!(install(&mut e, Path::new(&path), true).unwrap());
        e.map(0x0101_1000, 0x7000);
        e.set_global(0x0101_7718, 3.0f32);
        e.set_global(0x0101_6248, 0.5f32);
        const CALLBACK: u32 = 0x0900_7001;
        const FALLBACK: u32 = 0x00df_5f80;
        e.register_double(CALLBACK, |_, _| Ret::default());
        e.register_double(0x00df_5950, |_, _| Ret::default()); // Havok InitInfo
        e.register_double(FALLBACK, |_, _| Ret {
            st0: 7.0,
            ..Ret::default()
        });
        let handler = e.mem.alloc(0x30);
        let vtable = e.mem.alloc(0x48);
        let owner = e.mem.alloc(0x20);
        let modifier = e.mem.alloc(0x20);
        e.mem.set_u32(handler, vtable);
        e.mem.set_u32(handler + 0x24, owner);
        e.mem.set_u32(vtable + 0x40, CALLBACK);
        e.mem.set_u32(vtable + 0x44, CALLBACK);
        e.mem.set_u16(modifier, 0x17);
        let prop = e.mem.alloc(0x220);
        let fixed = e.mem.alloc(0x220);
        e.mem.set_u8(prop + 0xe8, 3);
        e.mem.set_u32(prop + 0x2c, 10);
        e.mem.set_u8(fixed + 0xe8, 5);
        let rp = e.mem.alloc(0x80);
        let rf = e.mem.alloc(0x80);
        for which in [rp, rf] {
            for axis in 0..3 {
                e.mem.set_f32(which + 0x50 + 0x14 * axis, 1.0);
            }
        }
        for axis in 0..3 {
            e.mem.set_f32(rp + 0x30 + 4 * axis, 0.01);
        }
        e.mem.set_f32(rp + 0x3c, 0.5); // inverse mass
        e.mem.set_f32(rp + 0x48, 5.0); // centre above the contact
        let contact = e.mem.alloc(0x20);
        let params = e.mem.alloc(0x1c);
        e.mem.set_f32(params, 0.2);
        e.mem.set_f32(params + 4, 0.5);
        e.mem.set_f32(params + 8, 1000.0);
        e.mem.set_f32(params + 0xc, -40.0);
        let out = e.mem.alloc(4);
        for (a, b, ra, rb, sign, mod_atom) in [
            (prop, fixed, rp, rf, 1.0, 0),
            (fixed, prop, rf, rp, -1.0, 0),
            (prop, fixed, rp, rf, 1.0, modifier),
        ] {
            e.mem.set_u32(owner + 0x10, mod_atom);
            e.mem.set_f32(contact + 0x18, sign);
            e.mem.set_f32(rp + 0x10, 30.0);
            e.mem.set_f32(rp + 0x18, -40.0);
            e.mem.set_f32(rp + 0x24, 0.0);
            e.call(
                SOLVE_SINGLE_CONTACT2,
                &args![handler, contact, params, a, b, ra, rb, out],
            );
            if mod_atom == 0 {
                assert!((e.mem.f32(out) - 120.0).abs() < 1.0e-4);
                assert!((e.mem.f32(prop + 0x1b8) - 20.0).abs() < 1.0e-4);
                assert!((e.mem.f32(prop + 0x1b0) - 18.0).abs() < 1.0e-4);
                assert!((e.mem.f32(prop + 0x1c4) - 1.2).abs() < 1.0e-4);
            } else {
                assert_eq!(e.mem.f32(out), 7.0); // the original call to Collide
                assert_eq!(e.mem.f32(prop + 0x1b8), -40.0);
            }
            assert_eq!(e.mem.f32(fixed + 0x1b8), 0.0);
        }
    }

    #[test]
    #[ignore = "requires the locally built NV_JOLT_LIBRARY"]
    fn backend_advances_registered_free_motion() {
        let path = std::env::var_os("NV_JOLT_LIBRARY").expect("path to nv-jolt library");
        let mut e = Engine::new();
        assert!(!install(&mut e, Path::new(&path), false).unwrap());
        // This fixture uses the real translated adapter and the C ABI; no game files required.
        e.map(0x010c_7000, 0x2000); // table and rotation constants normally mapped from the exe
        e.set_global(0x010c_794c, 100.0f32); // velocity limit table, index 1
        e.set_global(0x010c_7180, 1.0f32); // rotation matrix's identity lane
        let solver = e.mem.alloc(0x130);
        let info = e.mem.alloc(0x10);
        let gravity = e.mem.alloc(0x10);
        let list = e.mem.alloc(4);
        let body = e.mem.alloc(0x240);
        let state = body + 0xe0;
        e.mem.set_f32(info + 8, 0.05);
        e.mem.set_f32(info + 0xc, 20.0);
        e.mem.set_f32(gravity + 8, -5.0); // already multiplied by step time
        e.mem.set_u32(list, body);
        e.mem.set_u32(body + 0x2c, 10); // Props, the coffee mug's layer
        e.mem.set_u8(state + 8, 3);
        e.mem.set_u8(state + 0xbc, 1);
        e.mem.set_u8(state + 0xbd, 1);
        e.mem.set_u16(state + 0x11e, 0x3f00); // half gravity
        e.mem.set_f32(state + 0x68, 30.0);
        e.mem.set_f32(state + 0x8c, 1.0);
        e.mem.set_f32(state + 0x98, 2.0); // local centre of mass above mesh origin

        e.call(
            APPLY_FORCES_AND_STEP,
            &args![solver, info, gravity, list, 1u32, 0xe0u32],
        );
        assert!(e
            .ext_get::<Slot>()
            .unwrap()
            .get()
            .unwrap()
            .reported
            .load(Ordering::Relaxed));
        assert!((e.mem.f32(state + 0xd8) + 2.5).abs() < 1.0e-6);
        assert!((e.mem.f32(state + 0x68) - 29.875).abs() < 1.0e-5);
        assert!((e.mem.f32(state + 0x48) - 27.875).abs() < 1.0e-5);
    }
}
