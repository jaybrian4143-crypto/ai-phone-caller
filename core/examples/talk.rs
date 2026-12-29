//! Runs a conversation on a PC. Frames of the other party come in through stdin, the speech of the
//! AI leaves through stdout, and what happens is shown on stderr. Takes the service (openai, google, or one of them with
//! the address of a stand-in: google=ws://127.0.0.1:1234/) and a file with the instructions; for a call that comes in also files
//! with the opening and with the words for a caller who cannot be put through. The key comes from OPENAI_API_KEY or
//! GEMINI_API_KEY and is only used for the real service. A note for the AI goes into the file that NOTE names: `now`, `next` or `end` in the first line, the note below. It disappears when it is taken.

use std::io::{ErrorKind, Read, Write, stdin, stdout};
use std::time::{Duration, Instant};

use ai_call_core::connection::{open, recite};
use ai_call_core::conversation::{Conversation, FRAME_BYTES, Progress};
use ai_call_core::protocol::{Answering, Plan, Recital};
use ai_call_core::service::Service;

fn main() {
    let mut arguments = std::env::args().skip(1);
    let service = arguments.next().expect("service");
    let (service, endpoint) = service.split_once('=').map_or((service.as_str(), None), |(service, endpoint)| (service, Some(endpoint)));
    let service = Service::named(service).expect("openai or google");
    let endpoint = endpoint.unwrap_or(service.endpoint());
    let read = |path: String| std::fs::read_to_string(path).expect("a readable file").trim().to_owned();
    let instructions = read(arguments.next().expect("instructions"));
    let topic = instructions.lines().last().unwrap_or_default().to_owned();
    let key = std::env::var(if service == Service::Google { "GEMINI_API_KEY" } else { "OPENAI_API_KEY" }).unwrap_or_default();
    let spoken = |path: String| {
        let text = read(path);
        let (pcm, price) = recite(service, endpoint, &key, &text).expect("the words as given");
        eprintln!("spoken in advance\t{} ms\tUSD {price:.4}", pcm.len() / 48);
        Recital { text, pcm }
    };
    let answering = arguments.next().map(|opening| Answering { opening: spoken(opening), not_available: spoken(arguments.next().expect("words")) });

    let (readiness, mut conversation) = open(service, endpoint, &key, Plan { instructions, topic, answering }).expect("thread");
    if let Err(reason) = readiness.wait(Duration::from_secs(20)) {
        eprintln!("end\tnot ready: {reason}");
        return;
    }
    eprintln!("ready\t");
    let note = std::env::var("NOTE").ok();
    let (mut heard, mut spoken) = ([0; FRAME_BYTES], [0; FRAME_BYTES]);
    let end = loop {
        match stdin().lock().read_exact(&mut heard) {
            Err(error) if error.kind() == ErrorKind::UnexpectedEof => break "CALL_OVER",
            result => result.expect("stdin"),
        }
        if let Some(path) = &note
            && let Ok(text) = std::fs::read_to_string(path)
        {
            let (when, text) = text.split_once('\n').unwrap_or((&text, ""));
            let when = when.trim_end(); // also from an editor of Windows
            match when {
                "end" => conversation.wrap_up(),
                "now" | "next" => conversation.guide(text, when == "now"),
                _ => panic!("the note begins with {when}"),
            }
            std::fs::remove_file(path).expect("the note taken");
            eprintln!("note\t{when}\t{text}");
        }
        let progress = conversation.step(&heard, &mut spoken);
        show(&mut conversation);
        if progress == Progress::ConnectionLost {
            break "CONNECTION_LOST";
        }
        let mut output = stdout().lock();
        output.write_all(&spoken).and_then(|()| output.flush()).expect("stdout");
        if progress == Progress::EndedByAi {
            break "ENDED_BY_AI";
        }
    };
    conversation.finish();
    show(&mut conversation);
    let limit = Instant::now() + Duration::from_secs(5);
    while !conversation.is_complete() && Instant::now() < limit {
        std::thread::sleep(Duration::from_millis(20));
        conversation.check();
        show(&mut conversation);
    }
    conversation.conclude();
    show(&mut conversation);
    eprintln!("end\t{end}, everything written down: {}", conversation.is_complete());
}

fn show(conversation: &mut Conversation) {
    for news in conversation.take_log() {
        eprintln!("{}\t{}\t{}", news.topic.name(), news.item, news.text);
    }
}
