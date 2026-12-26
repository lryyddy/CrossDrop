// Shared artwork for the native shell icon and the in-window mark.
pub fn logo(n: usize) -> Vec<u8> {
    let mut pixels = vec![];
    for y in 0..n {
        for x in 0..n {
            let mut color = [0u32; 4];
            for a in 0..4 {
                for b in 0..4 {
                    let x = (x as f32 + (a as f32 + 0.5) / 4.) * 64. / n as f32;
                    let y = (y as f32 + (b as f32 + 0.5) / 4.) * 64. / n as f32;
                    let q = ((x - 32.).abs() - 16.).max(0.).powi(2)
                        + ((y - 32.).abs() - 16.).max(0.).powi(2);
                    if q > 256. {
                        continue;
                    }
                    let arrow = |x: f32, y: f32| {
                        (17.0..48.).contains(&x) && (y - 23.).abs() <= 3.2
                            || ((35.0..51.).contains(&x)
                                && (12.0..27.).contains(&y)
                                && (x - y - 23.).abs() <= 4.4)
                    };
                    let c = if arrow(x, y) {
                        [255, 255, 255]
                    } else if arrow(64. - x, 64. - y) {
                        [134, 251, 221]
                    } else {
                        [
                            22 + (y * 0.35) as u32,
                            160 - (x * 0.6 + y * 0.7) as u32,
                            227 + (x * 0.36) as u32,
                        ]
                    };
                    for i in 0..3 {
                        color[i] += c[i]
                    }
                    color[3] += 1;
                }
            }
            let d = color[3].max(1);
            pixels.extend([
                (color[0] / d) as u8,
                (color[1] / d) as u8,
                (color[2] / d) as u8,
                (color[3] * 255 / 16) as u8,
            ]);
        }
    }
    pixels
}
