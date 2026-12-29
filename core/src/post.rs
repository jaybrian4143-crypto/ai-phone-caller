//! Sends one request to an address that somebody else has named, and returns the answer. Such an address must not lead into
//! the network at home or into the phone itself, so only public ones are called, and only those that were looked at: the name
//! is not resolved a second time. Nobody is followed to another address.

use std::net::{IpAddr, SocketAddr};
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::lookup_host;
use tokio::time::timeout;
use tokio_rustls::rustls::pki_types::ServerName;

use crate::connection::{dial, tls};

const WITHIN: Duration = Duration::from_secs(10);
const ONE_ADDRESS_WITHIN: Duration = Duration::from_secs(4);
const LONGEST_ANSWER: u64 = 64 * 1024;

/// Status and body. Reasons are fixed words: the address and what is sent can hold secrets.
pub fn post(url: &str, headers: &[(String, String)], body: &str) -> Result<(u16, Vec<u8>), &'static str> {
    let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|_| "no thread")?;
    runtime.block_on(async { timeout(WITHIN, send(url, headers, body)).await.unwrap_or(Err("timed out")) })
}

async fn send(url: &str, headers: &[(String, String)], body: &str) -> Result<(u16, Vec<u8>), &'static str> {
    let (host, target) = split(url).ok_or("address not allowed")?;
    if headers.iter().any(|(name, value)| [name, value].iter().any(|text| text.bytes().any(|c| c.is_ascii_control()))) {
        return Err("header not allowed");
    }
    let mut addresses: Vec<SocketAddr> = lookup_host((host, 443)).await.map_err(|_| "name not found")?.collect();
    if addresses.is_empty() || !addresses.iter().all(|address| is_public(address.ip())) {
        return Err("address not allowed");
    }
    addresses.sort_by_key(|address| address.is_ipv6()); // IPv6 often leads nowhere
    let mut reached = None;
    for address in addresses {
        if let Ok(Ok(stream)) = timeout(ONE_ADDRESS_WITHIN, dial(address)).await {
            reached = Some(stream);
            break;
        }
    }
    let name = ServerName::try_from(host.to_owned()).map_err(|_| "address not allowed")?;
    let mut stream = tls().map_err(|_| "no encryption")?.connect(name, reached.ok_or("not reached")?).await.map_err(|_| "no encryption")?;
    let mut request = format!("POST {target} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\nContent-Length: {}\r\n", body.len());
    headers.iter().for_each(|(name, value)| request.push_str(&format!("{name}: {value}\r\n")));
    request.push_str("\r\n");
    request.push_str(body);
    stream.write_all(request.as_bytes()).await.map_err(|_| "not sent")?;
    stream.flush().await.map_err(|_| "not sent")?;
    let mut answer = Vec::new();
    // Many servers close without saying goodbye; what has come until then counts.
    let _ = stream.take(LONGEST_ANSWER).read_to_end(&mut answer).await;
    read(&answer).ok_or("answer not understood")
}

/// Name and target of an https address without port, user or fragment.
fn split(url: &str) -> Option<(&str, &str)> {
    let rest = url.strip_prefix("https://")?;
    let end = rest.find(['/', '?']).unwrap_or(rest.len());
    let (host, target) = rest.split_at(end);
    let is_name = host.contains('.') && host.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'.') && host.parse::<IpAddr>().is_err();
    let is_plain = target.bytes().all(|c| c.is_ascii_graphic() && c != b'#');
    (is_name && is_plain).then_some((host, if target.starts_with('/') { target } else { "/" })).filter(|_| target.is_empty() || target.starts_with('/'))
}

fn read(answer: &[u8]) -> Option<(u16, Vec<u8>)> {
    let end = answer.windows(4).position(|four| four == b"\r\n\r\n")?;
    let head = std::str::from_utf8(&answer[..end]).ok()?;
    let (first, headers) = head.split_once("\r\n").unwrap_or((head, ""));
    let status = first.strip_prefix("HTTP/1.")?.split(' ').nth(1)?.parse().ok()?;
    let is_chunked = headers.lines().filter_map(|line| line.split_once(':')).any(|(name, value)| {
        name.eq_ignore_ascii_case("transfer-encoding") && value.trim().eq_ignore_ascii_case("chunked")
    });
    let body = &answer[end + 4..];
    Some((status, if is_chunked { join(body) } else { body.to_vec() }))
}

/// Puts the pieces of a chunked body together, as far as they are there.
fn join(mut body: &[u8]) -> Vec<u8> {
    let mut whole = Vec::new();
    while let Some(end) = body.windows(2).position(|two| two == b"\r\n") {
        let size = std::str::from_utf8(&body[..end]).ok().and_then(|line| usize::from_str_radix(line.split(';').next()?.trim(), 16).ok());
        let Some(piece) = size.filter(|size| *size > 0).and_then(|size| body.get(end + 2..)?.get(..size)) else { break };
        whole.extend_from_slice(piece);
        body = body.get(end + 2 + piece.len() + 2..).unwrap_or_default();
    }
    whole
}

/// Anything that is not clearly an ordinary address on the internet is refused.
fn is_public(address: IpAddr) -> bool {
    match address {
        IpAddr::V4(ip) => {
            let [a, b, c, _] = ip.octets();
            !(ip.is_private() || ip.is_loopback() || ip.is_link_local() || ip.is_multicast() || ip.is_documentation()
                || a == 0 || a >= 240 || (a == 100 && (64..128).contains(&b)) || (a == 192 && b == 0 && c == 0)
                || (a == 192 && b == 88 && c == 99) || (a == 198 && (b == 18 || b == 19)))
        }
        IpAddr::V6(ip) => {
            let [a, b, ..] = ip.segments();
            // Global unicast without the parts that are reserved, stand for examples or wrap an IPv4 address.
            a & 0xe000 == 0x2000 && !(a == 0x2001 && (b < 0x200 || b == 0xdb8)) && a != 0x2002 && a != 0x3fff
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_addresses_on_the_internet() {
        for ip in ["127.0.0.1", "10.1.2.3", "192.168.1.1", "172.16.0.1", "169.254.1.1", "100.64.0.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "198.18.0.1", "::1", "::", "fe80::1",
            "fd00::1", "::ffff:127.0.0.1", "2001:db8::1", "2002:7f00:1::", "2001::1", "64:ff9b::7f00:1"] {
            assert!(!is_public(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["1.1.1.1", "104.18.0.1", "100.128.0.1", "2606:4700::1", "2001:4860:4860::8888"] {
            assert!(is_public(ip.parse().unwrap()), "{ip}");
        }
    }

    #[test]
    fn addresses_that_are_taken() {
        assert_eq!(split("https://a.example.com/x/y?z=1"), Some(("a.example.com", "/x/y?z=1")));
        assert_eq!(split("https://a.example.com"), Some(("a.example.com", "/")));
        for url in ["http://a.example.com/", "https://1.2.3.4/", "https://localhost/", "https://a.example.com:8443/", "https://u@a.example.com/", "https://a.example.com/#x",
            "https://a.example.com/ x", "https://a.example.com/\r\nX: y", "https://[::1]/", "https:///x", "https://a.example.com?x"] {
            assert_eq!(split(url), None, "{url}");
        }
    }

    #[test]
    fn answers() {
        assert_eq!(read(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi"), Some((200, b"hi".to_vec())));
        assert_eq!(read(b"HTTP/1.1 201 Created\r\ntransfer-encoding: chunked\r\n\r\n3\r\nabc\r\n2;x=y\r\nde\r\n0\r\n\r\n"), Some((201, b"abcde".to_vec())));
        assert_eq!(read(b"HTTP/1.1 204 No Content\r\n\r\n"), Some((204, Vec::new())));
        assert_eq!((read(b"nonsense\r\n\r\n"), read(b"HTTP/1.1 200 OK\r\n")), (None, None));
    }

    #[test]
    fn nothing_is_sent_to_places_at_home() {
        assert_eq!(post("https://127.0.0.1/", &[], ""), Err("address not allowed"));
        assert_eq!(post("https://a.example.com/", &[("a".into(), "b\r\nc: d".into())], ""), Err("header not allowed"));
    }
}
