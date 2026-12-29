use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct ImageSettings {
    pub brightness: i16,
    pub contrast: i16,
    pub saturation: i16,
    pub gamma: i16,
    pub temperature: i16,
    pub tint: i16,
    pub mirror: bool,
}

impl ImageSettings {
    pub fn clamped(self) -> Self {
        Self {
            brightness: self.brightness.clamp(-50, 50),
            contrast: self.contrast.clamp(-50, 50),
            saturation: self.saturation.clamp(-100, 100),
            gamma: self.gamma.clamp(-50, 50),
            temperature: self.temperature.clamp(-50, 50),
            tint: self.tint.clamp(-50, 50),
            mirror: self.mirror,
        }
    }
}

pub struct ImageCorrection {
    settings: ImageSettings,
    y: [u8; 256],
    u: [u8; 256],
    v: [u8; 256],
}

impl Default for ImageCorrection {
    fn default() -> Self {
        Self {
            settings: ImageSettings::default(),
            y: std::array::from_fn(|i| i as u8),
            u: std::array::from_fn(|i| i as u8),
            v: std::array::from_fn(|i| i as u8),
        }
    }
}

impl ImageCorrection {
    pub fn update(&mut self, settings: ImageSettings) {
        let settings = settings.clamped();
        if settings == self.settings {
            return;
        }
        self.settings = settings;
        let contrast = 1.0 + f32::from(settings.contrast)/100.0;
        let brightness = f32::from(settings.brightness)/100.0;
        let exponent = 2.0_f32.powf(-f32::from(settings.gamma)/50.0);
        let saturation = 1.0 + f32::from(settings.saturation)/100.0;
        let temperature = f32::from(settings.temperature)*0.4;
        let tint = f32::from(settings.tint)*0.3;
        for i in 0..256 {
            self.y[i] = if settings.brightness == 0 && settings.contrast == 0 && settings.gamma == 0 {
                i as u8
            } else {
                let x = ((i as f32-16.0)/219.0-0.5)*contrast+0.5+brightness;
                (16.0+219.0*x.clamp(0.0,1.0).powf(exponent)).round() as u8
            };
            self.u[i] = if settings.saturation == 0 && settings.temperature == 0 && settings.tint == 0 {
                i as u8
            } else {
                (128.0+(i as f32-128.0)*saturation-temperature+tint).round().clamp(16.0,240.0) as u8
            };
            self.v[i] = if settings.saturation == 0 && settings.temperature == 0 && settings.tint == 0 {
                i as u8
            } else {
                (128.0+(i as f32-128.0)*saturation+temperature+tint).round().clamp(16.0,240.0) as u8
            };
        }
    }

    pub fn apply(&self, pixels: &mut [u8], w: usize, h: usize) {
        if self.settings == ImageSettings::default() {
            return;
        }
        let (y, uv) = pixels.split_at_mut(w*h);
        let (u,v) = uv.split_at_mut(w*h/4);
        if self.settings.brightness != 0 || self.settings.contrast != 0 || self.settings.gamma != 0 {
            for value in y.iter_mut() {
                *value = self.y[usize::from(*value)];
            }
        }
        if self.settings.saturation != 0 || self.settings.temperature != 0 || self.settings.tint != 0 {
            for value in u.iter_mut() {
                *value = self.u[usize::from(*value)];
            }
            for value in v.iter_mut() {
                *value = self.v[usize::from(*value)];
            }
        }
        if self.settings.mirror {
            for row in y.chunks_exact_mut(w) {
                row.reverse();
            }
            for row in u.chunks_exact_mut(w/2) {
                row.reverse();
            }
            for row in v.chunks_exact_mut(w/2) {
                row.reverse();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn neutral_is_exact_and_adjustments_affect_planes() {
        let mut correction = ImageCorrection::default();
        let original = vec![16,80,180,235,90,200];
        let mut pixels = original.clone();
        correction.apply(&mut pixels,2,2);
        assert_eq!(pixels,original);
        correction.update(ImageSettings { brightness: 20, saturation: -100, ..Default::default() });
        correction.apply(&mut pixels,2,2);
        assert!(pixels[0] > original[0]);
        assert!(pixels[1] > original[1]);
        assert_eq!(pixels[3],235);
        assert_eq!(&pixels[4..], &[128,128]);
        correction.update(ImageSettings::default());
        pixels.clone_from(&original);
        correction.apply(&mut pixels,2,2);
        assert_eq!(pixels,original);
    }

    #[test]
    fn mirror_reverses_each_plane_row_and_gamma_lifts_midtones() {
        let mut correction = ImageCorrection::default();
        let mut p = vec![16,50,90,120,140,180,210,235,70,100,150,200];
        correction.update(ImageSettings { mirror: true, ..Default::default() });
        correction.apply(&mut p,4,2);
        assert_eq!(p,vec![120,90,50,16,235,210,180,140,100,70,200,150]);
        correction.update(ImageSettings { gamma: 50, ..Default::default() });
        correction.apply(&mut p,4,2);
        assert!(p[1]>90);
        assert_eq!(p[3],16);
        assert_eq!(p[4],235);
    }
}
