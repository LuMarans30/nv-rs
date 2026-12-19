//! Stereo fields in Fallout.ini's [nv-rs Display]. Keep the Android launcher's
//! editor and the game process in agreement, including hand-edited INIs.

#[derive(Clone, Copy)]
pub struct Field {
    pub name: &'static str,
    min: u32,
    max: u32,
    default: u32,
}

impl Field {
    pub fn accepts(self, value: i64) -> bool {
        (i64::from(self.min)..=i64::from(self.max)).contains(&value)
    }

    pub fn parse(self, raw: &str) -> u32 {
        raw.parse::<u32>()
            .ok()
            .filter(|&v| self.accepts(v.into()))
            .unwrap_or(self.default)
    }
}

pub const MODE: Field = Field {
    name: "iStereoMode",
    min: 0,
    max: 3,
    default: 0,
};
pub const DEPTH: Field = Field {
    name: "iStereoDepth",
    min: 0,
    max: 150,
    default: 100,
};
pub const CONVERGENCE: Field = Field {
    name: "iStereoConvergence",
    min: 50,
    max: 1000,
    default: 220,
};
pub const FIELDS: [Field; 3] = [MODE, DEPTH, CONVERGENCE];

pub fn read(text: &str) -> [u32; 3] {
    FIELDS.map(|field| {
        let raw = crate::settings::ini_value(text, "nv-rs Display", field.name);
        field.parse(raw.unwrap_or_default())
    })
}
