//! RFed's standard for the Android app (RFed-spec-next `RFed.md`, version 3):
//! JNI calls over app-links' `rfed_app`, the same facade the iOS binding
//! wraps (`retichat_rfed_*` there), and the router's propagation carrier on
//! the app's held link.
//!
//! > See DESIGN_PRINCIPLES.md — must be considered on every reply.
//!
//! Bytes cross as `ByteArray`, structure as JSON `String`. `null` or -1 means
//! an error, which `nativeLastError` names. A callback object's method runs
//! on a thread of the stack's: `RfedJsonCallback.onJson(String)`,
//! `RfedFlagCallback.onFlag(Boolean)`.

use std::sync::Arc;

use app_links::rfed::{self, Address, UploadInLxmfTerms};
use app_links::{rfed_app, AppLinks};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::{JNIEnv, JavaVM};
use lxmf_rust::ffi as lxmf;
use lxmf_rust::lxm_router::{CarriedUpload, CarrierDone, PropagationCarrier, UploadDone};
use reticulum_rust::ffi as rns;
use reticulum_rust::identity::Identity;

use super::{jbytes_to_vec, optional_jstring, vec_to_jbytes};

fn fail<T>(error: impl Into<String>, nothing: T) -> T {
    rns::set_error(error.into());
    nothing
}

fn out_string(env: &JNIEnv, value: String) -> jstring {
    env.new_string(value).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

fn identity(handle: jlong) -> Option<Identity> {
    rns::get_handle::<Identity>(handle as u64)
}

fn string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    if value.is_null() {
        return None;
    }
    env.get_string(value).ok().map(|s| s.into())
}

fn addresses(env: &JNIEnv, value: &JByteArray) -> Vec<Address> {
    if value.is_null() {
        return Vec::new();
    }
    jbytes_to_vec(env, value).chunks_exact(16).map(|c| c.try_into().expect("16 bytes")).collect()
}

/// A Kotlin callback object, called with JSON on a thread of the stack's.
fn json_callback(env: &JNIEnv, callback: &JObject) -> Result<Arc<dyn Fn(String) + Send + Sync>, String> {
    let jvm: JavaVM = env.get_java_vm().map_err(|e| format!("Failed to get JavaVM: {e}"))?;
    let callback: GlobalRef = env.new_global_ref(callback).map_err(|e| format!("Failed to keep the callback: {e}"))?;
    Ok(Arc::new(move |json: String| {
        let Ok(mut env) = jvm.attach_current_thread() else { return };
        let called = (|| -> jni::errors::Result<()> {
            let json = env.new_string(json)?;
            env.call_method(callback.as_obj(), "onJson", "(Ljava/lang/String;)V", &[JValue::Object(&json)])?;
            Ok(())
        })();
        if called.is_err() {
            let _ = env.exception_clear();
        }
    }))
}

/// A Kotlin callback object, called with one flag on a thread of the stack's.
fn flag_callback(env: &JNIEnv, callback: &JObject) -> Result<Arc<dyn Fn(bool) + Send + Sync>, String> {
    let jvm: JavaVM = env.get_java_vm().map_err(|e| format!("Failed to get JavaVM: {e}"))?;
    let callback: GlobalRef = env.new_global_ref(callback).map_err(|e| format!("Failed to keep the callback: {e}"))?;
    Ok(Arc::new(move |value: bool| {
        let Ok(mut env) = jvm.attach_current_thread() else { return };
        if env.call_method(callback.as_obj(), "onFlag", "(Z)V", &[JValue::Bool(value as jboolean)]).is_err() {
            let _ = env.exception_clear();
        }
    }))
}

/// The router's propagation carrier to the node whose identity hash is
/// `node_identity`, on the held link to its `rfed.link`, in the terms of
/// LXMF-rust's hook (the iOS binding has the same).
pub fn rfed_carrier(node_identity: &[u8], stamp_cost: u32) -> PropagationCarrier {
    let node_link = rfed::link_address(node_identity);
    PropagationCarrier {
        node: rfed::propagation_address(node_identity).to_vec(),
        stamp_cost,
        upload: Arc::new(move |pdata: Vec<u8>, done: UploadDone| {
            rfed::carry_upload(
                &node_link,
                pdata,
                Box::new(move |outcome| {
                    done(match outcome.in_lxmf_terms() {
                        UploadInLxmfTerms::Held => CarriedUpload::Held,
                        UploadInLxmfTerms::Refused(code) => CarriedUpload::Refused(code),
                        UploadInLxmfTerms::NotProved => CarriedUpload::NotProved,
                    })
                }),
            )
        }),
        get: Arc::new(move |data: Vec<u8>, done: CarrierDone| rfed::carry_get(&node_link, data, done)),
    }
}

/// `nativeRfedNode(nodeIdentity: ByteArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedNode(
    env: JNIEnv,
    _class: JClass,
    node_identity: JByteArray,
) -> jstring {
    let node = jbytes_to_vec(&env, &node_identity);
    if node.len() != 16 {
        return fail("node identity: 16 bytes wanted", std::ptr::null_mut());
    }
    out_string(&env, rfed_app::node(&node).to_string())
}

/// `nativeRfedRequest(json: String): ByteArray?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedRequest(
    mut env: JNIEnv,
    _class: JClass,
    object: JString,
) -> jbyteArray {
    match string(&mut env, &object).ok_or_else(|| "no request".to_owned()).and_then(|o| rfed_app::request(&o)) {
        Ok((_, data)) => vec_to_jbytes(&env, &data),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedRead(path: String, answer: ByteArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedRead(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    answer: JByteArray,
) -> jstring {
    let Some(path) = string(&mut env, &path) else { return fail("no path", std::ptr::null_mut()) };
    let answer = jbytes_to_vec(&env, &answer);
    out_string(&env, rfed_app::read(&path, &answer).to_string())
}

/// `nativeRfedReadPush(path: String, data: ByteArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedReadPush(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    data: JByteArray,
) -> jstring {
    let Some(path) = string(&mut env, &path) else { return fail("no path", std::ptr::null_mut()) };
    let data = jbytes_to_vec(&env, &data);
    out_string(&env, rfed_app::read_push(&path, &data).to_string())
}

/// `nativeRfedAfterHello(own: String, hello: String): String?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedAfterHello(
    mut env: JNIEnv,
    _class: JClass,
    own: JString,
    hello: JString,
) -> jstring {
    match (string(&mut env, &own), string(&mut env, &hello)) {
        (Some(own), Some(hello)) => match rfed_app::after_hello(&own, &hello) {
            Ok(after) => out_string(&env, after.to_string()),
            Err(e) => fail(e, std::ptr::null_mut()),
        },
        _ => fail("own and hello wanted", std::ptr::null_mut()),
    }
}

/// `nativeRfedSetHello(nodeLink: ByteArray, active: Boolean, since: Long, callback: RfedJsonCallback): Int`
/// (`since` below 0: none)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedSetHello(
    env: JNIEnv,
    _class: JClass,
    node_link: JByteArray,
    active: jboolean,
    since: jlong,
    callback: JObject,
) -> jint {
    let link = jbytes_to_vec(&env, &node_link);
    if link.len() != 16 {
        return fail("node link: 16 bytes wanted", -1);
    }
    match json_callback(&env, &callback) {
        Ok(answered) => {
            rfed_app::set_hello(&link, active != 0, (since >= 0).then_some(since as u64), answered);
            0
        }
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedClearHello(nodeLink: ByteArray): Int`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedClearHello(
    env: JNIEnv,
    _class: JClass,
    node_link: JByteArray,
) -> jint {
    AppLinks::set_link_opening(&jbytes_to_vec(&env, &node_link), None);
    0
}

/// `nativeRfedHelloAgain(nodeLink: ByteArray): Int` (1 when it went)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedHelloAgain(
    env: JNIEnv,
    _class: JClass,
    node_link: JByteArray,
) -> jint {
    AppLinks::repeat_opening(&jbytes_to_vec(&env, &node_link)) as jint
}

/// `nativeRfedSetCarrier(router: Long, nodeIdentity: ByteArray?, stampCost: Int): Int`:
/// the router's LXMF propagation on the held link to that node, each upload
/// stamped at `stampCost`, the cost the node takes an upload at on the link;
/// null removes it. 1 when a carrier reaches a node after the call, 0 when
/// none, -1 on error.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedSetCarrier(
    env: JNIEnv,
    _class: JClass,
    router: jlong,
    node_identity: JByteArray,
    stamp_cost: jint,
) -> jint {
    let node = if node_identity.is_null() { Vec::new() } else { jbytes_to_vec(&env, &node_identity) };
    let carrier = match node.len() {
        0 => None,
        16 => Some(rfed_carrier(&node, stamp_cost.max(0) as u32)),
        _ => return fail("node identity: 16 bytes wanted", -1),
    };
    match lxmf::router_set_propagation_carrier(router as u64, carrier) {
        Ok(reached) => reached.is_some() as jint,
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedPostStamp(channel: ByteArray, post: ByteArray, cost: Int): ByteArray?`
/// (an empty array when the cost is 0)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedPostStamp(
    env: JNIEnv,
    _class: JClass,
    channel: JByteArray,
    post: JByteArray,
    cost: jint,
) -> jbyteArray {
    let (channel, post) = (jbytes_to_vec(&env, &channel), jbytes_to_vec(&env, &post));
    match rfed_app::post_stamp(&channel, &post, cost.max(0) as u32) {
        Ok(Some(stamp)) => vec_to_jbytes(&env, &stamp),
        Ok(None) => vec_to_jbytes(&env, &[]),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedDistroRegister(distro: Long, devicePublicKey: ByteArray): ByteArray?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedDistroRegister(
    env: JNIEnv,
    _class: JClass,
    distro: jlong,
    device_public_key: JByteArray,
) -> jbyteArray {
    let Some(distro) = identity(distro) else { return fail("invalid distro handle", std::ptr::null_mut()) };
    match rfed_app::distro_register(&distro, &jbytes_to_vec(&env, &device_public_key)) {
        Ok(data) => vec_to_jbytes(&env, &data),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedDistroAnnounce(distro: Long, appData: ByteArray?, ratchet: ByteArray?): ByteArray?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedDistroAnnounce(
    env: JNIEnv,
    _class: JClass,
    distro: jlong,
    app_data: JByteArray,
    ratchet: JByteArray,
) -> jbyteArray {
    let Some(distro) = identity(distro) else { return fail("invalid distro handle", std::ptr::null_mut()) };
    let app_data = (!app_data.is_null()).then(|| jbytes_to_vec(&env, &app_data));
    let ratchet = (!ratchet.is_null()).then(|| jbytes_to_vec(&env, &ratchet)).filter(|r| !r.is_empty());
    match rfed_app::distro_announce(&distro, app_data.as_deref(), ratchet.as_deref()) {
        Ok(data) => vec_to_jbytes(&env, &data),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedDistroAnnounceWaits(distro: Long): Boolean`: whether the above
/// would wait now, as the Distro Address has no network stamp yet. It is being
/// made from then on.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedDistroAnnounceWaits(
    _env: JNIEnv,
    _class: JClass,
    distro: jlong,
) -> jboolean {
    let Some(distro) = identity(distro) else { return fail("invalid distro handle", 0) };
    match rfed_app::distro_announce_waits(&distro) {
        Ok(waits) => waits as jboolean,
        Err(e) => fail(e, 0),
    }
}

/// `nativeRfedDistroSync(message: ByteArray, cost: Int): ByteArray?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedDistroSync(
    env: JNIEnv,
    _class: JClass,
    message: JByteArray,
    cost: jint,
) -> jbyteArray {
    match rfed_app::distro_sync(&jbytes_to_vec(&env, &message), cost.max(0) as u32) {
        Ok(data) => vec_to_jbytes(&env, &data),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedOnPropagationHeard(callback: RfedJsonCallback): Int`: each node
/// whose `lxmf.propagation` announce is heard with LXMF's terms, its identity
/// hash (hex) to the callback (§8): the event the app hands its router the
/// carrier on. One for the process. 0, or -1.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOnPropagationHeard(
    env: JNIEnv,
    _class: JClass,
    callback: JObject,
) -> jint {
    match json_callback(&env, &callback) {
        Ok(heard) => {
            rfed_app::on_propagation_heard(heard);
            0
        }
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedOnNodeHeard(callback: RfedJsonCallback): Int`: each node's
/// `rfed.link` announce heard, a path response included, to the callback as
/// `{"node", "link", "name", "version", "backup", "usable", "hops"}` (hops null
/// when no path is held): home's, and the path response of the node home
/// named as the backup (`nativeRfedBackupNamed`). One for the process. 0, or -1.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOnNodeHeard(
    env: JNIEnv,
    _class: JClass,
    callback: JObject,
) -> jint {
    match json_callback(&env, &callback) {
        Ok(heard) => {
            rfed_app::on_node_heard(heard);
            0
        }
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedBackupNamed(link: ByteArray): String?`: the node at `link` that
/// home named as the backup (`/backup`), as `nativeRfedOnNodeHeard` gives a
/// node, when Reticulum holds its announce; else `"null"`, once its path is
/// asked for (`rfed_app::backup_named`). Null for a link that is not 16 bytes.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedBackupNamed(
    env: JNIEnv,
    _class: JClass,
    link: JByteArray,
) -> jstring {
    let link = jbytes_to_vec(&env, &link);
    if link.len() != 16 {
        return fail("link: 16 bytes wanted", std::ptr::null_mut());
    }
    out_string(&env, rfed_app::backup_named(&link).to_string())
}

/// `nativeRfedDistroAppData(announceName: ByteArray?): ByteArray?`: the app_data
/// of the Distro's announce, which the standard leaves to the clients (§5.2):
/// today's `[announce name | nil, nil, [SF_RFED_DISTRO]]`, the name cleaned
/// with the announce rules; none for an empty name.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedDistroAppData(
    env: JNIEnv,
    _class: JClass,
    announce_name: JByteArray,
) -> jbyteArray {
    let name = if announce_name.is_null() { Vec::new() } else { jbytes_to_vec(&env, &announce_name) };
    vec_to_jbytes(&env, &lxmf_rust::distro::distro_announce_app_data((!name.is_empty()).then_some(&name[..])))
}

/// `nativeRfedNewIdentity(): ByteArray?`: a new identity's 64-byte private key, for the alias.
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedNewIdentity(
    env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    match Identity::new(true).get_private_key() {
        Ok(key) => vec_to_jbytes(&env, &key),
        Err(e) => fail(e, std::ptr::null_mut()),
    }
}

/// `nativeRfedWakeAddress(alias: Long): String?` (hex)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedWakeAddress(
    env: JNIEnv,
    _class: JClass,
    alias: jlong,
) -> jstring {
    match identity(alias).and_then(|alias| rfed_app::wake_address(&alias)) {
        Some(address) => out_string(&env, rfed_app::hex(&address)),
        None => fail("invalid alias handle", std::ptr::null_mut()),
    }
}

/// `nativeRfedOpenWake(alias: Long, encrypted: ByteArray, home: ByteArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOpenWake(
    env: JNIEnv,
    _class: JClass,
    alias: jlong,
    encrypted: JByteArray,
    home: JByteArray,
) -> jstring {
    let Some(alias) = identity(alias) else { return fail("invalid alias handle", std::ptr::null_mut()) };
    let opened = rfed_app::open_wake(&alias, &jbytes_to_vec(&env, &encrypted), &addresses(&env, &home));
    out_string(&env, opened)
}

/// `nativeRfedHostWake(alias: Long, home: ByteArray, callback: RfedJsonCallback): Int`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedHostWake(
    env: JNIEnv,
    _class: JClass,
    alias: jlong,
    home: JByteArray,
    callback: JObject,
) -> jint {
    let Some(alias) = identity(alias) else { return fail("invalid alias handle", -1) };
    let on_wake = match json_callback(&env, &callback) {
        Ok(on_wake) => on_wake,
        Err(e) => return fail(e, -1),
    };
    match rfed_app::host_wake(&alias, addresses(&env, &home), on_wake) {
        Ok(_) => 0,
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedAnnounceWake(alias: Long, interfaces: String?): Int` (one name a line; null: all up)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedAnnounceWake(
    mut env: JNIEnv,
    _class: JClass,
    alias: jlong,
    interfaces: JString,
) -> jint {
    let Some(address) = identity(alias).and_then(|alias| rfed_app::wake_address(&alias)) else {
        return fail("invalid alias handle", -1);
    };
    let names: Vec<String> = match optional_jstring(&mut env, &interfaces) {
        Some(lines) => lines.lines().map(str::to_owned).collect(),
        None => reticulum_rust::transport::Transport::online_interface_names(),
    };
    match AppLinks::announce_held(&address, None, &names) {
        Ok(count) => count as jint,
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedBridgeToken(bridge: ByteArray, alias: Long, token: String?, environment: String?, callback: RfedJsonCallback): Int`
/// (`token` null: `/unregister`)
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedBridgeToken(
    mut env: JNIEnv,
    _class: JClass,
    bridge: JByteArray,
    alias: jlong,
    token: JString,
    environment: JString,
    callback: JObject,
) -> jint {
    let Some(alias) = identity(alias) else { return fail("invalid alias handle", -1) };
    let token = optional_jstring(&mut env, &token);
    let environment = optional_jstring(&mut env, &environment);
    let done = match json_callback(&env, &callback) {
        Ok(done) => done,
        Err(e) => return fail(e, -1),
    };
    let bridge = jbytes_to_vec(&env, &bridge);
    match rfed_app::bridge_token(&bridge, &alias, token.as_deref().map(|t| (t, environment.as_deref())), done) {
        Ok(()) => 0,
        Err(e) => fail(e, -1),
    }
}

/// `nativeRfedOldTokenRemoval(bridge: ByteArray, apple: Boolean, device: ByteArray, callback: RfedFlagCallback): Int`
#[no_mangle]
pub extern "system" fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOldTokenRemoval(
    env: JNIEnv,
    _class: JClass,
    bridge: JByteArray,
    apple: jboolean,
    device: JByteArray,
    callback: JObject,
) -> jint {
    let proved = match flag_callback(&env, &callback) {
        Ok(proved) => proved,
        Err(e) => return fail(e, -1),
    };
    let (bridge, device) = (jbytes_to_vec(&env, &bridge), jbytes_to_vec(&env, &device));
    match rfed_app::old_token_removal(&bridge, apple != 0, &device, proved) {
        Ok(()) => 0,
        Err(e) => fail(e, -1),
    }
}
