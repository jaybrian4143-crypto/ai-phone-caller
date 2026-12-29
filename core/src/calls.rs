//! Tells the calls of the phone apart, and decides when the app may end one. Android's Telecom
//! service gives every call an id and lists all of them, with their states, in the text that it dumps.
//!
//! The phone can only be told to end "the call", which is the one in front. So before every such
//! command the list has to show that this is the call that the app has placed or answered itself.

/// How long the end of a call may take before somebody has to look at it.
const END_WITHIN_MS: i64 = 12_000;
const SEND_AT_MOST: i32 = 3;
const SEND_AGAIN_AFTER_MS: i64 = 3_000;

struct Call<'a> {
    id: &'a str,
    state: &'a str,
    /// Not one of an app such as Messenger, which Telecom lists as well.
    is_phone_call: bool,
    /// The package that handles it.
    maker: &'a str,
}

impl Call<'_> {
    fn is_over(&self) -> bool {
        matches!(self.state, "DISCONNECTED" | "ABORTED")
    }

    /// States that only a call made on this phone goes through.
    fn is_being_placed(&self) -> bool {
        matches!(self.state, "NEW" | "CONNECTING" | "SELECT_PHONE_ACCOUNT" | "DIALING" | "PULLING")
    }

    fn is_ringing(&self) -> bool {
        matches!(self.state, "RINGING" | "SIMULATED_RINGING")
    }
}

/// What has become of the call of the app. The numbers are part of the interface to the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum Standing {
    /// The list could not be read, or another call is on its way: nothing can be said for certain.
    Unknown = -1,
    Gone = 0,
    /// Dialing or ringing at the other end.
    Calling = 1,
    /// Answered and in front. Another call may be ringing meanwhile.
    Talking = 2,
    /// On hold, or next to another call that is being talked on: the user has taken over.
    Away = 3,
    /// Somebody has already ended it.
    Ending = 4,
}

impl Standing {
    pub fn from_number(number: i32) -> Self {
        [Self::Gone, Self::Calling, Self::Talking, Self::Away, Self::Ending]
            .into_iter()
            .find(|standing| *standing as i32 == number)
            .unwrap_or(Self::Unknown)
    }
}

/// The numbers are part of the interface to the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum EndStep {
    Wait = 0,
    /// Tell the phone to end the call in front.
    Send = 1,
    Over = 2,
    /// The user has taken over: leave every call alone.
    HandOver = 3,
    /// Nothing helped so far.
    GiveUp = 4,
}

/// Whether there is any call, or nothing when the list cannot be read.
pub fn occupied(dump: &str) -> Option<bool> {
    Some(list(dump)?.iter().any(|call| !call.is_over()))
}

/// The id of the call that is being placed right now, if there is exactly one.
pub fn placed(dump: &str) -> Option<&str> {
    let calls = list(dump)?;
    let mut candidates = calls.iter().filter(|call| call.is_phone_call && call.is_being_placed());
    let first = candidates.next()?;
    candidates.next().is_none().then_some(first.id)
}

/// Whether this is a phone call that rings and nothing else is going on. Only then the app may answer it. With an app, the
/// same for a call of that app.
pub fn rings_alone(dump: &str, id: &str, app: Option<&str>) -> bool {
    alone(dump, id).is_some_and(|call| app.map_or(call.is_phone_call, |app| call.maker == app) && call.state == "RINGING")
}

/// Whether this is a call of that app which is being placed on this phone, and nothing else is going on. Only then the AI
/// may take it over from the user. Once it is active, nobody can tell from the list who has begun it.
pub fn placed_alone(dump: &str, id: &str, app: &str) -> bool {
    alone(dump, id).is_some_and(|call| call.maker == app && call.is_being_placed())
}

/// The call with this id, if there is no other.
fn alone<'a>(dump: &'a str, id: &str) -> Option<Call<'a>> {
    let mut present = list(dump)?.into_iter().filter(|call| !call.is_over());
    let first = present.next()?;
    (first.id == id && present.next().is_none()).then_some(first)
}

/// Whether there is no other call, not even one that rings.
pub fn is_only(dump: &str, id: &str) -> bool {
    list(dump).is_some_and(|calls| calls.iter().all(|call| call.id == id || call.is_over()))
}

pub fn standing(dump: &str, ours: &str) -> Standing {
    let Some(calls) = list(dump) else { return Standing::Unknown };
    let Some(call) = calls.iter().find(|call| call.id == ours) else { return Standing::Gone };
    let others: Vec<_> = calls.iter().filter(|other| other.id != ours && !other.is_over() && !other.is_ringing()).collect();
    match call.state {
        _ if call.is_over() => Standing::Gone,
        "ON_HOLD" => Standing::Away,
        _ if others.iter().any(|other| other.state == "ACTIVE") => Standing::Away,
        // One that is only starting or ending may or may not come to the front.
        _ if !others.is_empty() => Standing::Unknown,
        "DISCONNECTING" => Standing::Ending,
        "ACTIVE" => Standing::Talking,
        _ if call.is_being_placed() => Standing::Calling,
        _ => Standing::Unknown,
    }
}

/// What to do next in order to end the call. `sent` commands have been given, the last one
/// `since_sent_ms` ago, and `elapsed_ms` have passed since the decision to end it.
pub fn end_step(standing: Standing, sent: i32, since_sent_ms: i64, elapsed_ms: i64) -> EndStep {
    match standing {
        Standing::Gone => EndStep::Over,
        Standing::Away => EndStep::HandOver,
        _ if elapsed_ms > END_WITHIN_MS => EndStep::GiveUp,
        Standing::Unknown => EndStep::Wait,
        Standing::Ending if sent == 0 && elapsed_ms < SEND_AGAIN_AFTER_MS => EndStep::Wait,
        _ if sent == 0 || (sent < SEND_AT_MOST && since_sent_ms >= SEND_AGAIN_AFTER_MS) => EndStep::Send,
        _ => EndStep::Wait,
    }
}

/// All calls, or nothing unless the whole list is there and every entry is understood.
fn list(dump: &str) -> Option<Vec<Call<'_>>> {
    let indent = |line: &str| line.len() - line.trim_start().len();
    let mut lines = dump.lines().skip_while(|line| line.trim() != "mCalls:");
    let margin = indent(lines.next()?);
    let mut calls = Vec::new();
    for line in lines.filter(|line| !line.trim().is_empty()) {
        if indent(line) <= margin {
            let next_heading = ["mPendingCall:", "mCallAudioManager:"].iter().any(|heading| line.trim().starts_with(heading));
            return (next_heading && indent(line) == margin).then_some(calls);
        }
        let (id, rest) = line.trim().strip_prefix("[Call id=")?.split_once(", state=")?;
        let (state, details) = rest.split_once(',')?;
        let maker = details.split_once("tpac=ComponentInfo{").and_then(|(_, rest)| rest.split_once('/')).map_or("", |(package, _)| package);
        calls.push(Call { id, state, is_phone_call: details.contains(" handle=tel:"), maker });
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The entries are worded as on the Galaxy S22 with One UI 8. The ids of Messenger calls start with M.
    fn dump(calls: &[(&str, &str)]) -> String {
        let entry = |(id, state): &(&str, &str)| match id.starts_with('M') {
            true => format!("    [Call id={id}, state={state}, tpac=ComponentInfo{{com.facebook.orca/x.RtcSelfManagedConnectionService}}, ***, UserHandle{{0}}, cmgr=null, handle=fb-messenger:***, vidst=A, childs(0), has_parent(false), cap=[], prop=[ self_mng]], voip=true\n"),
            false => format!("    [Call id={id}, state={state}, tpac=ComponentInfo{{com.android.phone/com.android.services.telephony.TelephonyConnectionService}}, 2, UserHandle{{0}}, cmgr=null, handle=tel:***, vidst=A, childs(0), has_parent(false), cap=[], prop=[]], voip=false\n"),
        };
        let entries: String = calls.iter().map(entry).collect();
        format!("CallsManager: \n  mCalls: \n{entries}  mCallAudioManager:\n    All calls:\n      TC@1\n")
    }

    #[test]
    fn only_the_call_that_is_being_placed_is_claimed() {
        assert_eq!(placed(&dump(&[("TC@5", "DIALING")])), Some("TC@5"));
        assert_eq!(placed(&dump(&[("TC@5", "CONNECTING"), ("TC@4", "DISCONNECTED"), ("TC@6", "RINGING")])), Some("TC@5"));
        // A call that the user has just answered is not ours, whatever happened to the dialing.
        for others in [vec![], vec![("M6", "DIALING")], vec![("TC@6", "RINGING")], vec![("TC@6", "ACTIVE")], vec![("TC@5", "DIALING"), ("TC@6", "CONNECTING")]] {
            assert_eq!(placed(&dump(&others)), None);
        }
        assert!(is_only(&dump(&[("M5", "ACTIVE"), ("M4", "DISCONNECTED")]), "M5"));
        assert!(!is_only(&dump(&[("M5", "ACTIVE"), ("M6", "RINGING")]), "M5") && !is_only("", "M5"));
        assert_eq!(occupied(&dump(&[])), Some(false));
        assert_eq!(occupied(&dump(&[("TC@4", "ON_HOLD")])), Some(true));
        assert_eq!(occupied(&dump(&[("M4", "ACTIVE")])), Some(true));
    }

    #[test]
    fn our_call_is_told_apart_from_the_calls_of_the_user() {
        for (calls, expected) in [
            (vec![("TC@5", "DIALING")], Standing::Calling),
            (vec![("TC@5", "ACTIVE")], Standing::Talking),
            (vec![("TC@5", "ACTIVE"), ("TC@6", "RINGING")], Standing::Talking),
            (vec![("TC@5", "ON_HOLD"), ("TC@6", "ACTIVE")], Standing::Away),
            (vec![("TC@5", "ON_HOLD")], Standing::Away),
            (vec![("TC@5", "ACTIVE"), ("M6", "ACTIVE")], Standing::Away),
            (vec![("TC@5", "ACTIVE"), ("TC@6", "CONNECTING")], Standing::Unknown),
            (vec![("TC@5", "ACTIVE"), ("TC@6", "DISCONNECTING")], Standing::Unknown),
            (vec![("TC@5", "DISCONNECTING")], Standing::Ending),
            (vec![("TC@5", "DISCONNECTING"), ("TC@6", "ACTIVE")], Standing::Away),
            (vec![("TC@5", "DISCONNECTING"), ("TC@6", "DIALING")], Standing::Unknown),
            (vec![("TC@5", "DISCONNECTED"), ("TC@6", "ACTIVE")], Standing::Gone),
            (vec![("TC@6", "ACTIVE")], Standing::Gone), // the user ended ours and took the other one
            (vec![], Standing::Gone),
            (vec![("TC@5", "SOMETHING_NEW")], Standing::Unknown),
        ] {
            assert_eq!(standing(&dump(&calls), "TC@5"), expected, "{calls:?}");
        }
    }

    #[test]
    fn only_a_phone_call_that_rings_alone_may_be_answered() {
        for (calls, expected) in [
            (vec![("TC@5", "RINGING")], true),
            (vec![("TC@4", "DISCONNECTED"), ("TC@5", "RINGING")], true),
            (vec![("TC@5", "RINGING"), ("TC@6", "ACTIVE")], false),
            (vec![("TC@5", "RINGING"), ("TC@6", "RINGING")], false),
            (vec![("TC@6", "RINGING")], false),
            (vec![("TC@5", "ACTIVE")], false),
            (vec![], false),
        ] {
            assert_eq!(rings_alone(&dump(&calls), "TC@5", None), expected, "{calls:?}");
        }
        let messenger = Some("com.facebook.orca");
        assert!(rings_alone(&dump(&[("M5", "RINGING")]), "M5", messenger));
        assert!(!rings_alone(&dump(&[("M5", "RINGING")]), "M5", Some("jp.naver.line.android")));
        assert!(!rings_alone(&dump(&[("M5", "RINGING"), ("TC@6", "ACTIVE")]), "M5", messenger));
        assert!(!rings_alone(&dump(&[("TC@5", "RINGING")]), "TC@5", messenger));
        let of_an_app = dump(&[("TC@5", "RINGING")]).replace("handle=tel:", "handle=fb-messenger:");
        assert!(!rings_alone(&of_an_app, "TC@5", None));
        assert!(!rings_alone("Permission Denial", "TC@5", None));
    }

    #[test]
    fn only_a_call_that_the_user_is_placing_alone_in_that_app_may_be_taken_over() {
        let messenger = "com.facebook.orca";
        for (calls, expected) in [
            (vec![("M5", "DIALING")], true),
            (vec![("M4", "DISCONNECTED"), ("M5", "CONNECTING")], true),
            (vec![("M5", "ACTIVE")], false), // could be one that the user has answered
            (vec![("M5", "RINGING")], false),
            (vec![("M6", "DIALING")], false),
            (vec![("M5", "DIALING"), ("TC@6", "ACTIVE")], false),
            (vec![("M5", "DIALING"), ("TC@6", "RINGING")], false),
            (vec![], false),
        ] {
            assert_eq!(placed_alone(&dump(&calls), "M5", messenger), expected, "{calls:?}");
        }
        assert!(!placed_alone(&dump(&[("M5", "DIALING")]), "M5", "jp.naver.line.android"));
        assert!(!placed_alone(&dump(&[("TC@5", "DIALING")]), "TC@5", messenger)); // of the SIM card
        assert!(!placed_alone("Permission Denial", "M5", messenger));
    }

    #[test]
    fn a_list_that_is_not_fully_understood_counts_as_unknown() {
        let whole = dump(&[("TC@5", "ACTIVE")]);
        let cut_off = &whole[..whole.find("  mCallAudioManager").unwrap()];
        let not_indented = whole.replace("    [Call", "  [Call");
        let other_heading = whole.replace("mCallAudioManager", "mSomethingElse");
        for text in ["", "Permission Denial", cut_off, &not_indented, &other_heading, "  mCalls: \n    Call TC@5 ACTIVE\n  mCallAudioManager:\n"] {
            assert_eq!((standing(text, "TC@5"), occupied(text), placed(text)), (Standing::Unknown, None, None), "{text}");
        }
    }

    #[test]
    fn the_command_to_end_a_call_is_given_only_while_ours_is_in_front() {
        for standing in [Standing::Calling, Standing::Talking] {
            assert_eq!(end_step(standing, 0, 0, 0), EndStep::Send);
            assert_eq!(end_step(standing, 1, 2_900, 3_000), EndStep::Wait);
            assert_eq!(end_step(standing, 1, 3_000, 3_100), EndStep::Send);
            assert_eq!(end_step(standing, 3, 5_000, 11_000), EndStep::Wait);
            assert_eq!(end_step(standing, 3, 6_000, 12_001), EndStep::GiveUp);
        }
        for elapsed in [0, 5_000, 20_000] {
            assert_eq!(end_step(Standing::Away, 1, 5_000, elapsed), EndStep::HandOver);
            assert_eq!(end_step(Standing::Gone, 1, 5_000, elapsed), EndStep::Over);
            assert_ne!(end_step(Standing::Unknown, 0, 0, elapsed), EndStep::Send);
        }
        assert_eq!(end_step(Standing::Ending, 0, 0, 100), EndStep::Wait);
        assert_eq!(end_step(Standing::Ending, 0, 0, 3_000), EndStep::Send);
    }
}
