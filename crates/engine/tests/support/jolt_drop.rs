//! Local comparison against a standalone Jolt executable. See research/jolt-shadow/README.md.

use super::{
    box_body, empty_scene, gap, is_awake, step, ADD_ENTITY, BOX_RADIUS, CONTACTS, CONTINUOUS,
    LINEAR_VELOCITY, POSITION, ROTATION, SECONDS, SERIAL,
};
use engine::Engine;
use std::io::{BufWriter, Write};
use std::path::PathBuf;
use std::process::{Command, Stdio};

// The world gravity vector (+0x10, read by the translated hkpWorld constructor).
const WORLD_GRAVITY_Z: u32 = 0x18;
// hkpRigidBody constructor (00ca8c90); the material and damping fields follow the
// hkpRigidBodyCinfo layout (Xbox PDB).
const FRICTION: u32 = 0x90;
const RESTITUTION: u32 = 0x94;
const LINEAR_DAMPING: u32 = 0x194;
const ANGULAR_DAMPING: u32 = 0x198;
const SLAB_HALF: [f32; 3] = [40.0, 40.0, 5.0];
const BOX_HALF: f32 = 10.0;
const START_Z: f32 = 30.0;
const MASS: f32 = 10.0;
const STEPS: usize = 240;
const METRES_PER_HAVOK_UNIT: f32 = 0.1;

struct Sample {
    position: [f32; 3],
    velocity: [f32; 3],
    up_z: f32,
    awake: bool,
    contact_added: bool,
}

fn read_sample(e: &Engine, world: u32, body: u32, contact_added: bool) -> Sample {
    let metres =
        |offset| [0, 4, 8].map(|lane| e.mem.f32(body + offset + lane) * METRES_PER_HAVOK_UNIT);
    Sample {
        position: metres(POSITION),
        velocity: metres(LINEAR_VELOCITY),
        up_z: e.mem.f32(body + ROTATION + 0x28),
        awake: is_awake(e, world, body),
        contact_added,
    }
}

fn havok_drop() -> (String, Vec<Sample>) {
    let (mut e, world) = empty_scene(CONTINUOUS, 1);
    let slab = box_body(&mut e, SLAB_HALF, [0.0, 0.0, -SLAB_HALF[2]], 0.0, 1);
    let body = box_body(&mut e, [BOX_HALF; 3], [0.0, 0.0, START_Z], MASS, 4);
    e.call(ADD_ENTITY, &[world, slab, 1]);
    e.call(ADD_ENTITY, &[world, body, 1]);

    // Send the same geometry, timing and actual Havok material values to Jolt;
    // only lengths, velocities and acceleration change units (not mass or damping).
    let m = METRES_PER_HAVOK_UNIT;
    let fixture = format!(
        "{STEPS} {SECONDS} {} {} {} {} {} {} {MASS} {} {} {} {} {} {}\n",
        e.mem.f32(world + WORLD_GRAVITY_Z) * m,
        SLAB_HALF[0] * m,
        SLAB_HALF[2] * m,
        BOX_HALF * m,
        BOX_RADIUS * m,
        START_Z * m,
        e.mem.f32(slab + FRICTION),
        e.mem.f32(slab + RESTITUTION),
        e.mem.f32(body + FRICTION),
        e.mem.f32(body + RESTITUTION),
        e.mem.f32(body + LINEAR_DAMPING),
        e.mem.f32(body + ANGULAR_DAMPING),
    );
    let mut trace = vec![read_sample(&e, world, body, false)];
    for _ in 0..STEPS {
        CONTACTS.lock().unwrap().clear();
        step(&mut e, world);
        let contact = CONTACTS
            .lock()
            .unwrap()
            .iter()
            .any(|c| (c.a == slab && c.b == body) || (c.a == body && c.b == slab));
        trace.push(read_sample(&e, world, body, contact));
    }
    (fixture, trace)
}

fn parse_row(line: &str, step: usize) -> Option<Sample> {
    let mut fields = line.split_ascii_whitespace();
    if fields.next()?.parse::<usize>().ok()? != step {
        return None;
    }
    let mut number = || fields.next()?.parse::<f32>().ok().filter(|n| n.is_finite());
    let position = [number()?, number()?, number()?];
    let velocity = [number()?, number()?, number()?];
    let up_z = number()?;
    let mut flag = || match fields.next()? {
        "0" => Some(false),
        "1" => Some(true),
        _ => None,
    };
    let awake = flag()?;
    let contact_added = flag()?;
    fields.next().is_none().then_some(Sample {
        position,
        velocity,
        up_z,
        awake,
        contact_added,
    })
}

fn jolt_drop(probe: PathBuf, fixture: &str) -> Vec<Sample> {
    let mut child = Command::new(&probe)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap_or_else(|err| panic!("{}: {err}", probe.display()));
    child
        .stdin
        .take()
        .unwrap()
        .write_all(fixture.as_bytes())
        .unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "Jolt probe exited with {}",
        output.status
    );
    let stdout = String::from_utf8(output.stdout).unwrap();
    let trace: Vec<_> = stdout
        .lines()
        .enumerate()
        .map(|(i, line)| parse_row(line, i).unwrap_or_else(|| panic!("bad Jolt row {i}: {line}")))
        .collect();
    assert_eq!(trace.len(), STEPS + 1, "incomplete Jolt trace");
    trace
}

fn write_traces(path: PathBuf, havok: &[Sample], jolt: &[Sample]) -> std::io::Result<()> {
    let mut out = BufWriter::new(std::fs::File::create(path)?);
    writeln!(
        out,
        "engine\tstep\tseconds\tx_m\ty_m\tz_m\tvx_m_s\tvy_m_s\tvz_m_s\tup_z\tawake\tcontact_added"
    )?;
    for (name, samples) in [("Havok", havok), ("Jolt", jolt)] {
        for (i, s) in samples.iter().enumerate() {
            let [x, y, z] = s.position;
            let [vx, vy, vz] = s.velocity;
            writeln!(
                out,
                "{name}\t{i}\t{}\t{x}\t{y}\t{z}\t{vx}\t{vy}\t{vz}\t{}\t{}\t{}",
                i as f32 * SECONDS,
                s.up_z,
                u8::from(s.awake),
                u8::from(s.contact_added)
            )?;
        }
    }
    out.flush()
}

fn summarize(name: &str, trace: &[Sample]) -> usize {
    let start = &trace[0];
    assert!(start.awake && gap(start.position[2], START_Z * METRES_PER_HAVOK_UNIT) < 1e-5);
    let impact = trace
        .iter()
        .position(|s| s.contact_added)
        .expect("slab contact");
    let rebound = trace[impact..]
        .iter()
        .skip_while(|s| s.velocity[2] <= 0.01)
        .take_while(|s| s.velocity[2] > 0.01)
        .map(|s| s.position[2])
        .reduce(f32::max);
    let sleep = trace.iter().position(|s| !s.awake);
    let rest = trace.last().unwrap();
    println!("{name}: first contact step {impact}, first rebound peak Z {rebound:?} m, final Z {:.4} m, first sleep step {sleep:?}", rest.position[2]);
    assert!(
        (15..=60).contains(&impact),
        "{name}: unexpected time to contact"
    );
    let expected_z = (BOX_HALF + 2.0 * BOX_RADIUS) * METRES_PER_HAVOK_UNIT;
    assert!(
        gap(rest.position[2], expected_z) < 0.05,
        "{name}: box did not rest on slab"
    );
    assert!(
        rest.velocity.iter().all(|v| v.abs() < 0.05),
        "{name}: box still moving"
    );
    impact
}

#[test]
#[ignore = "needs the player's FalloutNV.exe and the standalone Jolt probe (NV_DATA, NV_JOLT_PROBE)"]
fn single_box_drop() {
    let probe =
        PathBuf::from(std::env::var_os("NV_JOLT_PROBE").expect("NV_JOLT_PROBE: path to jolt-drop"));
    let _one = SERIAL
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let (fixture, havok) = havok_drop();
    let jolt = jolt_drop(probe, &fixture);
    if let Some(path) = std::env::var_os("NV_JOLT_TRACE") {
        write_traces(path.into(), &havok, &jolt).expect("write NV_JOLT_TRACE");
    }
    let first_contact = summarize("Havok", &havok).min(summarize("Jolt", &jolt));
    let z_gaps = havok
        .iter()
        .zip(&jolt)
        .map(|(h, j)| gap(h.position[2], j.position[2]));
    let before_contact = z_gaps.clone().take(first_contact).fold(0.0, f32::max);
    let max_z_gap = z_gaps.fold(0.0, f32::max);
    println!("Maximum height difference: {before_contact:.4} m before contact; {max_z_gap:.4} m over {STEPS} steps");
}
