//! What assistants have asked for: a call, or other words for the opening. An assistant only asks. The user sees all of it on
//! the phone and allows this one request, and `Errands::approve` then gives away exactly what was shown, once.
//!
//! In memory only: what comes out of a call is kept with the call itself, and a request that is lost can be made again.

use serde_json::{Value, json};

use crate::assistants::random_text;

const MINUTE: u64 = 60_000;
/// How long the user has to decide.
pub const WAIT_MS: u64 = 10 * MINUTE;
/// How long an assistant can ask what has become of it.
const REMEMBER_MS: u64 = 24 * 60 * MINUTE;
const MAX_WAITING: usize = 3;
/// What the user can read at one glance before allowing it.
const MAX_TASK: usize = 300;
const MAX_LINES: usize = 10;
/// Every caller has to listen to it.
const MAX_GREETING: usize = 150;
/// The kind of a request that is about a call. The others are the names of what is to be said differently.
const CALL: &str = "call";
const GREETINGS: [&str; 2] = ["incoming", "outgoing"];

/// What an assistant wants. `assistant` is its connection, `by` what it is called, `person` the saved name or empty. For
/// a greeting, `task` holds its words, and there is no number.
pub struct Asked<'a> {
    pub kind: &'a str,
    pub assistant: &'a str,
    pub by: &'a str,
    pub person: &'a str,
    pub number: &'a str,
    pub task: &'a str,
}

#[derive(Clone, Copy, PartialEq)]
enum State {
    Waiting,
    Expired,
    Denied,
    Calling,
    Done,
}

struct Errand {
    id: String,
    kind: String,
    assistant: String,
    by: String,
    person: String,
    number: String,
    task: String,
    ends: u64,
    state: State,
    /// How the call went, in one word of the app, and the time under which it is kept, or 0.
    outcome: String,
    call: u64,
}

impl Errand {
    /// The second condition is for a clock that was set back.
    fn is_waiting(&self, now: u64) -> bool {
        self.state == State::Waiting && now < self.ends && self.ends - now <= WAIT_MS
    }
}

#[derive(Default)]
pub struct Errands {
    all: Vec<Errand>,
}

impl Errands {
    /// Before everything else: requests of assistants that are no longer connected are gone, and nothing about a person
    /// stays longer than it is needed.
    pub fn tidy(&mut self, now: u64, is_connected: impl Fn(&str) -> bool) {
        self.all.retain(|e| match e.state {
            State::Calling => true,
            _ => is_connected(&e.assistant) && now.saturating_sub(e.ends) < REMEMBER_MS,
        });
        for errand in self.all.iter_mut().filter(|e| e.state != State::Calling && !e.is_waiting(now)) {
            if errand.state == State::Waiting {
                errand.state = State::Expired; // for good, whatever the clock says later: number and task are gone
            }
            errand.person.clear();
            errand.number.clear();
            errand.task.clear();
        }
    }

    /// The id of the request, or why it is refused, in words for the assistant. The number is empty when a name was given
    /// that is not saved. That comes last: names can only be tried out with requests that the user gets to see.
    pub fn ask(&mut self, asked: &Asked, now: u64) -> Result<String, &'static str> {
        let number: String = asked.number.chars().filter(|c| !" -().".contains(*c)).collect();
        let task = asked.task.replace("\r\n", "\n");
        let task = task.trim();
        let is_call = asked.kind == CALL;
        if task.is_empty() {
            return Err("The task is missing.");
        }
        if !is_call && (!GREETINGS.contains(&asked.kind) || task.chars().count() > MAX_GREETING || task.lines().count() > 1) {
            return Err("A greeting is for incoming or outgoing calls and has at most 150 characters in one line.");
        }
        if task.chars().count() > MAX_TASK || task.lines().count() > MAX_LINES {
            return Err("The task is too long. The user has to read all of it on the phone: at most 300 characters in at most 10 lines.");
        }
        if task.chars().any(is_unseen) {
            return Err("The task holds characters that cannot be seen. Send plain text only.");
        }
        // An answer can get lost, and the assistant then asks again.
        if let Some(same) = self.all.iter().find(|e| e.is_waiting(now) && e.assistant == asked.assistant && e.kind == asked.kind && e.number == number && e.task == task) {
            return Ok(same.id.clone());
        }
        if self.all.iter().filter(|e| e.is_waiting(now)).count() >= MAX_WAITING {
            return Err("Three requests are waiting for the user already. Ask again when the user has decided about them.");
        }
        if is_call && number.is_empty() {
            return Err("There is no single saved entry with exactly this name. Ask the user for the number.");
        }
        let digits = number.strip_prefix('+').unwrap_or(&number);
        if is_call && (!(8..=15).contains(&digits.len()) || !digits.bytes().all(|c| c.is_ascii_digit())) {
            return Err("This is not a full phone number. It needs 8 to 15 digits, with an optional + in front. Emergency and short numbers cannot be called.");
        }
        let id = random_text(9);
        self.all.push(Errand {
            id: id.clone(),
            kind: asked.kind.into(),
            assistant: asked.assistant.into(),
            by: asked.by.into(),
            person: asked.person.into(),
            number,
            task: task.into(),
            ends: now + WAIT_MS,
            state: State::Waiting,
            outcome: String::new(),
            call: 0,
        });
        Ok(id)
    }

    /// For the screen: everything the user has to decide about.
    pub fn waiting(&self, now: u64) -> Value {
        self.all.iter().filter(|e| e.is_waiting(now)).map(shown).collect()
    }

    /// The user allows this one call. The request as it was shown, for dialing; nothing the second time.
    pub fn approve(&mut self, id: &str, now: u64) -> Option<Value> {
        let errand = self.all.iter_mut().find(|e| e.id == id && e.is_waiting(now))?;
        errand.state = State::Calling;
        Some(shown(errand))
    }

    /// The call could not even begin, for example because of another one. The user may try again while there is time.
    pub fn give_back(&mut self, id: &str) {
        if let Some(errand) = self.all.iter_mut().find(|e| e.id == id && e.state == State::Calling) {
            errand.state = State::Waiting;
        }
    }

    pub fn deny(&mut self, id: &str, now: u64) {
        if let Some(errand) = self.all.iter_mut().find(|e| e.id == id && e.is_waiting(now)) {
            errand.state = State::Denied;
        }
    }

    /// Nobody may ask any more. Calls that are under way go on.
    pub fn withdraw(&mut self) {
        self.all.retain(|e| e.state != State::Waiting);
    }

    /// The call is over, or never came about.
    pub fn settle(&mut self, id: &str, outcome: &str, call: u64) {
        if let Some(errand) = self.all.iter_mut().find(|e| e.id == id && e.state == State::Calling) {
            errand.state = State::Done;
            errand.outcome = outcome.into();
            errand.call = call;
        }
    }

    /// What has become of a request, for the assistant that has made it and for no other.
    pub fn look(&self, assistant: &str, id: &str, now: u64) -> Value {
        let Some(errand) = self.all.iter().find(|e| e.id == id && e.assistant == assistant) else {
            return json!({"state": "unknown"});
        };
        let state = match errand.state {
            State::Waiting if errand.is_waiting(now) => "waiting",
            State::Waiting | State::Expired => "expired",
            State::Denied => "denied",
            State::Calling => "calling",
            State::Done => "done",
        };
        json!({"state": state, "kind": errand.kind, "outcome": errand.outcome, "call": errand.call})
    }
}

fn shown(errand: &Errand) -> Value {
    json!({"id": errand.id, "kind": errand.kind, "assistant": errand.assistant, "by": errand.by, "person": errand.person, "number": errand.number, "task": errand.task,
        "ends": errand.ends, "costly": is_costly(&errand.number)})
}

/// Abroad, or one of the Taiwanese numbers that charge the caller extra (020). A hint on the screen, not a rule.
fn is_costly(number: &str) -> bool {
    let at_home = match number.strip_prefix("+886") {
        Some(rest) => format!("0{}", rest.trim_start_matches('0')),
        None if number.starts_with('+') => return true,
        None => number.into(),
    };
    ["00", "01", "020"].iter().any(|start| at_home.starts_with(start))
}

/// Why a note for the AI in a call is refused, in words for the assistant.
pub fn misfit_of_note(note: &str) -> Option<&'static str> {
    if note.trim().is_empty() || note.chars().count() > MAX_TASK || note.lines().count() > MAX_LINES {
        return Some("A note has 1 to 300 characters in at most 10 lines.");
    }
    note.chars().any(is_unseen).then_some("The note holds characters that cannot be seen. Send plain text only.")
}

/// The user allows what they have read, so there must be nothing in it that does not show, or that shows in another order.
fn is_unseen(c: char) -> bool {
    (c.is_control() && c != '\n')
        || matches!(c, '\u{AD}' | '\u{34F}' | '\u{61C}' | '\u{115F}' | '\u{1160}' | '\u{17B4}' | '\u{17B5}' | '\u{180B}'..='\u{180F}' | '\u{200B}'..='\u{200F}'
            | '\u{2028}'..='\u{202E}' | '\u{2060}'..='\u{206F}' | '\u{2800}' | '\u{3164}' | '\u{FE00}'..='\u{FE0F}' | '\u{FEFF}' | '\u{FFA0}' | '\u{FFF0}'..='\u{FFFB}'
            | '\u{E000}'..='\u{F8FF}' | '\u{E0000}'..='\u{10FFFF}')
}

#[cfg(test)]
mod tests {
    use super::*;

    const NUMBER: &str = "02-1234 5678";

    fn asked<'a>(number: &'a str, task: &'a str) -> Asked<'a> {
        Asked { kind: CALL, assistant: "a", by: "Claude", person: "", number, task }
    }

    fn ids(errands: &Errands, now: u64) -> Vec<String> {
        errands.waiting(now).as_array().unwrap().iter().map(|e| e["id"].as_str().unwrap().into()).collect()
    }

    #[test]
    fn what_was_shown_is_called_once() {
        let mut errands = Errands::default();
        let id = errands.ask(&asked(NUMBER, " 訂三個便當\n中午拿 "), 0).unwrap();
        let shown = errands.waiting(1)[0].clone();
        assert_eq!((&shown["number"], &shown["task"], &shown["by"]), (&json!("0212345678"), &json!("訂三個便當\n中午拿"), &json!("Claude")));
        assert_eq!(errands.look("a", &id, 1)["state"], "waiting");
        assert_eq!(errands.approve(&id, 1), Some(shown));
        assert_eq!(errands.approve(&id, 1), None);
        assert_eq!((errands.look("a", &id, 1)["state"].as_str(), ids(&errands, 1).len()), (Some("calling"), 0));
        errands.settle(&id, "talked", 77);
        errands.tidy(2, |_| true);
        assert_eq!(errands.look("a", &id, 2), json!({"state": "done", "kind": "call", "outcome": "talked", "call": 77}));
        assert!(errands.all[0].number.is_empty() && errands.all[0].task.is_empty());
        errands.tidy(WAIT_MS + REMEMBER_MS, |_| true);
        assert_eq!(errands.look("a", &id, 2)["state"], "unknown");
    }

    #[test]
    fn nothing_is_called_without_the_user() {
        let mut errands = Errands::default();
        let id = errands.ask(&asked(NUMBER, "x"), 1000).unwrap();
        // Too late, or after the clock was set back.
        for now in [1000 + WAIT_MS, 999] {
            assert_eq!((errands.approve(&id, now), errands.look("a", &id, now)["state"].as_str()), (None, Some("expired")));
        }
        assert_eq!(errands.look("b", &id, 1000)["state"], "unknown"); // somebody else's
        let over = errands.ask(&asked(NUMBER, "over"), 1000).unwrap();
        errands.tidy(1000 + WAIT_MS, |_| true);
        assert_eq!((errands.approve(&over, 1001), ids(&errands, 1001).len()), (None, 0)); // the clock is right again
        let id = errands.ask(&asked(NUMBER, "x"), 1000).unwrap();
        errands.deny(&id, 1000);
        assert_eq!((errands.approve(&id, 1000), errands.look("a", &id, 1000)["state"].as_str()), (None, Some("denied")));
        errands.settle(&id, "talked", 1);
        assert_eq!(errands.look("a", &id, 1000)["state"], "denied");
        // The assistant was removed, or nobody may ask any more.
        let id = errands.ask(&asked(NUMBER, "x"), 1000).unwrap();
        errands.tidy(1000, |assistant| assistant != "a");
        assert_eq!(errands.approve(&id, 1000), None);
        let id = errands.ask(&asked(NUMBER, "x"), 1000).unwrap();
        errands.withdraw();
        assert_eq!(errands.approve(&id, 1000), None);
    }

    #[test]
    fn three_may_wait_and_a_repeated_one_counts_once() {
        let mut errands = Errands::default();
        let first = errands.ask(&asked(NUMBER, "1"), 0).unwrap();
        assert_eq!(errands.ask(&asked("0212345678", "1"), 5), Ok(first.clone()));
        errands.ask(&asked(NUMBER, "2"), 0).unwrap();
        errands.ask(&asked(NUMBER, "3"), 0).unwrap();
        assert!(errands.ask(&asked(NUMBER, "4"), 0).is_err());
        errands.approve(&first, 0).unwrap();
        errands.give_back(&first);
        assert_eq!((ids(&errands, 0).len(), errands.approve(&first, WAIT_MS)), (3, None)); // no more time than before
        assert!(errands.ask(&asked(NUMBER, "4"), WAIT_MS).is_ok());
    }

    #[test]
    fn only_full_numbers_and_tasks_that_can_be_read() {
        let mut errands = Errands::default();
        for number in ["", "110", "+886110", "0212345678x", "０２１２３４５６７８", "0212345678;123", "1234567890123456", "++88621234567"] {
            assert!(errands.ask(&asked(number, "x"), 0).is_err(), "{number}");
        }
        let long = "字".repeat(MAX_TASK + 1);
        let lines = "1\n".repeat(MAX_LINES) + "1";
        for task in [" ", &long, &lines, "a\u{200B}b", "a\u{202E}b", "a\u{E0041}b", "a\tb", "a\rb"] {
            assert!(errands.ask(&asked(NUMBER, task), 0).is_err(), "{task:?}");
        }
        assert!(errands.ask(&asked(NUMBER, &long[3..]), 0).is_ok());
        assert!(misfit_of_note("改口說不方便透露").is_none() && [" ", long.as_str(), "a\u{200B}b"].iter().all(|note| misfit_of_note(note).is_some()));
    }

    #[test]
    fn names_cannot_be_tried_out_unseen() {
        let mut errands = Errands::default();
        let refused = |errands: &mut Errands, number: &str, task: &str| errands.ask(&asked(number, task), 0).unwrap_err();
        assert_eq!(refused(&mut errands, "", " "), refused(&mut errands, NUMBER, " "));
        for task in ["1", "2", "3"] {
            errands.ask(&asked(NUMBER, task), 0).unwrap();
        }
        assert_eq!(refused(&mut errands, "", "4"), refused(&mut errands, NUMBER, "4"));
    }

    #[test]
    fn a_greeting_is_asked_for_in_the_same_way() {
        let mut errands = Errands::default();
        let greeting = |kind, task| Asked { kind, ..asked("", task) };
        let id = errands.ask(&greeting("incoming", "使用者{狀況}，請留言。"), 0).unwrap();
        assert_eq!((&errands.waiting(0)[0]["kind"], errands.approve(&id, 0).is_some()), (&json!("incoming"), true));
        let long = "字".repeat(MAX_GREETING + 1);
        for (kind, task) in [("incoming", long.as_str()), ("incoming", "a\nb"), ("incoming", "a\u{200B}b"), ("incoming", ""), ("other", "x")] {
            assert!(errands.ask(&greeting(kind, task), 0).is_err(), "{kind} {task:?}");
        }
    }

    #[test]
    fn expensive_numbers_are_pointed_out() {
        for number in ["+81312345678", "0081312345678", "0204123456", "+886204123456", "+8860204123456"] {
            assert!(is_costly(number), "{number}");
        }
        for number in ["0212345678", "0912345678", "+886912345678", "0800123456", "23456789"] {
            assert!(!is_costly(number), "{number}");
        }
    }
}
