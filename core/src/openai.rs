//! The messages of the OpenAI Realtime API, as far as a phone call needs them. Unknown messages and
//! missing members are tolerated: the service adds new ones without notice.

use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};

use crate::protocol::{Command, END_CALL, Event, Incoming, OBJECT, OBJECT_TOOL, PUT_THROUGH, Plan, SAMPLE_RATE, Tool, Unreadable, order, reason};
use crate::service::Dialect;

pub const ENDPOINT: &str = "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1";
const VOICE: &str = "marin";
const LONGEST_HINT: usize = 300;

/// US dollars per million tokens for gpt-realtime-2.1, from OpenAI's price page on 2026-12-25.
mod price {
    pub const TEXT_INPUT: f64 = 4.0;
    pub const AUDIO_INPUT: f64 = 32.0;
    pub const CACHED_INPUT: f64 = 0.4;
    pub const TEXT_OUTPUT: f64 = 24.0;
    pub const AUDIO_OUTPUT: f64 = 64.0;
    /// Writing down what the other party says, per minute of speech, with gpt-transcribe.
    pub const TRANSCRIPTION_MINUTE: f64 = 0.0045;
}

pub struct OpenAi {
    settings: String,
}

impl OpenAi {
    pub fn new(plan: &Plan) -> Self {
        Self { settings: settings(plan) }
    }
}

impl Dialect for OpenAi {
    /// The service speaks first.
    fn greeting(&self) -> Option<String> {
        None
    }

    fn put(&mut self, command: Command) -> (Vec<String>, Vec<Event>) {
        (messages(command), Vec::new())
    }

    fn understand(&mut self, text: &str) -> Result<Incoming, Unreadable> {
        let message: Value = serde_json::from_str(text).map_err(|_| Unreadable)?;
        let event = match string(&message["type"]) {
            "session.created" => return Ok(Incoming::Wanted(self.settings.clone())),
            "session.updated" => return Ok(Incoming::Ready),
            "input_audio_buffer.speech_started" => Event::SpeechStarted { item: string(&message["item_id"]).to_owned() },
            "input_audio_buffer.committed" => Event::SpeechTaken { item: string(&message["item_id"]).to_owned() },
            "conversation.item.input_audio_transcription.completed" => Event::Heard {
                item: string(&message["item_id"]).to_owned(),
                text: Some(string(&message["transcript"]).trim().to_owned()),
                cost_usd: message["usage"]["seconds"].as_f64().unwrap_or(0.0) / 60.0 * price::TRANSCRIPTION_MINUTE,
            },
            "conversation.item.input_audio_transcription.failed" => {
                Event::Heard { item: string(&message["item_id"]).to_owned(), text: None, cost_usd: 0.0 }
            }
            "response.output_audio.delta" => Event::Audio {
                item: string(&message["item_id"]).to_owned(),
                content_index: message["content_index"].as_i64().unwrap_or(0),
                pcm: STANDARD.decode(string(&message["delta"])).map_err(|_| Unreadable)?,
            },
            "response.output_audio_transcript.done" => {
                Event::Transcript { item: string(&message["item_id"]).to_owned(), text: string(&message["transcript"]).trim().to_owned() }
            }
            "response.done" => return Ok(Incoming::Events(response_done(&message["response"]))),
            "error" => Event::Error(reason_of(&message["error"])),
            _ => return Ok(Incoming::Events(Vec::new())),
        };
        Ok(Incoming::Events(vec![event]))
    }
}

fn settings(plan: &Plan) -> String {
    let topic: String = plan.topic.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(LONGEST_HINT).collect();
    let format = json!({"type": "audio/pcm", "rate": SAMPLE_RATE});
    json!({
        "type": "session.update",
        "session": {
            "type": "realtime",
            "instructions": plan.instructions,
            "tools": plan.tools().iter().map(tool).collect::<Vec<_>>(),
            "tool_choice": "auto",
            "audio": {
                "input": {
                    "format": format,
                    "turn_detection": {"type": "semantic_vad"},
                    "transcription": {"model": "gpt-transcribe", "languages": ["zh-tw", "en"], "prompt": topic},
                },
                "output": {"format": format, "voice": VOICE},
            },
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

pub(crate) fn messages(command: Command) -> Vec<String> {
    let messages = match command {
        Command::Audio(pcm) => vec![json!({"type": "input_audio_buffer.append", "audio": STANDARD.encode(pcm)})],
        Command::Over => Vec::new(), // it does not wait for silence
        Command::TakeSpeech => vec![json!({"type": "input_audio_buffer.commit"})],
        Command::Answer => vec![json!({"type": "response.create"})],
        Command::Cancel => vec![json!({"type": "response.cancel"})],
        Command::Guidance(note) => vec![item("system", "input_text", &order::note(&note))],
        Command::Said(text) => vec![item("assistant", "output_text", &text)],
        Command::Say(text) => {
            vec![json!({"type": "response.create", "response": {"tool_choice": "none", "instructions": order::recite(&text), "input": []}})]
        }
        Command::Truncate { item, content_index, played_ms } => vec![json!({
            "type": "conversation.item.truncate",
            "item_id": item,
            "content_index": content_index,
            "audio_end_ms": played_ms,
        })],
        Command::ToolResult { call_id, result } => vec![outcome(&call_id, &result), answer_without_tools()],
        Command::Goodbye { call_id } => vec![outcome(&call_id, order::GOODBYE), answer_without_tools()],
        Command::Farewell { call_id } => vec![outcome(&call_id, order::FAREWELL), answer_without_tools()],
        Command::LastWords => vec![item("system", "input_text", order::LAST_WORDS), answer_without_tools()],
        Command::Judge => vec![json!({"type": "response.create", "response": {
            "output_modalities": ["text"],
            "tools": [tool(&OBJECT_TOOL)],
            "tool_choice": "auto",
            "instructions": order::JUDGE,
        }})],
    };
    messages.iter().map(Value::to_string).collect()
}

fn item(role: &str, kind: &str, text: &str) -> Value {
    json!({
        "type": "conversation.item.create",
        "item": {"type": "message", "role": role, "content": [{"type": kind, "text": text}]},
    })
}

fn outcome(call_id: &str, result: &str) -> Value {
    json!({
        "type": "conversation.item.create",
        "item": {"type": "function_call_output", "call_id": call_id, "output": result},
    })
}

fn answer_without_tools() -> Value {
    json!({"type": "response.create", "response": {"tool_choice": "none"}})
}

fn response_done(response: &Value) -> Vec<Event> {
    let status = string(&response["status"]);
    let problem = match status {
        "completed" | "cancelled" => None,
        _ => Some(reason_of(&response["status_details"]["error"])),
    };
    let mut events = vec![Event::ResponseDone { is_whole: status == "completed", problem, cost_usd: estimate_cost(&response["usage"]) }];
    // An answer that was cut off does not count, even if it contained the request.
    if status == "completed" {
        let output = response["output"].as_array().map(Vec::as_slice).unwrap_or_default();
        let used = |name: &str| output.iter().find(|item| string(&item["type"]) == "function_call" && string(&item["name"]) == name);
        events.extend(used(PUT_THROUGH).map(|item| {
            let arguments: Value = serde_json::from_str(string(&item["arguments"])).unwrap_or_default();
            Event::PutThroughRequested { call_id: string(&item["call_id"]).to_owned(), reason: string(&arguments["reason"]).trim().to_owned() }
        }));
        events.extend(used(OBJECT).map(|item| Event::CallerObjects { call_id: string(&item["call_id"]).to_owned() }));
        events.extend(used(END_CALL).map(|item| Event::EndCallRequested { call_id: string(&item["call_id"]).to_owned() }));
    }
    events
}

fn estimate_cost(usage: &Value) -> f64 {
    let tokens = |details: &Value, kind: &str| details[kind].as_f64().unwrap_or(0.0);
    let input = &usage["input_token_details"];
    let cached = &input["cached_tokens_details"];
    let output = &usage["output_token_details"];
    let (cached_text, cached_audio) = (tokens(cached, "text_tokens"), tokens(cached, "audio_tokens"));
    ((tokens(input, "text_tokens") - cached_text) * price::TEXT_INPUT
        + (tokens(input, "audio_tokens") - cached_audio) * price::AUDIO_INPUT
        + (cached_text + cached_audio) * price::CACHED_INPUT
        + tokens(output, "text_tokens") * price::TEXT_OUTPUT
        + tokens(output, "audio_tokens") * price::AUDIO_OUTPUT)
        / 1_000_000.0
}

fn reason_of(error: &Value) -> String {
    reason::service([string(&error["code"]), string(&error["type"])])
}

/// A missing member reads as an empty text.
fn string(value: &Value) -> &str {
    value.as_str().unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{Answering, Recital};

    fn parse(text: &str) -> Result<Incoming, Unreadable> {
        OpenAi { settings: String::new() }.understand(text)
    }

    /// Written down before there was another service, so that this one is still sent the same to the letter.
    #[test]
    fn the_messages_have_not_changed() {
        let words = |text: &str| Recital { text: text.into(), pcm: vec![1, 2, 3, 4] };
        let answering = Some(Answering { opening: words("您好，會錄音。"), not_available: words("抱歉") });
        let plan = Plan { instructions: "說明\n第二行".into(), topic: " 王先生  \n 訂位 ".into(), answering: None };
        let mut sent = vec![settings(&plan), settings(&Plan { answering, ..plan })];
        let call_id = || String::from("call_1");
        for command in [
            Command::Audio(vec![0, 1, 2, 255]),
            Command::Answer,
            Command::TakeSpeech,
            Command::Judge,
            Command::Cancel,
            Command::Guidance("不要說電話".into()),
            Command::Said("您好，會錄音。".into()),
            Command::Say("您好，會錄音。".into()),
            Command::Truncate { item: "item_1".into(), content_index: 0, played_ms: 250 },
            Command::ToolResult { call_id: call_id(), result: "ringing".into() },
            Command::Goodbye { call_id: call_id() },
            Command::Farewell { call_id: call_id() },
            Command::LastWords,
        ] {
            sent.extend(messages(command));
        }
        let expected: Vec<_> = include_str!("../tests/openai_messages.txt").lines().collect();
        assert_eq!(sent, expected);
    }

    #[test]
    fn problems_are_reported_without_the_texts_of_the_service() {
        let reason = |error: Value| match parse(&json!({"type": "error", "error": error}).to_string()) {
            Ok(Incoming::Events(events)) => events,
            other => panic!("{other:?}"),
        };
        let text = "Incorrect API key provided: sk-ab***yz";
        assert_eq!(reason(json!({"code": "invalid_api_key", "message": text})), [Event::Error("key_rejected".into())]);
        assert_eq!(reason(json!({"code": "insufficient_quota", "message": text})), [Event::Error("service: insufficient_quota".into())]);
        assert_eq!(reason(json!({"code": null, "type": "server_error", "message": text})), [Event::Error("service: server_error".into())]);
        assert_eq!(reason(json!({"code": "sk-Ab12", "type": text})), [Event::Error("service: unknown".into())]);
    }

    #[test]
    fn the_end_of_the_call_counts_only_in_a_completed_answer() {
        let done = |status: &str| {
            let message = json!({"type": "response.done", "response": {
                "status": status,
                "output": [{"type": "message"}, {"type": "function_call", "name": "end_call", "call_id": "c1"}],
                "usage": {
                    "input_token_details": {"text_tokens": 1000, "audio_tokens": 500,
                        "cached_tokens_details": {"text_tokens": 400, "audio_tokens": 100}},
                    "output_token_details": {"text_tokens": 50, "audio_tokens": 200},
                },
            }});
            match parse(&message.to_string()) {
                Ok(Incoming::Events(events)) => events,
                other => panic!("{other:?}"),
            }
        };
        let completed = done("completed");
        assert_eq!(completed[1], Event::EndCallRequested { call_id: "c1".into() });
        // 600 * 4 + 400 * 32 + 500 * 0.4 + 50 * 24 + 200 * 64 = 29400 millionths
        assert!(matches!(&completed[0], Event::ResponseDone { cost_usd, .. } if (cost_usd - 0.0294).abs() < 1e-9));
        assert_eq!(done("cancelled").len(), 1);
    }

    #[test]
    fn a_request_to_be_put_through_comes_with_its_reason() {
        let done = |arguments: &str| {
            let output = json!([{"type": "function_call", "name": "put_through", "call_id": "c", "arguments": arguments}]);
            parse(&json!({"type": "response.done", "response": {"status": "completed", "output": output}}).to_string()).unwrap()
        };
        let reason = |arguments: &str| match done(arguments) {
            Incoming::Events(events) => match &events[1] {
                Event::PutThroughRequested { reason, .. } => reason.clone(),
                other => panic!("{other:?}"),
            },
            other => panic!("{other:?}"),
        };
        assert_eq!(reason(r#"{"reason": " 家人住院 "}"#), "家人住院");
        assert_eq!((reason("{}").as_str(), reason("nonsense").as_str()), ("", ""));
        let silent = |text: &str| Recital { text: text.into(), pcm: Vec::new() };
        let has_tool = |plan: &Plan| settings(plan).contains(PUT_THROUGH);
        assert!(!has_tool(&Plan::default())); // only for calls that come in
        assert!(has_tool(&Plan { answering: Some(Answering { opening: silent("a"), not_available: silent("b") }), ..Plan::default() }));
    }
}
