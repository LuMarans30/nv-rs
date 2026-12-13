//! Shared with the lightweight Android settings library. A D-pad is one editable group.

pub const GROUPS: usize = 15;
pub const HIT_PADDING: f32 = 6.;

/// The double-tap gesture is handled before pad input. Reserve its entire rectangle.
pub fn console_zone(width: f32, height: f32) -> [f32; 4] {
    let s = scale(width, height);
    let centre = width * 0.5;
    [centre - 24. * s, 12. * s, centre + 24. * s, 56. * s]
}

#[derive(Clone, Copy, Debug)]
pub struct Group {
    pub x: f32,
    pub y: f32,
    pub half_width: f32,
    pub half_height: f32,
    pub corner: f32,
    pub unit: f32,
}

pub fn scale(width: f32, height: f32) -> f32 {
    (height / 360.0).min(width / 480.0)
}

/// v1: one optional normalized centre and size multiplier per group. Empty entries
/// retain the preset's edge anchors, even when the surface aspect ratio changes.
#[derive(Default)]
pub struct Layout([Option<[f32; 3]>; GROUPS]);

impl Layout {
    #[cfg(any(target_os = "android", test))]
    pub fn parse(text: &str) -> Self {
        let mut layout = Self::default();
        for (slot, entry) in layout.0.iter_mut().zip(text.split(';')) {
            let mut fields = entry.split(',').map(str::parse::<f32>);
            if let (Some(Ok(x)), Some(Ok(y)), Some(Ok(k)), None) =
                (fields.next(), fields.next(), fields.next(), fields.next())
            {
                if (0.0..=1.0).contains(&x) && (0.0..=1.0).contains(&y) && (0.6..=1.8).contains(&k)
                {
                    *slot = Some([x, y, k]);
                }
            }
        }
        layout
    }

    pub fn groups(&self, width: f32, height: f32) -> [Group; GROUPS] {
        let s = scale(width, height);
        let w = width / s;
        let h = height / s;
        // Order is the saved layout format and TouchLayoutActivity's preview order.
        let preset = [
            (81., h - 75., 43., 43., 43.),       // Move
            (w - 143., h - 67., 40., 40., 40.),  // Look (menu only)
            (w - 69., h - 89., 21., 21., 21.),   // A
            (w - 30., h - 129., 18., 18., 18.),  // B
            (w - 108., h - 129., 18., 18., 18.), // X
            (w - 69., h - 169., 18., 18., 18.),  // Y
            (68., h - 178., 43., 43., 6.),       // D-pad
            (51., 77., 26., 15., 8.),            // LB
            (w - 51., 77., 26., 15., 8.),        // RB
            (119., 55., 26., 15., 8.),           // LT
            (w - 119., 55., 26., 15., 8.),       // RT
            (157., h - 35., 19., 14., 10.),      // L3
            (w - 49., h - 35., 19., 14., 10.),   // R3
            (w * 0.5 - 60., 34., 21., 13., 7.),  // Back
            (w * 0.5 + 60., 34., 21., 13., 7.),  // Start
        ];
        std::array::from_fn(|i| {
            let (x, y, a, b, r) = preset[i];
            let (x, y, unit) = match self.0[i] {
                None => (x * s, y * s, s),
                Some([x, y, k]) => {
                    let u = k * s;
                    let inset = |v: f32, span: f32, radius: f32| {
                        let edge = radius * u + 4. * s;
                        (v * span).clamp(edge, span - edge)
                    };
                    let mut x = inset(x, width, a);
                    let mut y = inset(y, height, b);
                    // Snap the full button (including its touch padding) clear of the
                    // console even for old layouts or when the aspect ratio changes.
                    let [left, _, right, bottom] = console_zone(width, height);
                    let gap = (HIT_PADDING + 4.) * s;
                    let left = left - a * u - gap;
                    let right = right + a * u + gap;
                    let below = bottom + b * u + gap;
                    if x > left && x < right && y < below {
                        let side = if x < width * 0.5 { left } else { right };
                        if (side - x).abs() < below - y {
                            x = side;
                        } else {
                            y = below;
                        }
                    }
                    (x, y, u)
                }
            };
            Group {
                x,
                y,
                half_width: a * unit,
                half_height: b * unit,
                corner: r * unit,
                unit,
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preset_and_custom_controls_leave_the_console_clear_including_hit_padding() {
        let saved = ["0.49,0.07,1.8", "0.51,0.07,1.8", "0.5,0.15,1.5"];
        for (w, h) in [(480., 360.), (2772., 1280.), (1920., 1080.)] {
            let [left, _, right, bottom] = console_zone(w, h);
            let pad = HIT_PADDING * scale(w, h);
            let preset = Layout::default().groups(w, h);
            assert!(preset[13].x + preset[13].half_width + pad < left);
            assert!(preset[14].x - preset[14].half_width - pad > right);
            for entry in saved {
                for g in Layout::parse(&[entry; GROUPS].join(";")).groups(w, h) {
                    assert!(
                        g.x + g.half_width + pad < left
                            || g.x - g.half_width - pad > right
                            || g.y - g.half_height - pad > bottom
                    );
                }
            }
        }
    }

    #[test]
    fn edits_scale_and_clamp_without_moving_untouched_controls() {
        let custom = Layout::parse("NaN,0,1;0,1,1.8;0.4,0.4,1.5;0,1,100");
        for (w, h) in [(780., 360.), (1920., 1080.), (480., 360.)] {
            let groups = custom.groups(w, h);
            let stock = Layout::default().groups(w, h);
            assert_eq!(groups[0].x, stock[0].x);
            assert!(groups[1].x > groups[1].half_width);
            assert!(groups[1].y + groups[1].half_height < h);
            assert_eq!(groups[2].x, w * 0.4);
            assert_eq!(groups[2].unit, stock[2].unit * 1.5);
            assert_eq!(groups[2].corner, groups[2].half_width);
            assert_eq!(groups[2].half_width, stock[2].half_width * 1.5);
            assert_eq!(groups[3].x, stock[3].x);
        }
    }
}
