//! The connection against a stand-in for the AI service on this computer. No key, no cost.

use std::net::SocketAddr;
use std::time::{Duration, Instant};

use ai_call_core::connection::{open, recite};
use ai_call_core::protocol::Plan;
use ai_call_core::service::Service::{Google, OpenAi};
use ai_call_core::conversation::{FRAME_BYTES, Progress, Topic};
use futures_util::{SinkExt, StreamExt};
use serde_json::{Value, json};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::{WebSocketStream, accept_hdr_async};

type Socket = WebSocketStream<TcpStream>;

fn plan() -> Plan {
    Plan { instructions: "說明".into(), ..Plan::default() }
}

/// Accepts one connection, reports its headers and hands the socket to the given part.
fn serve<F>(part: impl FnOnce(Socket) -> F + Send + 'static) -> (SocketAddr, UnboundedReceiver<bool>)
where
    F: Future<Output = ()>,
{
    let (address_out, address) = std::sync::mpsc::channel();
    let (had_key, key_seen): (UnboundedSender<bool>, _) = unbounded_channel();
    std::thread::spawn(move || {
        tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(async move {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            address_out.send(listener.local_addr().unwrap()).unwrap();
            let (stream, _) = listener.accept().await.unwrap();
            let look = |request: &Request, response: Response| -> Result<Response, ErrorResponse> {
                had_key.send(["authorization", "x-goog-api-key"].iter().any(|name| request.headers().contains_key(*name))).unwrap();
                Ok(response)
            };
            part(accept_hdr_async(stream, look).await.unwrap()).await;
        });
    });
    (address.recv().unwrap(), key_seen)
}

async fn next(socket: &mut Socket) -> Value {
    loop {
        if let Message::Text(text) = socket.next().await.unwrap().unwrap() {
            let message: Value = serde_json::from_str(&text).unwrap();
            if message["event_type"] != "input.audio.append" {
                return message;
            }
        }
    }
}

async fn set_up(socket: &mut Socket) {
    socket.send(Message::text(json!({"type": "session.created"}).to_string())).await.unwrap();
    let settings = next(socket).await;
    assert_eq!((&settings["type"], &settings["session"]["instructions"]), (&json!("session.update"), &json!("說明")));
    socket.send(Message::text(json!({"type": "session.updated"}).to_string())).await.unwrap();
}

#[test]
fn a_conversation_starts_and_the_key_stays_here() {
    let (address, mut key_seen) = serve(|mut socket| async move {
        set_up(&mut socket).await;
        assert_eq!(next(&mut socket).await["type"], "response.create");
        for message in [
            json!({"type": "response.output_audio.delta", "item_id": "a", "delta": "AAAA"}),
            json!({"type": "response.output_audio_transcript.done", "item_id": "a", "transcript": "您好"}),
        ] {
            socket.send(Message::text(message.to_string())).await.unwrap();
        }
        tokio::time::sleep(Duration::from_millis(300)).await; // until it has been heard
        socket.close(None).await.unwrap();
        while socket.next().await.is_some_and(|message| message.is_ok()) {} // until the other side has closed as well
    });
    let (readiness, mut conversation) = open(OpenAi, &format!("ws://{address}/"), "sk-secret", plan()).unwrap();
    readiness.wait(Duration::from_secs(5)).unwrap();
    let (mut spoken, mut log) = ([0; FRAME_BYTES], Vec::new());
    let started = Instant::now();
    while conversation.step(&[0; FRAME_BYTES], &mut spoken) == Progress::GoingOn && started.elapsed() < Duration::from_secs(5) {
        std::thread::sleep(Duration::from_millis(5));
        log.extend(conversation.take_log());
    }
    log.extend(conversation.take_log());
    assert_eq!((log[0].topic, log[0].text.as_str()), (Topic::Ai, "您好"));
    assert!(log[1].topic == Topic::Problem && log[1].text.starts_with("connection: closed by the service"), "{log:?}");
    assert_eq!(key_seen.blocking_recv(), Some(false));
}

#[test]
fn words_spoken_in_advance_are_used_only_if_they_are_right() {
    let answers = |texts: &'static [&'static str]| {
        serve(move |mut socket| async move {
            socket.send(Message::text(json!({"type": "session.created"}).to_string())).await.unwrap();
            next(&mut socket).await;
            socket.send(Message::text(json!({"type": "session.updated"}).to_string())).await.unwrap();
            for (i, text) in texts.iter().enumerate() {
                assert!(next(&mut socket).await["response"]["instructions"].as_str().unwrap().ends_with("您好，會錄音。"));
                let sound = ["AAAA", "BBBB", "CCCC"][i];
                for message in [
                    json!({"type": "response.output_audio.delta", "item_id": "a", "delta": sound}),
                    json!({"type": "response.output_audio_transcript.done", "item_id": "a", "transcript": text}),
                    json!({"type": "response.done", "response": {"status": "completed"}}),
                ] {
                    socket.send(Message::text(message.to_string())).await.unwrap();
                }
            }
            while socket.next().await.is_some_and(|message| message.is_ok()) {}
        })
    };
    let (address, _key_seen) = answers(&["您好！", "您好，會錄音"]);
    let (sound, _) = recite(OpenAi, &format!("ws://{address}/"), "", "您好，會錄音。").unwrap();
    assert_eq!(sound, [4, 16, 65]); // BBBB, the second one
    let (address, _key_seen) = answers(&["您好！", "不會錄音", "您好，會錄音嗎"]);
    assert_eq!(recite(OpenAi, &format!("ws://{address}/"), "", "您好，會錄音。").unwrap_err(), "not_as_given");
}

#[test]
fn a_service_that_stops_taking_sound_is_noticed() {
    let (address, _key_seen) = serve(|mut socket| async move {
        set_up(&mut socket).await;
        std::future::pending::<()>().await; // stays connected but reads nothing more
    });
    let (readiness, mut conversation) = open(OpenAi, &format!("ws://{address}/"), "", plan()).unwrap();
    readiness.wait(Duration::from_secs(5)).unwrap();
    let mut spoken = [0; FRAME_BYTES];
    let mut frames = 0;
    // Much faster than in a call: only the amount of waiting sound matters here.
    while conversation.step(&[1; FRAME_BYTES], &mut spoken) == Progress::GoingOn {
        frames += 1;
        assert!(frames < 20_000, "not noticed");
        std::thread::sleep(Duration::from_micros(200));
    }
    assert_eq!(conversation.take_log().last().unwrap().text, "too_slow");
}

/// What Google is expected to send. Whether it really does is only known once there is a key.
#[test]
fn a_conversation_with_google_from_the_first_word_to_the_goodbye() {
    let (address, mut key_seen) = serve(|mut socket| async move {
        let setup = next(&mut socket).await; // this side speaks first
        assert_eq!((&setup["event_type"], &setup["model"]), (&json!("interaction.create"), &json!("gemini-live-1")));
        let created = json!({"event_type": "interaction.created", "interaction_id": "i"}).to_string();
        socket.send(Message::binary(created.into_bytes())).await.unwrap(); // both kinds of messages are allowed
        let status = |status: &str| json!({"event_type": "interaction.status_update", "status": status});
        let says = |id: &str, text: &str| {
            vec![
                json!({"event_type": "output.audio.start", "stream_id": id}),
                json!({"event_type": "output.audio.append", "stream_id": id, "data": "AAAABBBB"}),
                json!({"event_type": "output.transcript.start", "transcript_id": id, "source": "model", "stream_id": id}),
                json!({"event_type": "output.transcript.delta", "transcript_id": id, "transcription_type": "final", "text": text}),
                json!({"event_type": "output.transcript.stop", "transcript_id": id}),
                status("idle"),
            ]
        };
        async fn send(socket: &mut Socket, messages: Vec<Value>) {
            for message in messages {
                socket.send(Message::text(message.to_string())).await.unwrap();
            }
        }
        assert_eq!(next(&mut socket).await["event_type"], "input"); // the AI has to begin
        send(&mut socket, says("a", "您好")).await;
        tokio::time::sleep(Duration::from_millis(300)).await;
        send(&mut socket, vec![json!({"event_type": "function_call", "call_id": "c", "name": "end_call", "arguments": {}}), status("idle")]).await;
        assert_eq!(next(&mut socket).await["event_type"], "function_result");
        send(&mut socket, says("b", "再見")).await;
        while socket.next().await.is_some_and(|message| message.is_ok()) {}
    });
    let (readiness, mut conversation) = open(Google, &format!("ws://{address}/"), "secret", plan()).unwrap();
    readiness.wait(Duration::from_secs(5)).unwrap();
    let (mut spoken, mut log) = ([0; FRAME_BYTES], Vec::new());
    let started = Instant::now();
    let mut progress = Progress::GoingOn;
    while progress == Progress::GoingOn && started.elapsed() < Duration::from_secs(5) {
        progress = conversation.step(&[0; FRAME_BYTES], &mut spoken);
        std::thread::sleep(Duration::from_millis(5));
        log.extend(conversation.take_log().into_iter().filter(|news| news.topic != Topic::Cost));
    }
    let told: Vec<_> = log.iter().map(|news| (news.topic, news.text.as_str())).collect();
    assert_eq!((progress, told), (Progress::EndedByAi, vec![(Topic::Ai, "您好"), (Topic::Ending, ""), (Topic::Ai, "再見")]));
    assert_eq!(key_seen.blocking_recv(), Some(false));
}

/// Each key goes to its own service only.
#[test]
fn other_addresses_are_refused() {
    for (service, address) in [(OpenAi, "wss://example.com/"), (OpenAi, Google.endpoint()), (Google, OpenAi.endpoint()), (Google, "wss://example.com/")] {
        let (readiness, _conversation) = open(service, address, "sk-secret", plan()).unwrap();
        assert_eq!(readiness.wait(Duration::from_secs(5)), Err("connection: address not allowed".into()), "{address}");
    }
}
