//! The Android game-text dialog. Only explicit submissions cross back to the game thread.

use crate::{android_activity, code_page};
use engine_core::units::platform::{TextEditor, TextPrompt};
use jni::{jni_sig, jni_str, JValue};
use std::sync::Mutex;
use winit::platform::android::activity::AndroidApp;

struct Session {
    menu: u32,
    id: i64,
    title: String,
    text: String,
    revision: i64,
    multiline: bool,
    max_len: usize,
    busy: bool,
    pending: Option<Vec<u8>>,
    error: Option<&'static str>,
}

struct State {
    last_id: i64,
    session: Option<Session>,
}

static STATE: Mutex<State> = Mutex::new(State {
    last_id: 0,
    session: None,
});

pub(crate) const BRIDGE: TextEditor = TextEditor {
    is_for,
    open,
    close,
    replace_text,
    set_multiline,
    take_submit,
    reject,
};

pub(crate) fn is_open() -> bool {
    STATE.lock().unwrap().session.is_some()
}

fn is_for(menu: u32) -> bool {
    STATE
        .lock()
        .unwrap()
        .session
        .as_ref()
        .is_some_and(|s| s.menu == menu)
}

fn decode(bytes: &[u8]) -> String {
    String::from_utf16_lossy(&code_page::game_page().to_wide(bytes))
}

fn open(menu: u32, prompt: TextPrompt) {
    let mut state = STATE.lock().unwrap();
    state.last_id += 1;
    state.session = Some(Session {
        menu,
        id: state.last_id,
        title: decode(&prompt.title),
        text: decode(&prompt.initial),
        revision: 1,
        multiline: prompt.multiline,
        max_len: prompt.max_len,
        busy: false,
        pending: None,
        error: None,
    });
    drop(state);
    android_activity::post(update_java);
}

fn close(menu: u32) {
    let mut state = STATE.lock().unwrap();
    if state.session.as_ref().is_some_and(|s| s.menu == menu) {
        state.session = None;
        drop(state);
        android_activity::post(update_java);
    }
}

fn replace_text(menu: u32, text: &[u8]) {
    let mut state = STATE.lock().unwrap();
    if let Some(s) = state.session.as_mut().filter(|s| s.menu == menu) {
        s.text = decode(text);
        s.revision += 1;
        s.pending = None;
        s.busy = false;
        s.error = None;
        drop(state);
        android_activity::post(update_java);
    }
}

fn set_multiline(menu: u32, multiline: bool) {
    let mut state = STATE.lock().unwrap();
    if let Some(s) = state
        .session
        .as_mut()
        .filter(|s| s.menu == menu && s.multiline != multiline)
    {
        s.multiline = multiline;
        drop(state);
        android_activity::post(update_java);
    }
}

pub fn submit(id: i64, revision: i64, text: &str) -> Result<(), &'static str> {
    let mut state = STATE.lock().unwrap();
    let Some(s) = state.session.as_mut().filter(|s| s.id == id) else {
        return Err("This prompt is no longer open.");
    };
    if revision != s.revision {
        return Err("The game changed this prompt's text. Review it and try again.");
    }
    if s.busy || d3d9_wgpu::is_suspended() {
        return Err("The game is busy. Try again in a moment.");
    }
    let units: Vec<_> = text.encode_utf16().take(s.max_len + 1).collect();
    if units.len() > s.max_len {
        return Err("This text is too long.");
    }
    if text
        .chars()
        .any(|c| c.is_control() && !(s.multiline && c == '\n'))
    {
        return Err("Use text without special control characters.");
    }
    let (bytes, unsupported) = code_page::game_page().to_ansi_units(&units, b'?', false);
    if unsupported {
        return Err("Some characters are not supported by the game's language.");
    }
    s.error = None;
    s.busy = true;
    s.pending = Some(bytes);
    Ok(())
}

fn take_submit(menu: u32) -> Option<(i64, Vec<u8>)> {
    if d3d9_wgpu::is_suspended() {
        return None;
    }
    let mut state = STATE.lock().unwrap();
    let s = state.session.as_mut().filter(|s| s.menu == menu)?;
    s.pending.take().map(|text| (s.id, text))
}

fn reject(id: i64, reason: &'static str) {
    let mut state = STATE.lock().unwrap();
    if let Some(s) = state.session.as_mut().filter(|s| s.id == id) {
        s.busy = false;
        s.error = Some(reason);
        drop(state);
        android_activity::post(update_java);
    }
}

fn update_java(app: &AndroidApp) {
    // Observe the latest state, in case the prompt closed or was replaced before we ran.
    let snapshot = STATE.lock().unwrap().session.as_mut().map(|s| {
        (
            s.id,
            s.revision,
            s.title.clone(),
            s.text.clone(),
            s.multiline,
            s.error.take(),
        )
    });
    let (id, revision, title, text, multiline, error) = snapshot.unwrap_or_default();
    let result = android_activity::call(app, |env, activity| {
        let title = env.new_string(&title)?;
        let text = env.new_string(&text)?;
        let error = env.new_string(error.unwrap_or(""))?;
        env.call_method(
            activity,
            jni_str!("setGameTextEditor"),
            jni_sig!("(JJLjava/lang/String;Ljava/lang/String;ZLjava/lang/String;)V"),
            &[
                JValue::Long(id),
                JValue::Long(revision),
                JValue::Object(&title),
                JValue::Object(&text),
                JValue::Bool(multiline),
                JValue::Object(&error),
            ],
        )?;
        Ok(())
    });
    if let Err(error) = result {
        eprintln!("Android text editor: {error}");
    }
}
