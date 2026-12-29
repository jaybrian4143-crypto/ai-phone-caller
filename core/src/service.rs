//! The AI services that a call can use, and what differs between them from outside.

use crate::google::{self, Google};
use crate::openai::{self, OpenAi};
use crate::protocol::{Command, Event, Incoming, Plan, Unreadable};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Service {
    OpenAi,
    Google,
}

/// Turns commands into the messages of one service, and its messages into events.
pub trait Dialect: Send {
    /// What the service is told as soon as the connection is open, unless it speaks first.
    fn greeting(&self) -> Option<String>;

    /// The messages for a command, and what is known at once without the service.
    fn put(&mut self, command: Command) -> (Vec<String>, Vec<Event>);

    fn understand(&mut self, text: &str) -> Result<Incoming, Unreadable>;
}

impl Service {
    /// The names are part of the interface to the app.
    pub fn named(name: &str) -> Option<Self> {
        match name {
            "openai" => Some(Self::OpenAi),
            "google" => Some(Self::Google),
            _ => None,
        }
    }

    /// Whether it is certain to say in time that somebody has started to speak.
    pub fn notices_speech(self) -> bool {
        self == Self::OpenAi
    }

    pub fn endpoint(self) -> &'static str {
        match self {
            Self::OpenAi => openai::ENDPOINT,
            Self::Google => google::ENDPOINT,
        }
    }

    /// The name and the content of the header with the key.
    pub(crate) fn credentials(self, api_key: &str) -> (&'static str, String) {
        match self {
            Self::OpenAi => ("authorization", format!("Bearer {api_key}")),
            Self::Google => ("x-goog-api-key", api_key.to_owned()), // never in the address, which others may write down
        }
    }

    pub(crate) fn dialect(self, plan: &Plan) -> Box<dyn Dialect> {
        match self {
            Self::OpenAi => Box::new(OpenAi::new(plan)),
            Self::Google => Box::new(Google::new(plan)),
        }
    }
}
