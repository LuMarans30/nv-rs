//! Read one named BSA member to stdout (or list names when no member is given).
use std::{
    env,
    error::Error,
    io::{self, Write},
};

fn main() -> Result<(), Box<dyn Error>> {
    let mut args = env::args().skip(1);
    let path = args.next().ok_or("usage: member ARCHIVE [MEMBER]")?;
    let name = args.next();
    if args.next().is_some() {
        return Err("usage: member ARCHIVE [MEMBER]".into());
    }
    let archive = bsa::Archive::open(path)?;
    let mut out = io::BufWriter::new(io::stdout().lock());
    if let Some(name) = name {
        let entry = archive
            .find(&name)
            .ok_or_else(|| format!("member not found: {name}"))?;
        out.write_all(&archive.read(entry)?)?;
    } else {
        for entry in archive.files() {
            writeln!(out, "{}", entry.path)?;
        }
    }
    out.flush()?;
    Ok(())
}
