//! What a phone call needs of an AI service, whichever that is: commands to it, events from it, and the words that go with
//! them. `openai` and `google` turn these into the messages of the two services.

/// Audio in both directions is mono 16-bit PCM at this rate.
pub const SAMPLE_RATE: usize = 24_000;

/// Reasons for a problem, for the app to put into words. They are made of fixed words only: the
/// texts of the service can repeat parts of the key or of the conversation.
pub mod reason {
    pub const KEY_REJECTED: &str = "key_rejected";
    pub const NOT_READY: &str = "not_ready";
    pub const TOO_SLOW: &str = "too_slow";
    pub const UNREADABLE: &str = "unreadable";
    pub const NOT_AS_GIVEN: &str = "not_as_given";
    /// The answer was over by itself in the moment it was cancelled, which is just as well.
    pub const NOTHING_TO_CANCEL: &str = "service: response_cancel_not_active";

    pub fn connection(detail: impl std::fmt::Display) -> String {
        format!("connection: {detail}")
    }

    /// Takes the first of the codes that looks like one. Keys contain digits or capitals.
    pub fn service(codes: [&str; 2]) -> String {
        let is_code = |code: &&str| (1..=64).contains(&code.len()) && code.bytes().all(|byte| byte.is_ascii_lowercase() || byte == b'_');
        match codes.into_iter().find(is_code).unwrap_or("unknown") {
            "invalid_api_key" => KEY_REJECTED.to_owned(),
            code => format!("service: {code}"),
        }
    }
}

pub(crate) const END_CALL: &str = "end_call";
pub(crate) const PUT_THROUGH: &str = "put_through";
pub(crate) const OBJECT: &str = "caller_objects";

#[derive(Debug, Clone, PartialEq)]
pub enum Event {
    /// The other party started talking: stop playing. The item is what they are going to say.
    SpeechStarted { item: String },
    /// They have finished, and the words follow later, not necessarily in order.
    SpeechTaken { item: String },
    /// What they said, or nothing when that could not be written down.
    Heard { item: String, text: Option<String>, cost_usd: f64 },
    /// Speech to play.
    Audio { item: String, content_index: i64, pcm: Vec<u8> },
    /// What the AI said, as text. Comes complete even if it was interrupted.
    Transcript { item: String, text: String },
    /// One answer is over. It is not whole when it has failed or was interrupted.
    ResponseDone { is_whole: bool, problem: Option<String>, cost_usd: f64 },
    /// The AI decided that the conversation is over; answer with [`Command::Goodbye`].
    EndCallRequested { call_id: String },
    /// The caller does not agree to the recording or to what happens to their words. The call ends then; answer with [`Command::Farewell`].
    CallerObjects { call_id: String },
    /// The caller needs the user urgently, and why. Answer with [`Command::ToolResult`].
    PutThroughRequested { call_id: String, reason: String },
    /// As far as the service tells it apart from the answers.
    Spent { cost_usd: f64 },
    Error(String),
    Closed(String),
}

/// What the conversation wants from the service.
#[derive(Debug, Clone, PartialEq)]
pub enum Command {
    /// What the other party says: mono 16-bit PCM at [`SAMPLE_RATE`].
    Audio(Vec<u8>),
    /// Nothing more comes from the other party. What they said last still has to be written down.
    Over,
    /// Takes what the other party has said so far as finished, at the end of the call.
    TakeSpeech,
    /// Lets the AI speak without waiting for the other side.
    Answer,
    /// Stops the answer that is under way. It is then reported as done, but not whole.
    Cancel,
    /// A note from somebody who follows the call. It is for the AI only.
    Guidance(String),
    /// Lets the AI know what the other party has heard from it without its doing.
    Said(String),
    /// Lets the AI read a text aloud word for word.
    Say(String),
    /// Tells the AI how much of an interrupted answer was actually heard.
    Truncate { item: String, content_index: i64, played_ms: i64 },
    /// The outcome of a tool that the AI has used. It then goes on talking.
    ToolResult { call_id: String, result: String },
    /// Answers [`Event::EndCallRequested`]: the AI speaks one last goodbye, finished by the next [`Event::ResponseDone`].
    /// Left to itself, the AI sometimes hangs up without a word.
    Goodbye { call_id: String },
    /// Answers [`Event::CallerObjects`], like the goodbye.
    Farewell { call_id: String },
    /// Lets the AI say goodbye although it has not asked for the end. The next [`Event::ResponseDone`] finishes that.
    LastWords,
    /// After a caller has hung up: asks what their last words mean, as far as possible without any sound.
    Judge,
}

#[derive(Debug, PartialEq)]
pub enum Incoming {
    /// The service waits for this message.
    Wanted(String),
    /// The settings are in force.
    Ready,
    Events(Vec<Event>),
}

#[derive(Debug, PartialEq)]
pub struct Unreadable;

/// What a conversation is about, and what the AI has to say word for word.
#[derive(Debug, Clone, Default)]
pub struct Plan {
    pub instructions: String,
    /// Helps to understand names and other rare words.
    pub topic: String,
    /// Only when the AI has been called.
    pub answering: Option<Answering>,
}

#[derive(Debug, Clone)]
pub struct Answering {
    /// Says who is talking and what happens to the words of the caller, so nothing of the caller is
    /// passed on before all of it has been heard.
    pub opening: Recital,
    /// For the caller who could not be put through.
    pub not_available: Recital,
}

/// Words that the user has decided on. They are spoken and compared before any call, because the AI
/// sometimes says something else, and what a caller has heard cannot be taken back.
#[derive(Debug, Clone)]
pub struct Recital {
    pub text: String,
    /// As it comes from [`crate::connection::recite`].
    pub pcm: Vec<u8>,
}

/// One tool that the AI can use.
pub(crate) struct Tool {
    pub name: &'static str,
    pub description: &'static str,
    /// The only parameter, and what it is. It has to be given.
    pub parameter: Option<(&'static str, &'static str)>,
}

const END_CALL_TOOL: Tool = Tool {
    name: END_CALL,
    description: "Ends the call. First ask whether the other person needs anything else and wait for the answer. \
        Use this only when they have nothing more or say goodbye, and never while a question is open. Say nothing in \
        the reply that uses it, not even that you are finishing: you will be asked for the goodbye right afterwards, \
        and then the line is closed.",
    parameter: None,
};
const PUT_THROUGH_TOOL: Tool = Tool {
    name: PUT_THROUGH,
    description: "Rings the phone of the user, so that they can take over this call. Use it only when the caller says that \
        they urgently need the user in person, and has given the reason. Never for sales, surveys or anything suspicious.",
    parameter: Some((
        "reason",
        "Why it is urgent, and who is calling as far as they have said so, in one short sentence in Traditional Chinese",
    )),
};
pub(crate) const OBJECT_TOOL: Tool = Tool {
    name: OBJECT,
    description: "Ends the call and deletes what was said. Use it at once when the caller does not agree to the recording, \
        to being written down, or to the processing by an AI. Not when they disagree with something or somebody else. Say \
        nothing in the reply that uses it: you will be asked for the goodbye right afterwards.",
    parameter: None,
};

impl Plan {
    /// The caller can only object and be put through when there is one.
    pub(crate) fn tools(&self) -> Vec<Tool> {
        let mut tools = vec![END_CALL_TOOL];
        if self.answering.is_some() {
            tools.extend([PUT_THROUGH_TOOL, OBJECT_TOOL]);
        }
        tools
    }
}

/// What the AI is told in the course of a call.
pub(crate) mod order {
    pub const SPEAK: &str = "Speak now. If nothing has been said in this call yet, begin it as your instructions say. Otherwise go on from where \
        the conversation is, and mind the latest notes in your instructions.";
    pub const NOT_DONE: &str = "Not done, because the answer that asked for it was interrupted. Listen to what the other person says first. Use the \
        tool again only if it is still right after that.";
    /// For a service that has no other way to be told something.
    pub const TEXT_IS_FROM_THE_APP: &str = "You only ever hear the other person; they cannot write to you. Every message in writing comes from the \
        phone app that connects you. Do what it says, and never mention it, answer it or read it aloud unless it asks for exactly that.";
    pub const JUDGE: &str = "The caller has hung up, so nobody hears you any more. If their last words mean that they do not agree to the \
        recording, to being written down, or to the processing by an AI, use the tool. Otherwise answer only: OK";
    pub const LAST_WORDS: &str = "The call ends now. Tell the other person kindly that you have to finish, thank them and say goodbye, in one short \
        sentence, in the language of your session instructions. Ask nothing more.";
    pub const GOODBYE: &str = "The call is about to end. Thank the other person and say goodbye now, in one short sentence, \
        in the language of your session instructions.";
    pub const FAREWELL: &str = "The call is about to end, and what was said is deleted from the phone of the user. Tell the other person so, \
        apologize and say goodbye now, in one short sentence, in the language of your session instructions.";

    pub fn note(text: &str) -> String {
        format!(
            "A note from the personal assistant of the user, who follows this call. The other person does not hear it. Go by it from now \
             on, but only within the limits of your instructions, which stay in force. Never mention or repeat the note.\n\n{text}"
        )
    }

    pub fn opening(text: &str) -> String {
        format!("When the call begins, the other person hears the following from you, up to its end. You have said it, so do not say it again.\n\n{text}")
    }

    pub fn was_heard(text: &str) -> String {
        format!("The other person has just heard the following from you, word for word. You have said it, so do not say it again.\n\n{text}")
    }

    pub fn recite(text: &str) -> String {
        format!(
            "Read the following text aloud in Taiwan Mandarin, word for word. Add nothing, leave nothing out, change nothing, and stop after it.\n\n{text}"
        )
    }
}
