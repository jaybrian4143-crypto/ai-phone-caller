//! For trying out the summary on a PC. Takes the service (openai or google) and files. With a task file and a transcript file it prints the request;
//! with a response file in addition it prints the checked summary.

use ai_call_core::service::Service;
use ai_call_core::summary::{check, request};

fn main() {
    let mut arguments = std::env::args().skip(1);
    let service = Service::named(&arguments.next().expect("service")).expect("openai or google");
    let files: Vec<String> = arguments.map(|path| std::fs::read_to_string(path).expect("a readable file")).collect();
    match &files[..] {
        [task, transcript] => println!("{}", request(service, task, transcript)),
        [_, transcript, response] => println!("{}", check(service, response, transcript).unwrap_or_else(|| "no summary".into())),
        _ => panic!("expected: SERVICE TASK TRANSCRIPT [RESPONSE]"),
    }
}
