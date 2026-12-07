//! A fixed vocabulary projection of the pinned runtime. Never retains raw events,
//! addresses, identities, payloads or error strings. Missing observations are not success.
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::{Mutex, OnceLock},
    time::Instant,
};
use tracing::{
    Event, Subscriber,
    field::{Field, Visit},
};
use tracing_subscriber::{Layer, layer::SubscriberExt};

#[derive(Default)]
struct State {
    counters: BTreeMap<&'static str, u64>,
    events: VecDeque<Value>,
}
static STATE: OnceLock<Mutex<State>> = OnceLock::new();
static START: OnceLock<Instant> = OnceLock::new();
fn record(code: &'static str) {
    let mut state = STATE.get_or_init(Default::default).lock().unwrap();
    let count = state.counters.entry(code).or_default();
    *count = count.saturating_add(1);
    if state.events.len() == 96 {
        state.events.pop_front();
    }
    state.events.push_back(json!({"elapsedMs":START.get_or_init(Instant::now).elapsed().as_millis() as u64,"stage":code}));
}
fn category(message: &str) -> Option<&'static str> {
    // The SDK embeds its relay URL in these pinned messages. Map only the
    // status prefix, discard the entire dynamic message immediately.
    for (prefix, code) in [
        ("Connecting to '", "relay_connecting"),
        ("Connected to '", "relay_connected"),
        ("Disconnected from '", "relay_disconnected"),
        ("Completely disconnected from '", "relay_terminated"),
    ] {
        if message.starts_with(prefix) {
            return Some(code);
        }
    }
    Some(match message {
        "STUN observation succeeded" => "stun_succeeded",
        "NAT traversal failed" | "NAT traversal failed (suppressed by warn-rate-limit)" => {
            "traversal_failed"
        }
        "nostr notify loop entered" => "relay_notify_started",
        "nostr notify loop received first event" => "relay_notification_received",
        "nostr notification channel closed; notify loop exiting" => "relay_notify_closed",
        "nostr notification channel lagged; advert/signal events dropped" => "relay_notify_lagged",
        "failed to subscribe to Nostr discovery relays" => "relay_subscribe_failed",
        "Nostr discovery relay subscribe timed out" => "relay_subscribe_timeout",
        "failed to publish Nostr inbox relay list" => "relay_inbox_publish_failed",
        "Nostr inbox relay publish timed out" => "relay_inbox_publish_timeout",
        "failed to publish traversal advert" => "relay_advert_publish_failed",
        "Nostr traversal advert publish timed out" => "relay_advert_publish_timeout",
        "advert: resolved" => "peer_advert_resolved",
        "Failed to resolve Nostr advert endpoints for configured peer" => "peer_advert_failed",
        "Started Nostr UDP NAT traversal attempt" => "traversal_attempt",
        "traversal: initiator starting" => "traversal_initiator_started",
        "traversal: signal relays resolved against the client pool" => "signal_relays_resolved",
        "public-udp-addr: ephemeral bind failed" => "stun_bind_failed",
        "public-udp-addr: STUN failed"
        | "stun observation failed, falling back to LAN-only addresses" => "stun_failed",
        "traversal: initiator STUN observed" => "stun_initiator_observed",
        "traversal: responder STUN observed" => "stun_responder_observed",
        "traversal: offer sent" => "signal_offer_sent",
        "traversal: offer received" => "signal_offer_received",
        "traversal: answer sent" => "signal_answer_sent",
        "traversal: answer received" => "signal_answer_received",
        "traversal: initiator punch succeeded" | "traversal: responder punch succeeded" => {
            "punch_succeeded"
        }
        "traversal: responder punch failed" => "punch_failed",
        "traversal: significant peer clock skew observed" => "peer_clock_skew",
        _ => return None,
    })
}
#[derive(Default)]
struct Visitor {
    code: Option<&'static str>,
    error: Option<&'static str>,
}
fn error_category(error: &str) -> &'static str {
    if error.contains("has no overlay advert") {
        "error_missing_advert"
    } else if error.contains("does not contain udp:nat") {
        "error_missing_nat_endpoint"
    } else if error.contains("no usable traversal relays") {
        "error_missing_relays"
    } else if error.contains("signal timeout") {
        "error_signal_timeout"
    } else if error.contains("traversal attempt timed out") {
        "error_punch_timeout"
    } else if error.contains("timed out") {
        "error_timeout"
    } else if error.contains("dns lookup failed")
        || error.contains("resolve")
        || error.contains("dns")
    {
        "error_dns"
    } else if error.contains("no address for") {
        "error_no_usable_address"
    } else if let Some(errno) = stun_errno(error) {
        match errno {
            97 | 47 => "error_address_family",
            100 | 101 | 113 | 51 | 65 => "error_unreachable",
            1 | 13 => "error_not_permitted",
            111 => "error_refused",
            _ => "error_os_other",
        }
    } else if error.contains("refused") || error.contains("Permission denied") {
        "error_refused"
    } else if error.contains("stun failed") {
        "error_stun"
    } else if error.contains("protocol error") {
        "error_protocol"
    } else {
        "error_other_redacted"
    }
}
/// The pinned fork reports STUN send failures as fixed text carrying only the
/// OS error number; any other wording is not interpreted.
fn stun_errno(error: &str) -> Option<i32> {
    let digits = error.strip_prefix("stun failed: send failed errno=")?;
    digits.parse().ok()
}
impl Visit for Visitor {
    fn record_debug(&mut self, field: &Field, value: &dyn std::fmt::Debug) {
        // Only a pinned static message is interpreted; every dynamic field is ignored.
        if field.name() == "message" {
            self.code = category(&format!("{value:?}"));
        } else if field.name() == "error" {
            self.error = Some(error_category(&format!("{value:?}")));
        }
    }
}
struct Categories;
impl<S: Subscriber> Layer<S> for Categories {
    fn enabled(
        &self,
        meta: &tracing::Metadata<'_>,
        _: tracing_subscriber::layer::Context<'_, S>,
    ) -> bool {
        meta.target() == "nostr_relay_pool::relay::inner"
            || meta.target().starts_with("fips::nostr")
            || meta.target().starts_with("fips::node::lifecycle")
    }
    fn on_event(&self, event: &Event<'_>, _: tracing_subscriber::layer::Context<'_, S>) {
        let mut visitor = Visitor::default();
        event.record(&mut visitor);
        if let Some(code) = visitor.code {
            record(code);
            if let Some(error) = visitor.error {
                record(error);
            }
        }
    }
}
pub fn install() {
    static INSTALLED: OnceLock<bool> = OnceLock::new();
    INSTALLED.get_or_init(|| {
        tracing::subscriber::set_global_default(tracing_subscriber::registry().with(Categories))
            .is_ok()
    });
}
fn counts(reply: &Value, array: &str, fields: &[&str]) -> Vec<Value> {
    reply
        .pointer(&format!("/data/{array}"))
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .take(16)
        .map(|item| {
            let mut safe = serde_json::Map::new();
            for field in fields {
                if let Some(value) = item.get(*field).and_then(Value::as_u64) {
                    safe.insert((*field).into(), json!(value));
                }
            }
            if let Some(state) = item.get("handshake_state").and_then(Value::as_str) {
                safe.insert(
                    "handshakeState".into(),
                    json!(match state {
                        "initial" => "initial",
                        "sent_msg1" => "sent_msg1",
                        "sent_msg2" => "sent_msg2",
                        "established" => "established",
                        "failed" => "failed",
                        "complete" => "complete",
                        _ => "other_redacted",
                    }),
                );
            }
            safe.into()
        })
        .collect()
}
pub fn snapshot<E>(inspection: Value, mut query: impl FnMut(&str) -> Result<Value, E>) -> Value {
    let mut out = json!({"runtime":"fips-0.5.0/730cd985/android-bridge-diagnostics-v1",
        "identity":"private persistent transport identity; redacted",
        "engine":match inspection.get("state").and_then(Value::as_str) { Some("running")=>"running",Some("starting")=>"starting",Some("notInstalled")=>"stopped",_=>"failed" }});
    for (command, array, fields) in [
        (
            "show_transports",
            "transports",
            &[
                "packets_sent",
                "packets_recv",
                "bytes_sent",
                "bytes_recv",
                "send_errors",
                "recv_errors",
            ][..],
        ),
        (
            "show_connections",
            "connections",
            &["resend_count", "idle_ms"][..],
        ),
    ] {
        out[array] = match query(command) {
            Ok(reply) if reply.get("status").and_then(Value::as_str) == Some("ok") => {
                if array == "transports" {
                    let items = reply
                        .pointer("/data/transports")
                        .and_then(Value::as_array)
                        .cloned()
                        .unwrap_or_default();
                    let wrapped = json!({"data":{"transports":items.into_iter().map(|t|t.get("stats").cloned().unwrap_or(Value::Null)).collect::<Vec<_>>()}});
                    json!({"state":"observed","items":counts(&wrapped,array,fields)})
                } else {
                    json!({"state":"observed","items":counts(&reply,array,fields)})
                }
            }
            _ => json!({"state":"unavailable"}),
        };
    }
    out["authenticatedPeers"] = match query("show_peers") {
        Ok(reply) if reply.get("status").and_then(Value::as_str) == Some("ok") => json!(
            reply
                .pointer("/data/peers")
                .and_then(Value::as_array)
                .map(|p| p
                    .iter()
                    .filter(|v| v.get("connectivity").and_then(Value::as_str) == Some("connected"))
                    .count())
        ),
        _ => Value::Null,
    };
    let state = STATE.get_or_init(Default::default).lock().unwrap();
    out["counters"] = json!(state.counters);
    out["recentStages"] = json!(state.events);
    out["observationNote"] = json!(
        "Counters are process-local since start; absent stage means unobserved. STUN observed does not guarantee a public candidate. No raw runtime log is exported."
    );
    out
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dynamic_data_never_crosses_projection() {
        let secret = "nsec1-secret token=private npub1-private 192.168.1.1 relay.example payload";
        let out = snapshot(json!({"state":"running","nodeNpub":secret}), |_| {
            Ok::<_, ()>(
                json!({"status":"ok","data":{"peers":[{"connectivity":"connected","npub":secret}],"connections":[{"resend_count":4,"expected_peer":secret,"handshake_state":secret}],"transports":[{"local_addr":secret,"stats":{"packets_sent":5,"bytes_recv":0,"secret":secret}}]}}),
            )
        });
        assert!(!out.to_string().contains(secret));
        assert_eq!(out["authenticatedPeers"], 1);
        assert_eq!(out["connections"]["items"][0]["resend_count"], 4);
        assert_eq!(out["transports"]["items"][0]["packets_sent"], 5);
        assert!(category(secret).is_none());
        assert_eq!(
            category("Connected to 'wss://PRIVATE-RELAY'"),
            Some("relay_connected")
        );
        assert_eq!(
            error_category("signal timeout waiting for answer from npub1-SECRET"),
            "error_signal_timeout"
        );
        for (text, expected) in [
            ("stun failed: dns lookup failed errno=0", "error_dns"),
            (
                "stun failed: no address for stun:SECRET.example:3478",
                "error_no_usable_address",
            ),
            ("stun failed: send failed errno=97", "error_address_family"),
            ("stun failed: send failed errno=101", "error_unreachable"),
            ("stun failed: send failed errno=1", "error_not_permitted"),
            ("stun failed: send failed errno=22", "error_os_other"),
            ("stun failed: send failed errno=SECRET", "error_stun"),
            ("something SECRET else", "error_other_redacted"),
        ] {
            assert_eq!(error_category(text), expected);
        }
    }
    #[test]
    fn pinned_tracing_message_is_captured_without_dynamic_fields() {
        let subscriber = tracing_subscriber::registry().with(Categories);
        tracing::subscriber::with_default(
            subscriber,
            || tracing::debug!(target:"fips::nostr::runtime", error="SECRET", "traversal: offer sent"),
        );
        let state = STATE.get_or_init(Default::default).lock().unwrap();
        assert!(
            state
                .counters
                .get("signal_offer_sent")
                .copied()
                .unwrap_or(0)
                > 0
        );
        assert!(!json!(state.events).to_string().contains("SECRET"));
    }
    #[test]
    fn failed_queries_are_explicit() {
        let out = snapshot(json!({"state":"failed"}), |_| Err::<Value, _>(()));
        assert_eq!(out["transports"]["state"], "unavailable");
        assert!(out["authenticatedPeers"].is_null());
    }
}
