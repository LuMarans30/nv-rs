//! Activity JNI entry points for the native console editor.

use jni::{
    errors::ThrowRuntimeExAndDefault,
    objects::{JClass, JString},
    sys::jboolean,
    EnvUnowned,
};

#[no_mangle]
pub extern "system" fn Java_org_nvrs_android_GameActivity_nativeSubmitConsoleLine<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    line: JString<'a>,
) -> jboolean {
    env.with_env(|env| -> jni::errors::Result<_> {
        let line = line.try_to_string(env)?;
        Ok(engine_platform::console_editor::submit(line))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_org_nvrs_android_GameActivity_nativeCloseConsoleEditor<'a>(
    _: EnvUnowned<'a>,
    _: JClass<'a>,
) {
    engine_platform::console_editor::request_close();
}
