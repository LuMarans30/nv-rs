//! Activity JNI entry point for in-game text prompts.

use jni::{
    errors::ThrowRuntimeExAndDefault,
    objects::{JClass, JString},
    sys::{jlong, jstring},
    EnvUnowned,
};

#[no_mangle]
pub extern "system" fn Java_org_nvrs_android_GameActivity_nativeSubmitGameText<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    session: jlong,
    revision: jlong,
    text: JString<'a>,
) -> jstring {
    env.with_env(|env| -> jni::errors::Result<_> {
        match engine_platform::text_editor::submit(session, revision, &text.try_to_string(env)?) {
            Ok(()) => Ok(std::ptr::null_mut()),
            Err(reason) => Ok(env.new_string(reason)?.into_raw()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
