//! What the assistants of the user get to see: an MCP server that asks everybody to sign in first.
//!
//! The phone is the authority (OAuth 2.1 with PKCE). The page in the assistant's window shows a code, which the user types
//! into the phone. Typing instead of tapping "yes" matters: the address is public, so anyone can begin a sign-in, but only
//! the page that the user has in front of them shows the code that is accepted.
//!
//! Nothing in here opens a connection or a file. The caller hands over a request and the time, sends the answer, and stores
//! `Gate::stored` whenever `Gate::take_changed` says so.

use std::collections::HashMap;

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use serde_json::{Value, json};
use tokio_rustls::rustls::SupportedCipherSuite;
use tokio_rustls::rustls::crypto::ring::{self, cipher_suite::TLS13_AES_128_GCM_SHA256};

use crate::errands::{Asked, Errands, misfit_of_note};
use crate::events::{self, Letter, Wish};

const MINUTE: u64 = 60_000;
/// How long the phone accepts codes after the user has asked for it.
pub const WINDOW_MS: u64 = 10 * MINUTE;
const SIGN_IN_MS: u64 = 10 * MINUTE;
const GRANT_MS: u64 = MINUTE;
const ACCESS_MS: u64 = 60 * MINUTE;
/// An answer can get lost on its way to the assistant, which then asks again with the old token. Counted from the first
/// answer, and shorter once the new token has been seen.
const REPEAT_MS: u64 = 10 * MINUTE;
const REPEAT_WHEN_USED_MS: u64 = MINUTE;
const UNUSED_MS: u64 = 60 * 24 * 60 * MINUTE;
const MAX_SIGN_INS: usize = 20;
const MAX_WRONG_CODES: u32 = 5;
const MAX_ASSISTANTS: usize = 10;
const SCOPE: &str = "calls";

const MODERN: &str = "2026-07-28";
const LEGACY: [&str; 3] = ["2025-11-25", "2025-06-18", "2025-03-26"];
const META: &str = "io.modelcontextprotocol/";

/// The makers whose assistants may connect, with the addresses that they document. A code goes nowhere else, so nobody can
/// have one sent to a place of their own.
struct Maker {
    name: &'static str,
    host: &'static str,
    exact: &'static [&'static str],
    /// Followed by one plain word.
    prefix: Option<&'static str>,
}

const MAKERS: [Maker; 4] = [
    Maker { name: "Claude", host: "claude.ai", exact: &["https://claude.ai/api/mcp/auth_callback"], prefix: None },
    Maker {
        name: "ChatGPT",
        host: "chatgpt.com",
        exact: &["https://chatgpt.com/connector_platform_oauth_redirect"],
        prefix: Some("https://chatgpt.com/connector/oauth/"),
    },
    // It runs at Cursor. From cursor.com/oauth/mcp-client.json, 2026-12-28.
    Maker {
        name: "Grok Bot",
        host: "cursor.com",
        exact: &["https://www.cursor.com/agents/mcp/oauth/callback", "https://www.cursor.com/bot/mcp/oauth/callback"],
        prefix: None,
    },
    // The first is from muse.ai/oauth/client.json, 2026-12-28. The second is what it is said to register; it leads to the first.
    Maker {
        name: "Muse",
        host: "muse.ai",
        exact: &["https://muse.ai/api/hatch/oauth/callback", "https://agent.meta.ai/api/hatch/oauth/callback"],
        prefix: None,
    },
];

fn maker_of(redirect: &str) -> Option<&'static Maker> {
    MAKERS.iter().find(|maker| {
        maker.exact.contains(&redirect)
            || maker.prefix.and_then(|prefix| redirect.strip_prefix(prefix)).is_some_and(|rest| {
                (1..=80).contains(&rest.len()) && rest.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
            })
    })
}

pub struct Request<'a> {
    pub method: &'a str,
    /// Path and query.
    pub target: &'a str,
    pub headers: &'a [(String, String)],
    pub body: &'a [u8],
}

impl Request<'_> {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(key, _)| key.eq_ignore_ascii_case(name)).map(|(_, value)| value.as_str())
    }
}

#[derive(Debug, PartialEq)]
pub struct Answer {
    pub status: u16,
    pub headers: Vec<(&'static str, String)>,
    pub body: Vec<u8>,
}

impl Answer {
    fn new(status: u16) -> Self {
        Answer { status, headers: vec![("Cache-Control", "no-store".into())], body: Vec::new() }
    }

    fn json(status: u16, value: &Value) -> Self {
        Self::new(status).with("Content-Type", "application/json").body(value.to_string())
    }

    fn with(mut self, name: &'static str, value: impl Into<String>) -> Self {
        self.headers.push((name, value.into()));
        self
    }

    fn body(mut self, body: String) -> Self {
        self.body = body.into_bytes();
        self
    }
}

/// A tool that an assistant wants to use. The caller runs it and passes its result to `ToolCall::done`.
#[derive(Debug, PartialEq)]
pub struct ToolCall {
    /// The connection of the assistant, and what it is called.
    pub assistant: String,
    pub name: String,
    pub tool: String,
    pub arguments: Value,
    id: Value,
    modern: bool,
}

impl ToolCall {
    pub fn done(self, text: &str, is_error: bool) -> Answer {
        success(&self.id, json!({"content": [{"type": "text", "text": text}], "isError": is_error}), self.modern)
    }
}

/// An assistant that wants to be told when a call begins. Its address has to be proven first: the caller sends
/// `wish.proof` and passes the answer to `Gate::subscribe`.
#[derive(Debug, PartialEq)]
pub struct Subscribing {
    assistant: String,
    pub wish: Wish,
    id: Value,
    modern: bool,
}

#[derive(Debug, PartialEq)]
pub enum Outcome {
    Answer(Answer),
    Tool(ToolCall),
    Subscribe(Subscribing),
}

/// The answer to a request that has worked.
fn success(id: &Value, mut result: Value, modern: bool) -> Answer {
    if modern {
        result["resultType"] = "complete".into();
    }
    Answer::json(200, &json!({"jsonrpc": "2.0", "id": id, "result": result}))
}

/// Whoever is waiting for the user with the code that was typed.
#[derive(Debug, PartialEq)]
pub struct Candidate {
    pub sign_in: String,
    pub name: &'static str,
    pub host: &'static str,
}

#[derive(Debug, PartialEq)]
pub enum CodeProblem {
    Closed,
    Wrong,
    TooManyWrong,
}

struct SignIn {
    id: String,
    code: String,
    redirect: String,
    state: Option<String>,
    challenge: String,
    client: String,
    ends: u64,
    decision: Option<bool>,
}

/// A code that the assistant exchanges for tokens, once.
struct Grant {
    code: String,
    redirect: String,
    challenge: String,
    client: String,
    maker: &'static Maker,
    ends: u64,
}

pub struct Gate {
    /// `https://` and the public name, without a slash at the end.
    origin: String,
    /// The connected assistants: id, name, secret, generation, issued, used (is the current generation known to have
    /// arrived), since, seen. The secret makes the tokens, so nothing that opens anything is stored in the clear elsewhere.
    assistants: Vec<Value>,
    tools: Value,
    changed: bool,
    /// Connections that have ended because of a stolen token or for lack of use. They stay ended, whatever the file says.
    ended: Vec<String>,
    window: u64,
    wrong_codes: u32,
    sign_ins: Vec<SignIn>,
    grants: Vec<Grant>,
}

impl Gate {
    /// `stored` is what `stored` returned earlier, or empty. `tools` is the list as MCP wants it.
    pub fn new(origin: &str, stored: &str, tools: Value) -> Self {
        Gate {
            origin: origin.trim_end_matches('/').into(),
            assistants: read_list(stored),
            tools,
            changed: false,
            ended: Vec::new(),
            window: 0,
            wrong_codes: 0,
            sign_ins: Vec::new(),
            grants: Vec::new(),
        }
    }

    /// The address that the user gives to an assistant.
    pub fn address(&self) -> String {
        format!("{}/mcp", self.origin)
    }

    pub fn stored(&self) -> String {
        Value::Array(self.assistants.clone()).to_string()
    }

    /// Goes back to what `stored` returned earlier, except for connections that must not come back. Those are to be stored
    /// again as soon as anything happens.
    pub fn restore(&mut self, stored: &str) {
        self.assistants = read_list(stored);
        let before = self.assistants.len();
        self.assistants.retain(|a| !self.ended.iter().any(|id| a["id"] == id.as_str()));
        self.changed = self.assistants.len() != before;
    }

    fn end(&mut self, at: usize) {
        let gone = self.assistants.remove(at);
        self.ended.push(text(&gone["id"]));
        self.changed = true;
    }

    /// True once after every change that has to be stored.
    pub fn take_changed(&mut self) -> bool {
        std::mem::take(&mut self.changed)
    }

    /// For the screen: id, name, since and seen of every connected assistant, and every place where it wants to hear of calls,
    /// with whether the user has allowed that one.
    pub fn list(&self, now: u64) -> Value {
        let places = |a: &Value| -> Value {
            let all = a["events"].as_array().into_iter().flatten().filter(|one| !events::is_over(one, now));
            all.map(|one| json!({"id": one["id"], "event": events::of(one), "host": events::host(one), "allowed": one["allowed"] == true})).collect()
        };
        self.assistants.iter().map(|a| json!({"id": a["id"], "name": a["name"], "since": a["since"], "seen": a["seen"],
            "news": places(a)})).collect()
    }

    // ------------------------------------------------------------------------------------- news of calls

    /// The user chooses who hears of calls, one place at a time. Wanting it is not enough.
    pub fn choose(&mut self, subscription: &str, chosen: bool) {
        let all = self.assistants.iter_mut().filter_map(|a| a["events"].as_array_mut()).flatten();
        for one in all.filter(|one| one["id"] == subscription) {
            one["allowed"] = chosen.into();
            self.changed = true;
        }
    }

    /// The address has answered to the proof. Subscribing again with the same address only makes it last longer.
    fn subscribe(&mut self, asked: Subscribing, status: u16, body: &[u8], now: u64) -> Answer {
        let known = !events::is_over(self.subscription(&asked), now);
        let allowed = known && self.subscription(&asked)["allowed"] == true; // stays only with the same place
        let failed = |code: i32, message: &str, reason: &str| {
            Answer::json(200, &json!({"jsonrpc": "2.0", "id": asked.id, "error": {"code": code, "message": message, "data": {"reason": reason}}}))
        };
        let Some(at) = self.assistants.iter().position(|a| a["id"] == asked.assistant.as_str()) else { return Answer::new(401) };
        if !known && !asked.wish.is_proven(status, body) {
            return failed(-32015, "The callback has not answered as expected", if status == 0 { "unreachable" } else { "challenge_failed" });
        }
        let mut all = self.assistants[at]["events"].as_array().cloned().unwrap_or_default();
        all.retain(|one| one["id"] != asked.wish.id.as_str() && !events::is_over(one, now));
        if all.len() >= events::MOST_FOR_ONE {
            return failed(-32602, "There are too many subscriptions", "limit");
        }
        let mut stored = asked.wish.stored();
        stored["allowed"] = allowed.into();
        all.push(stored);
        self.assistants[at]["events"] = all.into();
        self.changed = true;
        success(&asked.id, asked.wish.granted(), asked.modern)
    }

    /// What is kept for this address already, or null.
    fn subscription(&self, asked: &Subscribing) -> &Value {
        let own = self.assistants.iter().find(|a| a["id"] == asked.assistant.as_str());
        own.and_then(|a| a["events"].as_array()?.iter().find(|one| one["id"] == asked.wish.id.as_str())).unwrap_or(&Value::Null)
    }

    /// Ends one subscription, because the assistant wants that or its address is gone for good.
    fn unsubscribe(&mut self, subscription: &str) {
        for assistant in &mut self.assistants {
            if let Some(all) = assistant["events"].as_array_mut() {
                let before = all.len();
                all.retain(|one| one["id"] != subscription);
                self.changed |= all.len() != before;
            }
        }
    }

    /// The letters for everybody who hears of this about a call, or only for one subscription that has to be tried again.
    /// `kind` is one of the events in `events::catalogue`, `event` this very one.
    fn announce(&self, kind: &str, event: &str, data: &Value, only: Option<&str>, at: u64, now: u64) -> Vec<(String, Letter)> {
        let listening = self.assistants.iter().filter_map(|a| a["events"].as_array()).flatten();
        listening
            .filter(|one| events::of(one) == kind && one["allowed"] == true && !events::is_over(one, now) && only.is_none_or(|only| one["id"] == only))
            .map(|one| (text(&one["id"]), events::announce(one, event, data, at, now)))
            .collect()
    }

    fn is_connected(&self, id: &str) -> bool {
        self.assistants.iter().any(|a| a["id"] == id)
    }

    pub fn disconnect(&mut self, id: &str) {
        self.assistants.retain(|a| a["id"] != id);
        self.changed = true;
    }

    /// The user wants to connect an assistant. Only from now on, and not for long, are codes shown and accepted.
    pub fn open_window(&mut self, now: u64) {
        self.window = now + WINDOW_MS;
        self.wrong_codes = 0;
    }

    /// Nothing more can be entered. What the user has allowed already stays, because the page of the assistant only comes
    /// for the answer some seconds later.
    pub fn close_window(&mut self) {
        self.window = 0;
        self.sign_ins.retain(|s| s.decision.is_some());
    }

    /// Everything that is under way is over, also what has been allowed and not yet collected.
    pub fn abort_sign_ins(&mut self) {
        self.window = 0;
        self.sign_ins.clear();
        self.grants.clear();
    }

    /// Which sign-in shows this code. Nothing is allowed yet; `decide` does that after the fingerprint.
    pub fn enter_code(&mut self, code: &str, now: u64) -> Result<Candidate, CodeProblem> {
        if now >= self.window {
            return Err(CodeProblem::Closed);
        }
        let typed: String = code.chars().filter(char::is_ascii_digit).collect();
        let mut fitting = self.sign_ins.iter().filter(|s| now < s.ends && s.decision.is_none() && same(s.code.as_bytes(), typed.as_bytes()));
        let only = fitting.next().filter(|_| fitting.next().is_none()); // codes are made unique, see `authorize`
        if let Some((sign_in, maker)) = only.and_then(|s| Some((s, maker_of(&s.redirect)?))) {
            return Ok(Candidate { sign_in: sign_in.id.clone(), name: maker.name, host: maker.host });
        }
        self.wrong_codes += 1;
        if self.wrong_codes >= MAX_WRONG_CODES {
            self.close_window();
            return Err(CodeProblem::TooManyWrong);
        }
        Err(CodeProblem::Wrong)
    }

    /// What the user has decided about the sign-in. False when it is over already.
    pub fn decide(&mut self, sign_in: &str, allow: bool, now: u64) -> bool {
        match self.sign_ins.iter_mut().find(|s| s.id == sign_in && now < s.ends && s.decision.is_none()) {
            Some(found) => {
                found.decision = Some(allow);
                self.window = 0;
                true
            }
            None => false,
        }
    }

    pub fn handle(&mut self, request: &Request, now: u64) -> Outcome {
        self.sign_ins.retain(|s| now < s.ends);
        self.grants.retain(|g| now < g.ends);
        let (path, query) = request.target.split_once('?').unwrap_or((request.target, ""));
        // The assistants call from their servers and name no origin. A page in a browser would, except for plain navigation.
        if request.method == "POST" && request.header("Origin").is_some() {
            return Outcome::Answer(Answer::new(403));
        }
        Outcome::Answer(match (request.method, path) {
            ("GET", "/.well-known/oauth-protected-resource" | "/.well-known/oauth-protected-resource/mcp") => Answer::json(200, &json!({
                "resource": self.address(),
                "authorization_servers": [self.origin],
                "scopes_supported": [SCOPE],
                "bearer_methods_supported": ["header"],
            })),
            ("GET", "/.well-known/oauth-authorization-server") => Answer::json(200, &json!({
                "issuer": self.origin,
                "authorization_endpoint": format!("{}/authorize", self.origin),
                "token_endpoint": format!("{}/token", self.origin),
                "registration_endpoint": format!("{}/register", self.origin),
                "response_types_supported": ["code"],
                "grant_types_supported": ["authorization_code", "refresh_token"],
                "code_challenge_methods_supported": ["S256"],
                "token_endpoint_auth_methods_supported": ["none"],
                "scopes_supported": [SCOPE],
                "authorization_response_iss_parameter_supported": true,
            })),
            ("POST", "/register") => register(request.body),
            ("GET", "/authorize") => self.authorize(query, now),
            ("GET", _) if path.starts_with("/sign-in/") => self.sign_in_page(&path["/sign-in/".len()..], now),
            ("POST", "/token") => self.token(request.body, now),
            ("POST", "/mcp") => return self.mcp(request, now),
            (_, "/mcp") => Answer::new(405).with("Allow", "POST"),
            _ => Answer::new(404),
        })
    }

    // ------------------------------------------------------------------------------------------- signing in

    fn authorize(&mut self, query: &str, now: u64) -> Answer {
        let fields = form(query);
        let field = |name: &str| fields.iter().find(|(key, _)| key == name).map(|(_, value)| value.as_str());
        let redirect = field("redirect_uri").unwrap_or_default();
        let client = field("client_id").unwrap_or_default();
        // Until these two fit together, nobody is sent anywhere.
        if maker_of(redirect).is_none() || !registered(client).is_some_and(|all| all.iter().any(|r| r == redirect)) {
            return page(400, "無法連接", "這個助理或它的回傳網址不在允許的清單中。", None);
        }
        let state = field("state").map(str::to_owned);
        if state.as_ref().is_some_and(|s| s.len() > 4096) {
            return page(400, "無法連接", "要求的內容過長。", None);
        }
        let challenge = field("code_challenge").unwrap_or_default();
        let error = if field("response_type") != Some("code") {
            Some("unsupported_response_type")
        } else if field("code_challenge_method") != Some("S256") || challenge.len() != 43 {
            Some("invalid_request")
        } else if field("resource").is_some_and(|r| !self.is_us(r)) {
            Some("invalid_target")
        } else {
            None
        };
        if let Some(error) = error {
            return self.back(redirect, &[("error", error)], state.as_deref());
        }
        if self.sign_ins.len() >= MAX_SIGN_INS {
            self.sign_ins.remove(0); // anyone can begin one, so old ones have to make room
        }
        let mut code = random_code();
        while self.sign_ins.iter().any(|s| s.code == code) {
            code = random_code();
        }
        let sign_in = SignIn {
            id: random_text(16),
            code,
            redirect: redirect.into(),
            state,
            challenge: challenge.into(),
            client: client.into(),
            ends: now + SIGN_IN_MS,
            decision: None,
        };
        let target = format!("{}/sign-in/{}", self.origin, sign_in.id);
        self.sign_ins.push(sign_in);
        Answer::new(302).with("Location", target)
    }

    /// The page asks for itself again every few seconds until the user has decided.
    fn sign_in_page(&mut self, id: &str, now: u64) -> Answer {
        let Some(at) = self.sign_ins.iter().position(|s| same(s.id.as_bytes(), id.as_bytes())) else {
            return page(404, "連接已失效", "請回到助理，重新連接一次。", None);
        };
        match self.sign_ins[at].decision {
            None if now >= self.window => {
                page(200, "請先在手機上準備", "開啟「AI電話」的「個人助理」，按「連接助理」。這個頁面會自動更新並顯示代碼。", Some(None))
            }
            None => page(200, "請在手機上輸入代碼", "在「AI電話」的「連接助理」輸入下方代碼，再以指紋核准。", Some(Some(&self.sign_ins[at].code))),
            Some(false) => {
                let sign_in = self.sign_ins.remove(at);
                self.back(&sign_in.redirect, &[("error", "access_denied")], sign_in.state.as_deref())
            }
            Some(true) => {
                let sign_in = self.sign_ins.remove(at);
                let Some(maker) = maker_of(&sign_in.redirect) else { return Answer::new(404) };
                let code = random_text(32);
                let answer = self.back(&sign_in.redirect, &[("code", &code)], sign_in.state.as_deref());
                self.grants.push(Grant {
                    code,
                    redirect: sign_in.redirect,
                    challenge: sign_in.challenge,
                    client: sign_in.client,
                    maker,
                    ends: now + GRANT_MS,
                });
                answer
            }
        }
    }

    /// Sends the browser back to the assistant. `iss` tells it who has answered.
    fn back(&self, redirect: &str, fields: &[(&str, &str)], state: Option<&str>) -> Answer {
        let mut target = String::from(redirect);
        let all = fields.iter().copied().chain(state.map(|s| ("state", s))).chain([("iss", self.origin.as_str())]);
        for (i, (key, value)) in all.enumerate() {
            target.push(if i == 0 { '?' } else { '&' });
            target.push_str(key);
            target.push('=');
            target.push_str(&escape_query(value));
        }
        Answer::new(302).with("Location", target).with("Referrer-Policy", "no-referrer")
    }

    fn is_us(&self, resource: &str) -> bool {
        let resource = resource.trim_end_matches('/');
        resource == self.address() || resource == self.origin
    }

    fn token(&mut self, body: &[u8], now: u64) -> Answer {
        let fields = form(std::str::from_utf8(body).unwrap_or_default());
        let given = |name: &str| fields.iter().find(|(key, _)| key == name).map(|(_, value)| value.as_str());
        let field = |name: &str| given(name).unwrap_or_default();
        let refused = |error: &str| Answer::json(400, &json!({"error": error}));
        if !field("resource").is_empty() && !self.is_us(field("resource")) {
            return refused("invalid_target");
        }
        match field("grant_type") {
            "authorization_code" => {
                // Taken out before anything is compared: a code is good for one attempt.
                let Some(at) = self.grants.iter().position(|g| same(g.code.as_bytes(), field("code").as_bytes())) else {
                    return refused("invalid_grant");
                };
                let grant = self.grants.remove(at);
                let verifier = field("code_verifier");
                let proof = URL_SAFE_NO_PAD.encode(sha256(verifier.as_bytes()));
                // OAuth 2.1 does not ask for the address a second time, but one that is given has to be the same.
                let fits = given("redirect_uri").is_none_or(|r| r == grant.redirect) && grant.client == field("client_id");
                if !fits || !is_verifier(verifier) || !same(proof.as_bytes(), grant.challenge.as_bytes()) {
                    return refused("invalid_grant");
                }
                if self.assistants.len() >= MAX_ASSISTANTS {
                    return refused("access_denied");
                }
                let id = random_text(9);
                self.assistants.push(json!({"id": id, "name": grant.maker.name, "client": grant.client, "secret": random_text(32), "generation": 1,
                    "issued": now, "used": false, "since": now, "seen": now}));
                self.changed = true;
                self.tokens(self.assistants.len() - 1, now)
            }
            "refresh_token" => self.refresh(field("refresh_token"), given("client_id"), now),
            _ => refused("unsupported_grant_type"),
        }
    }

    /// Every refresh starts a new generation. For a short time the one before gets the same answer again, because the first
    /// may not have arrived; after that, whoever still has it has stolen it, or was robbed of the new ones.
    fn refresh(&mut self, token: &str, client: Option<&str>, now: u64) -> Answer {
        let refused = || Answer::json(400, &json!({"error": "invalid_grant"}));
        let Some((at, generation, _)) = self.known("r", token) else { return refused() };
        let assistant = &mut self.assistants[at];
        if client.is_some_and(|client| assistant["client"] != client) {
            return refused();
        }
        let current = assistant["generation"].as_u64().unwrap_or(0);
        let age = now.saturating_sub(assistant["issued"].as_u64().unwrap_or(0));
        let repeat = if assistant["used"] == true { REPEAT_WHEN_USED_MS } else { REPEAT_MS };
        if now.saturating_sub(assistant["seen"].as_u64().unwrap_or(0)) > UNUSED_MS {
            self.end(at);
            return refused();
        }
        if generation == current {
            assistant["generation"] = (current + 1).into();
            assistant["issued"] = now.into();
            assistant["used"] = false.into();
            assistant["seen"] = now.into();
            self.changed = true;
        } else if generation + 1 != current || age > repeat {
            self.end(at);
            return refused();
        }
        self.tokens(at, now)
    }

    /// The same for the same generation, however often it is asked for.
    fn tokens(&self, at: usize, now: u64) -> Answer {
        let assistant = &self.assistants[at];
        let generation = assistant["generation"].as_u64().unwrap_or(0);
        let ends = assistant["issued"].as_u64().unwrap_or(0) + ACCESS_MS;
        Answer::json(200, &json!({
            "access_token": token(assistant, "a", generation, ends),
            "token_type": "Bearer",
            "expires_in": ends.saturating_sub(now) / 1000,
            "refresh_token": token(assistant, "r", generation, 0),
            "scope": SCOPE,
        }))
    }

    /// Which assistant a token was made for, with its generation and its end. The token itself is proven to be ours.
    fn known(&self, kind: &str, text: &str) -> Option<(usize, u64, u64)> {
        let mut parts = text.split('.');
        let (first, id, generation, ends) = (parts.next()?, parts.next()?, parts.next()?, parts.next()?);
        let (generation, ends) = (generation.parse().ok()?, ends.parse().ok()?);
        let at = self.assistants.iter().position(|a| a["id"] == id)?;
        (first == kind && same(token(&self.assistants[at], kind, generation, ends).as_bytes(), text.as_bytes())).then_some((at, generation, ends))
    }

    // ------------------------------------------------------------------------------------------------- MCP

    fn mcp(&mut self, request: &Request, now: u64) -> Outcome {
        let bearer = request.header("Authorization").and_then(|h| h.split_once(' ')).filter(|(scheme, _)| scheme.eq_ignore_ascii_case("bearer"));
        let allowed = bearer.and_then(|(_, text)| self.known("a", text.trim())).filter(|&(at, generation, ends)| {
            let assistant = &self.assistants[at];
            let current = assistant["generation"].as_u64().unwrap_or(0);
            let fresh = now.saturating_sub(assistant["issued"].as_u64().unwrap_or(0)) < REPEAT_WHEN_USED_MS;
            now < ends && (generation == current || (generation + 1 == current && fresh))
        });
        let Some((at, generation, _)) = allowed else {
            let problem = if bearer.is_some() { ", error=\"invalid_token\"" } else { "" };
            let hint = format!("Bearer resource_metadata=\"{}/.well-known/oauth-protected-resource/mcp\", scope=\"{SCOPE}\"{problem}", self.origin);
            return Outcome::Answer(Answer::new(401).with("WWW-Authenticate", hint));
        };
        let assistant = &mut self.assistants[at];
        if generation == assistant["generation"].as_u64().unwrap_or(0) && assistant["used"] != true {
            assistant["used"] = true.into();
            self.changed = true;
        }
        if now.saturating_sub(assistant["seen"].as_u64().unwrap_or(0)) > 10 * MINUTE {
            assistant["seen"] = now.into();
            self.changed = true;
        }
        let (id, name) = (text(&assistant["id"]), text(&assistant["name"]));
        self.message(request, id, name, now)
    }

    fn message(&mut self, request: &Request, assistant: String, name: String, now: u64) -> Outcome {
        let error = |status, id: &Value, code: i32, message: &str| {
            Outcome::Answer(Answer::json(status, &json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}})))
        };
        let Ok(message) = serde_json::from_slice::<Value>(request.body) else {
            return error(400, &Value::Null, -32700, "Parse error");
        };
        let id = message.get("id"); // none for a notification, which is something else than null
        let id_fits = id.is_none_or(|id| id.is_string() || id.is_i64() || id.is_u64());
        let (Some(method), true, true) = (message["method"].as_str(), message["jsonrpc"] == "2.0", id_fits) else {
            return error(400, &Value::Null, -32600, "Invalid request");
        };
        let is_notification = id.is_none();
        let id = id.unwrap_or(&Value::Null);
        let params = &message["params"];
        let wanted = params["_meta"][format!("{META}protocolVersion")].as_str();
        let header = request.header("MCP-Protocol-Version");
        for version in [wanted, header].into_iter().flatten() {
            if version != MODERN && (wanted.is_some() || !LEGACY.contains(&version)) {
                return Outcome::Answer(Answer::json(400, &json!({"jsonrpc": "2.0", "id": id, "error": {"code": -32022,
                    "message": "Unsupported protocol version", "data": {"supported": versions(), "requested": version}}})));
            }
        }
        let modern = wanted.is_some() || header == Some(MODERN);
        if modern {
            let named = if method == "tools/call" { params["name"].as_str() } else { None };
            let fits = header == wanted
                && request.header("Mcp-Method") == Some(method)
                && named.is_none_or(|name| request.header("Mcp-Name").is_some_and(|h| plain(h) == name));
            if !fits {
                return error(400, id, -32020, "Header mismatch");
            }
            if !is_notification && !params["_meta"][format!("{META}clientCapabilities")].is_object() {
                return error(400, id, -32602, "Client capabilities are missing");
            }
        }
        if is_notification {
            return Outcome::Answer(Answer::new(202));
        }
        let info = json!({"name": "ai-phone", "title": "AI電話", "version": "1.0.0"});
        let result = match method {
            "initialize" => {
                let asked = params["protocolVersion"].as_str().unwrap_or_default();
                let version = LEGACY.iter().find(|v| **v == asked).unwrap_or(&LEGACY[0]);
                json!({"protocolVersion": version, "capabilities": {"tools": {}, "events": {}}, "serverInfo": info})
            }
            "server/discover" => json!({"supportedVersions": versions(), "capabilities": {"tools": {}, "events": {}},
                "_meta": {format!("{META}serverInfo"): info}, "ttlMs": 0, "cacheScope": "private"}),
            "ping" => json!({}),
            "tools/list" if modern => json!({"tools": self.tools, "ttlMs": 0, "cacheScope": "private"}),
            "tools/list" => json!({"tools": self.tools}),
            "events/list" => json!({"events": events::catalogue()}),
            "events/subscribe" => match Wish::read(&assistant, params, now) {
                Ok(wish) => return Outcome::Subscribe(Subscribing { assistant, wish, id: id.clone(), modern }),
                Err(problem) => return error(200, id, -32602, problem),
            },
            "events/unsubscribe" => {
                let event = events::named(params).unwrap_or(events::CALL_STARTED);
                self.unsubscribe(&events::id(&assistant, params["delivery"]["url"].as_str().unwrap_or_default(), event));
                json!({})
            }
            "tools/call" => {
                let tool = params["name"].as_str().unwrap_or_default();
                if !self.tools.as_array().is_some_and(|all| all.iter().any(|t| t["name"] == tool)) {
                    return error(200, id, -32602, "Unknown tool");
                }
                let arguments = params.get("arguments").cloned().unwrap_or(json!({}));
                let call = ToolCall { assistant, name, tool: tool.into(), arguments, id: id.clone(), modern };
                let schema = self.tools.as_array().into_iter().flatten().find(|t| t["name"] == tool).map_or(&Value::Null, |t| &t["inputSchema"]);
                if let Some(problem) = misfit(schema, &call.arguments) {
                    return Outcome::Answer(call.done(&problem, true));
                }
                return Outcome::Tool(call);
            }
            _ => return error(if modern { 404 } else { 200 }, id, -32601, "Method not found"),
        };
        Outcome::Answer(success(id, result, modern))
    }
}

/// What is wrong with the arguments, going by as much of JSON Schema as the tools of this app use.
fn misfit(schema: &Value, arguments: &Value) -> Option<String> {
    let Some(given) = arguments.as_object() else { return Some("The arguments have to be an object.".into()) };
    let properties = schema["properties"].as_object();
    for (name, value) in given {
        match properties.and_then(|all| all.get(name)) {
            None if schema["additionalProperties"] == false => return Some("There is an argument that this tool does not have.".into()),
            Some(property) if property["type"] == "string" && !value.is_string() => return Some(format!("{name} has to be a text.")),
            Some(property) if property["enum"].as_array().is_some_and(|all| !all.contains(value)) => {
                return Some(format!("{name} has to be one of {}.", property["enum"]));
            }
            _ => {}
        }
    }
    let missing = schema["required"].as_array().into_iter().flatten().filter_map(Value::as_str).find(|name| !given.contains_key(*name));
    missing.map(|name| format!("{name} is missing."))
}

/// Nothing is remembered about a client: its id says all there is, and it can only name addresses of known makers. Others in
/// its list are left out, because Grok Bot also names addresses on a computer, where anything could answer.
fn register(body: &[u8]) -> Answer {
    let asked = serde_json::from_slice::<Value>(body).unwrap_or(Value::Null);
    let asked: Vec<&str> = asked["redirect_uris"].as_array().into_iter().flatten().filter_map(Value::as_str).take(10).collect();
    let redirects: Vec<&str> = asked.iter().copied().filter(|r| maker_of(r).is_some()).take(4).collect();
    if redirects.is_empty() {
        // Also for our own log: whether an assistant uses another address by now.
        let places = asked.iter().map(|r| place_of(r)).collect::<Vec<_>>().join(", ");
        let problem = format!("None of these belongs to an assistant that may connect: {places}");
        return Answer::json(400, &json!({"error": "invalid_redirect_uri", "error_description": problem}));
    }
    let id = format!("c.{}", URL_SAFE_NO_PAD.encode(json!(redirects).to_string()));
    Answer::json(201, &json!({
        "client_id": id,
        "redirect_uris": redirects,
        "grant_types": ["authorization_code", "refresh_token"],
        "response_types": ["code"],
        "token_endpoint_auth_method": "none",
        "scope": SCOPE,
    }))
}

/// Scheme and host of an address, without anything else that somebody may have put into it.
fn place_of(address: &str) -> String {
    let end = address.find("://").map_or(0, |at| at + 3);
    let end = address[end..].find(['/', '?', '#']).map_or(address.len(), |at| end + at);
    address[..end].chars().filter(|c| c.is_ascii_alphanumeric() || ".:-/".contains(*c)).take(80).collect()
}

fn registered(client: &str) -> Option<Vec<String>> {
    let list = URL_SAFE_NO_PAD.decode(client.strip_prefix("c.")?).ok()?;
    serde_json::from_slice(&list).ok()
}

fn read_list(stored: &str) -> Vec<Value> {
    serde_json::from_str::<Value>(stored).ok().and_then(|v| v.as_array().cloned()).unwrap_or_default()
}

/// `r` tokens carry no end; how long they are good for is decided when they come back.
fn token(assistant: &Value, kind: &str, generation: u64, ends: u64) -> String {
    let content = format!("{kind}.{}.{generation}.{ends}", assistant["id"].as_str().unwrap_or_default());
    let secret = assistant["secret"].as_str().unwrap_or_default();
    format!("{content}.{}", URL_SAFE_NO_PAD.encode(hmac_sha256(secret.as_bytes(), content.as_bytes())))
}

fn versions() -> Vec<&'static str> {
    std::iter::once(MODERN).chain(LEGACY).collect()
}

fn text(value: &Value) -> String {
    value.as_str().unwrap_or_default().into()
}

/// Undoes the encoding that the protocol prescribes for names outside ASCII.
fn plain(header: &str) -> String {
    let encoded = header.strip_prefix("=?base64?").and_then(|rest| rest.strip_suffix("?="));
    let decoded = encoded.and_then(|e| STANDARD.decode(e).ok()).and_then(|b| String::from_utf8(b).ok());
    decoded.unwrap_or_else(|| header.into())
}

// ------------------------------------------------------------------------------------------------- for Java

/// The gate as the app uses it: everything is one command and one answer, both JSON. An answer has `store` when the
/// connected assistants have changed; its text has to be kept for the next `Desk::new`. If that fails, the next command has
/// to be "not stored", which takes the change back: memory and file must never differ, or somebody who was removed would be
/// back after a restart.
pub struct Desk {
    gate: Gate,
    /// What the file holds.
    kept: String,
    /// What was handed out to be written into it last, with the ticket of a tool that began at the same time.
    handed_out: Option<(String, Option<i64>)>,
    /// Tools that the app is still running, by the ticket of the request.
    running: HashMap<i64, ToolCall>,
    /// Subscriptions whose address is being proven, in the same way.
    proving: HashMap<i64, Subscribing>,
    /// Calls that the assistants have asked for.
    errands: Errands,
}

impl Desk {
    pub fn new(origin: &str, stored: &str, tools: &str) -> Self {
        let gate = Gate::new(origin, stored, serde_json::from_str(tools).unwrap_or(json!([])));
        Desk { kept: gate.stored(), gate, handed_out: None, running: HashMap::new(), proving: HashMap::new(), errands: Errands::default() }
    }

    pub fn command(&mut self, command: &[u8]) -> String {
        let command = serde_json::from_slice::<Value>(command).unwrap_or(Value::Null);
        if let Some((text, tool)) = self.handed_out.take() {
            if command["do"] == "not stored" {
                self.gate.restore(&self.kept);
                if let Some(ticket) = tool {
                    self.running.remove(&ticket); // the app has not heard of it
                }
                return json!({}).to_string();
            }
            self.kept = text;
        }
        let mut answer = self.carry_out(&command);
        if self.gate.take_changed() {
            let text = self.gate.stored();
            answer["store"] = text.as_str().into();
            self.handed_out = Some((text, answer.get("tool").and(command["request"]["ticket"].as_i64())));
        }
        answer.to_string()
    }

    fn carry_out(&mut self, command: &Value) -> Value {
        let now = command["now"].as_u64().unwrap_or(0);
        let field = |name: &str| command[name].as_str().unwrap_or_default();
        self.errands.tidy(now, |assistant| self.gate.is_connected(assistant));
        match field("do") {
            "request" => self.request(&command["request"], now),
            "tool done" => match self.running.remove(&command["ticket"].as_i64().unwrap_or(0)) {
                // The user may have removed the assistant while the tool was looking things up.
                Some(call) if !self.gate.is_connected(&call.assistant) => json!({"answer": wire(Answer::new(401))}),
                Some(call) => json!({"answer": wire(call.done(field("text"), command["error"] == true))}),
                None => json!({"answer": wire(Answer::new(500))}),
            },
            "overview" => json!({"address": self.gate.address(), "assistants": self.gate.list(now)}),
            "proven" => match self.proving.remove(&command["ticket"].as_i64().unwrap_or(0)) {
                Some(asked) => {
                    let body = STANDARD.decode(field("body")).unwrap_or_default();
                    json!({"answer": wire(self.gate.subscribe(asked, command["status"].as_u64().unwrap_or(0) as u16, &body, now))})
                }
                None => json!({"answer": wire(Answer::new(500))}),
            },
            "choose" => {
                self.gate.choose(field("id"), command["chosen"] == true);
                json!({})
            }
            "announce" => {
                let at = command["at"].as_u64().unwrap_or(now);
                let letters = self.gate.announce(field("kind"), field("event"), &command["data"], command["only"].as_str(), at, now);
                let letters: Vec<_> = letters.into_iter().map(|(id, letter)| json!({"subscription": id, "letter": sealed(letter)})).collect();
                json!({"letters": letters})
            }
            "unsubscribe" => {
                self.gate.unsubscribe(field("id"));
                json!({})
            }
            "open window" => {
                self.gate.open_window(now);
                json!({})
            }
            "close window" => {
                self.gate.close_window();
                json!({})
            }
            "enter code" => match self.gate.enter_code(field("code"), now) {
                Ok(found) => json!({"sign_in": found.sign_in, "name": found.name, "host": found.host}),
                Err(CodeProblem::Closed) => json!({"problem": "closed"}),
                Err(CodeProblem::Wrong) => json!({"problem": "wrong"}),
                Err(CodeProblem::TooManyWrong) => json!({"problem": "too many"}),
            },
            "abort sign-ins" => {
                self.gate.abort_sign_ins();
                json!({})
            }
            "decide" => json!({"done": self.gate.decide(field("sign_in"), command["allow"] == true, now)}),
            "disconnect" => {
                self.gate.disconnect(field("id"));
                json!({})
            }
            "ask" => {
                let asked = Asked { kind: field("kind"), assistant: field("assistant"), by: field("by"), person: field("person"), number: field("number"), task: field("task") };
                if !self.gate.is_connected(asked.assistant) {
                    return json!({"refused": "This connection has ended."}); // while its question was being looked at
                }
                match self.errands.ask(&asked, now) {
                    Ok(id) => json!({"id": id}),
                    Err(why) => json!({"refused": why}),
                }
            }
            "check note" if !self.gate.is_connected(field("assistant")) => json!({"refused": "This connection has ended."}),
            "check note" => json!({"refused": misfit_of_note(field("note")).unwrap_or_default()}),
            "waiting" => json!({"errands": self.errands.waiting(now)}),
            "approve" => json!({"errand": self.errands.approve(field("id"), now)}),
            "give back" => {
                self.errands.give_back(field("id"));
                json!({})
            }
            "deny" => {
                self.errands.deny(field("id"), now);
                json!({})
            }
            "withdraw" => {
                self.errands.withdraw();
                json!({})
            }
            "settle" => {
                self.errands.settle(field("id"), field("outcome"), command["call"].as_u64().unwrap_or(0));
                json!({})
            }
            "look" => self.errands.look(field("assistant"), field("id"), now),
            _ => json!({"problem": "unknown command"}),
        }
    }

    /// A request as the tunnel hands it over, see `carrier.go`. Its answer, or the tool that the app has to run first.
    fn request(&mut self, request: &Value, now: u64) -> Value {
        let text = |value: &Value| value.as_str().unwrap_or_default().to_owned();
        let headers: Vec<_> = request["headers"].as_array().into_iter().flatten().map(|pair| (text(&pair[0]), text(&pair[1]))).collect();
        let Ok(body) = STANDARD.decode(request["body"].as_str().unwrap_or_default()) else {
            return json!({"answer": wire(Answer::new(400))});
        };
        let (method, target) = (text(&request["method"]), text(&request["target"]));
        match self.gate.handle(&Request { method: &method, target: &target, headers: &headers, body: &body }, now) {
            Outcome::Answer(answer) => json!({"answer": wire(answer)}),
            Outcome::Tool(call) => {
                let tool = json!({"assistant": call.assistant, "name": call.name, "tool": call.tool, "arguments": call.arguments});
                self.running.insert(request["ticket"].as_i64().unwrap_or(0), call);
                json!({"tool": tool})
            }
            Outcome::Subscribe(asked) if !events::is_over(self.gate.subscription(&asked), now) => {
                json!({"answer": wire(self.gate.subscribe(asked, 0, &[], now))}) // proven before
            }
            Outcome::Subscribe(asked) => {
                let letter = sealed(asked.wish.proof(now));
                self.proving.insert(request["ticket"].as_i64().unwrap_or(0), asked);
                json!({"prove": letter})
            }
        }
    }
}

fn sealed(letter: Letter) -> Value {
    json!({"url": letter.url, "headers": letter.headers, "body": letter.body})
}

fn wire(answer: Answer) -> Value {
    json!({"status": answer.status, "headers": answer.headers, "body": STANDARD.encode(answer.body)})
}

// ------------------------------------------------------------------------------------------------ the page

/// `code`: none for a page that is final, otherwise it asks again by itself and shows the code if there is one.
fn page(status: u16, title: &str, explanation: &str, code: Option<Option<&str>>) -> Answer {
    let again = if code.is_some() { "<meta http-equiv=\"refresh\" content=\"3\">" } else { "" };
    let code = code.flatten().map(|c| format!("<p class=\"code\">{} {}</p>", &c[..3], &c[3..])).unwrap_or_default();
    let html = format!(
        "<!doctype html><html lang=\"zh-Hant\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">{again}\
         <title>{title}</title><style>body{{font:18px/1.6 system-ui,sans-serif;max-width:26em;margin:14vh auto;padding:0 1.2em;\
         color:#14181b;background:#eef0f2}}h1{{font-size:1.5em}}.code{{font-size:2.6em;font-weight:700;letter-spacing:.08em;color:#0b7a70}}\
         @media(prefers-color-scheme:dark){{body{{color:#eee;background:#101314}}.code{{color:#5cc9bd}}}}</style></head>\
         <body><h1>{title}</h1><p>{explanation}</p>{code}</body></html>"
    );
    Answer::new(status)
        .with("Content-Type", "text/html; charset=utf-8")
        .with("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        .with("X-Frame-Options", "DENY")
        .with("X-Content-Type-Options", "nosniff")
        .with("Referrer-Policy", "no-referrer")
        .body(html)
}

// --------------------------------------------------------------------------------------------- small tools

/// The fields of a query or a form.
fn form(text: &str) -> Vec<(String, String)> {
    text.split('&').filter(|part| !part.is_empty()).map(|part| part.split_once('=').unwrap_or((part, ""))).map(|(k, v)| (unescape(k), unescape(v))).collect()
}

fn unescape(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut plain = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let code = (bytes[i] == b'%').then(|| bytes.get(i + 1..i + 3)).flatten().and_then(|h| std::str::from_utf8(h).ok()).filter(|h| h.bytes().all(|c| c.is_ascii_hexdigit()));
        match code.and_then(|h| u8::from_str_radix(h, 16).ok()) {
            Some(byte) => {
                plain.push(byte);
                i += 3;
            }
            None => {
                plain.push(if bytes[i] == b'+' { b' ' } else { bytes[i] });
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&plain).into_owned()
}

fn escape_query(text: &str) -> String {
    let mut escaped = String::with_capacity(text.len());
    for byte in text.bytes() {
        if byte.is_ascii_alphanumeric() || b"-._~".contains(&byte) {
            escaped.push(byte as char);
        } else {
            escaped.push_str(&format!("%{byte:02X}"));
        }
    }
    escaped
}

/// RFC 7636: 43 to 128 characters out of these.
fn is_verifier(text: &str) -> bool {
    (43..=128).contains(&text.len()) && text.bytes().all(|c| c.is_ascii_alphanumeric() || b"-._~".contains(&c))
}

/// Takes the same time wherever the difference is.
pub(crate) fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && !a.is_empty() && a.iter().zip(b).fold(0, |differences, (x, y)| differences | (x ^ y)) == 0
}

/// Hash and random numbers come from the library that already secures the connection to the AI.
pub(crate) fn sha256(data: &[u8]) -> Vec<u8> {
    match TLS13_AES_128_GCM_SHA256 {
        SupportedCipherSuite::Tls13(suite) => suite.common.hash_provider.hash(data).as_ref().to_vec(),
        #[allow(unreachable_patterns)]
        _ => unreachable!("a suite of TLS 1.3"),
    }
}

/// RFC 2104.
pub(crate) fn hmac_sha256(key: &[u8], data: &[u8]) -> Vec<u8> {
    let mut block = [0; 64];
    let key = if key.len() > block.len() { sha256(key) } else { key.to_vec() };
    block[..key.len()].copy_from_slice(&key);
    let inner: Vec<u8> = block.iter().map(|b| b ^ 0x36).chain(data.iter().copied()).collect();
    let outer: Vec<u8> = block.iter().map(|b| b ^ 0x5c).chain(sha256(&inner)).collect();
    sha256(&outer)
}

fn random<const N: usize>() -> [u8; N] {
    let mut bytes = [0; N];
    #[expect(deprecated, reason = "concerns the key exchange of connections; this is only for its random numbers")]
    let provider = ring::default_provider();
    provider.secure_random.fill(&mut bytes).expect("random numbers");
    bytes
}

pub(crate) fn random_text(length: usize) -> String {
    URL_SAFE_NO_PAD.encode(&random::<32>()[..length])
}

/// Six digits, each as likely as the others.
fn random_code() -> String {
    loop {
        let number = u32::from_be_bytes(random());
        if number < 4_294_000_000 {
            return format!("{:06}", number % 1_000_000);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const ORIGIN: &str = "https://phone.example.ts.net";
    const CLAUDE: &str = "https://claude.ai/api/mcp/auth_callback";
    const VERIFIER: &str = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    const CHALLENGE: &str = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    fn gate() -> Gate {
        Gate::new(ORIGIN, "", json!([{"name": "look", "inputSchema": {"type": "object"}}]))
    }

    fn send(gate: &mut Gate, method: &str, target: &str, headers: &[(&str, &str)], body: &str, now: u64) -> Outcome {
        let headers: Vec<_> = headers.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
        gate.handle(&Request { method, target, headers: &headers, body: body.as_bytes() }, now)
    }

    fn answer(outcome: Outcome) -> (u16, String, String) {
        let Outcome::Answer(a) = outcome else { panic!("a tool") };
        let location = a.headers.iter().find(|(k, _)| *k == "Location").map(|(_, v)| v.clone()).unwrap_or_default();
        (a.status, location, String::from_utf8(a.body).unwrap())
    }

    fn body(outcome: Outcome) -> Value {
        serde_json::from_str(&answer(outcome).2).unwrap()
    }

    fn client(gate: &mut Gate, redirect: &str) -> String {
        let made = body(send(gate, "POST", "/register", &[], &json!({"redirect_uris": [redirect], "client_name": "<b>x"}).to_string(), 0));
        made["client_id"].as_str().unwrap().into()
    }

    fn begin(gate: &mut Gate, now: u64) -> String {
        let id = client(gate, CLAUDE);
        let target = format!("/authorize?response_type=code&client_id={id}&redirect_uri={}&code_challenge={CHALLENGE}&code_challenge_method=S256&state=a%26b&resource={}",
            escape_query(CLAUDE), escape_query(&format!("{ORIGIN}/mcp")));
        let (status, location, _) = answer(send(gate, "GET", &target, &[], "", now));
        assert_eq!(status, 302);
        location.strip_prefix(ORIGIN).unwrap().into()
    }

    fn shown(page: &str) -> String {
        let start = page.find("class=\"code\">").expect("a code") + 13;
        page[start..start + 7].into()
    }

    /// Signs in all the way and returns the tokens.
    fn connect(gate: &mut Gate, now: u64) -> Value {
        gate.open_window(now);
        let page = begin(gate, now);
        let code = shown(&answer(send(gate, "GET", &page, &[], "", now)).2);
        let candidate = gate.enter_code(&code, now).unwrap();
        assert_eq!((candidate.name, candidate.host), ("Claude", "claude.ai"));
        assert!(gate.decide(&candidate.sign_in, true, now));
        let (_, location, _) = answer(send(gate, "GET", &page, &[], "", now));
        let fields = form(location.strip_prefix(CLAUDE).unwrap().trim_start_matches('?'));
        assert_eq!(fields[1..], [("state".into(), "a&b".into()), ("iss".into(), ORIGIN.into())]);
        exchange(gate, &fields[0].1, VERIFIER, now)
    }

    fn exchange(gate: &mut Gate, code: &str, verifier: &str, now: u64) -> Value {
        exchange_with(gate, code, verifier, &format!("&redirect_uri={}", escape_query(CLAUDE)), now)
    }

    fn exchange_with(gate: &mut Gate, code: &str, verifier: &str, more: &str, now: u64) -> Value {
        let id = client(gate, CLAUDE);
        body(send(gate, "POST", "/token", &[], &format!("grant_type=authorization_code&code={code}&client_id={id}&code_verifier={verifier}{more}"), now))
    }

    /// Everything up to the code for the assistant.
    fn grant(gate: &mut Gate) -> String {
        gate.open_window(0);
        let page = begin(gate, 0);
        let code = shown(&answer(send(gate, "GET", &page, &[], "", 0)).2);
        let candidate = gate.enter_code(&code, 0).unwrap();
        gate.decide(&candidate.sign_in, true, 0);
        let (_, location, _) = answer(send(gate, "GET", &page, &[], "", 0));
        assert_eq!(answer(send(gate, "GET", &page, &[], "", 0)).0, 404);
        form(location.split_once('?').unwrap().1).remove(0).1
    }

    fn refresh(gate: &mut Gate, tokens: &Value, now: u64) -> Value {
        body(send(gate, "POST", "/token", &[], &format!("grant_type=refresh_token&refresh_token={}", tokens["refresh_token"].as_str().unwrap()), now))
    }

    fn list(gate: &mut Gate, token: &str, now: u64) -> u16 {
        let bearer = format!("Bearer {token}");
        answer(send(gate, "POST", "/mcp", &[("authorization", &bearer)], r#"{"jsonrpc":"2.0","id":1,"method":"tools/list"}"#, now)).0
    }

    fn access(tokens: &Value) -> &str {
        tokens["access_token"].as_str().unwrap()
    }

    #[test]
    fn known_values_of_hash_and_hmac() {
        assert_eq!(URL_SAFE_NO_PAD.encode(sha256(VERIFIER.as_bytes())), CHALLENGE); // RFC 7636, appendix B
        let hex: String = hmac_sha256(b"Jefe", b"what do ya want for nothing?").iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hex, "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"); // RFC 4231, case 2
        let long: String = hmac_sha256(&[0xaa; 131], b"Test Using Larger Than Block-Size Key - Hash Key First").iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(long, "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"); // RFC 4231, case 6
    }

    #[test]
    fn an_assistant_connects_and_uses_a_tool() {
        let mut gate = gate();
        let tokens = connect(&mut gate, 1000);
        assert!(gate.take_changed());
        let bearer = format!("Bearer {}", access(&tokens));
        let call = r#"{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"look","arguments":{"a":1}}}"#;
        let Outcome::Tool(tool) = send(&mut gate, "POST", "/mcp", &[("Authorization", &bearer)], call, 2000) else { panic!("no tool") };
        assert_eq!((tool.name.as_str(), tool.tool.as_str(), &tool.arguments), ("Claude", "look", &json!({"a": 1})));
        let done = body(Outcome::Answer(tool.done("seen", false)));
        assert_eq!((&done["id"], &done["result"]["content"][0]["text"]), (&json!(7), &json!("seen")));
        // It is still connected after a restart, and gone when the user removes it.
        let mut later = Gate::new(ORIGIN, &gate.stored(), json!([]));
        assert_eq!(list(&mut later, access(&tokens), 3000), 200);
        let id = later.list(0)[0]["id"].as_str().unwrap().to_owned();
        later.disconnect(&id);
        assert_eq!(list(&mut later, access(&tokens), 3000), 401);
        assert!(!gate.list(0).to_string().contains("secret"));
    }

    #[test]
    fn nothing_without_a_token() {
        let mut gate = gate();
        let Outcome::Answer(a) = send(&mut gate, "POST", "/mcp", &[], r#"{"jsonrpc":"2.0","id":1,"method":"tools/list"}"#, 0) else { panic!() };
        assert_eq!((a.status, a.body.len()), (401, 0));
        assert!(a.headers.iter().any(|(k, v)| *k == "WWW-Authenticate" && v.contains("/.well-known/oauth-protected-resource/mcp")));
        let tokens = connect(&mut gate, 0);
        let token = access(&tokens);
        let other = format!("{}A", &token[..token.len() - 1]);
        let longer = token.replace(&format!(".{ACCESS_MS}."), &format!(".{}.", ACCESS_MS * 9));
        assert_ne!(longer, token);
        for wrong in ["", "x", "a.b.c.d.e", &other, &longer, tokens["refresh_token"].as_str().unwrap()] {
            assert!(wrong == token || list(&mut gate, wrong, 1) == 401, "{wrong}");
        }
        assert_eq!((list(&mut gate, token, ACCESS_MS - 1), list(&mut gate, token, ACCESS_MS)), (200, 401));
    }

    #[test]
    fn codes_only_when_the_user_wants_to_connect() {
        let mut gate = gate();
        let page = begin(&mut gate, 0);
        assert!(!answer(send(&mut gate, "GET", &page, &[], "", 0)).2.contains("class=\"code\""));
        assert_eq!(gate.enter_code("123456", 0), Err(CodeProblem::Closed));
        gate.open_window(0);
        let code = shown(&answer(send(&mut gate, "GET", &page, &[], "", 0)).2);
        // Somebody else begins one as well; the user types what is on their own screen.
        let stranger = begin(&mut gate, 0);
        let candidate = gate.enter_code(&code, 0).unwrap();
        assert!(page.ends_with(&candidate.sign_in) && !stranger.ends_with(&candidate.sign_in));
        assert!(gate.decide(&candidate.sign_in, true, 0));
        assert!(!answer(send(&mut gate, "GET", &stranger, &[], "", 0)).2.contains("class=\"code\""));
        assert!(!gate.decide(&candidate.sign_in, false, 0));
        // Guessing ends the window, and so does the time.
        gate.open_window(0);
        for _ in 1..MAX_WRONG_CODES {
            assert_eq!(gate.enter_code("no digits", 0), Err(CodeProblem::Wrong));
        }
        assert_eq!(gate.enter_code("1", 0), Err(CodeProblem::TooManyWrong));
        gate.open_window(0);
        assert_eq!(gate.enter_code("1", WINDOW_MS), Err(CodeProblem::Closed));
    }

    #[test]
    fn the_user_refuses() {
        let mut gate = gate();
        gate.open_window(0);
        let page = begin(&mut gate, 0);
        let code = shown(&answer(send(&mut gate, "GET", &page, &[], "", 0)).2);
        let candidate = gate.enter_code(&code, 0).unwrap();
        gate.decide(&candidate.sign_in, false, 0);
        let (_, location, _) = answer(send(&mut gate, "GET", &page, &[], "", 0));
        assert!(location.starts_with(&format!("{CLAUDE}?error=access_denied&state=a%26b&iss=")), "{location}");
        assert_eq!(gate.list(0), json!([]));
    }

    #[test]
    fn codes_go_to_known_makers_only() {
        let mut gate = gate();
        for bad in ["https://evil.example/cb", "http://localhost:1/callback", "https://claude.ai.evil.example/api/mcp/auth_callback",
            "https://claude.ai/api/mcp/auth_callback?x=1", "https://chatgpt.com/connector/oauth/", "https://chatgpt.com/connector/oauth/../../x",
            "https://www.cursor.com/agents/mcp/oauth/callback/x", "https://muse.ai/api/hatch/oauth/callback?x=1", "http://localhost:8787/callback",
            "cursor://anysphere.cursor-mcp/oauth/callback"] {
            let made = send(&mut gate, "POST", "/register", &[], &json!({"redirect_uris": [bad]}).to_string(), 0);
            assert_eq!(answer(made).0, 400, "{bad}");
            let forged = format!("c.{}", URL_SAFE_NO_PAD.encode(json!([bad]).to_string()));
            let target = format!("/authorize?response_type=code&client_id={forged}&redirect_uri={}&code_challenge={CHALLENGE}&code_challenge_method=S256", escape_query(bad));
            let (status, location, _) = answer(send(&mut gate, "GET", &target, &[], "", 0));
            assert_eq!((status, location.as_str()), (400, ""), "{bad}");
        }
        for good in ["https://chatgpt.com/connector_platform_oauth_redirect", "https://chatgpt.com/connector/oauth/aB-9_x",
            "https://muse.ai/api/hatch/oauth/callback", "https://agent.meta.ai/api/hatch/oauth/callback"] {
            client(&mut gate, good);
        }
        // Grok Bot names all of these. Only the one of its maker is taken, and the others get no code later either.
        let grok = "https://www.cursor.com/agents/mcp/oauth/callback";
        let list = json!({"redirect_uris": ["cursor://anysphere.cursor-mcp/oauth/callback", grok, "http://localhost:8787/callback"]});
        let made = body(send(&mut gate, "POST", "/register", &[], &list.to_string(), 0));
        assert_eq!(made["redirect_uris"], json!([grok]));
        for (redirect, expected) in [(grok, 200), ("http://localhost:8787/callback", 400)] {
            let target = format!("/authorize?response_type=code&client_id={}&redirect_uri={}&code_challenge={CHALLENGE}&code_challenge_method=S256&resource={}",
                made["client_id"].as_str().unwrap(), escape_query(redirect), escape_query(&format!("{ORIGIN}/mcp")));
            let status = answer(send(&mut gate, "GET", &target, &[], "", 0)).0;
            assert_eq!(status == 400, expected == 400, "{redirect}: {status}");
        }
        let refused = body(send(&mut gate, "POST", "/register", &[], &json!({"redirect_uris": ["https://new.example/cb?code=<b>1", "x://y/z"]}).to_string(), 0));
        assert!(refused["error_description"].as_str().unwrap().ends_with("connect: https://new.example, x://y"));
        // Without PKCE or for another server the assistant hears about it, but gets nothing.
        let id = client(&mut gate, CLAUDE);
        for (fields, error) in [("&code_challenge_method=plain", "invalid_request"), ("&code_challenge_method=S256&resource=https%3A%2F%2Fother.example%2Fmcp", "invalid_target")] {
            let target = format!("/authorize?response_type=code&client_id={id}&redirect_uri={}&code_challenge={CHALLENGE}{fields}", escape_query(CLAUDE));
            assert!(answer(send(&mut gate, "GET", &target, &[], "", 0)).1.starts_with(&format!("{CLAUDE}?error={error}&iss=")));
        }
    }

    #[test]
    fn a_code_is_good_for_one_attempt() {
        let other = format!("{}X", &VERIFIER[..42]);
        for (verifier, more, after) in [(other.as_str(), "", 0), (VERIFIER, "", GRANT_MS), (VERIFIER, "&redirect_uri=https%3A%2F%2Fclaude.ai%2F", 0)] {
            let mut gate = gate();
            let code = grant(&mut gate);
            assert_eq!(exchange_with(&mut gate, &code, verifier, more, after)["error"], "invalid_grant");
            assert_eq!(exchange(&mut gate, &code, VERIFIER, 0)["error"], "invalid_grant");
        }
        let mut gate = gate();
        let code = grant(&mut gate);
        assert!(exchange_with(&mut gate, &code, VERIFIER, "", 0)["access_token"].is_string(), "the address is optional");
        assert!(is_verifier(&"a".repeat(43)) && is_verifier(&"~".repeat(128)));
        for bad in ["", &"a".repeat(42), &"a".repeat(129), &format!("{}/", "a".repeat(43))] {
            assert!(!is_verifier(bad), "{bad}");
        }
    }

    #[test]
    fn a_code_that_two_pages_show_allows_neither() {
        let mut gate = gate();
        gate.open_window(0);
        begin(&mut gate, 0);
        begin(&mut gate, 0);
        assert_ne!(gate.sign_ins[0].code, gate.sign_ins[1].code);
        gate.sign_ins[1].code = gate.sign_ins[0].code.clone();
        let code = gate.sign_ins[0].code.clone();
        assert_eq!(gate.enter_code(&code, 0), Err(CodeProblem::Wrong));
    }

    #[test]
    fn tokens_are_renewed() {
        // The answer was lost: the very same again, but not for ever, even if nobody has used the new ones.
        let mut gate = gate();
        let first = connect(&mut gate, 0);
        let second = refresh(&mut gate, &first, ACCESS_MS);
        let mut again = refresh(&mut gate, &first, ACCESS_MS + REPEAT_MS);
        assert_eq!(again["expires_in"].take(), (ACCESS_MS - REPEAT_MS) / 1000);
        assert_eq!((&again["access_token"], &again["refresh_token"]), (&second["access_token"], &second["refresh_token"]));
        assert_eq!(refresh(&mut gate, &first, ACCESS_MS + REPEAT_MS + 1)["error"], "invalid_grant");
        assert_eq!(gate.list(0), json!([]));
        // Two at the same moment are no theft.
        let mut gate = self::gate();
        let first = connect(&mut gate, 0);
        let second = refresh(&mut gate, &first, 1000);
        assert_eq!((list(&mut gate, access(&second), 1001), list(&mut gate, access(&first), 1002)), (200, 200));
        assert!(refresh(&mut gate, &first, 1003)["access_token"].is_string());
        // Once the new ones were used, the old one can soon only be stolen. That ends the connection for both.
        let later = 1000 + REPEAT_WHEN_USED_MS + 1;
        assert_eq!(list(&mut gate, access(&first), later), 401);
        assert_eq!(refresh(&mut gate, &first, later)["error"], "invalid_grant");
        assert_eq!(refresh(&mut gate, &second, later)["error"], "invalid_grant");
        // Two months without a sign of life.
        let mut gate = self::gate();
        let first = connect(&mut gate, 0);
        assert_eq!(refresh(&mut gate, &first, UNUSED_MS + 1)["error"], "invalid_grant");
        // Another client gets nothing, and that does not end the connection either.
        let mut gate = self::gate();
        let first = connect(&mut gate, 0);
        let (other, own) = (client(&mut gate, MAKERS[1].exact[0]), client(&mut gate, CLAUDE));
        let ask = |id: &str| format!("grant_type=refresh_token&client_id={id}&refresh_token={}", first["refresh_token"].as_str().unwrap());
        assert_eq!(body(send(&mut gate, "POST", "/token", &[], &ask(&other), 1))["error"], "invalid_grant");
        assert!(body(send(&mut gate, "POST", "/token", &[], &ask(&own), 2))["access_token"].is_string());
    }

    #[test]
    fn the_rules_of_the_protocol() {
        let mut gate = gate();
        let tokens = connect(&mut gate, 0);
        let bearer = format!("Bearer {}", access(&tokens));
        let meta = r#""_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"#;
        let modern = |method: &'static str, name: &'static str| vec![("MCP-Protocol-Version", MODERN), ("Mcp-Method", method), ("Mcp-Name", name)];
        for (what, body, headers, status, has) in [
            ("handshake", r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"#.to_string(), vec![], 200, "\"2025-06-18\""),
            ("notification", r#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#.into(), vec![], 202, ""),
            ("discovery", format!(r#"{{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{{{meta}}}}}"#), modern("server/discover", ""), 200, "supportedVersions"),
            ("list", format!(r#"{{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{{{meta}}}}}"#), modern("tools/list", ""), 200, "\"complete\""),
            ("missing headers", format!(r#"{{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{{{meta}}}}}"#), vec![], 400, "-32020"),
            ("other name", format!(r#"{{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{{"name":"look",{meta}}}}}"#), modern("tools/call", "dial"), 400, "-32020"),
            ("unknown tool", r#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"dial"}}"#.into(), vec![], 200, "-32602"),
            ("no object", r#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"look","arguments":null}}"#.into(), vec![], 200, "\"isError\":true"),
            ("unknown method", r#"{"jsonrpc":"2.0","id":1,"method":"dial"}"#.into(), vec![], 200, "-32601"),
            ("unknown version", r#"{"jsonrpc":"2.0","id":1,"method":"ping"}"#.into(), vec![("MCP-Protocol-Version", "1900-01-01")], 400, "-32022"),
            ("no capabilities", format!(r#"{{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{{{}}}}}"#, meta.replace("clientCapabilities", "x")), modern("tools/list", ""), 400, "-32602"),
            ("nonsense", "{".into(), vec![], 400, "-32700"),
            ("a list", "[1]".into(), vec![], 400, "-32600"),
            ("no version of JSON-RPC", r#"{"id":1,"method":"ping"}"#.into(), vec![], 400, "-32600"),
            ("id is null", r#"{"jsonrpc":"2.0","id":null,"method":"ping"}"#.into(), vec![], 400, "-32600"),
            ("id is no name", r#"{"jsonrpc":"2.0","id":[1],"method":"tools/call","params":{"name":"look"}}"#.into(), vec![], 400, "-32600"),
        ] {
            let headers: Vec<_> = headers.into_iter().chain([("Authorization", bearer.as_str())]).collect();
            let (got, _, text) = answer(send(&mut gate, "POST", "/mcp", &headers, &body, 1));
            assert!(got == status && text.contains(has), "{what}: {got} {text}");
        }
        assert_eq!(answer(send(&mut gate, "POST", "/mcp", &[("Authorization", &bearer), ("Origin", "https://claude.ai")], "{}", 1)).0, 403);
        assert_eq!(answer(send(&mut gate, "GET", "/mcp", &[], "", 1)).0, 405);
        assert_eq!(answer(send(&mut gate, "GET", "/.env", &[], "", 1)).0, 404);
    }

    /// What the app does, from the first request to the result of a tool.
    #[test]
    fn commands_of_the_app() {
        let tools = r#"[{"name": "look", "inputSchema": {"type": "object"}}]"#;
        let mut desk = Desk::new(ORIGIN, "", tools);
        let run = |desk: &mut Desk, command: Value| serde_json::from_str::<Value>(&desk.command(command.to_string().as_bytes())).unwrap();
        let plain = |answer: &Value| String::from_utf8(STANDARD.decode(answer["answer"]["body"].as_str().unwrap()).unwrap()).unwrap();
        let ask = |method: &str, target: &str, headers: Value, body: &str| json!({"do": "request", "now": 1,
            "request": {"ticket": 5, "method": method, "target": target, "headers": headers, "body": STANDARD.encode(body)}});
        assert_eq!(run(&mut desk, json!({"do": "overview"})), json!({"address": format!("{ORIGIN}/mcp"), "assistants": []}));
        assert_eq!(run(&mut desk, json!({"do": "enter code", "code": "1", "now": 1}))["problem"], "closed");
        run(&mut desk, json!({"do": "open window", "now": 1}));
        let page = begin(&mut desk.gate, 1);
        let code = shown(&plain(&run(&mut desk, ask("GET", &page, json!([]), ""))));
        let found = run(&mut desk, json!({"do": "enter code", "code": code, "now": 1}));
        assert_eq!((&found["name"], &found["host"]), (&json!("Claude"), &json!("claude.ai")));
        assert_eq!(run(&mut desk, json!({"do": "decide", "sign_in": found["sign_in"], "allow": true, "now": 1})), json!({"done": true}));
        let back = run(&mut desk, ask("GET", &page, json!([]), ""));
        let location = back["answer"]["headers"].as_array().unwrap().iter().find(|h| h[0] == "Location").unwrap()[1].as_str().unwrap().to_owned();
        let form = format!("grant_type=authorization_code&code={}&client_id={}&code_verifier={VERIFIER}",
            form(location.split_once('?').unwrap().1).remove(0).1, client(&mut desk.gate, CLAUDE));
        let made = run(&mut desk, ask("POST", "/token", json!([["Content-Type", "x"]]), &form));
        let store = made["store"].as_str().expect("something to keep").to_owned();
        let tokens: Value = serde_json::from_str(&plain(&made)).unwrap();
        // Everything goes on after a restart of the app.
        let mut desk = Desk::new(ORIGIN, &store, tools);
        let headers = json!([["Authorization", format!("Bearer {}", access(&tokens))]]);
        let call = r#"{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"look"}}"#;
        let wanted = run(&mut desk, ask("POST", "/mcp", headers.clone(), call));
        assert_eq!((&wanted["tool"]["name"], &wanted["tool"]["tool"], &wanted["tool"]["arguments"]), (&json!("Claude"), &json!("look"), &json!({})));
        let done = run(&mut desk, json!({"do": "tool done", "ticket": 5, "text": "seen"}));
        assert!(plain(&done).contains("\"seen\"") && done["answer"]["status"] == 200);
        assert_eq!(run(&mut desk, json!({"do": "tool done", "ticket": 5, "text": "seen"}))["answer"]["status"], 500);
        let id = run(&mut desk, json!({"do": "overview"}))["assistants"][0]["id"].clone();
        assert_eq!(run(&mut desk, json!({"do": "disconnect", "id": id})), json!({"store": "[]"}));
        assert_eq!(run(&mut desk, ask("POST", "/mcp", headers, call))["answer"]["status"], 401);
        for nonsense in ["", "[]", r#"{"do":"request"}"#, r#"{"do":"request","request":{"body":"%"}}"#] {
            assert!(desk.command(nonsense.as_bytes()).starts_with('{'), "{nonsense}");
        }
    }

    /// The user approves and leaves the screen at once; the page of the assistant comes for the answer later.
    #[test]
    fn leaving_after_the_approval() {
        for (abort, status) in [(false, 302), (true, 404)] {
            let mut gate = gate();
            gate.open_window(0);
            let page = begin(&mut gate, 0);
            let undecided = begin(&mut gate, 0);
            let code = shown(&answer(send(&mut gate, "GET", &page, &[], "", 0)).2);
            let candidate = gate.enter_code(&code, 0).unwrap();
            gate.decide(&candidate.sign_in, true, 0);
            gate.close_window();
            if abort {
                gate.abort_sign_ins();
            }
            assert_eq!(answer(send(&mut gate, "GET", &undecided, &[], "", 3000)).0, 404);
            assert_eq!(answer(send(&mut gate, "GET", &page, &[], "", 3000)).0, status);
        }
    }

    /// The file could not be written: everything is as before, for this process and for the next one.
    #[test]
    fn what_is_not_stored_has_not_happened() {
        let mut first = gate();
        let tokens = connect(&mut first, 0);
        let kept = first.stored();
        let mut desk = Desk::new(ORIGIN, &kept, "[]");
        let run = |desk: &mut Desk, command: Value| serde_json::from_str::<Value>(&desk.command(command.to_string().as_bytes())).unwrap();
        let id = desk.gate.list(0)[0]["id"].clone();
        assert_eq!(run(&mut desk, json!({"do": "disconnect", "id": id}))["store"], "[]");
        run(&mut desk, json!({"do": "not stored"}));
        assert_eq!((desk.gate.stored(), list(&mut desk.gate, access(&tokens), 1)), (kept.clone(), 200));
        // A renewal that was not stored must not be repeated from memory either: the old token begins it anew.
        desk.gate.take_changed();
        desk.gate.restore(&kept);
        let renew = json!({"do": "request", "now": 5, "request": {"ticket": 1, "method": "POST", "target": "/token", "headers": [],
            "body": STANDARD.encode(format!("grant_type=refresh_token&refresh_token={}", tokens["refresh_token"].as_str().unwrap()))}});
        assert!(run(&mut desk, renew.clone())["store"].is_string());
        run(&mut desk, json!({"do": "not stored"}));
        assert!(run(&mut desk, renew)["store"].is_string(), "asks again to be stored");
        // Once it is stored, it stays, and "not stored" out of place changes nothing.
        run(&mut desk, json!({"do": "overview"}));
        run(&mut desk, json!({"do": "not stored"}));
        assert_eq!(desk.gate.assistants[0]["generation"], 2);
    }

    #[test]
    fn a_stolen_connection_stays_ended() {
        let mut first = gate();
        let old = connect(&mut first, 0);
        let new = refresh(&mut first, &old, 1);
        list(&mut first, access(&new), 2); // the new one has arrived
        let mut desk = Desk::new(ORIGIN, &first.stored(), "[]");
        let run = |desk: &mut Desk, command: Value| serde_json::from_str::<Value>(&desk.command(command.to_string().as_bytes())).unwrap();
        let now = REPEAT_MS + 10;
        let renew = json!({"do": "request", "now": now, "request": {"ticket": 1, "method": "POST", "target": "/token", "headers": [],
            "body": STANDARD.encode(format!("grant_type=refresh_token&refresh_token={}", old["refresh_token"].as_str().unwrap()))}});
        assert_eq!(run(&mut desk, renew)["store"], "[]");
        run(&mut desk, json!({"do": "not stored"}));
        assert_eq!(list(&mut desk.gate, access(&new), now), 401);
        assert_eq!(run(&mut desk, json!({"do": "overview"}))["store"], "[]", "it has to be written as soon as possible");
    }

    #[test]
    fn a_tool_that_could_not_begin_is_forgotten() {
        let mut first = gate();
        let tokens = connect(&mut first, 0);
        let mut desk = Desk::new(ORIGIN, &first.stored(), r#"[{"name": "look"}]"#);
        let call = r#"{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"look"}}"#;
        for ticket in 1..4 {
            let ask = json!({"do": "request", "now": 1, "request": {"ticket": ticket, "method": "POST", "target": "/mcp",
                "headers": [["Authorization", format!("Bearer {}", access(&tokens))]], "body": STANDARD.encode(call)}});
            assert!(desk.command(ask.to_string().as_bytes()).contains("\"store\""));
            assert_eq!(desk.running.len(), 1);
            desk.command(br#"{"do":"not stored"}"#);
            assert!(desk.running.is_empty());
        }
    }

    #[test]
    fn a_call_is_only_allowed_for_who_is_still_connected() {
        let mut first = gate();
        connect(&mut first, 0);
        let id = first.list(0)[0]["id"].clone();
        let mut desk = Desk::new(ORIGIN, &first.stored(), "[]");
        let run = |desk: &mut Desk, command: Value| serde_json::from_str::<Value>(&desk.command(command.to_string().as_bytes())).unwrap();
        let ask = |who: &Value, task: &str| json!({"do": "ask", "kind": "call", "now": 1, "assistant": who, "by": "Claude", "number": "0212345678", "task": task});
        assert!(run(&mut desk, ask(&json!("stranger"), "x"))["refused"].is_string());
        let asked = run(&mut desk, ask(&id, "x"));
        let shown = run(&mut desk, json!({"do": "waiting", "now": 1}))["errands"][0].clone();
        assert_eq!((&shown["id"], &shown["assistant"]), (&asked["id"], &id));
        assert_eq!(run(&mut desk, json!({"do": "approve", "id": asked["id"], "now": 1}))["errand"], shown);
        assert_eq!(run(&mut desk, json!({"do": "approve", "id": asked["id"], "now": 1}))["errand"], Value::Null);
        run(&mut desk, json!({"do": "settle", "id": asked["id"], "outcome": "talked", "call": 9, "now": 1}));
        assert_eq!(run(&mut desk, json!({"do": "look", "assistant": id, "id": asked["id"], "now": 1}))["state"], "done");
        let next = run(&mut desk, ask(&id, "y"));
        run(&mut desk, json!({"do": "disconnect", "id": id, "now": 1}));
        assert_eq!(run(&mut desk, json!({"do": "approve", "id": next["id"], "now": 1}))["errand"], Value::Null);
    }

    #[test]
    fn an_assistant_hears_of_calls_once_its_address_is_proven() {
        let mut first = gate();
        let tokens = connect(&mut first, 0);
        let mut desk = Desk::new(ORIGIN, &first.stored(), "[]");
        let run = |desk: &mut Desk, command: Value| serde_json::from_str::<Value>(&desk.command(command.to_string().as_bytes())).unwrap();
        let plain = |answer: &Value| serde_json::from_slice::<Value>(&STANDARD.decode(answer["answer"]["body"].as_str().unwrap()).unwrap()).unwrap();
        let bearer = format!("Bearer {}", access(&tokens));
        let ask = |method: &str, params: Value| json!({"do": "request", "now": 1, "request": {"ticket": 6, "method": "POST", "target": "/mcp",
            "headers": [["Authorization", bearer]], "body": STANDARD.encode(json!({"jsonrpc": "2.0", "id": 9, "method": method, "params": params}).to_string())}});
        let wish = json!({"name": "call.started", "arguments": {}, "delivery": {"mode": "webhook", "url": "https://hooks.example.com/a", "secret": "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"}});
        let call = json!({"do": "announce", "kind": "call.started", "now": 5_000, "at": 4_000, "event": "evt_1", "data": {"call": "k", "direction": "incoming", "with": "x"}});
        assert_eq!(plain(&run(&mut desk, ask("events/list", json!({}))))["result"]["events"][0]["name"], "call.started");
        // Somebody who only names the address of another gets nothing.
        assert!(run(&mut desk, ask("events/subscribe", wish.clone()))["prove"]["url"].is_string());
        let refused = run(&mut desk, json!({"do": "proven", "ticket": 6, "status": 200, "body": STANDARD.encode("{}"), "now": 1}));
        assert_eq!(plain(&refused)["error"]["code"], -32015);
        assert_eq!(run(&mut desk, call.clone())["letters"], json!([]));

        let proof = run(&mut desk, ask("events/subscribe", wish.clone()))["prove"].clone();
        let challenge = serde_json::from_str::<Value>(proof["body"].as_str().unwrap()).unwrap()["challenge"].clone();
        let done = run(&mut desk, json!({"do": "proven", "ticket": 6, "status": 200, "body": STANDARD.encode(json!({"challenge": challenge}).to_string()), "now": 1}));
        let id = plain(&done)["result"]["id"].clone();
        assert!(done["store"].as_str().unwrap().contains("hooks.example.com"));
        // It knows the address now, so subscribing again needs no proof.
        assert_eq!(plain(&run(&mut desk, ask("events/subscribe", wish.clone())))["result"]["id"], id);
        // It is the user who chooses who hears of calls.
        assert_eq!(run(&mut desk, call.clone())["letters"], json!([]));
        let overview = run(&mut desk, json!({"do": "overview", "now": 1}))["assistants"][0].clone();
        assert_eq!(overview["news"], json!([{"id": id, "event": "call.started", "host": "hooks.example.com", "allowed": false}]));
        assert!(!overview.to_string().contains("whsec"));
        run(&mut desk, json!({"do": "choose", "id": id, "chosen": true, "now": 1}));
        // Another place of the same assistant has to be allowed by itself; the same one stays allowed when it is renewed.
        let mut second = wish.clone();
        second["delivery"]["url"] = json!("https://elsewhere.example.com/b");
        let proof = run(&mut desk, ask("events/subscribe", second))["prove"].clone();
        let challenge = serde_json::from_str::<Value>(proof["body"].as_str().unwrap()).unwrap()["challenge"].clone();
        run(&mut desk, json!({"do": "proven", "ticket": 6, "status": 200, "body": STANDARD.encode(json!({"challenge": challenge}).to_string()), "now": 1}));
        run(&mut desk, ask("events/subscribe", wish.clone()));
        let news = run(&mut desk, json!({"do": "overview", "now": 1}))["assistants"][0]["news"].clone();
        let allowed = |host: &str| news.as_array().unwrap().iter().find(|one| one["host"] == host).unwrap()["allowed"].clone();
        assert_eq!((allowed("hooks.example.com"), allowed("elsewhere.example.com")), (json!(true), json!(false)));
        let letters = run(&mut desk, call.clone())["letters"].clone();
        assert_eq!((letters.as_array().unwrap().len(), &letters[0]["subscription"]), (1, &id));
        let body: Value = serde_json::from_str(letters[0]["letter"]["body"].as_str().unwrap()).unwrap();
        assert_eq!((&body["eventId"], &body["timestamp"], &body["data"]["with"]), (&json!("evt_1"), &json!("1970-01-01T00:00:04Z"), &json!("x")));

        // Hearing of the end of a call is another subscription, which the user has to allow by itself.
        let mut after = wish.clone();
        after["name"] = json!("call.ended");
        let proof = run(&mut desk, ask("events/subscribe", after.clone()))["prove"].clone();
        let challenge = serde_json::from_str::<Value>(proof["body"].as_str().unwrap()).unwrap()["challenge"].clone();
        let done = run(&mut desk, json!({"do": "proven", "ticket": 6, "status": 200, "body": STANDARD.encode(json!({"challenge": challenge}).to_string()), "now": 1}));
        let ended = plain(&done)["result"]["id"].clone();
        assert_ne!(ended, id);
        let mut over = call.clone();
        over["kind"] = json!("call.ended");
        over["event"] = json!("evt_2");
        assert_eq!(run(&mut desk, over.clone())["letters"], json!([])); // and whoever hears of the beginning hears nothing of this
        run(&mut desk, json!({"do": "choose", "id": ended, "chosen": true, "now": 1}));
        let letters = run(&mut desk, over.clone())["letters"].clone();
        assert_eq!((letters.as_array().unwrap().len(), &letters[0]["subscription"]), (1, &ended));
        assert_eq!(serde_json::from_str::<Value>(letters[0]["letter"]["body"].as_str().unwrap()).unwrap()["name"], "call.ended");
        assert_eq!(run(&mut desk, call.clone())["letters"].as_array().unwrap().len(), 1);
        run(&mut desk, ask("events/unsubscribe", after));
        assert_eq!(run(&mut desk, over)["letters"], json!([]));

        // It ends when the user wants that, with the time, or when the assistant wants it.
        run(&mut desk, json!({"do": "choose", "id": id, "chosen": false, "now": 1}));
        assert_eq!(run(&mut desk, call.clone())["letters"], json!([]));
        run(&mut desk, json!({"do": "choose", "id": id, "chosen": true, "now": 1}));
        let mut later = call.clone();
        later["now"] = json!(8 * 24 * 60 * MINUTE);
        assert_eq!(run(&mut desk, later)["letters"], json!([]));
        assert_eq!(plain(&run(&mut desk, ask("events/unsubscribe", wish)))["result"], json!({}));
        assert_eq!(run(&mut desk, call)["letters"], json!([]));
    }

    #[test]
    fn arguments_have_to_be_as_declared() {
        let schema = json!({"properties": {"a": {"type": "string"}, "b": {"type": "string", "enum": ["now", "later"]}}, "required": ["a"], "additionalProperties": false});
        assert_eq!(misfit(&schema, &json!({"a": "x"})), None);
        assert_eq!(misfit(&schema, &json!({"a": "x", "b": "now"})), None);
        assert!(misfit(&schema, &json!({"a": "x", "b": "nov"})).is_some());
        for wrong in [json!([]), json!({}), json!({"b": "x"}), json!({"a": 1}), json!({"a": "x", "b": null}), json!({"a": "x", "c": "x"})] {
            assert!(misfit(&schema, &wrong).is_some(), "{wrong}");
        }
        assert!(misfit(&json!({"properties": {}, "additionalProperties": false}), &json!({"limit": "1"})).is_some());
        // The list of the app itself: every tool says what it takes, and takes nothing else.
        let tools: Value = serde_json::from_str(include_str!("../../android/app/src/main/res/raw/assistant_tools.json")).unwrap();
        assert!(tools.as_array().unwrap().iter().all(|t| t["inputSchema"]["additionalProperties"] == false && t["inputSchema"]["properties"].is_object()));
    }

    #[test]
    fn nothing_is_handed_to_who_was_removed_meanwhile() {
        let mut first = gate();
        let tokens = connect(&mut first, 0);
        let id = first.list(0)[0]["id"].clone();
        let mut desk = Desk::new(ORIGIN, &first.stored(), r#"[{"name": "look"}]"#);
        let call = r#"{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"look"}}"#;
        let ask = json!({"do": "request", "now": 1, "request": {"ticket": 4, "method": "POST", "target": "/mcp",
            "headers": [["Authorization", format!("Bearer {}", access(&tokens))]], "body": STANDARD.encode(call)}});
        assert!(desk.command(ask.to_string().as_bytes()).contains("\"tool\""));
        desk.command(json!({"do": "disconnect", "id": id, "now": 1}).to_string().as_bytes());
        let done: Value = serde_json::from_str(&desk.command(br#"{"do":"tool done","ticket":4,"text":"secret","now":1}"#)).unwrap();
        assert_eq!((&done["answer"]["status"], &done["answer"]["body"]), (&json!(401), &json!("")));
    }

    #[test]
    fn strangers_cannot_fill_the_memory() {
        let mut gate = gate();
        for _ in 0..MAX_SIGN_INS + 5 {
            begin(&mut gate, 0);
        }
        assert_eq!(gate.sign_ins.len(), MAX_SIGN_INS);
        begin(&mut gate, SIGN_IN_MS);
        assert_eq!(gate.sign_ins.len(), 1);
    }
}
