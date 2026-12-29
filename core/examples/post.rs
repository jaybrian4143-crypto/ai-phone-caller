//! Sends an empty JSON object to an address and shows status and length of the answer.

fn main() {
    let url = std::env::args().nth(1).expect("an address");
    match ai_call_core::post::post(&url, &[("Content-Type".into(), "application/json".into())], "{}") {
        Ok((status, body)) => println!("status {status}, {} bytes", body.len()),
        Err(reason) => println!("{reason}"),
    }
}
