//! Tells assistants that a call has begun, so that they can follow it without having been asked, or that it is over (MCP Events, SEP-3415, in the
//! form that ChatGPT uses). An assistant subscribes with an address of its maker and a secret; the phone proves that the
//! address belongs to whoever has subscribed, and signs what it sends (Standard Webhooks).
//!
//! An event says that there is a call, and with whom. What is said in it is only in `watch_call` and `read_call`.

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use serde_json::{Value, json};

use crate::assistants::{hmac_sha256, random_text, same, sha256};

const HOUR: u64 = 60 * 60_000;
/// Whoever has subscribed comes back before that; if not, nobody is interested any more.
const LONGEST_MS: u64 = 7 * 24 * HOUR;
pub const MOST_FOR_ONE: usize = 5;
pub const CALL_STARTED: &str = "call.started";
pub const CALL_ENDED: &str = "call.ended";

/// For `events/list`.
pub fn catalogue() -> Value {
    let text = |description: &str| json!({"type": "string", "description": description});
    json!([{
        "name": CALL_STARTED,
        "description": "The AI on the user's phone has just answered a call or is placing one. Subscribe when the user wants you to supervise the calls. \
            When it comes, follow the call at once with watch_call until it has ended, and step in with guide_call or end_call if the user has asked for that.",
        "delivery": ["webhook"],
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": false},
        "payloadSchema": {
            "type": "object",
            "properties": {
                "call": text("Which call, as in watch_call"),
                "direction": {"type": "string", "enum": ["incoming", "outgoing"]},
                "with": text("The saved name, or the last digits of the number. Only when the AI places the call; a caller has to have heard the opening before anything is told about them"),
            },
            "required": ["call", "direction"],
            "additionalProperties": false,
        },
    }, {
        "name": CALL_ENDED,
        "description": "A call that the AI on the user's phone has answered or placed is over, and its result is ready. Subscribe when the user wants to be \
            reminded of calls. When it comes, look at the call with read_call and tell the user what matters.",
        "delivery": ["webhook"],
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": false},
        "payloadSchema": {
            "type": "object",
            "properties": {
                "call_id": text("Which call, for read_call"),
                "direction": {"type": "string", "enum": ["incoming", "outgoing"]},
                "with": text("The saved name, or the last digits of the number"),
                "urgent": {"type": "boolean", "description": "The caller wanted the user at once and has not reached them"},
            },
            "required": ["call_id", "direction", "with", "urgent"],
            "additionalProperties": false,
        },
    }])
}

/// What has to be sent, and where. The caller sends it with `post::post`.
#[derive(Debug, Clone, PartialEq)]
pub struct Letter {
    pub url: String,
    pub headers: Vec<(&'static str, String)>,
    pub body: String,
}

/// A subscription that is not proven yet.
#[derive(Debug, PartialEq)]
pub struct Wish {
    pub id: String,
    event: &'static str,
    url: String,
    secret: String,
    ends: u64,
    challenge: String,
}

impl Wish {
    /// What is wrong with it, in words for the assistant, or the wish.
    pub fn read(assistant: &str, params: &Value, now: u64) -> Result<Wish, &'static str> {
        let delivery = &params["delivery"];
        let (url, secret) = (delivery["url"].as_str().unwrap_or_default(), delivery["secret"].as_str().unwrap_or_default());
        let Some(event) = named(params) else { return Err("There is no such event.") };
        if !params["arguments"].as_object().is_none_or(|given| given.is_empty()) {
            return Err("This event takes no arguments.");
        }
        if delivery["mode"] != "webhook" || !url.starts_with("https://") || url.len() > 2_000 {
            return Err("Only webhooks with an https address are possible.");
        }
        if !key(secret).is_some_and(|key| (24..=64).contains(&key.len())) {
            return Err("The secret has to be whsec_ and 24 to 64 bytes in base64.");
        }
        let wanted = params["ttlMs"].as_u64().unwrap_or(LONGEST_MS);
        Ok(Wish { id: id(assistant, url, event), event, url: url.into(), secret: secret.into(), ends: now + wanted.clamp(HOUR, LONGEST_MS), challenge: random_text(24) })
    }

    pub fn proof(&self, now: u64) -> Letter {
        letter(&self.id, &self.url, &self.secret, &format!("msg_{}", random_text(12)), &json!({"type": "verification", "challenge": self.challenge}), now)
    }

    /// Whether the other side has answered as only somebody can who has got the letter.
    pub fn is_proven(&self, status: u16, body: &[u8]) -> bool {
        let answer = serde_json::from_slice::<Value>(body).unwrap_or_default();
        (200..300).contains(&status) && same(answer["challenge"].as_str().unwrap_or_default().as_bytes(), self.challenge.as_bytes())
    }

    /// As it is kept with the assistant.
    pub fn stored(&self) -> Value {
        json!({"id": self.id, "event": self.event, "url": self.url, "secret": self.secret, "ends": self.ends})
    }

    /// For the assistant: until when it holds.
    pub fn granted(&self) -> Value {
        json!({"id": self.id, "refreshBefore": iso(self.ends), "cursor": null, "truncated": false})
    }
}

/// The event that an assistant means, if there is one with that name.
pub fn named(params: &Value) -> Option<&'static str> {
    [CALL_STARTED, CALL_ENDED].into_iter().find(|event| params["name"] == *event)
}

/// What a subscription is for. Until 0.43 there was only one event, and nothing was written down about that.
pub fn of(subscription: &Value) -> &str {
    subscription["event"].as_str().unwrap_or(CALL_STARTED)
}

/// The same for the same assistant, address and event, so that subscribing twice is subscribing once.
pub fn id(assistant: &str, url: &str, event: &str) -> String {
    format!("sub_{}", &URL_SAFE_NO_PAD.encode(sha256(format!("{assistant}\n{url}\n{event}").as_bytes()))[..22])
}

/// Where the news go, for the user to see.
pub fn host(subscription: &Value) -> &str {
    let rest = subscription["url"].as_str().unwrap_or_default().trim_start_matches("https://");
    rest.split('/').next().unwrap_or_default()
}

pub fn is_over(subscription: &Value, now: u64) -> bool {
    now >= subscription["ends"].as_u64().unwrap_or(0)
}

/// The news of a call for one subscription. `event` names this one, also when it is sent again, and `at` is when it has happened.
pub fn announce(subscription: &Value, event: &str, data: &Value, at: u64, now: u64) -> Letter {
    let field = |name: &str| subscription[name].as_str().unwrap_or_default();
    let body = json!({"eventId": event, "name": of(subscription), "timestamp": iso(at), "data": data, "cursor": null});
    letter(field("id"), field("url"), field("secret"), event, &body, now)
}

fn letter(subscription: &str, url: &str, secret: &str, message: &str, body: &Value, now: u64) -> Letter {
    let (body, seconds) = (body.to_string(), now / 1000);
    let signature = STANDARD.encode(hmac_sha256(&key(secret).unwrap_or_default(), format!("{message}.{seconds}.{body}").as_bytes()));
    Letter {
        url: url.into(),
        headers: vec![
            ("Content-Type", "application/json".into()),
            ("webhook-id", message.into()),
            ("webhook-timestamp", seconds.to_string()),
            ("webhook-signature", format!("v1,{signature}")),
            ("X-MCP-Subscription-Id", subscription.into()),
        ],
        body,
    }
}

fn key(secret: &str) -> Option<Vec<u8>> {
    STANDARD.decode(secret.strip_prefix("whsec_")?).ok()
}

/// Milliseconds since 1970 as UTC in ISO 8601.
fn iso(ms: u64) -> String {
    let (days, seconds) = ((ms / 86_400_000) as i64, ms / 1000 % 86_400);
    // Counted from the first of March, so that the day that is sometimes missing comes last.
    let shifted = days + 719_468;
    let (era, day_of_era) = (shifted.div_euclid(146_097), shifted.rem_euclid(146_097));
    let year_of_era = (day_of_era - day_of_era / 1_460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_from_march = (5 * day_of_year + 2) / 153;
    let (day, month) = (day_of_year - (153 * month_from_march + 2) / 5 + 1, (month_from_march + 2) % 12 + 1);
    let year = year_of_era + era * 400 + i64::from(month <= 2);
    format!("{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}Z", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SECRET: &str = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    fn params() -> Value {
        json!({"name": CALL_STARTED, "arguments": {}, "delivery": {"mode": "webhook", "url": "https://hooks.example.com/a", "secret": SECRET}, "cursor": null})
    }

    #[test]
    fn dates() {
        for (ms, text) in [(0, "1970-01-01T00:00:00Z"), (951_782_400_000, "2000-02-29T00:00:00Z"), (1_798_234_583_000, "2026-12-25T21:36:23Z"), (1_798_761_599_999, "2026-12-31T23:59:59Z")] {
            assert_eq!(iso(ms), text);
        }
    }

    #[test]
    fn signed_as_the_standard_says() {
        // The example of Standard Webhooks: key, id, time and body give this signature.
        let signature = STANDARD.encode(hmac_sha256(&key(SECRET).unwrap(), br#"msg_p5jXN8AQM9LWM0D4loKWxJek.1614265330.{"test": 2432232314}"#));
        assert_eq!(signature, "g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=");
        let letter = letter("sub_1", "https://x", SECRET, "msg_1", &json!({"a": 1}), 5_999);
        assert_eq!((letter.headers[1].1.as_str(), letter.headers[2].1.as_str(), letter.body.as_str()), ("msg_1", "5", r#"{"a":1}"#));
        assert_eq!(letter.headers[3].1, format!("v1,{}", STANDARD.encode(hmac_sha256(&key(SECRET).unwrap(), br#"msg_1.5.{"a":1}"#))));
    }

    #[test]
    fn only_who_gets_the_letter_can_prove_it() {
        let wish = Wish::read("a", &params(), 0).unwrap();
        let sent: Value = serde_json::from_str(&wish.proof(0).body).unwrap();
        let answer = json!({"challenge": sent["challenge"]}).to_string();
        assert!(wish.is_proven(200, answer.as_bytes()));
        for (status, body) in [(302, answer.as_str()), (200, "{}"), (200, r#"{"challenge": "x"}"#), (200, "")] {
            assert!(!wish.is_proven(status, body.as_bytes()));
        }
        assert_eq!(wish.granted()["refreshBefore"], iso(LONGEST_MS));
    }

    #[test]
    fn wishes_that_cannot_be_granted() {
        let with = |path: &str, value: Value| {
            let mut params = params();
            *params.pointer_mut(path).unwrap() = value;
            Wish::read("a", &params, 0).is_err()
        };
        assert!(with("/name", json!("other")) && with("/arguments", json!({"a": 1})) && with("/delivery/mode", json!("poll")));
        assert!(with("/delivery/url", json!("http://hooks.example.com/")) && with("/delivery/secret", json!("whsec_AAAA")) && with("/delivery/secret", json!("x")));
        let mut short = params();
        short["ttlMs"] = json!(1);
        assert_eq!(Wish::read("a", &short, 5).unwrap().ends, 5 + HOUR);
    }
}
