//! Carries a call between the phone and the AI. The phone sets the pace: for every 20 ms that arrive
//! from the other party, exactly 20 ms are sent back. Speech waiting to be played therefore stays
//! here and can be dropped at once when the other party interrupts.

use std::collections::{HashSet, VecDeque};
use std::sync::mpsc::{Receiver, TryRecvError};
use std::time::{Duration, Instant};

use tokio::sync::mpsc::Sender;
use tokio::sync::mpsc::error::TrySendError;

use crate::audio;
use crate::protocol::{Answering, Command, Event, Recital, SAMPLE_RATE, reason};

const FRAME_MS: i64 = 20;
const BYTES_PER_MS: i64 = SAMPLE_RATE as i64 * 2 / 1000;
pub const FRAME_BYTES: usize = (BYTES_PER_MS * FRAME_MS) as usize;
pub type Frame = [u8; FRAME_BYTES];

const SEND_FRAMES: usize = 2;
/// Messages that may wait for the network: about eight seconds of sound. A conversation that lags
/// further behind makes no sense any more.
pub const LONGEST_QUEUE: usize = 8_000 / (FRAME_MS as usize * SEND_FRAMES);
/// Lets the last words reach the other party.
const FRAMES_AFTER_GOODBYE: u32 = 60;
const LONGEST_GOODBYE_FRAMES: u32 = 500;
/// Sound that has been handed over but not heard yet when an interruption arrives.
const PLAYBACK_DELAY_MS: i64 = 150;
/// Of silence, before the AI is asked once more after an answer that has failed.
const FRAMES_BEFORE_RETRY: u32 = 50;
/// How long after the last sound the service may still report that somebody has started to speak.
const LATE_WORDS_WITHIN: Duration = Duration::from_millis(1_500);
/// The same for a service that needs to hear silence first.
const LATE_WORDS_WITHIN_IF_SLOW: Duration = Duration::from_millis(3_000);
/// In percent. A line without anybody speaking stays below that.
const LOUD: i32 = 5;

const FRAMES_PER_SECOND: u32 = 1_000 / FRAME_MS as u32;
/// How long the phone rings for the user when a caller needs them urgently.
const RING_FRAMES: u32 = 15 * FRAMES_PER_SECOND;
/// A caller who is silent for so long has nothing more to say, once they could not be put through.
const SILENCE_AFTER_REFUSAL: u32 = 10 * FRAMES_PER_SECOND;
const LONGEST_SILENCE: u32 = 30 * FRAMES_PER_SECOND;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Progress {
    GoingOn,
    EndedByAi,
    /// Or the AI cannot answer any more. Either way nobody is left to talk to the other party.
    ConnectionLost,
}

/// Something for the user to read. The names are part of the interface to the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Topic {
    /// The AI has said the text.
    Ai,
    /// The other party cut into what the AI was saying.
    Interrupted,
    /// The other party has started to say something.
    Other,
    /// What it was. Empty when it could not be written down.
    Heard,
    Ending,
    /// The caller has heard the whole opening. Only what is said from now on may be kept.
    Open,
    /// The caller does not agree to what happens to their words. Nothing of them may be kept.
    Objection,
    /// The caller needs the user urgently, with the reason. The phone has to ring now.
    PutThrough,
    /// The user has not taken the call in time, so the phone has to stop ringing.
    NotAvailable,
    Cost,
    Problem,
}

impl Topic {
    pub fn name(self) -> &'static str {
        match self {
            Self::Ai => "ai",
            Self::Interrupted => "interrupted",
            Self::Other => "other",
            Self::Heard => "heard",
            Self::Ending => "ending",
            Self::Open => "open",
            Self::Objection => "objection",
            Self::PutThrough => "put_through",
            Self::NotAvailable => "not_available",
            Self::Cost => "cost",
            Self::Problem => "problem",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct News {
    pub topic: Topic,
    /// What was said, as far as the news is about that; empty otherwise.
    pub item: String,
    pub text: String,
}

/// The part of a conversation that only exists when the AI has been called.
struct Reception {
    texts: Answering,
    /// The caller has heard all of the opening.
    is_open: bool,
    connecting: Connecting,
    /// Since anybody has said anything.
    silent_frames: u32,
    /// What the caller has said last, as long as the AI has not answered to it.
    unanswered: String,
    /// What the AI has already answered to, although the words were not written down yet.
    answered: HashSet<String>,
}

/// How far the attempt is to put the caller through. There is only one in every call.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Connecting {
    NotAsked,
    Ringing { frames_left: u32 },
    /// The caller has to be told as soon as nobody is talking.
    Refused,
    Told,
}

/// What somebody who follows the call wants to come after the answer that is under way.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Next {
    Answer,
    Goodbye,
}

// The names of what is said without the AI. Those of the service look different.
const OPENING: &str = "opening";
const NOT_AVAILABLE: &str = "not available";
/// By then the caller knows what it is about. If they interrupt earlier, it is said again later.
const ESSENTIAL_MS: i64 = 3_000;

pub struct Conversation {
    service: Sender<Command>,
    events: Receiver<Event>,
    playback: Playback,
    reception: Option<Reception>,
    /// Whether the service is certain to say in time that somebody speaks. If not, the loudness of the line counts as well.
    notices_speech: bool,
    /// An answer of the AI is on its way.
    answering: bool,
    unsent: Vec<u8>,
    log: Vec<News>,
    /// What the AI is going to say. It counts as said once the other party starts to hear it.
    unspoken: Vec<(String, String)>,
    /// The other party is talking right now.
    listening: bool,
    /// Said by the other party, but not written down yet.
    unwritten: HashSet<String>,
    /// When sound last went to the service.
    sound_sent_at: Option<Instant>,
    finishing: bool,
    /// Asked to take what was said last, and not answered yet.
    taking_speech: bool,
    total_cost: f64,
    started: bool,
    lost: bool,
    /// The last answer has failed, although the connection is there.
    answer_failed: bool,
    retry_in_frames: Option<u32>,
    /// Waits for the end of the answer that was cancelled. Until then nothing of that one is played any more.
    next: Option<Next>,
    /// The goodbye was not the idea of the AI, so it says nothing about what it made of the last words of the caller.
    wrapped_up: bool,
    /// It has failed twice in a row, so the AI would only be silent.
    given_up: bool,
    end_requested: bool,
    goodbye_spoken: bool,
    ending_frames: u32,
    quiet_frames: u32,
}

impl Conversation {
    /// With texts for answering when the AI has been called, and without when it calls somebody.
    pub fn new(service: Sender<Command>, events: Receiver<Event>, texts: Option<Answering>, notices_speech: bool) -> Self {
        let reception = |texts| Reception { texts, is_open: false, connecting: Connecting::NotAsked, silent_frames: 0, unanswered: String::new(), answered: HashSet::new() };
        Self {
            service,
            events,
            playback: Playback::default(),
            reception: texts.map(reception),
            notices_speech,
            answering: false,
            unsent: Vec::with_capacity(FRAME_BYTES * SEND_FRAMES),
            log: Vec::new(),
            unspoken: Vec::new(),
            listening: false,
            unwritten: HashSet::new(),
            sound_sent_at: None,
            finishing: false,
            taking_speech: false,
            total_cost: 0.0,
            started: false,
            lost: false,
            answer_failed: false,
            retry_in_frames: None,
            next: None,
            wrapped_up: false,
            given_up: false,
            end_requested: false,
            goodbye_spoken: false,
            ending_frames: 0,
            quiet_frames: 0,
        }
    }

    /// Takes 20 ms from the other party and fills in the 20 ms that the other party hears next.
    /// The first frame starts the conversation. Never waits.
    pub fn step(&mut self, heard: &Frame, spoken: &mut Frame) -> Progress {
        spoken.fill(0);
        if !self.started {
            self.started = true;
            match &self.reception {
                None => self.begin(), // the AI speaks first
                Some(reception) => self.recite(OPENING, reception.texts.opening.clone()),
            }
        }
        if self.check() == Progress::ConnectionLost {
            return Progress::ConnectionLost;
        }

        let speaking = self.playback.fill(spoken);
        self.tell_spoken();
        if self.end_requested {
            // Nothing more is sent, so no new answer starts while the goodbye is playing.
            self.ending_frames += 1;
            self.goodbye_spoken |= self.ending_frames > LONGEST_GOODBYE_FRAMES;
            self.quiet_frames = if self.goodbye_spoken && !speaking { self.quiet_frames + 1 } else { 0 };
            if self.quiet_frames >= FRAMES_AFTER_GOODBYE {
                return Progress::EndedByAi;
            }
        } else {
            if self.may_listen() {
                self.unsent.extend_from_slice(heard);
            }
            if self.unsent.len() == FRAME_BYTES * SEND_FRAMES {
                self.send_sound();
            }
            if !speaking {
                self.retry_in_frames = self.retry_in_frames.map(|frames| frames - 1);
            }
            if self.retry_in_frames == Some(0) {
                self.retry_in_frames = None;
                self.begin();
            }
            let is_loud = !self.notices_speech && audio::level(heard) >= LOUD;
            if self.receive(speaking, is_loud) {
                return Progress::EndedByAi;
            }
        }
        Progress::GoingOn
    }

    /// Asks the AI to speak without having heard anything.
    fn begin(&mut self) {
        self.answering = true;
        self.send(Command::Answer);
    }

    /// Says words that were spoken in advance.
    fn recite(&mut self, name: &str, words: Recital) {
        self.send(Command::Said(words.text.clone()));
        self.unspoken.push((name.to_owned(), words.text));
        self.playback.add(Speech { item: name.to_owned(), content_index: 0, pcm: words.pcm });
    }

    fn may_listen(&self) -> bool {
        self.reception.as_ref().is_none_or(|reception| reception.is_open)
    }

    /// What has to happen by itself while a caller is there. Returns whether nobody has anything more to say.
    fn receive(&mut self, speaking: bool, is_loud: bool) -> bool {
        let busy = speaking || self.listening || is_loud;
        let idle = !busy && !self.answering;
        let Some(reception) = &mut self.reception else { return false };
        let opens = !reception.is_open && self.playback.has_started(OPENING) && self.playback.has_been_heard();
        reception.is_open |= opens;
        reception.silent_frames = if busy || !reception.is_open { 0 } else { reception.silent_frames + 1 };
        match &mut reception.connecting {
            Connecting::Ringing { frames_left: 0 } => self.refuse_connection(),
            Connecting::Ringing { frames_left } => *frames_left -= 1,
            Connecting::Refused if idle => {
                reception.connecting = Connecting::Told;
                reception.silent_frames = 0;
                let words = reception.texts.not_available.clone();
                self.recite(NOT_AVAILABLE, words);
            }
            Connecting::Told if idle && reception.silent_frames >= SILENCE_AFTER_REFUSAL => return true,
            _ => {}
        }
        if opens {
            self.note(Topic::Open, "");
        }
        // Also when the AI owes an answer that does not come.
        self.reception.as_ref().is_some_and(|reception| reception.silent_frames >= LONGEST_SILENCE)
    }

    /// A note for the AI from somebody who follows the call. It counts from the next answer on; at once means that the AI
    /// breaks off what it is saying and answers anew. The opening is always said to its end, and while the other party
    /// talks there is nothing to break off: the answer to that comes after the note anyway.
    pub fn guide(&mut self, note: &str, at_once: bool) {
        if self.is_ending() {
            return;
        }
        self.send(Command::Guidance(note.to_owned()));
        if at_once && self.started && self.may_listen() && !self.listening {
            self.break_off(Next::Answer);
        }
    }

    /// Ends the call from outside: the AI says goodbye, and then it is over as if it had decided so itself.
    pub fn wrap_up(&mut self) {
        if !self.is_ending() {
            self.break_off(Next::Goodbye);
        }
    }

    fn is_ending(&self) -> bool {
        self.end_requested || self.finishing || self.lost || self.next == Some(Next::Goodbye)
    }

    fn break_off(&mut self, next: Next) {
        if let Some(cut) = self.cut_off()
            && cut.item != OPENING
            && cut.item != NOT_AVAILABLE
        {
            self.send(Command::Truncate { item: cut.item, content_index: cut.content_index, played_ms: cut.played_ms });
        }
        if self.answering {
            if self.next.is_none() {
                self.send(Command::Cancel);
            }
            self.next = Some(next);
        } else {
            self.go_on(next);
        }
    }

    fn go_on(&mut self, next: Next) {
        self.retry_in_frames = None;
        match next {
            Next::Answer if self.listening => {} // the service answers what is being said
            Next::Answer => self.begin(),
            Next::Goodbye => {
                self.end_requested = true;
                self.wrapped_up = true;
                self.note(Topic::Ending, "");
                self.send(Command::LastWords);
            }
        }
    }

    /// The user does not want to take the call, or has not done so in time.
    pub fn refuse_connection(&mut self) {
        let Some(reception) = &mut self.reception else { return };
        if !matches!(reception.connecting, Connecting::Ringing { .. }) {
            return;
        }
        reception.connecting = Connecting::Refused;
        self.note(Topic::NotAvailable, "");
    }

    fn put_through(&mut self, call_id: String, reason: String) {
        let Some(reception) = &mut self.reception else { return };
        let result = match reception.connecting {
            Connecting::NotAsked if reason.is_empty() => "Not done. Ask the caller for the reason first.",
            Connecting::NotAsked => {
                reception.connecting = Connecting::Ringing { frames_left: RING_FRAMES };
                self.note(Topic::PutThrough, reason);
                "The phone of the user is ringing now. Tell the caller in one short sentence that you are trying to reach the user, \
                 and ask them to wait. Promise nothing."
            }
            Connecting::Ringing { .. } => "The phone is still ringing. Ask the caller to wait.",
            Connecting::Refused | Connecting::Told => "Not possible any more: the user does not answer. Offer to take a message.",
        };
        self.answering = true;
        self.send(Command::ToolResult { call_id, result: result.to_owned() });
    }

    /// Takes in what the service has sent. Also of use while there is no sound, such as before the
    /// other party answers: a connection that is lost by then must not lead to a silent call.
    pub fn check(&mut self) -> Progress {
        loop {
            match self.events.try_recv() {
                Ok(event) => self.handle(event),
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Disconnected) => {
                    self.lost = true;
                    break;
                }
            }
        }
        if self.finishing && self.listening && !self.taking_speech {
            self.taking_speech = true;
            self.send(Command::TakeSpeech);
        }
        if self.lost || self.given_up { Progress::ConnectionLost } else { Progress::GoingOn }
    }

    /// What happened since the last look.
    pub fn take_log(&mut self) -> Vec<News> {
        std::mem::take(&mut self.log)
    }

    /// The call is over. What the other party said last is often what matters most, so it is still
    /// written down: go on with [`Conversation::check`] until [`Conversation::is_complete`].
    ///
    /// A short answer right before the end may not have been noticed by the service yet. It is taken
    /// as soon as it is. Taking whatever is there without that would turn mere noise into words.
    pub fn finish(&mut self) {
        self.finishing = true;
        if !self.end_requested {
            if !self.unsent.is_empty() {
                self.send_sound();
            }
            self.send(Command::Over);
        }
        self.check();
        self.cut_off(); // nothing is played any more
    }

    /// Nobody waits any longer. Whoever objects and hangs up at once must be heard as well, so if the AI has not
    /// come to an answer about the last words, they are looked through here. The AI understands more, which is
    /// why this is only the last resort.
    pub fn conclude(&mut self) {
        let Some(reception) = &mut self.reception else { return };
        if is_objection(&std::mem::take(&mut reception.unanswered)) {
            self.note(Topic::Objection, "");
        }
    }

    pub fn is_complete(&self) -> bool {
        let limit = if self.notices_speech { LATE_WORDS_WITHIN } else { LATE_WORDS_WITHIN_IF_SLOW };
        let too_early = self.sound_sent_at.is_some_and(|sent| sent.elapsed() < limit);
        // What the AI makes of the last words of a caller can be that they object.
        let undecided = self.reception.is_some() && self.answering;
        self.lost || (!too_early && !undecided && !self.listening && self.unwritten.is_empty())
    }

    fn handle(&mut self, event: Event) {
        match event {
            Event::Audio { .. } if self.next.is_some() => {}
            Event::Audio { .. } if self.finishing => {}
            Event::Audio { item, content_index, pcm } => self.playback.add(Speech { item, content_index, pcm }),
            Event::SpeechStarted { item } => {
                self.listening = true;
                self.retry_in_frames = None; // the service answers what they are going to say
                self.tell(Topic::Other, item, "");
                if !self.end_requested // the goodbye is played to its end
                    && let Some(cut) = self.cut_off()
                {
                    if cut.item != NOT_AVAILABLE {
                        self.send(Command::Truncate { item: cut.item, content_index: cut.content_index, played_ms: cut.played_ms });
                    } else if cut.played_ms < ESSENTIAL_MS
                        && let Some(reception) = &mut self.reception
                    {
                        reception.connecting = Connecting::Refused;
                    }
                }
            }
            Event::SpeechTaken { item } => {
                self.listening = false;
                // What is taken at the end gets no answer by itself, but a caller may have objected.
                let asks = !self.taking_speech || self.reception.is_some();
                // One that reports the beginning only together with the end has not been asked to take it.
                let is_last = self.taking_speech || self.finishing && !self.notices_speech;
                if is_last && asks {
                    self.send(Command::Judge);
                }
                self.answering = asks;
                self.taking_speech = false;
                self.unwritten.insert(item);
            }
            Event::Heard { item, text, cost_usd } => {
                self.unwritten.remove(&item);
                let text = text.unwrap_or_default();
                if let Some(reception) = &mut self.reception
                    && !reception.answered.remove(&item)
                {
                    reception.unanswered.push_str(&text);
                    reception.unanswered.push('\n');
                }
                self.tell(Topic::Heard, item, text);
                self.spend(cost_usd);
            }
            Event::Transcript { item, text } => {
                if self.playback.has_started(&item) {
                    self.tell(Topic::Ai, item, text);
                } else if !self.finishing && self.next.is_none() && !self.playback.is_cut_off(&item) {
                    self.unspoken.push((item, text));
                }
            }
            Event::ResponseDone { is_whole, problem, cost_usd } => {
                self.goodbye_spoken |= self.end_requested; // also when it failed: the call ends anyway
                self.answering = false;
                if let Some(reception) = &mut self.reception
                    && is_whole
                    && !self.wrapped_up
                {
                    reception.unanswered.clear();
                    reception.answered.extend(self.unwritten.iter().cloned());
                }
                if !self.end_requested {
                    let failed = problem.is_some();
                    self.given_up |= failed && self.answer_failed;
                    self.answer_failed = failed;
                    self.retry_in_frames = failed.then_some(FRAMES_BEFORE_RETRY);
                }
                if let Some(problem) = problem {
                    self.note(Topic::Problem, problem);
                }
                self.spend(cost_usd);
                if let Some(next) = self.next.take()
                    && !self.finishing
                {
                    self.go_on(next);
                }
            }
            Event::Spent { cost_usd } => self.spend(cost_usd),
            Event::PutThroughRequested { .. } if self.end_requested || self.finishing => {}
            Event::PutThroughRequested { call_id, reason } => self.put_through(call_id, reason),
            Event::CallerObjects { call_id } => {
                self.note(Topic::Objection, ""); // counts at any time, even when the call is over already
                if !self.end_requested && !self.finishing {
                    self.end_requested = true;
                    self.send(Command::Farewell { call_id });
                }
            }
            Event::EndCallRequested { .. } if self.end_requested || self.finishing => {}
            Event::EndCallRequested { call_id } => {
                self.end_requested = true;
                self.note(Topic::Ending, "");
                self.send(Command::Goodbye { call_id });
            }
            // Taking speech at the end fails when the service has just taken it by itself.
            Event::Error(_) if self.finishing => {
                self.listening &= !self.taking_speech;
                self.taking_speech = false;
            }
            Event::Error(reason) if reason == reason::NOTHING_TO_CANCEL => {}
            Event::Error(reason) => self.note(Topic::Problem, reason),
            Event::Closed(reason) => {
                self.lost = true;
                self.note(Topic::Problem, reason);
            }
        }
    }

    fn tell_spoken(&mut self) {
        while let Some(at) = self.unspoken.iter().position(|(item, _)| self.playback.has_started(item)) {
            let (item, text) = self.unspoken.remove(at);
            self.tell(Topic::Ai, item, text);
        }
    }

    /// Drops what the other party has not heard, and marks what they have heard only in part.
    fn cut_off(&mut self) -> Option<Cut> {
        let cut = self.playback.interrupt()?;
        self.unspoken.clear();
        if self.playback.has_started(&cut.item) {
            self.tell(Topic::Interrupted, cut.item.clone(), "");
        }
        Some(cut)
    }

    fn send_sound(&mut self) {
        let sound = std::mem::replace(&mut self.unsent, Vec::with_capacity(FRAME_BYTES * SEND_FRAMES));
        self.send(Command::Audio(sound));
        self.sound_sent_at = Some(Instant::now());
    }

    fn send(&mut self, command: Command) {
        // A connection that is gone reports itself through the events; one that lags behind does not.
        if let Err(TrySendError::Full(_)) = self.service.try_send(command)
            && !self.lost
        {
            self.lost = true;
            self.note(Topic::Problem, reason::TOO_SLOW);
        }
    }

    fn spend(&mut self, dollars: f64) {
        self.total_cost += dollars;
        self.note(Topic::Cost, format!("{:.4}", self.total_cost));
    }

    fn note(&mut self, topic: Topic, text: impl Into<String>) {
        self.tell(topic, String::new(), text);
    }

    fn tell(&mut self, topic: Topic, item: String, text: impl Into<String>) {
        self.log.push(News { topic, item, text: text.into() });
    }
}

/// Whether these words clearly refuse the recording, being written down or the AI. "I do not agree with
/// him" does not. Refusal and what is refused have to be in the same part of a sentence.
fn is_objection(words: &str) -> bool {
    const REFUSALS: [&str; 9] = ["不同意", "不要", "不想", "不願意", "不希望", "不准", "拒絕", "反對", "別"];
    const REFUSED: [&str; 7] = ["錄", "轉成文字", "轉文字", "跟ai", "和ai", "與ai", "ai處理"];
    const PARTICLES: [char; 6] = ['喔', '哦', '啊', '啦', '耶', '了'];
    let words = words.to_lowercase().replace(' ', "");
    words.split(|c: char| !c.is_alphanumeric()).any(|part| {
        // Without saying to what, it can only be the question in the opening.
        part.trim_end_matches(PARTICLES).ends_with("不同意")
            || REFUSALS.iter().any(|refusal| {
                part.split_once(refusal).is_some_and(|(_, rest)| {
                    !rest.starts_with('忘') && REFUSED.iter().any(|refused| rest.contains(refused)) && !rest.contains("紀錄") && !rest.contains("記錄")
                })
            })
    })
}

struct Speech {
    item: String,
    content_index: i64,
    pcm: Vec<u8>,
}

struct Cut {
    item: String,
    content_index: i64,
    played_ms: i64,
}

/// Speech of the AI that is waiting to be heard. It arrives faster than it can be played.
#[derive(Default)]
struct Playback {
    queue: VecDeque<Speech>,
    /// Into the first entry.
    offset: usize,
    /// The answer being played; empty when there is none.
    item: String,
    content_index: i64,
    /// Of that answer, already handed over.
    item_bytes: i64,
    /// Since the last speech.
    silent_frames: i64,
    /// The rest of this answer is ignored.
    cut_off: String,
    /// All answers that the other party has heard at least the beginning of.
    started: HashSet<String>,
}

impl Playback {
    fn add(&mut self, speech: Speech) {
        if speech.item != self.cut_off {
            self.queue.push_back(speech);
        }
    }

    fn has_started(&self, item: &str) -> bool {
        self.started.contains(item)
    }

    /// Whether nothing is left to play, and the other party has heard the last of it.
    fn has_been_heard(&self) -> bool {
        self.queue.is_empty() && self.silent_frames * FRAME_MS >= PLAYBACK_DELAY_MS
    }

    fn is_cut_off(&self, item: &str) -> bool {
        self.cut_off == item
    }

    /// Fills one silent frame as far as there is something to say. Returns whether there was speech.
    fn fill(&mut self, target: &mut Frame) -> bool {
        let mut filled = 0;
        while filled < target.len() {
            let Some(first) = self.queue.front() else { break };
            if first.item != self.item {
                self.item.clone_from(&first.item);
                self.started.insert(first.item.clone());
                self.content_index = first.content_index;
                self.item_bytes = 0;
            }
            let count = (target.len() - filled).min(first.pcm.len() - self.offset);
            target[filled..filled + count].copy_from_slice(&first.pcm[self.offset..self.offset + count]);
            filled += count;
            self.offset += count;
            self.item_bytes += count as i64;
            if self.offset == first.pcm.len() {
                self.queue.pop_front();
                self.offset = 0;
            }
        }
        self.silent_frames = if filled > 0 { 0 } else { self.silent_frames + 1 };
        filled > 0
    }

    /// Drops everything that is waiting, and tells how far the other party heard it.
    fn interrupt(&mut self) -> Option<Cut> {
        let silent_ms = self.silent_frames * FRAME_MS;
        let still_audible = !self.item.is_empty() && silent_ms < PLAYBACK_DELAY_MS;
        if self.queue.is_empty() && !still_audible {
            return None;
        }
        // Silence since then has made up for the delay, but not for more than that.
        let mut played_ms = (self.item_bytes / BYTES_PER_MS - PLAYBACK_DELAY_MS + silent_ms.min(PLAYBACK_DELAY_MS)).max(0);
        if let Some(next) = self.queue.front().filter(|next| next.item != self.item) {
            // The next answer was waiting and none of it has been heard.
            self.item.clone_from(&next.item);
            self.content_index = next.content_index;
            played_ms = 0;
        }
        self.queue.clear();
        self.offset = 0;
        self.cut_off = std::mem::take(&mut self.item);
        Some(Cut { item: self.cut_off.clone(), content_index: self.content_index, played_ms })
    }
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc::{Sender, channel};

    use serde_json::Value;
    use tokio::sync::mpsc;

    use super::*;
    use crate::openai::messages;

    fn speaks(item: &str) -> Event {
        Event::SpeechStarted { item: item.into() }
    }

    fn news((topic, item, text): (Topic, &str, &str)) -> News {
        News { topic, item: item.into(), text: text.into() }
    }

    struct Call {
        conversation: Conversation,
        service: mpsc::Receiver<Command>,
        events: Sender<Event>,
        spoken: Vec<u8>,
        taken: Vec<Value>,
    }

    impl Call {
        fn new() -> Self {
            Self::with(None)
        }

        fn with(texts: Option<Answering>) -> Self {
            let (outgoing, service) = mpsc::channel(LONGEST_QUEUE);
            let (events, incoming) = channel();
            Self { conversation: Conversation::new(outgoing, incoming, texts, true), service, events, spoken: Vec::new(), taken: Vec::new() }
        }

        /// The AI has been called. The opening takes 200 ms, the other words four seconds.
        fn called() -> Self {
            let words = |text: &str, ms: usize| Recital { text: text.into(), pcm: vec![7; ms * BYTES_PER_MS as usize] };
            Self::with(Some(Answering { opening: words("會錄音", 200), not_available: words("抱歉", 4_000) }))
        }

        /// The opening is over.
        fn answered() -> Self {
            let mut call = Self::called();
            call.frames(18);
            assert_eq!(call.everything_sent().len(), 1); // what the AI has to know, and nothing of the caller
            assert_eq!(call.told(), [(Topic::Ai, OPENING, "會錄音"), (Topic::Open, "", "")].map(news));
            call
        }

        /// One whole answer of the AI, 200 ms long.
        fn says(&self, item: &str, text: &str) {
            self.speech(item, 200);
            self.event(Event::Transcript { item: item.into(), text: text.into() });
            self.event(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 });
        }

        fn event(&self, event: Event) {
            self.events.send(event).unwrap();
        }

        fn speech(&self, item: &str, ms: usize) {
            self.event(Event::Audio { item: item.into(), content_index: 0, pcm: vec![7; ms * BYTES_PER_MS as usize] });
        }

        fn frames(&mut self, count: usize) -> Progress {
            let mut progress = Progress::GoingOn;
            for _ in 0..count {
                let mut frame = [0xff; FRAME_BYTES];
                progress = self.conversation.step(&[1; FRAME_BYTES], &mut frame);
                self.spoken.extend_from_slice(&frame);
                if progress != Progress::GoingOn {
                    break;
                }
            }
            progress
        }

        /// As if the last sound had been sent long ago.
        fn time_passes(&mut self) {
            self.conversation.sound_sent_at = None;
        }

        fn told(&mut self) -> Vec<News> {
            self.conversation.take_log()
        }

        /// Everything sent to the service so far, except sound, as OpenAI gets it.
        fn sent(&mut self) -> Vec<Value> {
            self.everything_sent().into_iter().filter(|message| message["type"] != "input_audio_buffer.append").collect()
        }

        fn everything_sent(&mut self) -> Vec<Value> {
            self.take_sent();
            std::mem::take(&mut self.taken)
        }

        fn take_sent(&mut self) {
            let messages = std::iter::from_fn(|| self.service.try_recv().ok()).flat_map(messages);
            self.taken.extend(messages.map(|text| serde_json::from_str::<Value>(&text).unwrap()));
        }

        /// While the network takes everything at once.
        fn many_frames(&mut self, count: usize) -> Progress {
            for _ in 1..count {
                assert_eq!(self.frames(1), Progress::GoingOn);
                self.take_sent();
            }
            self.frames(1)
        }
    }

    #[test]
    fn an_interruption_stops_the_speech_and_reports_what_was_heard() {
        let mut call = Call::new();
        call.speech("a", 1000);
        call.frames(20); // 400 ms handed over
        call.event(speaks("u"));
        call.speech("a", 1000); // still under way when the interruption happened
        call.spoken.clear();
        call.frames(5);
        assert!(call.spoken.iter().all(|&byte| byte == 0));
        let sent = call.sent();
        assert_eq!(sent[0]["type"], "response.create");
        assert_eq!((&sent[1]["type"], &sent[1]["item_id"], &sent[1]["audio_end_ms"]), (&"conversation.item.truncate".into(), &"a".into(), &250.into()));
        call.speech("b", 20); // the next answer is heard again
        call.frames(1);
        assert!(call.spoken.ends_with(&[7; FRAME_BYTES]));
    }

    #[test]
    fn only_what_was_played_counts_as_said() {
        let says = |item: &str| Event::Transcript { item: item.into(), text: format!("text {item}") };
        let mut call = Call::new();
        call.speech("a", 100);
        call.event(says("a"));
        call.speech("b", 100);
        call.event(says("b"));
        call.frames(5);
        assert_eq!(call.told(), [news((Topic::Ai, "a", "text a"))]);
        call.frames(1); // hung up at the beginning of the second answer
        call.speech("c", 100);
        call.conversation.finish();
        call.event(says("c"));
        call.speech("d", 100);
        call.event(says("d"));
        call.conversation.check();
        assert_eq!(call.told(), [(Topic::Ai, "b", "text b"), (Topic::Interrupted, "b", "")].map(news));
    }

    #[test]
    fn a_gap_in_the_sound_does_not_count_as_heard() {
        let mut call = Call::new();
        call.speech("a", 20);
        call.frames(20); // 20 ms of speech, then 380 ms of nothing because the network is slow
        call.speech("a", 500);
        call.event(speaks("u"));
        call.frames(1);
        assert_eq!(call.sent()[1]["audio_end_ms"], 20);
    }

    #[test]
    fn the_last_words_of_the_other_party_are_still_written_down() {
        let heard = |item: &str, text: Option<&str>| Event::Heard { item: item.into(), text: text.map(Into::into), cost_usd: 0.001 };
        let mut call = Call::new();
        call.event(speaks("u1"));
        call.event(Event::SpeechTaken { item: "u1".into() });
        call.event(speaks("u2"));
        call.frames(3);
        call.sent();
        call.conversation.finish(); // hung up in the middle of the second sentence
        assert_eq!(call.sent().last().unwrap()["type"], "input_audio_buffer.commit");
        call.event(Event::SpeechTaken { item: "u2".into() });
        call.event(heard("u2", Some("三百三十元")));
        call.conversation.check();
        assert!(!call.conversation.is_complete());
        call.event(heard("u1", None));
        call.conversation.check();
        call.time_passes();
        assert!(call.conversation.is_complete());
        let told: Vec<_> = call.told().into_iter().filter(|news| news.topic != Topic::Cost).collect();
        assert_eq!(told, [(Topic::Other, "u1", ""), (Topic::Other, "u2", ""), (Topic::Heard, "u2", "三百三十元"), (Topic::Heard, "u1", "")].map(news));
    }

    #[test]
    fn words_that_the_service_notices_only_after_the_end_are_not_lost() {
        let mut call = Call::new();
        call.frames(3);
        call.sent();
        call.conversation.finish(); // nobody has been heard so far
        assert_eq!(call.sent(), [] as [Value; 0]); // so nothing is taken: it could be mere noise
        assert!(!call.conversation.is_complete());
        call.event(speaks("u"));
        call.conversation.check();
        call.conversation.check();
        let sent = call.sent();
        assert_eq!((sent.len(), &sent[0]["type"]), (1, &"input_audio_buffer.commit".into()));
        call.time_passes();
        assert!(!call.conversation.is_complete());
        call.event(Event::SpeechTaken { item: "u".into() });
        call.event(Event::Heard { item: "u".into(), text: Some("好".into()), cost_usd: 0.0 });
        call.conversation.check();
        assert!(call.conversation.is_complete());
        assert_eq!(call.told()[1], news((Topic::Heard, "u", "好")));
    }

    #[test]
    fn an_ai_that_cannot_answer_any_more_does_not_keep_the_call() {
        let failed = || Event::ResponseDone { is_whole: false, problem: Some("service: server_error".into()), cost_usd: 0.0 };
        let mut call = Call::new();
        call.frames(1);
        call.event(failed());
        call.speech("a", 200); // what it had said before is still played
        assert_eq!(call.frames(10 + 49), Progress::GoingOn);
        assert_eq!(call.sent().len(), 1);
        assert_eq!(call.frames(1), Progress::GoingOn);
        assert_eq!(call.sent()[0]["type"], "response.create"); // asked once more
        call.event(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 });
        call.event(failed()); // much later, so this is a new problem
        assert_eq!(call.frames(1), Progress::GoingOn);
        call.event(speaks("u")); // the service answers by itself after that
        assert_eq!(call.frames(60), Progress::GoingOn);
        assert!(call.sent().iter().all(|message| message["type"] != "response.create"));
        call.event(failed());
        assert_eq!(call.frames(1), Progress::ConnectionLost);
        call.conversation.finish(); // what they were saying is still written down
        assert_eq!(call.sent().last().unwrap()["type"], "input_audio_buffer.commit");
        assert!(!call.conversation.is_complete());
    }

    #[test]
    fn a_caller_is_heard_only_after_the_whole_opening() {
        let mut call = Call::called();
        // 10 frames of speech and 150 ms until the last of it has been heard, with a margin of one frame.
        call.frames(10 + 8);
        assert_eq!(call.spoken.iter().filter(|&&byte| byte == 7).count(), 200 * BYTES_PER_MS as usize);
        let sent = call.everything_sent();
        assert_eq!((sent.len(), &sent[0]["item"]["role"]), (1, &"assistant".into()));
        assert!(call.conversation.unsent.is_empty());
        call.frames(2);
        let sent = call.everything_sent();
        assert_eq!((sent.len(), &sent[0]["type"]), (1, &"input_audio_buffer.append".into()));
    }

    #[test]
    fn an_urgent_caller_is_put_through_once_for_fifteen_seconds() {
        let asks = |reason: &str| Event::PutThroughRequested { call_id: "c".into(), reason: reason.into() };
        let refusals = |told: Vec<News>| told.iter().filter(|news| news.item == NOT_AVAILABLE && news.topic == Topic::Ai).count();
        let mut call = Call::answered();
        call.event(asks(""));
        call.frames(1);
        assert!(call.told().is_empty()); // not without a reason
        call.says("a", "請問原因？");
        call.event(asks("家人住院"));
        call.frames(1);
        assert!(call.told().contains(&news((Topic::PutThrough, "", "家人住院"))));
        call.says("b", "請稍候");
        assert_eq!(call.many_frames(749), Progress::GoingOn);
        assert!(call.told().iter().all(|news| news.topic != Topic::NotAvailable));
        call.event(speaks("u")); // is talking when the time is up
        call.frames(3);
        assert_eq!(call.told()[1..], [news((Topic::NotAvailable, "", ""))]);
        call.event(Event::SpeechTaken { item: "u".into() });
        call.says("c", "好的");
        call.frames(11 + 100);
        assert_eq!(refusals(call.told()), 1);
        call.sent();
        call.event(speaks("v")); // two seconds of it are not enough
        call.frames(1);
        assert_eq!(call.sent(), [] as [Value; 0]); // the service does not know these words by a name
        call.event(Event::SpeechTaken { item: "v".into() });
        call.says("d", "是");
        call.frames(11 + 200);
        assert_eq!(refusals(call.told()), 1);
        call.event(asks("再試一次"));
        call.frames(1);
        assert!(call.told().iter().all(|news| news.topic != Topic::PutThrough));
        call.says("e", "無法轉接");
        assert_eq!(call.many_frames(10 + 499), Progress::GoingOn);
        assert_eq!(call.frames(1), Progress::EndedByAi); // ten seconds without a word
    }

    #[test]
    fn a_caller_who_objects_is_not_listened_to_any_more() {
        let mut call = Call::called();
        call.frames(17);
        assert!(call.told().iter().all(|news| news.topic != Topic::Open)); // not before the last word has been heard
        let mut call = Call::answered();
        call.event(Event::CallerObjects { call_id: "c".into() });
        call.frames(50);
        assert_eq!(call.told(), [news((Topic::Objection, "", ""))]);
        assert!(call.everything_sent().iter().all(|message| message["type"] != "input_audio_buffer.append"));
        call.says("a", "抱歉，再見");
        assert_eq!(call.frames(10 + 59), Progress::GoingOn);
        assert_eq!(call.frames(1), Progress::EndedByAi);
    }

    #[test]
    fn an_objection_right_before_hanging_up_still_counts() {
        let heard = |text: &str| Event::Heard { item: "u".into(), text: Some(text.into()), cost_usd: 0.0 };
        let done = || Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 };
        let objected = |call: &mut Call| call.told().iter().any(|news| news.topic == Topic::Objection);
        for (words, is_clear) in [("我不同意他的說法，請他回電", false), ("我不同意喔。", true)] {
            // Hung up in the middle of speaking: the AI is asked what it means.
            let mut call = Call::answered();
            call.event(speaks("u"));
            call.frames(5);
            call.conversation.finish();
            call.sent();
            call.event(Event::SpeechTaken { item: "u".into() });
            call.event(heard(words));
            call.conversation.check();
            assert_eq!(call.sent()[0]["response"]["output_modalities"][0], "text");
            call.time_passes();
            assert!(!call.conversation.is_complete() && !objected(&mut call)); // nothing is deleted before it has said so
            call.event(done());
            call.conversation.check();
            assert!(call.conversation.is_complete());
            call.conversation.conclude();
            assert!(!objected(&mut call), "{words}"); // the AI has decided

            // Hung up while the AI was about to answer, and it does not get that far.
            let mut call = Call::answered();
            call.event(speaks("u"));
            call.event(Event::SpeechTaken { item: "u".into() });
            call.event(heard(words));
            call.frames(5);
            call.conversation.finish();
            assert!(!objected(&mut call));
            call.conversation.conclude();
            assert_eq!(objected(&mut call), is_clear, "{words}");
        }
        // It has decided before the words were written down.
        let mut call = Call::answered();
        call.event(speaks("u"));
        call.event(Event::SpeechTaken { item: "u".into() });
        call.event(Event::CallerObjects { call_id: "c".into() });
        call.event(done());
        call.frames(1);
        assert!(objected(&mut call));
        call.event(heard("不要錄音"));
        call.conversation.finish();
        call.conversation.conclude();
        assert!(!objected(&mut call)); // not told twice
    }

    #[test]
    fn an_answer_that_was_interrupted_has_judged_nothing() {
        let mut call = Call::answered();
        call.event(speaks("u"));
        call.event(Event::SpeechTaken { item: "u".into() });
        call.event(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 }); // before the words are there
        call.event(Event::Heard { item: "u".into(), text: Some("不要錄音".into()), cost_usd: 0.0 });
        call.frames(1);
        call.conversation.finish();
        call.conversation.conclude();
        assert!(call.told().iter().any(|news| news.topic == Topic::Objection));
    }

    #[test]
    fn only_clear_words_count_as_an_objection_without_the_ai() {
        for words in [
            "不同意", "我不同意。", "不同意啦，再見", "我不同意錄音", "不要錄音", "我不想跟 AI 說話", "不同意轉成文字",
            "我不同意你們錄音", "我不同意這通電話被錄音", "請不要把我說的話轉成文字", "你好，我不願意被錄", "別錄",
        ] {
            assert!(is_objection(words), "{words}");
        }
        for words in [
            "我不同意他的說法，請他回電", "主管不同意這個方案", "請問可以錄音嗎", "同意", "不要緊，謝謝", "別忘了把錄音寄給我",
            "請他不要忘記錄音檔", "不要緊，可以錄音", "我不想改通話紀錄",
        ] {
            assert!(!is_objection(words), "{words}");
        }
    }

    #[test]
    fn the_user_can_refuse_at_once_and_a_silent_caller_does_not_keep_the_line() {
        let mut call = Call::answered();
        call.conversation.refuse_connection(); // nobody has asked
        assert!(call.told().is_empty());
        call.event(Event::PutThroughRequested { call_id: "c".into(), reason: "急事".into() });
        call.frames(1);
        call.says("a", "請稍候");
        call.frames(11);
        call.conversation.refuse_connection();
        call.frames(2);
        assert!(call.told().contains(&news((Topic::Ai, NOT_AVAILABLE, "抱歉"))));

        let mut call = Call::answered();
        assert_eq!(call.many_frames(1_498), Progress::GoingOn);
        assert_eq!(call.frames(1), Progress::EndedByAi); // thirty seconds
    }

    #[test]
    fn last_words_are_judged_even_if_the_service_reports_them_all_at_once() {
        let mut call = Call::answered();
        call.conversation.notices_speech = false;
        call.conversation.finish();
        call.sent();
        call.event(speaks("u"));
        call.event(Event::SpeechTaken { item: "u".into() });
        call.event(Event::Heard { item: "u".into(), text: Some("我不想要這樣".into()), cost_usd: 0.0 });
        call.conversation.check();
        assert_eq!(call.sent()[0]["response"]["output_modalities"][0], "text");
        call.time_passes();
        assert!(!call.conversation.is_complete());
        call.event(Event::CallerObjects { call_id: "c".into() });
        call.event(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 });
        call.conversation.check();
        assert!(call.conversation.is_complete() && call.told().iter().any(|news| news.topic == Topic::Objection));
    }

    #[test]
    fn a_caller_whom_the_service_does_not_notice_is_not_hung_up_on() {
        let mut call = Call::answered();
        call.conversation.notices_speech = false;
        let mut says = |loudness: i16, frames: usize| {
            let heard: Frame = std::array::from_fn(|i| loudness.to_le_bytes()[i % 2]);
            let ended = (0..frames).any(|_| call.conversation.step(&heard, &mut [0; FRAME_BYTES]) != Progress::GoingOn);
            call.take_sent();
            ended
        };
        for _ in 0..50 {
            assert!(!says(4_000, 50)); // fifty seconds of speech without a word from the service
        }
        for _ in 0..29 {
            assert!(!says(300, 50)); // the noise of the line
        }
        assert!(says(300, 51));
    }

    #[test]
    fn the_call_ends_only_after_the_goodbye_was_heard() {
        let mut call = Call::new();
        call.event(Event::EndCallRequested { call_id: "c1".into() });
        assert_eq!(call.frames(100), Progress::GoingOn); // the goodbye is not there yet
        let sent = call.sent();
        assert_eq!((&sent[1]["item"]["call_id"], &sent[2]["response"]["tool_choice"]), (&"c1".into(), &"none".into()));
        call.speech("bye", 200);
        call.event(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.01 });
        call.event(speaks("u")); // must not cut the goodbye off
        call.spoken.clear();
        assert_eq!(call.frames(10 + 59), Progress::GoingOn);
        assert_eq!(call.frames(1), Progress::EndedByAi);
        assert_eq!(call.spoken.iter().filter(|&&byte| byte == 7).count(), 200 * BYTES_PER_MS as usize);
    }

    fn types(sent: &[Value]) -> Vec<&str> {
        sent.iter().map(|message| message["type"].as_str().unwrap()).collect()
    }

    #[test]
    fn a_note_counts_for_the_next_answer_or_breaks_off_the_present_one() {
        let mut call = Call::new();
        call.speech("a", 1_000);
        call.frames(20);
        call.sent();
        call.conversation.guide("不要說電話", false);
        let sent = call.sent();
        assert_eq!((types(&sent), &sent[0]["item"]["role"]), (vec!["conversation.item.create"], &Value::from("system")));
        assert!(sent[0]["item"]["content"][0]["text"].as_str().unwrap().ends_with("不要說電話"));
        call.spoken.clear();
        call.frames(1);
        assert!(call.spoken.contains(&7)); // the AI goes on talking
        call.conversation.guide("停", true);
        assert_eq!(types(&call.sent()), ["conversation.item.create", "conversation.item.truncate", "response.cancel"]);
        // What is still on its way is not heard any more, and the new answer waits for the end of the old one.
        call.speech("a2", 500);
        call.spoken.clear();
        call.frames(5);
        assert!(!call.spoken.contains(&7) && call.sent().is_empty());
        call.told();
        // What the other party has heard of it is still written down.
        call.event(Event::Transcript { item: "a".into(), text: "說到一半".into() });
        call.event(Event::Transcript { item: "a2".into(), text: "沒有說".into() });
        call.event(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
        call.frames(1);
        assert_eq!(call.told()[0], news((Topic::Ai, "a", "說到一半")));
        assert!(!call.told().iter().any(|n| n.item == "a2"));
        assert_eq!(types(&call.sent()), ["response.create"]);
        call.speech("b", 100);
        call.frames(5);
        assert!(call.spoken.contains(&7));
    }

    #[test]
    fn a_note_leaves_the_opening_and_the_other_party_alone() {
        let mut call = Call::called();
        call.frames(3);
        call.everything_sent();
        call.conversation.guide("x", true);
        assert_eq!(types(&call.everything_sent()), ["conversation.item.create"]);
        call.spoken.clear();
        call.frames(2);
        assert!(call.spoken.contains(&7));
        let mut call = Call::answered();
        call.event(speaks("c"));
        call.frames(1);
        call.sent();
        call.conversation.guide("x", true);
        assert_eq!(types(&call.sent()), ["conversation.item.create"]);
    }

    #[test]
    fn an_end_from_outside_still_has_a_goodbye() {
        let mut call = Call::new();
        call.speech("a", 1_000);
        call.frames(20);
        call.sent();
        call.conversation.wrap_up();
        call.conversation.wrap_up(); // twice is once
        call.conversation.guide("too late", true);
        assert_eq!(types(&call.sent()), ["conversation.item.truncate", "response.cancel"]);
        call.event(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
        assert_eq!(call.frames(FRAMES_AFTER_GOODBYE as usize * 2), Progress::GoingOn); // the goodbye is still missing
        assert_eq!(types(&call.sent()), ["conversation.item.create", "response.create"]);
        call.says("bye", "再見");
        assert_eq!(call.frames(FRAMES_AFTER_GOODBYE as usize + 20), Progress::EndedByAi);
    }

    #[test]
    fn an_end_from_outside_does_not_swallow_an_objection() {
        let mut call = Call::answered();
        call.event(speaks("c"));
        call.event(Event::SpeechTaken { item: "c".into() });
        call.event(Event::Heard { item: "c".into(), text: Some("不要錄音".into()), cost_usd: 0.0 });
        call.frames(1);
        call.conversation.wrap_up(); // before the AI has come to an answer
        call.event(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
        call.frames(1);
        call.says("bye", "再見");
        assert_eq!(call.frames(FRAMES_AFTER_GOODBYE as usize + 20), Progress::EndedByAi);
        call.conversation.finish();
        call.told();
        call.conversation.conclude();
        assert_eq!(call.told()[0].topic, Topic::Objection);
    }

    #[test]
    fn a_lost_connection_ends_the_conversation_even_before_an_answer() {
        let mut call = Call::new();
        assert_eq!(call.conversation.check(), Progress::GoingOn);
        call.event(Event::Closed("connection: ended".into()));
        assert_eq!(call.conversation.check(), Progress::ConnectionLost);
        assert_eq!(call.told(), [(Topic::Problem, "", "connection: ended")].map(news));
        assert_eq!(call.frames(1), Progress::ConnectionLost);
    }

    #[test]
    fn a_network_that_lags_behind_ends_the_conversation() {
        let mut call = Call::new();
        assert_eq!(call.frames(300), Progress::GoingOn);
        call.sent(); // the network takes everything, so the next eight seconds start from nothing
        assert_eq!(call.frames(LONGEST_QUEUE * SEND_FRAMES), Progress::GoingOn);
        assert_eq!(call.frames(5), Progress::ConnectionLost);
        assert_eq!(call.told(), [(Topic::Problem, "", "too_slow")].map(news));
    }
}
