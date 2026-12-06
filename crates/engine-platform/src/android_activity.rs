//! Dispatch calls to the NativeActivity's Java UI thread.

use jni::objects::JObject;
use std::sync::OnceLock;
use winit::platform::android::activity::AndroidApp;

static APP: OnceLock<AndroidApp> = OnceLock::new();

pub(crate) fn set_app(app: AndroidApp) {
    let _ = APP.set(app);
}

pub(crate) fn app() -> Option<&'static AndroidApp> {
    APP.get()
}

pub(crate) fn vm(app: &AndroidApp) -> jni::JavaVM {
    // SAFETY: the activity's VM lives for the process.
    unsafe { jni::JavaVM::from_raw(app.vm_as_ptr().cast()) }
}

pub(crate) fn post(callback: fn(&AndroidApp)) {
    if let Some(app) = app() {
        app.run_on_java_main_thread(Box::new(move || callback(app)));
    }
}

pub(crate) fn call<T>(
    app: &AndroidApp,
    callback: impl FnOnce(&mut jni::Env<'_>, &JObject<'_>) -> jni::errors::Result<T>,
) -> jni::errors::Result<T> {
    vm(app).attach_current_thread(|env| {
        // SAFETY: AndroidApp owns a global reference to the activity.
        let activity = unsafe { JObject::from_raw(env, app.activity_as_ptr().cast()) };
        let result = callback(env, &activity);
        if env.exception_check() {
            env.exception_describe();
            env.exception_clear();
        }
        result
    })
}
