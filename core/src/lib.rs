//! The part of the AI phone caller that does not depend on Android: the connection to the AI
//! service, the course of a conversation, which call may be answered or ended, the check of its summary, and the arithmetic on sound.
//!
//! Android itself is only reachable through Java, so the app keeps a thin Java shell that opens
//! the audio, dials and hangs up. `android` is the bridge between the two.

pub mod assistants;
pub mod audio;
pub mod calls;
pub mod connection;
pub mod conversation;
pub mod errands;
pub mod events;
pub mod google;
pub mod openai;
pub mod post;
pub mod protocol;
pub mod ringing;
pub mod service;
pub mod summary;

#[cfg(target_os = "android")]
mod android;
