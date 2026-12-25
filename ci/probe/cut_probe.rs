//! A big answer from Telegram's real servers over connections that end before it is through: does it arrive, after how long, or does the
//! engine give the caller an error of its own (PROTOCOL_ERROR_ANSWER_LOST), as a list of chats would get it?
//! A small relay on 127.0.0.1 stands in front of the datacenter: each connection passes so many bytes down, then it is reset or falls
//! silent. Usage: cut_probe <dc> <runs per case> <out>
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use mtproto_engine::mtproto_core::auth_key::AuthKey;
use mtproto_engine::mtproto_core::crypto::RsaPublicKey;
use mtproto_engine::mtproto_core::rpc::{ApiEnvironment, RequestFlags, RequestId, RpcEvent, RpcRequest, SessionRole};
use mtproto_engine::mtproto_core::session::ServerSalt;
use mtproto_engine::{AuthKeyMaterial, DcAddress, Engine, EngineCallbacks, EngineConfig, EngineEvent, KeyGeneration, LogLevel, PfsSetup, SessionHandle, SessionSetup};

const KEY: &str = "-----BEGIN RSA PUBLIC KEY-----\nMIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g\n5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO\n62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/\n+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9\nt6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs\n5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB\n-----END RSA PUBLIC KEY-----";

type Msg = (Instant, EngineEvent);
#[derive(Default)]
struct Hub { to: Mutex<HashMap<u64, Sender<Msg>>>, early: Mutex<HashMap<u64, Vec<Msg>>> }
impl EngineCallbacks for Hub {
    fn on_event(&self, session: SessionHandle, event: EngineEvent) {
        let msg = (Instant::now(), event);
        let to = self.to.lock().unwrap();
        match to.get(&session.0) { Some(s) => drop(s.send(msg)), None => self.early.lock().unwrap().entry(session.0).or_default().push(msg) }
    }
    fn on_log(&self, _l: LogLevel, _m: &str) {}
}
impl Hub {
    fn listen(&self, session: SessionHandle) -> Receiver<Msg> {
        let (s, r) = channel();
        let mut to = self.to.lock().unwrap();
        for m in self.early.lock().unwrap().remove(&session.0).unwrap_or_default() { let _ = s.send(m); }
        to.insert(session.0, s);
        r
    }
}

/// What a connection lets through: so many bytes down (None: all), then a reset (true) or silence (false); bytes per second down (0: no limit).
#[derive(Clone, Copy, Debug)]
struct Pass { bytes: Option<usize>, reset: bool, bps: usize }

/// The relay: connection n follows plan[n], the last entry for all that come later. Counting starts anew with `arm`.
struct Relay { port: u16, plan: Arc<Mutex<Vec<Pass>>>, made: Arc<AtomicUsize> }
impl Relay {
    fn start(to: String) -> Self {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let plan = Arc::new(Mutex::new(vec![Pass { bytes: None, reset: true, bps: 0 }]));
        let made = Arc::new(AtomicUsize::new(0));
        let (p, m) = (plan.clone(), made.clone());
        std::thread::spawn(move || for c in l.incoming() {
            let Ok(client) = c else { continue };
            let n = m.fetch_add(1, Ordering::SeqCst);
            let pass = { let p = p.lock().unwrap(); p[n.min(p.len() - 1)] };
            let to = to.clone();
            std::thread::spawn(move || {
                let Ok(server) = TcpStream::connect(&to) else { return };
                let _ = client.set_nodelay(true); let _ = server.set_nodelay(true);
                let (mut c2, mut s2) = (client.try_clone().unwrap(), server.try_clone().unwrap());
                std::thread::spawn(move || {
                    let mut b = [0u8; 16384];
                    while let Ok(n) = c2.read(&mut b) { if n == 0 || s2.write_all(&b[..n]).is_err() { break; } }
                    let _ = s2.shutdown(Shutdown::Both);
                });
                let (mut client, mut server) = (client, server);
                let (mut b, mut passed) = ([0u8; 4096], 0usize);
                loop {
                    let Ok(n) = server.read(&mut b) else { break };
                    if n == 0 { break; }
                    let left = pass.bytes.map_or(n, |m| m.saturating_sub(passed).min(n));
                    if left > 0 && client.write_all(&b[..left]).is_err() { break; }
                    passed += left;
                    if pass.bps > 0 { std::thread::sleep(Duration::from_secs_f64(left as f64 / pass.bps as f64)); }
                    if left < n {
                        if !pass.reset { std::thread::sleep(Duration::from_secs(90)); }
                        break;
                    }
                }
                let _ = client.shutdown(Shutdown::Both); let _ = server.shutdown(Shutdown::Both);
            });
        });
        Self { port, plan, made }
    }
    fn arm(&self, plan: Vec<Pass>) { *self.plan.lock().unwrap() = plan; self.made.store(0, Ordering::SeqCst); }
}

fn unix() -> f64 { SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs_f64() }
fn environment() -> ApiEnvironment {
    ApiEnvironment { layer: 236, api_id: 9, device_model: "Pixel 5".into(), system_version: "SDK 30".into(), app_version: "13.4.4".into(), system_lang_code: "en-us".into(),
        lang_pack: "android".into(), lang_code: "en".into(), proxy: None, params: None, init_hash: "cut".into(), disable_updates: false }
}
fn text(out: &mut Vec<u8>, s: &str) { out.push(s.len() as u8); out.extend_from_slice(s.as_bytes()); while out.len() % 4 != 0 { out.push(0); } }

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let (dc, runs) = (a[1].parse::<i32>().unwrap(), a[2].parse::<usize>().unwrap());
    let host = if dc == 4 { "149.154.167.91" } else { "149.154.167.51" };
    let hub = Arc::new(Hub::default());
    let engine = Engine::new(EngineConfig { worker_threads: 2, ..EngineConfig::default() }, hub.clone()).unwrap();
    let keys = || vec![RsaPublicKey::from_pem(KEY).unwrap()];
    let mut s = SessionSetup::new(dc, SessionRole::Worker { requires_auth_token: false }, vec![DcAddress { host: host.into(), port: 443, secret: None }]);
    s.key_generation = Some(KeyGeneration { public_keys: keys(), temporary_expires_in: None });
    s.keep_connected = true;
    let h = engine.create_session(s);
    let e = hub.listen(h);
    let (perm, salt, diff) = loop { if let (_, EngineEvent::AuthKeyCreated { key, salt, time_difference, expires_at: None, .. }) = e.recv_timeout(Duration::from_secs(40)).expect("no key") { break (AuthKey::from_slice(&key).unwrap(), salt, time_difference); } };
    engine.destroy_session(h);
    let relay = Relay::start(format!("{host}:443"));
    let mut out = std::fs::File::create(&a[3]).unwrap();
    let free = Pass { bytes: None, reset: true, bps: 0 };
    let cut = |b: usize, reset: bool| Pass { bytes: Some(b), reset, bps: 0 };
    let mut cases: Vec<(String, Vec<Pass>)> = vec![("no cut".into(), vec![free])];
    for (n, r) in [("reset", true), ("silent", false)] {
        for b in [2_000usize, 20_000, 60_000, 120_000] { cases.push((format!("one {n} at {b}"), vec![cut(b, r), free])); }
        cases.push((format!("five times {n} at 60000"), vec![cut(60_000, r), cut(60_000, r), cut(60_000, r), cut(60_000, r), cut(60_000, r), free]));
        cases.push((format!("always {n} at 60000"), vec![cut(60_000, r)]));
    }
    for (name, plan) in cases {
        for run in 0..runs {
            let mut s = SessionSetup::new(dc, SessionRole::Main, vec![DcAddress { host: "127.0.0.1".into(), port: relay.port, secret: None }]);
            s.auth_key = Some(AuthKeyMaterial { key: perm.clone(), salts: vec![ServerSalt { salt, valid_since: unix() + diff - 60.0, valid_until: unix() + diff + 1700.0 }], init_hash: None });
            s.environment = Some(environment()); s.time_difference = diff; s.online = true;
            s.pfs = Some(PfsSetup { lifetime: 86_400, public_keys: keys(), permanent_key_from_host: true, temporary_key: None });
            relay.arm(vec![free]);
            let h = engine.create_session(s);
            let e = hub.listen(h);
            let id = engine.next_request_id();
            engine.send(h, RpcRequest { id, body: 0xc4f9_186bu32.to_le_bytes().to_vec(), flags: RequestFlags::default(), invoke_after: None });
            let wait = |id: RequestId, limit: f64| -> (String, f64, usize, HashMap<String, usize>) {
                let t = Instant::now(); let mut drops = HashMap::new();
                while let Some(left) = Duration::from_secs_f64(limit).checked_sub(t.elapsed()) {
                    match e.recv_timeout(left) {
                        Ok((_, EngineEvent::Rpc(RpcEvent::Completed { id: d, body, .. }))) if d == id => return ("answered".into(), t.elapsed().as_secs_f64(), body.len(), drops),
                        Ok((_, EngineEvent::Rpc(RpcEvent::Failed { id: d, code, message, .. }))) if d == id => return (format!("{code} {message}"), t.elapsed().as_secs_f64(), 0, drops),
                        Ok((_, EngineEvent::ConnectionDropped { reason, .. })) => *drops.entry(reason.name().to_string()).or_default() += 1,
                        Ok(_) => {}
                        Err(_) => break,
                    }
                }
                ("no answer".into(), limit, 0, drops)
            };
            let ready = wait(id, 30.0);
            // The plan holds for the connections from here on: the one there is ends now.
            relay.arm(plan.clone());
            engine.reset_connections();
            let mut body = 0xf2f2_330au32.to_le_bytes().to_vec(); text(&mut body, "android"); text(&mut body, "en");
            let id = engine.next_request_id();
            engine.send(h, RpcRequest { id, body, flags: RequestFlags { automatic_flood_wait: false, retry_server_errors: false, ..RequestFlags::default() }, invoke_after: None });
            let r = wait(id, 75.0);
            let line = format!("{{\"case\":{name:?},\"run\":{run},\"dc\":{dc},\"ready\":{:?},\"end\":{:?},\"s\":{:.2},\"bytes\":{},\"connections\":{},\"drops\":{:?}}}", ready.0, r.0, r.1, r.2, relay.made.load(Ordering::SeqCst), r.3);
            println!("{line}"); writeln!(out, "{line}").unwrap();
            engine.destroy_session(h);
        }
    }
    engine.shutdown();
}
