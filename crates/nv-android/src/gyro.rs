//! Activity JNI entry points for the Android sensor thread and lifecycle resets.

use jni::{
    objects::JClass,
    sys::{jfloat, jint, jlong},
    EnvUnowned,
};

#[no_mangle]
pub extern "system" fn Java_org_nvrs_android_GameActivity_nativeGyroSample<'a>(
    _: EnvUnowned<'a>,
    _: JClass<'a>,
    timestamp_ns: jlong,
    x: jfloat,
    y: jfloat,
    z: jfloat,
    gx: jfloat,
    gy: jfloat,
    gz: jfloat,
    rotation: jint,
) {
    engine_platform::gyro::sample(timestamp_ns, [x, y, z], [gx, gy, gz], rotation);
}

#[no_mangle]
pub extern "system" fn Java_org_nvrs_android_GameActivity_nativeGyroReset<'a>(
    _: EnvUnowned<'a>,
    _: JClass<'a>,
) {
    engine_platform::gyro::reset();
}
