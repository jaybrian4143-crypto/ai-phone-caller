//! The messages of Google's Live Interactions API with `gemini-live-1`, as far as a phone call needs them. From the guide and the
//! types of Google's own library, read on 2026-12-28. Unknown messages and missing members are tolerated.
//!
//! The service lacks some of what a call needs, so this keeps track of the answer under way: it cannot be told to stop an
//! answer, nor how much of one was heard, and it does not always say in time that somebody speaks.

use std::collections::HashMap;

use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};

use crate::audio::Resampler;
use crate::protocol::{Command, END_CALL, Event, Incoming, OBJECT, PUT_THROUGH, Plan, Tool, Unreadable, order, reason};
use crate::service::Dialect;

pub const ENDPOINT: &str = "wss://generativelanguage.googleapis.com/v1beta/interactions/live";
const MODEL: &str = "gemini-live-1";
const VOICE: &str = "Kore";
/// Without it the voices speak as if in the United States.
const LANGUAGE: &str = "zh-Hant";
/// Of silence after the end of a call. The service takes the last words as finished once it hears nothing for about 0.8 s.
const SILENCE_CHUNKS: usize = 20;
const SILENCE_CHUNK_BYTES: usize = 3_200; // 100 ms

/// US dollars per million tokens for gemini-live-1, from Google's price page on 2026-12-28.
mod price {
    pub const TEXT_INPUT: f64 = 0.75;
    pub const AUDIO_INPUT: f64 = 3.0;
    /// Of the price of the input.
    pub const CACHED: f64 = 0.05;
    /// Also for what the AI thinks.
    pub const TEXT_OUTPUT: f64 = 4.5;
    pub const AUDIO_OUTPUT: f64 = 12.0;
}

pub struct Google {
    setup: String,
    /// With everything that has been added in the course of the call.
    instructions: String,
    /// The AI knows it from the beginning.
    opening: String,
    resampler: Resampler,
    /// Of names that were given to what somebody says.
    names: u32,
    output: Option<Output>,
    /// The service is working on an answer that the conversation waits for.
    is_answering: bool,
    /// The service got something new to answer, so an interruption that it reports before the next answer was made by this side.
    is_breaking_off: bool,
    /// The last answer was cut off and no other has begun, so a tool that is used now belongs to that one.
    is_cut_off: bool,
    /// For the service, with the next command.
    replies: Vec<Value>,
    /// What the other party is saying right now.
    speech: Option<String>,
    /// Said by the other party and answered already, although no words of it have come.
    wordless: Option<String>,
    /// What is being written down, by the names that the service uses.
    transcripts: HashMap<String, Words>,
    /// The names of the tools that were used.
    calls: HashMap<String, String>,
}

/// What the AI is saying.
struct Output {
    item: String,
    stream: String,
    /// Nothing of it is played any more.
    is_dropped: bool,
}

struct Words {
    item: String,
    by_ai: bool,
    text: String,
}

impl Google {
    pub fn new(plan: &Plan) -> Self {
        let opening = plan.answering.as_ref().map(|answering| answering.opening.text.clone()).unwrap_or_default();
        let mut instructions = format!("{}\n\n{}", plan.instructions, order::TEXT_IS_FROM_THE_APP);
        if !opening.is_empty() {
            instructions += &format!("\n\n{}", order::opening(&opening));
        }
        Self {
            setup: setup(plan, &instructions),
            instructions,
            opening,
            resampler: Resampler::new(),
            names: 0,
            output: None,
            is_answering: false,
            is_breaking_off: false,
            is_cut_off: false,
            replies: Vec::new(),
            speech: None,
            wordless: None,
            transcripts: HashMap::new(),
            calls: HashMap::new(),
        }
    }

    fn name(&mut self, kind: &str) -> String {
        self.names += 1;
        format!("{kind} {}", self.names)
    }

    /// Nothing more of the present answer is wanted. The service only stops when it gets something new to answer.
    fn break_off(&mut self) {
        self.is_breaking_off = true;
        self.is_answering = false;
        if let Some(output) = &mut self.output {
            output.is_dropped = true;
        }
    }

    fn add_instruction(&mut self, text: &str) -> Vec<Value> {
        self.instructions += &format!("\n\n{text}");
        vec![json!({"event_type": "interaction.update", "system_instruction": self.instructions})]
    }

    fn result(&mut self, call_id: &str, text: &str) -> Vec<Value> {
        let name = self.calls.remove(call_id).unwrap_or_default();
        vec![outcome(call_id, &name, text)]
    }

    /// The AI answers, so the other party has finished, even if the service has not said so.
    fn take_speech(&mut self) -> Option<Event> {
        let item = self.speech.take()?;
        if !self.transcripts.values().any(|words| words.item == item) {
            self.wordless = Some(item.clone());
        }
        Some(Event::SpeechTaken { item })
    }

    fn event(&mut self, message: &Value) -> Result<Vec<Event>, Unreadable> {
        let mut events = Vec::new();
        match string(&message["event_type"]) {
            "interaction.status_update" => match string(&message["status"]) {
                "in_progress" => {
                    self.is_answering = true;
                    self.is_cut_off = false;
                }
                "idle" => events = self.idle(),
                status @ ("failed" | "incomplete" | "budget_exceeded") => {
                    self.is_answering = false;
                    events.push(Event::ResponseDone { is_whole: false, problem: Some(reason::service([status, ""])), cost_usd: 0.0 });
                }
                _ => {}
            },
            "output.audio.start" => {
                events.extend(self.take_speech());
                self.start_output(string(&message["stream_id"]));
            }
            "output.audio.append" => {
                let pcm = STANDARD.decode(string(&message["data"])).map_err(|_| Unreadable)?;
                let stream = string(&message["stream_id"]);
                let is_other = |output: &Output| !stream.is_empty() && output.stream != stream;
                if self.output.as_ref().is_none_or(is_other) {
                    events.extend(self.take_speech());
                    self.start_output(stream);
                }
                let is_padding = pcm.len() <= 4 && pcm.iter().all(|&byte| byte == 0); // sometimes comes before the sound
                if let Some(output) = &self.output
                    && !output.is_dropped
                    && !is_padding
                {
                    events.push(Event::Audio { item: output.item.clone(), content_index: 0, pcm });
                }
            }
            "output.transcript.start" => {
                let by_ai = string(&message["source"]) != "user";
                let item = if by_ai { self.item_of(string(&message["stream_id"])) } else { self.speech_begins(&mut events) };
                self.transcripts.insert(string(&message["transcript_id"]).to_owned(), Words { item, by_ai, text: String::new() });
            }
            "output.transcript.delta" => {
                if string(&message["transcription_type"]) != "interim"
                    && let Some(words) = self.transcripts.get_mut(string(&message["transcript_id"]))
                {
                    words.text += string(&message["text"]);
                }
            }
            "output.transcript.stop" => {
                if let Some(words) = self.transcripts.remove(string(&message["transcript_id"])) {
                    self.written_down(words, &mut events);
                }
            }
            "output.interrupted" if self.is_breaking_off => self.is_breaking_off = false,
            "output.interrupted" => {
                if let Some(output) = &mut self.output {
                    output.is_dropped = true;
                }
                if self.speech.is_none() {
                    let item = self.name("heard");
                    self.speech = Some(item.clone());
                    events.push(Event::SpeechStarted { item });
                }
                if std::mem::take(&mut self.is_answering) {
                    events.push(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
                }
                self.is_cut_off = true;
            }
            // An answer that was cut off does not count, or somebody who is just talking would be hung up on. If the AI still wants it, it asks again.
            "function_call" if std::mem::take(&mut self.is_cut_off) => {
                self.replies.push(outcome(string(&message["call_id"]), string(&message["name"]), order::NOT_DONE));
            }
            "function_call" => {
                events.extend(self.take_speech());
                self.is_answering = false;
                events.push(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 });
                let (call_id, name) = (string(&message["call_id"]).to_owned(), string(&message["name"]));
                self.calls.insert(call_id.clone(), name.to_owned());
                events.extend(match name {
                    END_CALL => Some(Event::EndCallRequested { call_id }),
                    OBJECT => Some(Event::CallerObjects { call_id }),
                    PUT_THROUGH => {
                        let reason = string(&message["arguments"]["reason"]).trim().to_owned();
                        Some(Event::PutThroughRequested { call_id, reason })
                    }
                    _ => None,
                });
            }
            "usage_update" => {
                let usage = if message["usage"].is_object() { &message["usage"] } else { message };
                events.push(Event::Spent { cost_usd: estimate_cost(usage) });
            }
            "error" => events.push(Event::Error(reason_of(&message["error"]))),
            _ => {}
        }
        Ok(events)
    }

    fn start_output(&mut self, stream: &str) {
        let item = self.name("said");
        self.output = Some(Output { item, stream: stream.to_owned(), is_dropped: false });
        self.is_answering = true;
        self.is_breaking_off = false;
        self.is_cut_off = false;
    }

    /// What the AI says in this stream.
    fn item_of(&mut self, stream: &str) -> String {
        match &self.output {
            Some(output) if stream.is_empty() || output.stream == stream => output.item.clone(),
            _ => {
                self.start_output(stream); // the words can come before the sound
                self.output.as_ref().map(|output| output.item.clone()).unwrap_or_default()
            }
        }
    }

    /// The name for the words of the other party that are about to come.
    fn speech_begins(&mut self, events: &mut Vec<Event>) -> String {
        // An interruption can be reported before the words.
        if let Some(item) = &self.speech
            && !self.transcripts.values().any(|words| words.item == *item)
        {
            return item.clone();
        }
        let item = self.wordless.take().unwrap_or_else(|| self.name("heard"));
        // While the AI is answering already, these are the words that it answers to. Somebody who cuts in is reported as an interruption.
        if self.output.as_ref().is_none_or(|output| output.is_dropped) {
            self.speech = Some(item.clone());
            events.push(Event::SpeechStarted { item: item.clone() });
        }
        item
    }

    fn written_down(&mut self, words: Words, events: &mut Vec<Event>) {
        let (item, text) = (words.item, words.text.trim().to_owned());
        if words.by_ai {
            if !text.is_empty() {
                events.push(Event::Transcript { item, text });
            }
            return;
        }
        self.is_cut_off = false; // what comes now is the answer to this
        if self.speech.as_ref() == Some(&item) {
            self.speech = None;
            events.push(Event::SpeechTaken { item: item.clone() });
        }
        events.push(Event::Heard { item, text: Some(text).filter(|text| !text.is_empty()), cost_usd: 0.0 });
    }

    /// The service has nothing more to do.
    fn idle(&mut self) -> Vec<Event> {
        let mut events = Vec::new();
        self.output = None;
        let is_noise = |item: &String| !self.transcripts.values().any(|words| words.item == *item);
        if self.speech.as_ref().is_some_and(is_noise) {
            // An interruption without words. If somebody does speak, their words still come, and it begins anew.
            events.extend(self.take_speech());
            self.is_answering = false;
            events.push(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
        } else if std::mem::take(&mut self.is_answering) {
            events.push(Event::ResponseDone { is_whole: true, problem: None, cost_usd: 0.0 });
        }
        if let Some(item) = &self.wordless {
            events.push(Event::Heard { item: item.clone(), text: None, cost_usd: 0.0 });
        }
        events
    }
}

impl Dialect for Google {
    fn greeting(&self) -> Option<String> {
        Some(self.setup.clone())
    }

    fn put(&mut self, command: Command) -> (Vec<String>, Vec<Event>) {
        let mut events = Vec::new();
        let mut messages = std::mem::take(&mut self.replies);
        messages.extend(match command {
            Command::Audio(pcm) => vec![sound(&self.resampler.convert(&pcm))],
            Command::Over => vec![sound(&[0; SILENCE_CHUNK_BYTES]); SILENCE_CHUNKS],
            Command::Answer => {
                self.break_off();
                vec![order_now(order::SPEAK)]
            }
            Command::Cancel => {
                self.break_off();
                self.is_cut_off = true;
                events.push(Event::ResponseDone { is_whole: false, problem: None, cost_usd: 0.0 });
                Vec::new()
            }
            Command::Guidance(note) => self.add_instruction(&order::note(&note)),
            Command::Said(text) if text == self.opening => Vec::new(),
            Command::Said(text) => self.add_instruction(&order::was_heard(&text)),
            Command::Say(text) => vec![input(&order::recite(&text))],
            Command::ToolResult { call_id, result } => self.result(&call_id, &result),
            Command::Goodbye { call_id } => self.result(&call_id, order::GOODBYE),
            Command::Farewell { call_id } => self.result(&call_id, order::FAREWELL),
            Command::LastWords => {
                self.break_off();
                vec![order_now(order::LAST_WORDS)]
            }
            Command::Judge => {
                self.break_off();
                self.is_cut_off = false; // the answer to this can be a tool, and an objection from before counts as well
                vec![order_now(order::JUDGE)]
            }
            // The silence at the end does the first, and for the second there is no message.
            Command::TakeSpeech | Command::Truncate { .. } => Vec::new(),
        });
        (messages.iter().map(Value::to_string).collect(), events)
    }

    fn understand(&mut self, text: &str) -> Result<Incoming, Unreadable> {
        let message: Value = serde_json::from_str(text).map_err(|_| Unreadable)?;
        // Several can come at once.
        let messages = message["events"].as_array().map_or(std::slice::from_ref(&message), Vec::as_slice);
        if messages.iter().any(|message| string(&message["event_type"]) == "interaction.created") {
            return Ok(Incoming::Ready); // nothing else has happened by then
        }
        let mut events = Vec::new();
        for message in messages {
            events.extend(self.event(message)?);
        }
        Ok(Incoming::Events(events))
    }
}

fn setup(plan: &Plan, instructions: &str) -> String {
    let words: Vec<_> = plan.topic.split(|c: char| !c.is_alphanumeric()).filter(|word| (2..=12).contains(&word.chars().count())).take(50).collect();
    json!({
        "event_type": "interaction.create",
        "model": MODEL,
        "store": false,
        "system_instruction": instructions,
        "tools": plan.tools().iter().map(tool).collect::<Vec<_>>(),
        "generation_config": {
            "speech_config": [{"voice": VOICE, "language": LANGUAGE}],
            "audio_config": {"input_stream": "audio/pcm;rate=16000", "vad_mode": "auto"},
            "transcription_config": {"language_codes": [LANGUAGE, "en"], "custom_vocabulary": words},
        },
    })
    .to_string()
}

fn tool(tool: &Tool) -> Value {
    let mut parameters = json!({"type": "object", "properties": {}});
    if let Some((name, description)) = tool.parameter {
        parameters["required"] = json!([name]);
        parameters["properties"][name] = json!({"type": "string", "description": description});
    }
    json!({"type": "function", "name": tool.name, "description": tool.description, "parameters": parameters})
}

fn sound(pcm: &[u8]) -> Value {
    json!({"event_type": "input.audio.append", "data": STANDARD.encode(pcm)})
}

fn input(text: &str) -> Value {
    json!({"event_type": "input", "content": [{"type": "text", "text": text}]})
}

/// Does not wait until the AI has finished what it is saying.
fn order_now(text: &str) -> Value {
    let mut input = input(text);
    input["mode"] = "immediate".into();
    input
}

fn outcome(call_id: &str, name: &str, text: &str) -> Value {
    json!({"event_type": "function_result", "call_id": call_id, "name": name, "is_error": false, "result": {"result": text}})
}

/// Fixed words for the codes of the service, the same as for the other one where they mean the same.
fn reason_of(error: &Value) -> String {
    match string(&error["code"]) {
        "authentication" | "unauthenticated" | "permission_denied" => reason::KEY_REJECTED.to_owned(),
        "payment_required" | "quota_exceeded" => reason::service(["insufficient_quota", ""]),
        "too_many_requests" => reason::service(["rate_limit_exceeded", ""]),
        code => reason::service([code, ""]),
    }
}

fn estimate_cost(usage: &Value) -> f64 {
    let tokens = |list: &str, kind: &str| -> f64 {
        let entries = usage[list].as_array().map(Vec::as_slice).unwrap_or_default();
        let of_kind = entries.iter().filter(|entry| string(&entry["modality"]).eq_ignore_ascii_case(kind));
        of_kind.filter_map(|entry| entry["tokens"].as_f64()).sum()
    };
    let input = |kind: &str, price: f64| {
        let cached = tokens("cached_tokens_by_modality", kind);
        (tokens("input_tokens_by_modality", kind) - cached + cached * price::CACHED) * price
    };
    (input("text", price::TEXT_INPUT)
        + input("audio", price::AUDIO_INPUT)
        + (tokens("output_tokens_by_modality", "text") + usage["total_thought_tokens"].as_f64().unwrap_or(0.0)) * price::TEXT_OUTPUT
        + tokens("output_tokens_by_modality", "audio") * price::AUDIO_OUTPUT)
        / 1_000_000.0
}

/// A missing member reads as an empty text.
fn string(value: &Value) -> &str {
    value.as_str().unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{Answering, Recital};

    fn google() -> Google {
        Google::new(&Plan { instructions: "說明".into(), ..Plan::default() })
    }

    fn called() -> Plan {
        let words = |text: &str| Recital { text: text.into(), pcm: Vec::new() };
        let answering = Some(Answering { opening: words("您好，會錄音。"), not_available: words("抱歉") });
        Plan { instructions: "說明".into(), topic: "向王先生的店訂位，2位".into(), answering }
    }

    /// What comes of these messages, in short.
    fn hears(google: &mut Google, messages: &[Value]) -> Vec<String> {
        let events = messages.iter().flat_map(|message| match google.understand(&message.to_string()) {
            Ok(Incoming::Events(events)) => events,
            other => panic!("{other:?}"),
        });
        events.map(|event| short(&event)).collect()
    }

    fn short(event: &Event) -> String {
        match event {
            Event::SpeechStarted { item } => format!("started {item}"),
            Event::SpeechTaken { item } => format!("taken {item}"),
            Event::Heard { item, text, .. } => format!("{item}: {}", text.as_deref().unwrap_or("-")),
            Event::Audio { item, pcm, .. } => format!("sound {item} {}", pcm.len()),
            Event::Transcript { item, text } => format!("{item}: {text}"),
            Event::ResponseDone { is_whole, problem, .. } => format!("done {is_whole} {}", problem.as_deref().unwrap_or("-")),
            other => format!("{other:?}"),
        }
    }

    fn status(status: &str) -> Value {
        json!({"event_type": "interaction.status_update", "interaction_id": "i", "status": status})
    }

    fn audio(stream: &str, kind: &str) -> Value {
        json!({"event_type": format!("output.audio.{kind}"), "stream_id": stream, "data": STANDARD.encode([1; 6])})
    }

    fn words(id: &str, source: &str, text: &str) -> [Value; 4] {
        let delta = |kind: &str, text: &str| json!({"event_type": "output.transcript.delta", "transcript_id": id, "transcription_type": kind, "text": text});
        [
            json!({"event_type": "output.transcript.start", "transcript_id": id, "source": source}),
            delta("interim", "沒聽清楚"),
            delta("final", text),
            json!({"event_type": "output.transcript.stop", "transcript_id": id}),
        ]
    }

    fn sent(google: &mut Google, command: Command) -> Vec<Value> {
        google.put(command).0.iter().map(|text| serde_json::from_str(text).unwrap()).collect()
    }

    #[test]
    fn the_setup_has_the_opening_and_only_the_tools_of_the_call() {
        let setup = |plan: &Plan| serde_json::from_str::<Value>(&Google::new(plan).greeting().unwrap()).unwrap();
        let names = |setup: &Value| setup["tools"].as_array().unwrap().iter().map(|tool| tool["name"].as_str().unwrap().to_owned()).collect::<Vec<_>>();
        let placed = setup(&Plan { instructions: "說明".into(), ..Plan::default() });
        assert_eq!((&placed["store"], names(&placed)), (&json!(false), vec![END_CALL.to_owned()]));
        let answered = setup(&called());
        assert_eq!(names(&answered), [END_CALL, PUT_THROUGH, OBJECT]);
        let instructions = answered["system_instruction"].as_str().unwrap();
        assert!(instructions.starts_with("說明\n") && instructions.contains("您好，會錄音。"));
        assert_eq!(answered["generation_config"]["transcription_config"]["custom_vocabulary"], json!(["向王先生的店訂位", "2位"]));

        let mut google = Google::new(&called());
        assert!(sent(&mut google, Command::Said("您好，會錄音。".into())).is_empty()); // it is in there already
        let update = &sent(&mut google, Command::Said("抱歉".into()))[0];
        assert_eq!(update["event_type"], "interaction.update");
        let note = &sent(&mut google, Command::Guidance("不要說電話".into()))[0]["system_instruction"];
        // An update replaces everything, so nothing may be missing.
        assert!(["說明", "您好，會錄音。", "抱歉", "不要說電話"].iter().all(|part| note.as_str().unwrap().contains(part)));
    }

    #[test]
    fn a_question_and_its_answer() {
        let mut google = google();
        let mut messages = vec![status("in_progress")];
        messages.extend(words("t1", "user", " 還有位子嗎 "));
        messages.extend([audio("out_0", "start"), audio("out_0", "append")]);
        messages.extend(words("t2", "model", "有的"));
        messages.extend([audio("out_0", "stop"), status("idle"), status("idle")]);
        assert_eq!(
            hears(&mut google, &messages),
            ["started heard 1", "taken heard 1", "heard 1: 還有位子嗎", "sound said 2 6", "said 2: 有的", "done true -"]
        );
    }

    #[test]
    fn words_that_come_after_the_answer_has_begun_are_no_interruption() {
        let mut google = google();
        let mut messages = vec![audio("out_0", "start"), audio("out_0", "append")];
        messages.extend(words("t1", "user", "你好"));
        assert_eq!(hears(&mut google, &messages), ["sound said 1 6", "heard 2: 你好"]);
    }

    #[test]
    fn an_interruption_ends_the_answer_and_the_rest_of_it_is_dropped() {
        let mut google = google();
        let interrupted = json!({"event_type": "output.interrupted"});
        let messages = [audio("out_0", "start"), interrupted.clone(), audio("out_0", "append"), status("idle")];
        // Nothing was said, so nobody is speaking any more.
        assert_eq!(hears(&mut google, &messages), ["started heard 2", "done false -", "taken heard 2", "done false -", "heard 2: -"]);
        // It was only slow: the words begin the same speech anew.
        assert_eq!(hears(&mut google, &words("t1", "user", "等一下")), ["started heard 2", "taken heard 2", "heard 2: 等一下"]);
        let messages = [audio("out_1", "start"), interrupted];
        assert_eq!(hears(&mut google, &messages), ["started heard 4", "done false -"]);
        assert_eq!(hears(&mut google, &words("t2", "user", "不用了")), ["taken heard 4", "heard 4: 不用了"]);
    }

    #[test]
    fn an_answer_that_is_broken_off_from_here_is_no_interruption() {
        let mut google = google();
        hears(&mut google, &[audio("out_0", "start")]);
        let (messages, events) = google.put(Command::Cancel);
        assert!(messages.is_empty() && matches!(events[..], [Event::ResponseDone { is_whole: false, .. }]));
        let order = &sent(&mut google, Command::Answer)[0];
        assert_eq!((&order["event_type"], &order["mode"]), (&json!("input"), &json!("immediate")));
        let late = [audio("out_0", "append"), json!({"event_type": "output.interrupted"}), status("idle")];
        assert_eq!(hears(&mut google, &late), [] as [&str; 0]);
        let next = [audio("out_1", "start"), audio("out_1", "append"), status("idle")];
        assert_eq!(hears(&mut google, &next), ["sound said 2 6", "done true -"]);
    }

    #[test]
    fn an_answer_that_begins_too_late_to_be_broken_off_is_no_interruption_either() {
        let mut google = google();
        sent(&mut google, Command::Judge); // the service has begun to answer by itself, but that is not known here yet
        let messages = [status("in_progress"), json!({"event_type": "output.interrupted"}), audio("out_0", "start"), audio("out_0", "append"), status("idle")];
        assert_eq!(hears(&mut google, &messages), ["sound said 1 6", "done true -"]);
    }

    #[test]
    fn a_tool_of_an_answer_that_was_cut_off_does_not_count() {
        let ends = json!({"event_type": "function_call", "call_id": "c1", "name": END_CALL, "arguments": {}});
        let ending = r#"EndCallRequested { call_id: "c1" }"#;
        let silence = || Command::Audio(vec![0; 1_920]);
        let mut google = google();
        hears(&mut google, &[audio("out_0", "start"), json!({"event_type": "output.interrupted"})]);
        assert_eq!(hears(&mut google, std::slice::from_ref(&ends)), [] as [&str; 0]);
        let told = sent(&mut google, silence());
        assert_eq!((told.len(), &told[0]["call_id"], &told[0]["result"]["result"]), (2, &json!("c1"), &json!(order::NOT_DONE)));
        assert_eq!(sent(&mut google, silence()).len(), 1); // told once
        // It still wants to, now that the other party has finished.
        assert_eq!(hears(&mut google, std::slice::from_ref(&ends)), ["taken heard 2", "done true -", ending]);

        // The same when somebody who follows the call has cut in.
        hears(&mut google, &[audio("out_1", "start")]);
        google.put(Command::Cancel);
        assert_eq!(hears(&mut google, std::slice::from_ref(&ends)), [] as [&str; 0]);

        // What it makes of the last words of a caller always counts.
        hears(&mut google, &[audio("out_2", "start"), json!({"event_type": "output.interrupted"})]);
        google.put(Command::Judge);
        let objects = json!({"event_type": "function_call", "call_id": "c2", "name": OBJECT, "arguments": {}});
        assert_eq!(hears(&mut google, &[objects]).last().unwrap(), r#"CallerObjects { call_id: "c2" }"#);
    }

    #[test]
    fn a_tool_is_answered_by_its_name_and_the_goodbye_ends_with_the_next_answer() {
        let mut google = google();
        let call = |name: &str, arguments: Value| json!({"event_type": "function_call", "call_id": "c1", "name": name, "arguments": arguments});
        let asked = hears(&mut google, &[status("in_progress"), call(PUT_THROUGH, json!({"reason": " 家人住院 "}))]);
        assert_eq!(asked, ["done true -", r#"PutThroughRequested { call_id: "c1", reason: "家人住院" }"#]);
        hears(&mut google, &[call(END_CALL, json!({}))]);
        let result = &sent(&mut google, Command::Goodbye { call_id: "c1".into() })[0];
        assert_eq!((&result["name"], &result["call_id"]), (&json!(END_CALL), &json!("c1")));
        // The end of the answer with the tool is not the end of the goodbye.
        assert_eq!(hears(&mut google, &[status("idle")]), [] as [&str; 0]);
        let goodbye = [status("in_progress"), audio("out_0", "start"), audio("out_0", "append"), status("idle")];
        assert_eq!(hears(&mut google, &goodbye), ["sound said 1 6", "done true -"]);
    }

    #[test]
    fn problems_are_reported_without_the_texts_of_the_service() {
        let mut google = google();
        let error = |code: &str| json!({"event_type": "error", "error": {"code": code, "message": "key AIza123 is not valid"}});
        for (code, expected) in [
            ("authentication", "key_rejected"),
            ("quota_exceeded", "service: insufficient_quota"),
            ("too_many_requests", "service: rate_limit_exceeded"),
            ("invalid_request", "service: invalid_request"),
            ("AIza123", "service: unknown"),
        ] {
            assert_eq!(google.understand(&error(code).to_string()), Ok(Incoming::Events(vec![Event::Error(expected.into())])));
        }
        assert_eq!(hears(&mut google, &[status("failed")]), ["done false service: failed"]);
    }

    #[test]
    fn several_messages_can_come_at_once_and_the_price_is_added_up() {
        let mut google = google();
        assert_eq!(google.understand(r#"{"event_type": "interaction.created", "interaction_id": "i"}"#), Ok(Incoming::Ready));
        let of = |text: u32, audio: u32| json!([{"modality": "text", "tokens": text}, {"modality": "audio", "tokens": audio}]);
        let usage = json!({"event_type": "usage_update", "usage": {
            "input_tokens_by_modality": of(1000, 2000), "cached_tokens_by_modality": of(400, 1000), "output_tokens_by_modality": of(10, 300),
            "total_thought_tokens": 90,
        }});
        let batch = json!({"events": [status("in_progress"), usage]}).to_string();
        let Ok(Incoming::Events(events)) = google.understand(&batch) else { panic!() };
        // (600 + 20) * 0.75 + (1000 + 50) * 3 + 100 * 4.5 + 300 * 12 = 7665 millionths
        assert!(matches!(events[..], [Event::Spent { cost_usd }] if (cost_usd - 0.007665).abs() < 1e-9));
    }

    #[test]
    fn the_last_words_are_followed_by_silence() {
        let mut google = google();
        let sent = sent(&mut google, Command::Over);
        let bytes: usize = sent.iter().map(|message| STANDARD.decode(message["data"].as_str().unwrap()).unwrap().len()).sum();
        assert_eq!(bytes, 2 * 16_000 * 2); // two seconds
    }
}
