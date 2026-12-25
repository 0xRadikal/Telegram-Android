//! Real MTProxies, twice each: checked as Telegram Android checks them in engine mode (ConnectionsManagerEngine.cpp engineCheckProxy:
//! a worker session under the shared temporary key, help.getConfig, 10 s) and used as the app uses the proxy it is on (the main
//! session: set_proxy, then a new environment with its no-op, as engineApplyProxy does), watched for a while.
//! One JSON line per proxy. Usage: proxy_probe <list> <dc> <part> <parts> <checks at once> <main sessions> <watch s> <out>
//! The list: "server port secret-hex" per line. With "carry" as a ninth argument: the check, then answers of three sizes through each
//! proxy that answered it (<watch s>: the time each answer has).
use std::collections::HashMap;
use std::io::Write;
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use mtproto_engine::mtproto_core::auth_key::AuthKey;
use mtproto_engine::mtproto_core::crypto::RsaPublicKey;
use mtproto_engine::mtproto_core::rpc::{ApiEnvironment, RequestFlags, RequestId, RpcEvent, RpcRequest, SessionRole};
use mtproto_engine::mtproto_core::session::ServerSalt;
use mtproto_engine::{
    AuthKeyMaterial, BoundTemporaryKey, DcAddress, Engine, EngineCallbacks, EngineConfig, EngineEvent, KeyGeneration,
    LogLevel, PfsSetup, ProxyConfig, SessionHandle, SessionSetup,
};

const KEY: &str = "-----BEGIN RSA PUBLIC KEY-----\nMIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g\n5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO\n62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/\n+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9\nt6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs\n5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB\n-----END RSA PUBLIC KEY-----";
const HELP_GET_CONFIG: u32 = 0xc4f9_186b;
const LIFETIME: i32 = 86_400;

type Msg = (Instant, EngineEvent);

#[derive(Default)]
struct Hub {
    to: Mutex<HashMap<u64, Sender<Msg>>>,
    early: Mutex<HashMap<u64, Vec<Msg>>>,
}

impl EngineCallbacks for Hub {
    fn on_event(&self, session: SessionHandle, event: EngineEvent) {
        let msg = (Instant::now(), event);
        let to = self.to.lock().unwrap();
        match to.get(&session.0) {
            Some(sender) => drop(sender.send(msg)),
            None => self.early.lock().unwrap().entry(session.0).or_default().push(msg),
        }
    }
    fn on_log(&self, _level: LogLevel, _message: &str) {}
}

impl Hub {
    fn listen(&self, session: SessionHandle) -> Receiver<Msg> {
        let (sender, receiver) = channel();
        let mut to = self.to.lock().unwrap();
        for msg in self.early.lock().unwrap().remove(&session.0).unwrap_or_default() {
            let _ = sender.send(msg);
        }
        to.insert(session.0, sender);
        receiver
    }
    fn forget(&self, session: SessionHandle) {
        self.to.lock().unwrap().remove(&session.0);
        self.early.lock().unwrap().remove(&session.0);
    }
}

fn unix() -> f64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs_f64()
}

fn environment(hash: String) -> ApiEnvironment {
    ApiEnvironment {
        layer: 236,
        api_id: std::env::var("PROBE_API_ID").ok().and_then(|v| v.trim().parse().ok()).unwrap_or(9),
        device_model: "Pixel 5".into(),
        system_version: "SDK 30".into(),
        app_version: "13.4.4".into(),
        system_lang_code: "en-us".into(),
        lang_pack: "android".into(),
        lang_code: "en".into(),
        proxy: None,
        params: None,
        init_hash: hash,
        disable_updates: false,
    }
}

fn addresses(dc: i32) -> Vec<DcAddress> {
    let host = match dc {
        1 => "149.154.175.53",
        2 => "149.154.167.51",
        3 => "149.154.175.100",
        4 => "149.154.167.91",
        _ => "91.108.56.130",
    };
    vec![DcAddress { host: host.into(), port: 443, secret: None }]
}

fn get_config(id: RequestId, without_updates: bool) -> RpcRequest {
    RpcRequest {
        id,
        body: HELP_GET_CONFIG.to_le_bytes().to_vec(),
        flags: RequestFlags {
            automatic_flood_wait: !without_updates,
            retry_server_errors: !without_updates,
            without_updates,
            ..RequestFlags::default()
        },
        invoke_after: None,
    }
}

struct Keys {
    permanent: AuthKey,
    salts: Vec<ServerSalt>,
    difference: f64,
    temporary: BoundTemporaryKey,
}

fn setup(dc: i32, role: SessionRole, keys: &Keys, proxy: Option<ProxyConfig>) -> SessionSetup {
    let mut s = SessionSetup::new(dc, role, addresses(dc));
    s.proxy = proxy;
    s.auth_key = Some(AuthKeyMaterial { key: keys.permanent.clone(), salts: keys.salts.clone(), init_hash: None });
    s.environment = Some(environment("direct".into()));
    s.time_difference = keys.difference;
    s.online = true;
    s.keep_connected = true;
    s.idle_disconnect_after = None;
    s.request_timeout = 5.0;
    s.pfs = Some(PfsSetup {
        lifetime: LIFETIME,
        public_keys: vec![RsaPublicKey::from_pem(KEY).unwrap()],
        permanent_key_from_host: true,
        temporary_key: Some(keys.temporary.clone()),
    });
    s
}

fn make_keys(engine: &Engine, hub: &Hub, dc: i32) -> Keys {
    let mut s = SessionSetup::new(dc, SessionRole::Worker { requires_auth_token: false }, addresses(dc));
    s.key_generation = Some(KeyGeneration { public_keys: vec![RsaPublicKey::from_pem(KEY).unwrap()], temporary_expires_in: None });
    s.keep_connected = true;
    let handle = engine.create_session(s);
    let events = hub.listen(handle);
    let (permanent, salt, difference) = loop {
        let (_, event) = events.recv_timeout(Duration::from_secs(40)).expect("no permanent key in 40 s");
        if let EngineEvent::AuthKeyCreated { key, salt, time_difference, expires_at: None, .. } = event {
            break (AuthKey::from_slice(&key).unwrap(), salt, time_difference);
        }
    };
    engine.destroy_session(handle);
    hub.forget(handle);
    let salts = vec![ServerSalt { salt, valid_since: unix() + difference - 60.0, valid_until: unix() + difference + 1700.0 }];
    let mut s = SessionSetup::new(dc, SessionRole::Main, addresses(dc));
    s.auth_key = Some(AuthKeyMaterial { key: permanent.clone(), salts: salts.clone(), init_hash: None });
    s.environment = Some(environment("direct".into()));
    s.time_difference = difference;
    s.online = true;
    s.pfs = Some(PfsSetup { lifetime: LIFETIME, public_keys: vec![RsaPublicKey::from_pem(KEY).unwrap()], permanent_key_from_host: true, temporary_key: None });
    let handle = engine.create_session(s);
    let events = hub.listen(handle);
    let id = engine.next_request_id();
    engine.send(handle, get_config(id, false));
    let (mut made, mut expires, mut bound_to, mut temp_salts, mut answered) = (None, 0, 0u64, Vec::new(), false);
    let end = Instant::now() + Duration::from_secs(40);
    while Instant::now() < end && !(answered && made.is_some() && bound_to != 0 && !temp_salts.is_empty()) {
        match events.recv_timeout(Duration::from_secs(5)).map(|m| m.1) {
            Ok(EngineEvent::AuthKeyCreated { key, expires_at: Some(at), .. }) => (made, expires) = (AuthKey::from_slice(&key), at),
            Ok(EngineEvent::TemporaryKeyInUse { permanent_key_id, .. }) => bound_to = permanent_key_id as u64,
            Ok(EngineEvent::Rpc(RpcEvent::SaltsUpdated { salts })) => temp_salts = salts,
            Ok(EngineEvent::Rpc(RpcEvent::Completed { .. })) => answered = true,
            Ok(EngineEvent::Rpc(RpcEvent::Failed { code, message, .. })) => panic!("help.getConfig directly: {code} {message}"),
            _ => {}
        }
    }
    engine.destroy_session(handle);
    hub.forget(handle);
    let made = made.expect("no temporary key");
    assert!(answered && bound_to != 0, "the temporary key was not bound");
    Keys { permanent, salts, difference, temporary: BoundTemporaryKey { material: AuthKeyMaterial { key: made, salts: temp_salts, init_hash: None }, expires_at: expires, bound_to: Some(bound_to) } }
}

/// One check as the app makes it: (ms or -1, why it ended, tries, first "connected" ms, drops).
fn check(engine: &Engine, hub: &Hub, dc: i32, keys: &Keys, proxy: &ProxyConfig) -> String {
    let started = Instant::now();
    let handle = engine.create_session(setup(dc, SessionRole::Worker { requires_auth_token: false }, keys, Some(proxy.clone())));
    let events = hub.listen(handle);
    let id = engine.next_request_id();
    engine.send(handle, get_config(id, true));
    let (mut ms, mut why, mut connects, mut first, mut drops, mut lost) = (-1.0, "timeout".to_string(), 0, -1.0, Vec::new(), false);
    let mut connected = false;
    let mut total = 0.0;
    while let Some(left) = Duration::from_secs(10).checked_sub(started.elapsed()) {
        let Ok((at, event)) = events.recv_timeout(left) else { break };
        let t = at.saturating_duration_since(started).as_secs_f64() * 1000.0;
        match event {
            EngineEvent::Rpc(RpcEvent::Completed { id: done, duration, .. }) if done == id => {
                (ms, why, total) = (duration * 1000.0, "answered".into(), t);
                break;
            }
            EngineEvent::Rpc(RpcEvent::Failed { id: done, code, message, .. }) if done == id => {
                (why, total) = (format!("failed {code} {message}"), t);
                break;
            }
            EngineEvent::ConnectionState { state, .. } => {
                if state.connected && !connected {
                    connects += 1;
                    if first < 0.0 {
                        first = t;
                    }
                }
                connected = state.connected;
            }
            EngineEvent::ConnectionDropped { reason, .. } => drops.push(reason.name()),
            EngineEvent::TemporaryKeyDropped { .. } => lost = true,
            _ => {}
        }
    }
    engine.destroy_session(handle);
    hub.forget(handle);
    let mut count: Vec<(String, usize)> = Vec::new();
    for d in drops {
        match count.iter_mut().find(|(n, _)| n == d) {
            Some((_, c)) => *c += 1,
            None => count.push((d.into(), 1)),
        }
    }
    format!("{{\"ms\":{ms:.0},\"total\":{total:.0},\"why\":{why:?},\"opened\":{connects},\"first_open\":{first:.0},\"key_lost\":{lost},\"drops\":{{{}}}}}", count.iter().map(|(n, c)| format!("{n:?}:{c}")).collect::<Vec<_>>().join(","))
}

/// The proxy as the app's own: when the engine says connected, when the server is first heard, and for how long each was shown.
fn real(engine: &Engine, hub: &Hub, handle: SessionHandle, events: &Receiver<Msg>, proxy: &ProxyConfig, watch: f64, n: usize) -> String {
    let shown = proxy.display_address();
    while events.try_recv().is_ok() {}
    let started = Instant::now();
    engine.set_proxy(handle, Some(proxy.clone()));
    let id = engine.next_request_id();
    engine.update_environment(handle, environment(format!("p{n}")), Some(get_config(id, false)));
    let _ = hub;
    let (mut connected_since, mut proven) = (None::<f64>, false);
    let (mut first_connected, mut first_proven, mut answer, mut unproven_ms, mut proven_ms, mut opens, mut drops) = (-1.0, -1.0, -1.0, 0.0, 0.0, 0, HashMap::<&str, usize>::new());
    let close = |from: &mut Option<f64>, proven: bool, t: f64, a: &mut f64, b: &mut f64| {
        if let Some(s) = from.take() {
            if proven { *b += t - s } else { *a += t - s }
        }
    };
    while let Some(left) = Duration::from_secs_f64(watch).checked_sub(started.elapsed()) {
        let Ok((at, event)) = events.recv_timeout(left) else { break };
        let t = at.saturating_duration_since(started).as_secs_f64() * 1000.0;
        match event {
            EngineEvent::ConnectionState { state, proxy_address } if proxy_address.as_deref() == Some(shown.as_str()) => {
                let good = state.connected && (!state.updating_connection_context || state.awaiting_key_binding);
                close(&mut connected_since, proven, t, &mut unproven_ms, &mut proven_ms);
                if state.connected {
                    if first_connected < 0.0 {
                        first_connected = t;
                    }
                    if !good {
                        opens += 1;
                    }
                    connected_since = Some(t);
                    proven = good;
                    if good && first_proven < 0.0 {
                        first_proven = t;
                    }
                }
            }
            EngineEvent::ConnectionDropped { reason, .. } => *drops.entry(reason.name()).or_default() += 1,
            EngineEvent::Rpc(RpcEvent::Completed { id: done, .. }) if done == id && answer < 0.0 => answer = t,
            _ => {}
        }
    }
    let t = started.elapsed().as_secs_f64() * 1000.0;
    close(&mut connected_since, proven, t, &mut unproven_ms, &mut proven_ms);
    engine.cancel(handle, id);
    format!("{{\"connected\":{first_connected:.0},\"proven\":{first_proven:.0},\"answer\":{answer:.0},\"false_ms\":{unproven_ms:.0},\"true_ms\":{proven_ms:.0},\"opens\":{opens},\"watch\":{:.0},\"drops\":{{{}}}}}", watch * 1000.0, drops.iter().map(|(n, c)| format!("{n:?}:{c}")).collect::<Vec<_>>().join(","))
}

fn text(out: &mut Vec<u8>, s: &str) {
    out.push(s.len() as u8);
    out.extend_from_slice(s.as_bytes());
    while out.len() % 4 != 0 {
        out.push(0);
    }
}

/// Answers of three sizes through the proxy, one after the other, as the app's own session asks: help.getConfig (1 KB), the list of
/// countries, the whole language pack. For each: ms from the request to the answer, bytes, and the connections lost meanwhile.
fn carry(engine: &Engine, handle: SessionHandle, events: &Receiver<Msg>, proxy: &ProxyConfig, limit: f64, n: usize) -> String {
    while events.try_recv().is_ok() {}
    engine.set_proxy(handle, Some(proxy.clone()));
    let first = engine.next_request_id();
    engine.update_environment(handle, environment(format!("c{n}")), Some(get_config(first, false)));
    let mut countries = 0x7357_87a8u32.to_le_bytes().to_vec();
    text(&mut countries, "en");
    countries.extend_from_slice(&0i32.to_le_bytes());
    let mut pack = 0xf2f2_330au32.to_le_bytes().to_vec();
    text(&mut pack, "android");
    text(&mut pack, "en");
    let mut parts = Vec::new();
    for (name, body) in [("config", None), ("countries", Some(countries)), ("pack", Some(pack))] {
        let id = match body {
            None => first,
            Some(body) => {
                let id = engine.next_request_id();
                engine.send(handle, RpcRequest { id, body, flags: RequestFlags::default(), invoke_after: None });
                id
            }
        };
        let started = Instant::now();
        let (mut ms, mut bytes, mut why, mut drops) = (-1.0, 0, "timeout".to_string(), HashMap::<&str, usize>::new());
        while let Some(left) = Duration::from_secs_f64(limit).checked_sub(started.elapsed()) {
            let Ok((at, event)) = events.recv_timeout(left) else { break };
            match event {
                EngineEvent::Rpc(RpcEvent::Completed { id: done, body, .. }) if done == id => {
                    (ms, bytes, why) = (at.saturating_duration_since(started).as_secs_f64() * 1000.0, body.len(), "answered".into());
                    break;
                }
                EngineEvent::Rpc(RpcEvent::Failed { id: done, code, message, .. }) if done == id => {
                    why = format!("failed {code} {message}");
                    break;
                }
                EngineEvent::ConnectionDropped { reason, .. } => *drops.entry(reason.name()).or_default() += 1,
                _ => {}
            }
        }
        engine.cancel(handle, id);
        parts.push(format!("\"{name}\":{{\"ms\":{ms:.0},\"bytes\":{bytes},\"why\":{why:?},\"drops\":{{{}}}}}", drops.iter().map(|(n, c)| format!("{n:?}:{c}")).collect::<Vec<_>>().join(",")));
        if ms < 0.0 {
            break;
        }
    }
    parts.join(",")
}

fn unhex(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 { return None; }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok()).collect()
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let (dc, part, parts, at_once, mains, watch) = (a[2].parse::<i32>().unwrap(), a[3].parse::<usize>().unwrap(), a[4].parse::<usize>().unwrap(), a[5].parse::<usize>().unwrap(), a[6].parse::<usize>().unwrap(), a[7].parse::<f64>().unwrap());
    let list: Vec<(usize, ProxyConfig, String)> = std::fs::read_to_string(&a[1]).unwrap().lines().enumerate().filter(|(i, _)| i % parts == part).filter_map(|(i, l)| {
        let f: Vec<&str> = l.split_whitespace().collect();
        Some((i, ProxyConfig::MtProxy { host: f.first()?.to_string(), port: f.get(1)?.parse().ok()?, secret: unhex(f.get(2)?)? }, l.to_string()))
    }).collect();
    let hub = Arc::new(Hub::default());
    let engine = Arc::new(Engine::new(EngineConfig { worker_threads: 4, ..EngineConfig::default() }, hub.clone()).expect("engine"));
    let keys = Arc::new(make_keys(&engine, &hub, dc));
    println!("keys made; {} proxies in this part", list.len());
    let list = Arc::new(list);
    let results: Arc<Mutex<HashMap<usize, Vec<String>>>> = Arc::default();
    let run_checks = |name: &'static str, which: Arc<Vec<usize>>| {
        let next = Arc::new(Mutex::new(0usize));
        let threads: Vec<_> = (0..at_once).map(|_| {
            let (engine, hub, keys, list, which, next, results) = (engine.clone(), hub.clone(), keys.clone(), list.clone(), which.clone(), next.clone(), results.clone());
            std::thread::spawn(move || loop {
                let k = { let mut n = next.lock().unwrap(); let k = *n; *n += 1; k };
                let Some(&i) = which.get(k) else { return };
                let r = check(&engine, &hub, dc, &keys, &list[i].1);
                results.lock().unwrap().entry(i).or_default().push(format!("\"{name}\":{r}"));
            })
        }).collect();
        for t in threads { t.join().unwrap(); }
        println!("{name}: {} checks done at {:.0} s", which.len(), unix() % 100_000.0);
    };
    let all = Arc::new((0..list.len()).collect::<Vec<_>>());
    if a.get(9).is_some_and(|m| m == "carry") {
        run_checks("check1", all.clone());
        let answered: Vec<usize> = { let r = results.lock().unwrap(); (0..list.len()).filter(|i| r.get(i).is_some_and(|v| v[0].contains("answered"))).collect() };
        println!("{} answered the check", answered.len());
        let (answered, next) = (Arc::new(answered), Arc::new(Mutex::new(0usize)));
        let threads: Vec<_> = (0..mains).map(|_| {
            let (engine, hub, keys, list, next, results, answered) = (engine.clone(), hub.clone(), keys.clone(), list.clone(), next.clone(), results.clone(), answered.clone());
            std::thread::spawn(move || {
                let handle = engine.create_session(setup(dc, SessionRole::Main, &keys, None));
                let events = hub.listen(handle);
                std::thread::sleep(Duration::from_secs(3));
                loop {
                    let k = { let mut n = next.lock().unwrap(); let k = *n; *n += 1; k };
                    let Some(&i) = answered.get(k) else { break };
                    let r = carry(&engine, handle, &events, &list[i].1, watch, i);
                    results.lock().unwrap().entry(i).or_default().push(r);
                }
                engine.destroy_session(handle);
            })
        }).collect();
        for t in threads { t.join().unwrap(); }
        let mut out = std::fs::File::create(&a[8]).unwrap();
        let results = results.lock().unwrap();
        for (k, (i, _, line)) in list.iter().enumerate() {
            writeln!(out, "{{\"i\":{i},\"dc\":{dc},\"proxy\":{line:?},{}}}", results.get(&k).map(|v| v.join(",")).unwrap_or_default()).unwrap();
        }
        engine.shutdown();
        return;
    }
    run_checks("check1", all.clone());
    run_checks("check2", all.clone());
    // As the app's own proxy: each of them, whatever the checks said.
    let next = Arc::new(Mutex::new(0usize));
    let threads: Vec<_> = (0..mains).map(|_| {
        let (engine, hub, keys, list, next, results) = (engine.clone(), hub.clone(), keys.clone(), list.clone(), next.clone(), results.clone());
        std::thread::spawn(move || {
            let handle = engine.create_session(setup(dc, SessionRole::Main, &keys, None));
            let events = hub.listen(handle);
            std::thread::sleep(Duration::from_secs(3));
            loop {
                let k = { let mut n = next.lock().unwrap(); let k = *n; *n += 1; k };
                if k >= list.len() { break; }
                let r = real(&engine, &hub, handle, &events, &list[k].1, watch, k);
                results.lock().unwrap().entry(k).or_default().push(format!("\"real\":{r}"));
            }
            engine.destroy_session(handle);
        })
    }).collect();
    for t in threads { t.join().unwrap(); }
    println!("real: done");
    run_checks("check3", all.clone());
    let mut out = std::fs::File::create(&a[8]).unwrap();
    let results = results.lock().unwrap();
    for (k, (i, _, line)) in list.iter().enumerate() {
        writeln!(out, "{{\"i\":{i},\"dc\":{dc},\"proxy\":{line:?},{}}}", results.get(&k).map(|v| v.join(",")).unwrap_or_default()).unwrap();
    }
    engine.shutdown();
}
