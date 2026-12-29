//! One connection to the AI service, served by a thread of its own. The call never waits for the
//! network: it only puts messages into one queue and takes events out of another.

use std::cell::RefCell;
use std::collections::VecDeque;
use std::io;
use std::net::SocketAddr;
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::thread;
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::{TcpSocket, TcpStream, lookup_host};
use tokio::sync::{Notify, mpsc};
use tokio::time::{interval, timeout};
use tokio_rustls::TlsConnector;
use tokio_rustls::rustls::crypto::ring;
use tokio_rustls::rustls::pki_types::ServerName;
use tokio_rustls::rustls::{ClientConfig, RootCertStore};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::error::ProtocolError;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::{Error, Message};
use tokio_tungstenite::{WebSocketStream, client_async};

use crate::conversation::{Conversation, LONGEST_QUEUE};
use crate::protocol::{Command, Event, Incoming, Plan, Unreadable, reason};
use crate::service::{Dialect, Service};

const CONNECT_WITHIN: Duration = Duration::from_secs(15);
/// Leaves time for the next address when the first one, often IPv6, leads nowhere.
const CONNECT_ONE_ADDRESS_WITHIN: Duration = Duration::from_secs(5);
const PING_EVERY: Duration = Duration::from_secs(10);
/// Every ping is answered, so a longer silence means that the network is gone.
const LONGEST_SILENCE: Duration = Duration::from_secs(20);
const CLOSE_WITHIN: Duration = Duration::from_secs(2);
const RECITE_READY_WITHIN: Duration = Duration::from_secs(20);
const RECITE_WITHIN: Duration = Duration::from_secs(40);
const RECITE_ATTEMPTS: u32 = 3;
/// Small, so that sound waits in our own queue, where it is noticed, and not unseen in the system.
const SYSTEM_BUFFER_BYTES: u32 = 64 * 1024;

/// Starts connecting. Wait for the readiness before the first step of the conversation. Dropping the
/// conversation closes the connection.
pub fn open(service: Service, endpoint: &str, api_key: &str, plan: Plan) -> io::Result<(Arc<Readiness>, Conversation)> {
    let (readiness, outgoing, events) = connect(service, endpoint, api_key, &plan)?;
    Ok((readiness, Conversation::new(outgoing, events, plan.answering, service.notices_speech())))
}

/// Lets the AI speak a text in advance, and waits for it. Returns the sound and its price, but only if
/// it was the text and nothing else.
pub fn recite(service: Service, endpoint: &str, api_key: &str, text: &str) -> Result<(Vec<u8>, f64), String> {
    let plan = Plan { instructions: "You read texts aloud.".into(), ..Plan::default() };
    let (readiness, commands, events) = connect(service, endpoint, api_key, &plan).map_err(|error| reason::connection(error.kind()))?;
    readiness.wait(RECITE_READY_WITHIN)?;
    let mut price = 0.0;
    for _ in 0..RECITE_ATTEMPTS {
        commands.try_send(Command::Say(text.to_owned())).map_err(|_| reason::connection("ended"))?;
        let deadline = Instant::now() + RECITE_WITHIN;
        let (mut sound, mut is_right) = (Vec::new(), false);
        loop {
            match events.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
                Ok(Event::Audio { pcm, .. }) => sound.extend(pcm),
                Ok(Event::Transcript { text: said, .. }) => is_right = is_same_text(&said, text),
                Ok(Event::ResponseDone { problem, cost_usd, .. }) => {
                    price += cost_usd;
                    match problem {
                        Some(problem) => return Err(problem),
                        None if is_right && !sound.is_empty() => return Ok((sound, price)),
                        None => break,
                    }
                }
                Ok(Event::Spent { cost_usd }) => price += cost_usd,
                Ok(Event::Error(reason) | Event::Closed(reason)) => return Err(reason),
                Ok(_) => {}
                Err(_) => return Err(reason::NOT_READY.into()),
            }
        }
    }
    Err(reason::NOT_AS_GIVEN.into())
}

/// Apart from punctuation, which cannot be heard.
fn is_same_text(said: &str, given: &str) -> bool {
    let letters = |text: &str| text.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect::<String>();
    letters(said) == letters(given)
}

type Line = (Arc<Readiness>, mpsc::Sender<Command>, Receiver<Event>);

fn connect(service: Service, endpoint: &str, api_key: &str, plan: &Plan) -> io::Result<Line> {
    let (outgoing, commands) = mpsc::channel(LONGEST_QUEUE);
    let (event_sender, events) = channel();
    let readiness = Arc::new(Readiness::default());
    let outlet = Outlet { events: event_sender, readiness: readiness.clone() };
    let (endpoint, api_key, dialect) = (endpoint.to_owned(), api_key.to_owned(), service.dialect(plan));
    thread::Builder::new().name("ai-connection".into()).spawn(move || {
        let reason = match tokio::runtime::Builder::new_current_thread().enable_all().build() {
            Ok(runtime) => runtime.block_on(serve(service, &endpoint, &api_key, dialect, commands, &outlet)),
            Err(error) => reason::connection(error.kind()),
        };
        outlet.fail(Event::Closed(reason.clone()), reason);
    })?;
    Ok((readiness, outgoing, events))
}

/// How connecting went, once that is known. The first result stays.
#[derive(Default)]
pub struct Readiness {
    settled: Mutex<Option<Result<(), String>>>,
    changed: Condvar,
}

impl Readiness {
    /// Returns when the connection is open and the settings have been accepted.
    pub fn wait(&self, limit: Duration) -> Result<(), String> {
        let settled = self.settled.lock().unwrap_or_else(PoisonError::into_inner);
        let (settled, _) =
            self.changed.wait_timeout_while(settled, limit, |settled| settled.is_none()).unwrap_or_else(PoisonError::into_inner);
        settled.clone().unwrap_or_else(|| Err(reason::NOT_READY.into()))
    }

    fn settle(&self, result: Result<(), String>) {
        self.settled.lock().unwrap_or_else(PoisonError::into_inner).get_or_insert(result);
        self.changed.notify_all();
    }
}

/// The side of the network thread.
struct Outlet {
    events: Sender<Event>,
    readiness: Arc<Readiness>,
}

impl Outlet {
    fn pass_on(&self, event: Event) {
        // Nobody listens any more once the call is over.
        let _ = self.events.send(event);
    }

    fn fail(&self, event: Event, reason: String) {
        self.readiness.settle(Err(reason));
        self.pass_on(event);
    }
}

impl Drop for Outlet {
    /// Also reached when the thread ends unexpectedly, so that nobody waits for it in vain.
    fn drop(&mut self) {
        self.readiness.settle(Err(reason::connection("the network thread ended")));
    }
}

/// Runs the connection to its end and tells why it ended.
async fn serve(
    service: Service,
    endpoint: &str,
    api_key: &str,
    dialect: Box<dyn Dialect>,
    mut commands: mpsc::Receiver<Command>,
    outlet: &Outlet,
) -> String {
    let socket = match timeout(CONNECT_WITHIN, call_service(service, endpoint, api_key)).await {
        Ok(Ok(socket)) => socket,
        Ok(Err(reason)) => return reason,
        Err(_) => return reason::connection("timed out"),
    };
    let (mut sink, mut stream) = socket.split();
    let unsent = RefCell::new(VecDeque::from_iter(dialect.greeting()));
    let dialect = RefCell::new(dialect);
    let wanted = Notify::new();

    let send = async {
        let mut ping = interval(PING_EVERY);
        loop {
            let next = unsent.borrow_mut().pop_front();
            let message = match next {
                Some(text) => Message::text(text),
                None => tokio::select! {
                    command = commands.recv() => match command {
                        Some(command) => {
                            let (messages, events) = dialect.borrow_mut().put(command);
                            events.into_iter().for_each(|event| outlet.pass_on(event));
                            unsent.borrow_mut().extend(messages);
                            continue;
                        }
                        None => {
                            let _ = timeout(CLOSE_WITHIN, sink.send(Message::Close(None))).await;
                            return "closed by this side".to_owned();
                        }
                    },
                    () = wanted.notified() => continue,
                    _ = ping.tick() => Message::Ping(Default::default()),
                },
            };
            if let Err(error) = sink.send(message).await {
                return describe(&error);
            }
        }
    };

    let understand = |text: &str| match dialect.borrow_mut().understand(text) {
        Ok(Incoming::Wanted(message)) => {
            unsent.borrow_mut().push_back(message);
            wanted.notify_one();
        }
        Ok(Incoming::Ready) => outlet.readiness.settle(Ok(())),
        Ok(Incoming::Events(events)) => events.into_iter().for_each(|event| match event {
            Event::Error(reason) => outlet.fail(Event::Error(reason.clone()), reason),
            event => outlet.pass_on(event),
        }),
        Err(Unreadable) => outlet.fail(Event::Error(reason::UNREADABLE.into()), reason::UNREADABLE.into()),
    };

    let receive = async {
        loop {
            match timeout(LONGEST_SILENCE, stream.next()).await {
                Err(_) => return reason::connection("no sign of life"),
                Ok(None) => return reason::connection("ended"),
                Ok(Some(Err(error))) => return describe(&error),
                Ok(Some(Ok(Message::Close(frame)))) => {
                    let code: u16 = frame.map_or(1005, |frame| frame.code.into());
                    return reason::connection(format_args!("closed by the service, code {code}"));
                }
                Ok(Some(Ok(Message::Text(text)))) => understand(&text),
                Ok(Some(Ok(Message::Binary(bytes)))) => understand(std::str::from_utf8(&bytes).unwrap_or_default()), // Google may do that
                Ok(Some(Ok(_))) => {} // pings and pongs
            }
        }
    };

    tokio::select! {
        reason = send => reason,
        reason = receive => reason,
    }
}

trait Transport: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Transport for T {}

async fn call_service(service: Service, endpoint: &str, api_key: &str) -> Result<WebSocketStream<Box<dyn Transport>>, String> {
    let mut request = endpoint.into_client_request().map_err(|error| describe(&error))?;
    let encrypted = request.uri().scheme_str() == Some("wss");
    let host = request.uri().host().unwrap_or_default().to_owned();
    let port = request.uri().port_u16().unwrap_or(if encrypted { 443 } else { 80 });
    // The key goes to the service that it is for and nowhere else. A stand-in for tests has to run on this computer.
    if endpoint == service.endpoint() {
        let (name, key) = service.credentials(api_key);
        let mut key = HeaderValue::from_str(&key).map_err(|_| reason::KEY_REJECTED)?;
        key.set_sensitive(true);
        request.headers_mut().insert(name, key);
    } else if host != "127.0.0.1" {
        return Err(reason::connection("address not allowed"));
    }

    let tcp = reach(&host, port).await.map_err(|error| reason::connection(error.kind()))?;
    let _ = tcp.set_nodelay(true); // sound is sent in small pieces
    let transport: Box<dyn Transport> = if encrypted {
        let name = ServerName::try_from(host).map_err(|_| reason::connection("invalid server name"))?;
        Box::new(tls()?.connect(name, tcp).await.map_err(|error| reason::connection(format_args!("encryption, {}", error.kind())))?)
    } else {
        Box::new(tcp)
    };
    match client_async(request, transport).await {
        Ok((socket, _)) => Ok(socket),
        Err(error) => Err(describe(&error)),
    }
}

async fn reach(host: &str, port: u16) -> io::Result<TcpStream> {
    let mut last = io::Error::from(io::ErrorKind::NotFound);
    for address in lookup_host((host, port)).await? {
        match timeout(CONNECT_ONE_ADDRESS_WITHIN, dial(address)).await {
            Ok(Ok(stream)) => return Ok(stream),
            Ok(Err(error)) => last = error,
            Err(_) => last = io::ErrorKind::TimedOut.into(),
        }
    }
    Err(last)
}

pub(crate) async fn dial(address: SocketAddr) -> io::Result<TcpStream> {
    let socket = if address.is_ipv4() { TcpSocket::new_v4() } else { TcpSocket::new_v6() }?;
    socket.set_send_buffer_size(SYSTEM_BUFFER_BYTES)?;
    socket.connect(address).await
}

pub(crate) fn tls() -> Result<TlsConnector, String> {
    let roots = RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() };
    // The provider is named explicitly: choosing one by itself can fail at run time.
    #[expect(deprecated, reason = "only lacks post-quantum key exchange; the replacement is hard to build for Android")]
    let provider = ring::default_provider();
    let config = ClientConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .map_err(|_| reason::connection("encryption is not available"))?
        .with_root_certificates(roots)
        .with_no_client_auth();
    Ok(TlsConnector::from(Arc::new(config)))
}

/// Uses fixed words instead of the library's text, which could contain parts of the request.
fn describe(error: &Error) -> String {
    match error {
        Error::Http(response) if response.status().as_u16() == 401 => reason::KEY_REJECTED.to_owned(),
        Error::Http(response) => reason::connection(format_args!("HTTP status {}", response.status().as_u16())),
        Error::Io(error) => reason::connection(error.kind()),
        Error::ConnectionClosed | Error::AlreadyClosed | Error::Protocol(ProtocolError::ResetWithoutClosingHandshake) => reason::connection("ended"),
        Error::Capacity(_) => reason::connection("a message was too large"),
        _ => reason::connection("protocol error"),
    }
}
