"""Turns the engine's own test server (crate mtproto-testserver, TelegramMessenger/mtproto-engine at the commit the app is built with)
into the protocol half of a mock Telegram: any API call goes to a program on a socket (api.py), and the server opens more doors to the
same state, with a secret each, as MTProxies would. Usage: patch_server.py <engine directory>"""
import sys

root = sys.argv[1] + '/crates/mtproto-testserver/'
path = root + 'src/lib.rs'
s = open(path, encoding='utf-8').read()


def one(a, b):
    global s
    assert s.count(a) == 1, (s.count(a), a[:120])
    s = s.replace(a, b)


one('''    pub fn start(keys: Vec<AuthKey>, options: ServerOptions) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
''', '''    pub fn start(keys: Vec<AuthKey>, options: ServerOptions) -> Self {
        Self::start_at("127.0.0.1:0", keys, options, None)
    }

    /// Lab: on an address of choice.
    pub fn start_on(address: &str, options: ServerOptions) -> Self {
        Self::start_at(address, Vec::new(), options, None)
    }

    /// Lab: another door to the same server, as an MTProxy with this secret is one to a datacenter.
    pub fn door(&self, address: &str, options: ServerOptions) -> Self {
        Self::start_at(address, Vec::new(), options, Some(self.shared.clone()))
    }

    fn start_at(address: &str, keys: Vec<AuthKey>, options: ServerOptions, shared: Option<Arc<Mutex<Shared>>>) -> Self {
        let listener = TcpListener::bind(address).expect("bind");
''')
one('''        let shared = Arc::new(Mutex::new(Shared {
            keys: keys.into_iter().map(|key| (key.id(), key)).collect(),''', '''        let shared = shared.unwrap_or_else(|| Arc::new(Mutex::new(Shared {
            keys: keys.into_iter().map(|key| (key.id(), key)).collect(),''')
one('''            help_test: HelpTestReply::Answer,
            hide_permanent_keys: false,
        }));''', '''            help_test: HelpTestReply::Answer,
            hide_permanent_keys: false,
        })));''')
one('''                                        None => api::ApiReply::Error(400, "METHOD_INVALID".into()),
''', '''                                        None => match external_call(options.datacenter_id, permanent, constructor, &body) {
                                            Some(Some((reply, 0))) => reply,
                                            Some(Some((reply, later))) => {
                                                if let api::ApiReply::Result(result) = &reply {
                                                    delayed.push(Delayed {
                                                        at: clock + Duration::from_millis(later),
                                                        session_id,
                                                        body: sp::rpc_result(message.msg_id, result),
                                                    });
                                                    session.answered_queries.insert(message.msg_id, 0);
                                                }
                                                continue;
                                            }
                                            Some(None) => continue,
                                            None => api::ApiReply::Error(400, "METHOD_INVALID".into()),
                                        },
''')
one('''            _ => return (None, flags),
        }
    }
}

/// Skips the JSONValue''', '''            constructor if EXTERNAL.get().is_some() => {
                return (Some(Inner::Api(constructor, reader.rest().to_vec())), flags);
            }
            _ => return (None, flags),
        }
    }
}

/// Lab: the program that answers API calls (api.py).
pub static EXTERNAL: std::sync::OnceLock<Mutex<TcpStream>> = std::sync::OnceLock::new();

/// One call: length, datacenter, key, constructor, body; the answer: length, kind (0 a result, 1 an error, 2 none at all, 3 a result that
/// is ready only after some ms, which come before it), body.
fn external_call(dc: i32, key: u64, constructor: u32, body: &[u8]) -> Option<Option<(api::ApiReply, u64)>> {
    let mut stream = EXTERNAL.get()?.lock().unwrap();
    let mut frame = Vec::with_capacity(body.len() + 20);
    frame.extend_from_slice(&((body.len() + 16) as u32).to_le_bytes());
    frame.extend_from_slice(&dc.to_le_bytes());
    frame.extend_from_slice(&key.to_le_bytes());
    frame.extend_from_slice(&constructor.to_le_bytes());
    frame.extend_from_slice(body);
    stream.write_all(&frame).ok()?;
    let mut head = [0u8; 5];
    stream.read_exact(&mut head).ok()?;
    let mut answer = vec![0u8; u32::from_le_bytes([head[0], head[1], head[2], head[3]]) as usize];
    stream.read_exact(&mut answer).ok()?;
    Some(match head[4] {
        0 => Some((api::ApiReply::Result(answer), 0)),
        1 => Some((
            api::ApiReply::Error(
                i32::from_le_bytes([answer[0], answer[1], answer[2], answer[3]]),
                String::from_utf8_lossy(&answer[4..]).into_owned(),
            ),
            0,
        )),
        3 => {
            let later = u32::from_le_bytes([answer[0], answer[1], answer[2], answer[3]]);
            Some((api::ApiReply::Result(answer[4..].to_vec()), u64::from(later)))
        }
        _ => None,
    })
}

/// Skips the JSONValue''')
# A real server tells of every new session, and the app asks what it has missed then (updates.getDifference). This one did not, so nothing
# that begins with an absence could happen in the lab (run 52194683511).
one('''        let session = shared_ref.sessions.entry(session_id).or_insert_with(|| {
''', '''        let mut new_session = false;
        let session = shared_ref.sessions.entry(session_id).or_insert_with(|| {
            new_session = true;
''')
one('''        session.peer.salt = salt;
        if !http {
''', '''        session.peer.salt = salt;
        if new_session && EXTERNAL.get().is_some() {
            let first_id = decoded.messages.iter().map(|m| m.msg_id).min().unwrap_or(decoded.header.msg_id);
            let unique_id = session_id.wrapping_mul(6_364_136_223_846_793_005) | 1;
            outgoing.push((sp::new_session_created(first_id, unique_id, salt), true));
        }
        if !http {
''')
# tgnet's own handshake derives the first salt from the nonces, as the real server does; the test server has one fixed salt and refused
# every bind for it. Salts are not what the lab is about.
one('''        } else if decoded.header.salt != salt
            && !shared_ref''', '''        } else if EXTERNAL.get().is_none()
            && decoded.header.salt != salt
            && !shared_ref''')
# After a change of proxy tgnet's own connection sends two requests for a key at once, and the real server answers the last one (22 of 22, 16
# of them through public MTProxies: runs 51754518749 and 51755612609). The test server answered both, so that every answer belonged to the
# request before, for ever (run 51751681393), and that looked like an error of tgnet's.
one('''            if starts_handshake {
                let fault''', '''            if EXTERNAL.get().is_some() && starts_handshake && !wire.plain.is_empty() {
                continue;
            }
            if starts_handshake {
                let fault''')
# An answer that the client drops leaves the real server's queue (core.telegram.org/mtproto/service_messages, rpc_answer_dropped). The test
# server kept it, and sent it first over every new connection: where one carries 16 KB, nothing behind it ever came (run 51713007366).
one('''                    ids::RPC_DROP_ANSWER => {}
''', '''                    ids::RPC_DROP_ANSWER => {
                        let dropped = i64::from_le_bytes(message.body[4..12].try_into().unwrap());
                        session.unacked.retain(|(_, _, body)| {
                            !(body.len() >= 12
                                && u32::from_le_bytes(body[..4].try_into().unwrap()) == ids::RPC_RESULT
                                && i64::from_le_bytes(body[4..12].try_into().unwrap()) == dropped)
                        });
                    }
''')
open(path, 'w', encoding='utf-8').write(s)

open(root + 'src/bin/mock-telegram.rs', 'w', encoding='utf-8').write('''//! mock-telegram <address of the datacenter> <address of api.py> [<address of a door> <its secret, hex>]...
use std::net::TcpStream;
use std::sync::Mutex;

use mtproto_testserver::{EXTERNAL, ServerOptions, TestServer};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let api = TcpStream::connect(&a[2]).expect("api.py");
    api.set_nodelay(true).expect("nodelay");
    assert!(EXTERNAL.set(Mutex::new(api)).is_ok());
    let mut options = ServerOptions { datacenter_id: 2, ..ServerOptions::default() };
    options.handshake.live_time = true;
    let server = TestServer::start_on(&a[1], options.clone());
    let doors: Vec<TestServer> = a[3..]
        .chunks(2)
        .map(|d| {
            let secret = (0..d[1].len()).step_by(2).map(|i| u8::from_str_radix(&d[1][i..i + 2], 16).expect("hex")).collect();
            server.door(&d[0], ServerOptions { secret: Some(secret), ..options.clone() })
        })
        .collect();
    println!("ready, {} doors", doors.len());
    loop {
        std::thread::sleep(std::time::Duration::from_secs(10));
        println!("{}", server.with_stats(|s| format!("connections {} handshakes {} binds {} pings {} redelivered {}", s.connections, s.handshakes, s.binds, s.pings, s.redelivered_answers)));
    }
}
''')
print('patched')
