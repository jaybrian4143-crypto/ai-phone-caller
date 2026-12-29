//! Decides, while an incoming call rings, whether the AI may answer it. Whatever is not certain means
//! that the phone goes on ringing as if this app did not exist.

/// The AI is made ready this long before it is going to answer.
const WARM_UP_MS: i64 = 8_000;

/// What the app knows about the call and the phone at this moment. The bits are part of the interface.
pub mod fact {
    /// A call of the mobile network, or of an app whose calls the user wants the AI to answer.
    pub const PHONE_CALL: i32 = 1;
    /// No other call exists, not even one of an app.
    pub const ONLY_CALL: i32 = 2;
    /// The network says that it has to do with an emergency.
    pub const EMERGENCY: i32 = 4;
    /// The user does not want the AI to answer this number.
    pub const NEVER_ANSWER: i32 = 8;
    /// The app is still busy with another call.
    pub const APP_BUSY: i32 = 16;
    /// The helper and the AI are both there.
    pub const READY: i32 = 32;
}

/// The numbers are part of the interface to the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum RingStep {
    /// The user still has time to answer.
    Wait = 0,
    /// Get everything ready, but let it ring.
    WarmUp = 1,
    Answer = 2,
    // The AI leaves this call alone, and why.
    NotAPhoneCall = 3,
    Emergency = 4,
    NeverAnswer = 5,
    OtherCall = 6,
    AppBusy = 7,
}

pub fn step(facts: i32, ringing_ms: i64, wait_ms: i64) -> RingStep {
    let is = |fact: i32| facts & fact != 0;
    match () {
        () if !is(fact::PHONE_CALL) => RingStep::NotAPhoneCall,
        () if is(fact::EMERGENCY) => RingStep::Emergency,
        () if is(fact::NEVER_ANSWER) => RingStep::NeverAnswer,
        () if !is(fact::ONLY_CALL) => RingStep::OtherCall,
        () if is(fact::APP_BUSY) => RingStep::AppBusy,
        () if ringing_ms >= wait_ms && is(fact::READY) => RingStep::Answer,
        () if ringing_ms >= wait_ms - WARM_UP_MS => RingStep::WarmUp,
        () => RingStep::Wait,
    }
}

#[cfg(test)]
mod tests {
    use super::fact::*;
    use super::*;

    const GOOD: i32 = PHONE_CALL | ONLY_CALL | READY;

    #[test]
    fn the_user_has_the_whole_time_to_answer() {
        assert_eq!(step(GOOD, 11_999, 20_000), RingStep::Wait);
        assert_eq!(step(GOOD, 12_000, 20_000), RingStep::WarmUp);
        assert_eq!(step(GOOD, 19_999, 20_000), RingStep::WarmUp);
        assert_eq!(step(GOOD, 20_000, 20_000), RingStep::Answer);
        assert_eq!(step(GOOD, 0, 0), RingStep::Answer); // everything is answered at once
    }

    #[test]
    fn a_call_that_is_not_certain_goes_on_ringing() {
        for (facts, expected) in [
            (GOOD & !READY, RingStep::WarmUp), // may still become ready
            (GOOD & !PHONE_CALL, RingStep::NotAPhoneCall),
            (GOOD & !ONLY_CALL, RingStep::OtherCall),
            (GOOD | EMERGENCY, RingStep::Emergency),
            (GOOD | NEVER_ANSWER, RingStep::NeverAnswer),
            (GOOD | APP_BUSY, RingStep::AppBusy),
            (0, RingStep::NotAPhoneCall),
        ] {
            assert_eq!(step(facts, 60_000, 20_000), expected);
        }
    }
}
