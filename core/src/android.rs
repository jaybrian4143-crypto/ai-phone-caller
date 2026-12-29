//! The native methods of the Java class `dev.aiphonecaller.core.Core`. Errors and panics in here
//! become Java exceptions, so they end a call but never the process.

use std::sync::Arc;
use std::time::Duration;

use jni::errors::{Error, ThrowRuntimeExAndDefault};
use jni::objects::{JByteArray, JClass, JObjectArray, JShortArray, JString};
use jni::sys::{jboolean, jint, jlong, jshort};
use jni::{Env, EnvUnowned};

use crate::assistants::Desk;
use crate::connection::{Readiness, open, recite};
use crate::conversation::{Conversation, FRAME_BYTES, Progress};
use crate::calls::{self, Standing};
use crate::protocol::{Answering, Plan, Recital};
use crate::service::Service;
use crate::{audio, ringing, summary};

struct Session {
    readiness: Arc<Readiness>,
    conversation: Conversation,
}

/// # Safety
/// `handle` must come from `open` and must not have been closed. The Java class guarantees both, and
/// that no two threads use a session at the same time.
unsafe fn session<'a>(handle: jlong) -> &'a mut Session {
    unsafe { &mut *(handle as *mut Session) }
}

fn named(env: &mut Env<'_>, service: &JString<'_>) -> Result<Service, Error> {
    Ok(Service::named(&service.try_to_string(env)?).expect("a service that is known"))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_open<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    api_key: JString<'local>,
    instructions: JString<'local>,
    topic: JString<'local>,
    opening: JString<'local>,
    opening_sound: JByteArray<'local>,
    not_available: JString<'local>,
    not_available_sound: JByteArray<'local>,
) -> jlong {
    env.with_env(|env| -> Result<jlong, Error> {
        let (service, api_key) = (named(env, &service)?, api_key.try_to_string(env)?);
        let answering = if opening.is_null() {
            None
        } else {
            Some(Answering {
                opening: Recital { text: opening.try_to_string(env)?, pcm: env.convert_byte_array(&opening_sound)? },
                not_available: Recital { text: not_available.try_to_string(env)?, pcm: env.convert_byte_array(&not_available_sound)? },
            })
        };
        let plan = Plan { instructions: instructions.try_to_string(env)?, topic: topic.try_to_string(env)?, answering };
        let (readiness, conversation) = open(service, service.endpoint(), &api_key, plan).expect("a network thread");
        Ok(Box::into_raw(Box::new(Session { readiness, conversation })) as jlong)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Lets the AI speak a text in advance. Returns null and puts the reason into `problem` when that has failed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_recite<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    api_key: JString<'local>,
    text: JString<'local>,
    problem: JObjectArray<'local, JString<'local>>,
) -> JByteArray<'local> {
    env.with_env(|env| -> Result<JByteArray<'local>, Error> {
        let service = named(env, &service)?;
        match recite(service, service.endpoint(), &api_key.try_to_string(env)?, &text.try_to_string(env)?) {
            Ok((sound, _)) => env.byte_array_from_slice(&sound),
            Err(reason) => {
                let reason = env.new_string(reason)?;
                problem.set_element(env, 0, reason)?;
                Ok(JByteArray::null())
            }
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Returns null when the AI is ready, otherwise the reason why it is not.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_awaitReady<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    seconds: jint,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, Error> {
        let limit = Duration::from_secs(seconds.max(0) as u64);
        match unsafe { session(handle) }.readiness.wait(limit) {
            Ok(()) => Ok(JString::null()),
            Err(reason) => env.new_string(reason),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_step<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    heard: JByteArray<'local>,
    spoken: JByteArray<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let mut input = [0; FRAME_BYTES];
        let mut output = [0; FRAME_BYTES];
        heard.get_region(env, 0, &mut input)?;
        let progress = unsafe { session(handle) }.conversation.step(&input.map(i8::cast_unsigned), &mut output);
        spoken.set_region(env, 0, &output.map(u8::cast_signed))?;
        Ok(number(progress))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Like `step`, for the time when there is no sound.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_check<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    env.with_env(|_| -> Result<jint, Error> { Ok(number(unsafe { session(handle) }.conversation.check())) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn number(progress: Progress) -> jint {
    match progress {
        Progress::GoingOn => 0,
        Progress::EndedByAi => 1,
        Progress::ConnectionLost => 2,
    }
}

/// The user does not take the call that the AI wanted to put through.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_refuseConnection<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    env.with_env(|_| -> Result<(), Error> {
        unsafe { session(handle) }.conversation.refuse_connection();
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// A note for the AI from an assistant that follows the call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_guide<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    note: JString<'local>,
    at_once: jboolean,
) {
    env.with_env(|env| -> Result<(), Error> {
        let note = note.try_to_string(env)?;
        unsafe { session(handle) }.conversation.guide(&note, at_once);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Ends the call from outside, with a goodbye.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_wrapUp<'local>(mut env: EnvUnowned<'local>, _class: JClass<'local>, handle: jlong) {
    env.with_env(|_| -> Result<(), Error> {
        unsafe { session(handle) }.conversation.wrap_up();
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Lets the last words of the other party be written down after the call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_finish<'local>(mut env: EnvUnowned<'local>, _class: JClass<'local>, handle: jlong) {
    env.with_env(|_| -> Result<(), Error> {
        unsafe { session(handle) }.conversation.finish();
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// The last step: nobody waits for the AI any longer.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_conclude<'local>(mut env: EnvUnowned<'local>, _class: JClass<'local>, handle: jlong) {
    env.with_env(|_| -> Result<(), Error> {
        unsafe { session(handle) }.conversation.conclude();
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// 1 when everything that was said has been written down, as far as that is possible.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_isComplete<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    env.with_env(|_| -> Result<jint, Error> { Ok(unsafe { session(handle) }.conversation.is_complete().into()) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The question to the language model about a finished call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_summaryRequest<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    task: JString<'local>,
    transcript: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, Error> {
        let request = summary::request(named(env, &service)?, &task.try_to_string(env)?, &transcript.try_to_string(env)?);
        env.new_string(request)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// The checked summary, or null when the response holds none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_checkSummary<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    response: JString<'local>,
    transcript: JString<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, Error> {
        match summary::check(named(env, &service)?, &response.try_to_string(env)?, &transcript.try_to_string(env)?) {
            Some(summary) => env.new_string(summary),
            None => Ok(JString::null()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Returns topics, items and texts in turn, or null when nothing has happened since the last call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_takeLog<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JObjectArray<'local, JString<'local>> {
    env.with_env(|env: &mut Env<'local>| -> Result<_, Error> {
        let log = unsafe { session(handle) }.conversation.take_log();
        if log.is_empty() {
            return Ok(JObjectArray::<JString>::null());
        }
        let result = JObjectArray::<JString>::new(env, log.len() * 3, JString::null())?;
        for (i, news) in log.iter().enumerate() {
            for (j, part) in [news.topic.name(), &news.item, &news.text].into_iter().enumerate() {
                let part = env.new_string(part)?;
                result.set_element(env, i * 3 + j, part)?;
            }
        }
        Ok(result)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_close<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    env.with_env(|_| -> Result<(), Error> {
        drop(unsafe { Box::from_raw(handle as *mut Session) });
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_callStanding<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
    ours: JString<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let (dump, ours) = (env.convert_byte_array(&dump)?, ours.try_to_string(env)?);
        Ok(calls::standing(&String::from_utf8_lossy(&dump), &ours) as jint)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// 1 when this call rings and there is no other.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_ringsAlone<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
    id: JString<'local>,
    app: JString<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let (dump, id) = (env.convert_byte_array(&dump)?, id.try_to_string(env)?);
        let app = if app.is_null() { None } else { Some(app.try_to_string(env)?) };
        Ok(calls::rings_alone(&String::from_utf8_lossy(&dump), &id, app.as_deref()).into())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// 1 when this call is being placed in that app and there is no other.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_placedAlone<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
    id: JString<'local>,
    app: JString<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let (dump, id, app) = (env.convert_byte_array(&dump)?, id.try_to_string(env)?, app.try_to_string(env)?);
        Ok(calls::placed_alone(&String::from_utf8_lossy(&dump), &id, &app).into())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Whether there is no other call than this one.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_isOnlyCall<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
    id: JString<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let (dump, id) = (env.convert_byte_array(&dump)?, id.try_to_string(env)?);
        Ok(calls::is_only(&String::from_utf8_lossy(&dump), &id).into())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Returns null unless exactly one call is being placed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_placedCall<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, Error> {
        let dump = env.convert_byte_array(&dump)?;
        match calls::placed(&String::from_utf8_lossy(&dump)) {
            Some(id) => env.new_string(id),
            None => Ok(JString::null()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// 1 when there is any call, 0 when there is none, -1 when that cannot be told.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_phoneOccupied<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dump: JByteArray<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let dump = env.convert_byte_array(&dump)?;
        Ok(calls::occupied(&String::from_utf8_lossy(&dump)).map_or(-1, jint::from))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_endStep<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    standing: jint,
    sent: jint,
    since_sent_ms: jlong,
    elapsed_ms: jlong,
) -> jint {
    env.with_env(|_| -> Result<jint, Error> {
        Ok(calls::end_step(Standing::from_number(standing), sent, since_sent_ms, elapsed_ms) as jint)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_ringStep<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    facts: jint,
    ringing_ms: jlong,
    wait_ms: jlong,
) -> jint {
    env.with_env(|_| -> Result<jint, Error> { Ok(ringing::step(facts, ringing_ms, wait_ms) as jint) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_level<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    frame: JByteArray<'local>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> { Ok(audio::level(&env.convert_byte_array(&frame)?)) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_toCallFormat<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    frame: JByteArray<'local>,
    output: JShortArray<'local>,
    previous: jshort,
) -> jshort {
    env.with_env(|env| -> Result<jshort, Error> {
        let mut input = [0; FRAME_BYTES];
        let mut converted = [0; FRAME_BYTES / 2 * audio::EXPANSION];
        frame.get_region(env, 0, &mut input)?;
        let last = audio::to_call_format(&input.map(i8::cast_unsigned), &mut converted, previous);
        output.set_region(env, 0, &converted)?;
        Ok(last)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_openDesk<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    origin: JString<'local>,
    stored: JString<'local>,
    tools: JString<'local>,
) -> jlong {
    env.with_env(|env| -> Result<jlong, Error> {
        let desk = Desk::new(&origin.try_to_string(env)?, &stored.try_to_string(env)?, &tools.try_to_string(env)?);
        Ok(Box::into_raw(Box::new(desk)) as jlong)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Sends something to an address on the internet that somebody else has named. Returns the status, or 0 with the reason in
/// `answer[0]`; otherwise the body, base64, is there. Takes up to ten seconds.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_post<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    letter: JString<'local>,
    answer: JObjectArray<'local, JString<'local>>,
) -> jint {
    env.with_env(|env| -> Result<jint, Error> {
        let letter: serde_json::Value = serde_json::from_str(&letter.try_to_string(env)?).unwrap_or_default();
        let text = |value: &serde_json::Value| value.as_str().unwrap_or_default().to_owned();
        let headers: Vec<_> = letter["headers"].as_array().into_iter().flatten().map(|pair| (text(&pair[0]), text(&pair[1]))).collect();
        let (status, body) = match crate::post::post(&text(&letter["url"]), &headers, &text(&letter["body"])) {
            Ok((status, body)) => (status, base64::Engine::encode(&base64::engine::general_purpose::STANDARD, body)),
            Err(reason) => (0, reason.to_owned()),
        };
        let body = env.new_string(body)?;
        answer.set_element(env, 0, body)?;
        Ok(status.into())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// The Java class never closes a desk and uses it from one thread at a time.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aiphonecaller_core_Core_deskCommand<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    desk: jlong,
    command: JByteArray<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<JString<'local>, Error> {
        let command = env.convert_byte_array(&command)?;
        let answer = unsafe { &mut *(desk as *mut Desk) }.command(&command);
        env.new_string(answer)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
