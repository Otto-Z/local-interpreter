//! Minimal WAV reader for tests and the speed tool (16-bit PCM or 32-bit float, any channel count).

use std::path::Path;

/// Reads a WAV file as mono samples in [-1, 1] (channels are averaged) and its sample rate.
pub fn read_wav(path: &Path) -> std::io::Result<(Vec<f32>, u32)> {
    parse_wav(&std::fs::read(path)?)
}

fn invalid(msg: &str) -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::InvalidData, msg.to_string())
}

pub(crate) fn parse_wav(data: &[u8]) -> std::io::Result<(Vec<f32>, u32)> {
    if data.len() < 12 || &data[0..4] != b"RIFF" || &data[8..12] != b"WAVE" {
        return Err(invalid("not a RIFF/WAVE file"));
    }
    let u16_at = |i: usize| u16::from_le_bytes([data[i], data[i + 1]]);
    let u32_at = |i: usize| u32::from_le_bytes([data[i], data[i + 1], data[i + 2], data[i + 3]]);

    let mut pos = 12;
    let mut fmt: Option<(u16, u16, u32, u16)> = None;
    while pos + 8 <= data.len() {
        let id = &data[pos..pos + 4];
        let size = u32_at(pos + 4) as usize;
        let body = pos + 8;
        let end = body.saturating_add(size).min(data.len());
        if id == b"fmt " {
            if size < 16 || body + 16 > data.len() {
                return Err(invalid("short fmt chunk"));
            }
            let mut format = u16_at(body);
            if format == 0xFFFE && size >= 40 {
                // WAVE_FORMAT_EXTENSIBLE: the real format is the first two bytes of the sub-format GUID.
                format = u16_at(body + 24);
            }
            fmt = Some((
                format,
                u16_at(body + 2),
                u32_at(body + 4),
                u16_at(body + 14),
            ));
        } else if id == b"data" {
            let (format, channels, rate, bits) = fmt.ok_or_else(|| invalid("data before fmt"))?;
            let channels = channels.max(1) as usize;
            let bytes = &data[body..end];
            let mono: Vec<f32> = match (format, bits) {
                (1, 16) => frames(bytes, 2, channels, |b| {
                    i16::from_le_bytes([b[0], b[1]]) as f32 / 32768.0
                }),
                (3, 32) => frames(bytes, 4, channels, |b| {
                    // Float WAVs may exceed full scale or hold NaN/inf; the models expect [-1, 1].
                    let x = f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
                    if x.is_finite() {
                        x.clamp(-1.0, 1.0)
                    } else {
                        0.0
                    }
                }),
                _ => {
                    return Err(invalid(
                        "only 16-bit PCM and 32-bit float WAV are supported",
                    ))
                }
            };
            return Ok((mono, rate));
        }
        pos = body + size + (size & 1);
    }
    Err(invalid("no data chunk"))
}

fn frames(bytes: &[u8], width: usize, channels: usize, sample: impl Fn(&[u8]) -> f32) -> Vec<f32> {
    bytes
        .chunks_exact(width * channels)
        .map(|frame| frame.chunks_exact(width).map(&sample).sum::<f32>() / channels as f32)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::parse_wav;

    fn wav(format: u16, channels: u16, bits: u16, payload: &[u8]) -> Vec<u8> {
        let mut v = Vec::new();
        v.extend_from_slice(b"RIFF");
        v.extend_from_slice(&(36 + payload.len() as u32).to_le_bytes());
        v.extend_from_slice(b"WAVEfmt ");
        v.extend_from_slice(&16u32.to_le_bytes());
        v.extend_from_slice(&format.to_le_bytes());
        v.extend_from_slice(&channels.to_le_bytes());
        v.extend_from_slice(&16000u32.to_le_bytes());
        v.extend_from_slice(&(16000u32 * channels as u32 * bits as u32 / 8).to_le_bytes());
        v.extend_from_slice(&(channels * bits / 8).to_le_bytes());
        v.extend_from_slice(&bits.to_le_bytes());
        v.extend_from_slice(b"LIST");
        v.extend_from_slice(&3u32.to_le_bytes());
        v.extend_from_slice(&[0, 0, 0, 0]); // odd chunk + pad byte
        v.extend_from_slice(b"data");
        v.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        v.extend_from_slice(payload);
        v
    }

    #[test]
    fn pcm16_stereo_is_downmixed() {
        let mut p = Vec::new();
        for s in [16384i16, -16384, 32767, 32767] {
            p.extend_from_slice(&s.to_le_bytes());
        }
        let (s, rate) = parse_wav(&wav(1, 2, 16, &p)).unwrap();
        assert_eq!(rate, 16000);
        assert_eq!(s.len(), 2);
        assert!(s[0].abs() < 1e-6);
        assert!((s[1] - 32767.0 / 32768.0).abs() < 1e-6);
    }

    #[test]
    fn float32_mono() {
        let mut p = Vec::new();
        for s in [0.5f32, -0.25] {
            p.extend_from_slice(&s.to_le_bytes());
        }
        let (s, _) = parse_wav(&wav(3, 1, 32, &p)).unwrap();
        assert_eq!(s, vec![0.5, -0.25]);
    }

    #[test]
    fn float32_out_of_range_is_sanitised() {
        let mut p = Vec::new();
        for s in [1.5f32, -3.0, f32::NAN, f32::INFINITY] {
            p.extend_from_slice(&s.to_le_bytes());
        }
        let (s, _) = parse_wav(&wav(3, 1, 32, &p)).unwrap();
        assert_eq!(s, vec![1.0, -1.0, 0.0, 0.0]);
    }

    #[test]
    fn rejects_other_files() {
        assert!(parse_wav(b"not a wav file at all").is_err());
        assert!(parse_wav(&wav(1, 1, 8, &[0, 1])).is_err());
    }
}
