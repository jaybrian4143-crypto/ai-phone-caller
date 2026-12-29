//! Turns the sound of the AI into the only format that the call uplink takes, and that of the call into what a service takes.

/// Samples of the output for every sample of the input: twice the rate, two channels.
pub const EXPANSION: usize = 4;

/// Converts mono 16-bit PCM at 24 kHz into stereo at 48 kHz. `previous` is the last sample of the
/// frame before; the last sample of this frame is returned.
pub fn to_call_format(frame: &[u8], output: &mut [i16], mut previous: i16) -> i16 {
    for (bytes, target) in frame.as_chunks().0.iter().zip(output.as_chunks_mut::<EXPANSION>().0) {
        let sample = i16::from_le_bytes(*bytes);
        let between = ((i32::from(previous) + i32::from(sample)) / 2) as i16;
        *target = [between, between, sample, sample];
        previous = sample;
    }
    previous
}

/// How loud a frame is, in percent of the loudest possible sound. For the display only.
pub fn level(frame: &[u8]) -> i32 {
    let peak = frame.as_chunks().0.iter().map(|bytes| i32::from(i16::from_le_bytes(*bytes)).abs()).max().unwrap_or(0);
    peak * 100 / (1 << 15)
}

/// Converts mono 16-bit PCM from 24 kHz to 16 kHz, piece by piece. What 16 kHz cannot hold is taken out, or it would come back as other tones.
pub struct Resampler {
    filter: [f32; Self::TAPS],
    /// The end of the sound so far, as much as the next samples need.
    input: Vec<f32>,
    /// Of the next sample, in steps of 48 kHz from the beginning of the input.
    at: usize,
}

impl Resampler {
    /// At 48 kHz, where both rates meet: every second step is a sample of the input, every third one of the output.
    const TAPS: usize = 64;
    const CUTOFF: f32 = 7_200.0 / 48_000.0;

    pub fn new() -> Self {
        let mut filter = std::array::from_fn(|i| {
            let x = i as f32 - (Self::TAPS - 1) as f32 / 2.0;
            let window = 0.5 - 0.5 * (std::f32::consts::TAU * (i as f32 + 0.5) / Self::TAPS as f32).cos();
            (std::f32::consts::TAU * Self::CUTOFF * x).sin() / (std::f32::consts::PI * x) * window
        });
        let sum: f32 = filter.iter().sum();
        filter.iter_mut().for_each(|tap| *tap *= 2.0 / sum); // only every second step has a sample
        Self { filter, input: vec![0.0; Self::TAPS / 2], at: Self::TAPS }
    }

    pub fn convert(&mut self, pcm: &[u8]) -> Vec<u8> {
        self.input.extend(pcm.as_chunks().0.iter().map(|&bytes| f32::from(i16::from_le_bytes(bytes))));
        let mut output = Vec::with_capacity(pcm.len() * 2 / 3 + 2);
        while self.at / 2 < self.input.len() {
            // Steps without a sample are nothing, so only every second tap counts.
            let first = self.at % 2;
            let taps = self.filter[first..].iter().step_by(2);
            let sum: f32 = taps.enumerate().map(|(i, tap)| tap * self.input[(self.at - first) / 2 - i]).sum();
            output.extend((sum.round() as i16).to_le_bytes());
            self.at += 3;
        }
        let done = (self.at - Self::TAPS) / 2;
        self.input.drain(..done);
        self.at -= done * 2;
        output
    }
}

impl Default for Resampler {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_voice_passes_the_change_of_the_rate_and_what_does_not_fit_is_taken_out() {
        /// The height of a tone after the change, converted in pieces of 40 ms like in a call.
        fn height(hertz: f32) -> (usize, i16) {
            let wave = |i: usize| ((std::f32::consts::TAU * hertz * i as f32 / 24_000.0).sin() * 10_000.0) as i16;
            let sound: Vec<u8> = (0..24_000).flat_map(|i| wave(i).to_le_bytes()).collect();
            let mut resampler = Resampler::new();
            let output: Vec<u8> = sound.chunks(1_920).flat_map(|piece| resampler.convert(piece)).collect();
            let samples: Vec<i16> = output.as_chunks().0.iter().map(|&bytes| i16::from_le_bytes(bytes)).collect();
            (samples.len(), samples[1_000..].iter().map(|sample| sample.saturating_abs()).max().unwrap())
        }
        for hertz in [100.0, 1_000.0, 3_400.0, 5_000.0] {
            let (samples, height) = height(hertz);
            assert_eq!(samples, 16_000);
            assert!((9_700..=10_100).contains(&height), "{hertz} Hz: {height}");
        }
        for hertz in [9_000.0, 11_000.0] {
            assert!(height(hertz).1 < 200, "{hertz} Hz: {}", height(hertz).1);
        }
    }

    #[test]
    fn samples_are_doubled_across_frame_borders() {
        let mut output = [0; 8];
        let frame: Vec<u8> = [100_i16, -32768].iter().flat_map(|sample| sample.to_le_bytes()).collect();
        assert_eq!(to_call_format(&frame, &mut output, 50), -32768);
        assert_eq!(output, [75, 75, 100, 100, -16334, -16334, -32768, -32768]);
    }
}
