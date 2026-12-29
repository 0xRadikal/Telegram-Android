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
# What the real server does when a session comes back over another connection (measured on 2026-12-29 with a session of an account of its own, REVIEW R273): the receipts
# in the first packet count at once; short messages without one are sent again; of a long answer that it has begun to send it only says that there is one (msg_detailed_info),
# and sends it when it is asked to. The test server sent everything again, first of all, what the very packet confirmed as well.
one('''                resend =
                    session.unacked.iter().filter(|(id, _, _)| !resent_for.answers.contains(id)).cloned().collect();
                resent_for.answers.extend(resend.iter().map(|(id, _, _)| *id));
''', '''                resend =
                    session.unacked.iter().filter(|(id, _, _)| !resent_for.answers.contains(id)).cloned().collect();
                resent_for.answers.extend(resend.iter().map(|(id, _, _)| *id));
                if EXTERNAL.get().is_some() {
                    kept = std::mem::take(&mut resend);
                }
''')
one('''        let salt = shared_ref.salt;
        let mut new_session = false;
''', '''        let salt = shared_ref.salt;
        let mut kept: Vec<(i64, i32, Vec<u8>)> = Vec::new();
        let mut new_session = false;
''')
one('''                        session.answered_queries.insert(message.msg_id, 0);
                    }
                }
            }
        }
    }
    Reaction {
''', '''                        session.answered_queries.insert(message.msg_id, 0);
                    }
                }
            }
        }
        for (id, seq, body) in kept {
            if !session.unacked.iter().any(|(other, _, _)| *other == id) || resend.iter().any(|(other, _, _)| *other == id) {
                continue;
            }
            if body.len() > 1024 && u32::from_le_bytes(body[..4].try_into().unwrap()) == ids::RPC_RESULT {
                let mut info = Vec::with_capacity(28);
                info.extend_from_slice(&0x276d_3ec6u32.to_le_bytes());
                info.extend_from_slice(&body[4..12]);
                info.extend_from_slice(&id.to_le_bytes());
                info.extend_from_slice(&(body.len() as i32).to_le_bytes());
                info.extend_from_slice(&0i32.to_le_bytes());
                outgoing.push((info, false));
            } else {
                resend.push((id, seq, body));
            }
        }
    }
    Reaction {
''')
# And its updates: so many a second, so many bytes each (MOCK_UPDATES="5,700"), to every session that has asked anything without invokeWithoutUpdates. They wait while
# there is no connection. A big account gets five or six a second, and behind the filter in Iran they filled the main connection (private run p116).
# MOCK_UPDATES="5,hex:<bytes>": this update, fifteen times to each session: until the app knows the account's state it takes none.
one('''    sent_packets: VecDeque<Vec<u8>>,
}
''', '''    sent_packets: VecDeque<Vec<u8>>,
    wants_updates: bool,
    updated_at: Option<Instant>,
    updated: usize,
}

/// Lab: how often an update comes, what it says, and how many times a session gets it.
pub static UPDATES: std::sync::OnceLock<(Duration, Vec<u8>, usize)> = std::sync::OnceLock::new();
''')
one('''                sent_packets: VecDeque::new(),
            }
        });
''', '''                sent_packets: VecDeque::new(),
                wants_updates: false,
                updated_at: None,
                updated: 0,
            }
        });
''')
one('''                        stats.without_updates += usize::from(flags.without_updates);
''', '''                        stats.without_updates += usize::from(flags.without_updates);
                        session.wants_updates |= !flags.without_updates;
''')
one('''    let mut encrypted_packets = 0usize;
''', '''    let mut encrypted_packets = 0usize;
    let mut last_session: Option<i64> = None;
''')
one('''        let (packet, quick_ack) = match decoder.decode_client_frame(&mut wire.plain) {
            Ok(Some(frame)) => frame,
            Ok(None) => {
                if !wire.read_some(&stop)? {
''', '''        if let (Some(id), Some((every, body, most))) = (last_session, UPDATES.get()) {
            let mut packets = Vec::new();
            if let Some(session) = shared.lock().unwrap().sessions.get_mut(&id)
                && session.wants_updates
            {
                let now = Instant::now();
                let mut at = session.updated_at.unwrap_or(now);
                while now >= at + *every && packets.len() < 300 && session.updated < *most {
                    at += *every;
                    session.updated += 1;
                    session.peer.server_time = server_now(session.clock_offset);
                    let msg_id = session.peer.next_msg_id(false);
                    session.unacked.push((msg_id, 1, body.clone()));
                    packets.push(session.peer.seal(msg_id, 1, body));
                    resent_for.answers.insert(msg_id);
                }
                session.updated_at = Some(at);
            }
            for packet in packets {
                wire.send_frame(&packet)?;
            }
        }

        let (packet, quick_ack) = match decoder.decode_client_frame(&mut wire.plain) {
            Ok(Some(frame)) => frame,
            Ok(None) => {
                if !wire.read_some(&stop)? {
''')
one('''        if kill_now {
            let _ = wire.stream.shutdown(Shutdown::Both);
            return Ok(());
        }
        if let Some(mode) = trickle {
''', '''        last_session = Some(session_id);
        if kill_now {
            let _ = wire.stream.shutdown(Shutdown::Both);
            return Ok(());
        }
        if let Some(mode) = trickle {
''')
open(path, 'w', encoding='utf-8').write(s)

open(root + 'src/bin/mock-telegram.rs', 'w', encoding='utf-8').write('''//! mock-telegram <address of the datacenter> <address of api.py> [<address of a door> <its secret, hex>]...
use std::net::TcpStream;
use std::sync::Mutex;

use mtproto_testserver::{EXTERNAL, ServerOptions, TestServer, UPDATES};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let api = TcpStream::connect(&a[2]).expect("api.py");
    api.set_nodelay(true).expect("nodelay");
    assert!(EXTERNAL.set(Mutex::new(api)).is_ok());
    if let Some((rate, size)) = std::env::var("MOCK_UPDATES").ok().and_then(|v| v.split_once(',').map(|(a, b)| (a.to_owned(), b.to_owned()))) {
        let every = std::time::Duration::from_secs_f64(1.0 / rate.trim().parse::<f64>().expect("a second"));
        let mut body = Vec::new();
        if let Some(hex) = size.trim().strip_prefix("hex:") {
            body.extend((0..hex.len()).step_by(2).map(|i| u8::from_str_radix(&hex[i..i + 2], 16).expect("hex")));
            assert!(UPDATES.set((every, body, 15)).is_ok());
        } else {
        // updates: so many times that somebody nobody knows was seen just now
        let count = (size.trim().parse::<usize>().expect("bytes").saturating_sub(36) / 20).max(1);
        body.extend_from_slice(&0x74ae_4240u32.to_le_bytes());
        body.extend_from_slice(&0x1cb5_c415u32.to_le_bytes());
        body.extend_from_slice(&(count as i32).to_le_bytes());
        for i in 0..count {
            body.extend_from_slice(&0xe5bd_f8deu32.to_le_bytes());
            body.extend_from_slice(&(5_000_000_000i64 + i as i64).to_le_bytes());
            body.extend_from_slice(&0x008c_703fu32.to_le_bytes());
            body.extend_from_slice(&(1_700_000_000i32 + i as i32).to_le_bytes());
        }
        for _ in 0..2 {
            body.extend_from_slice(&0x1cb5_c415u32.to_le_bytes());
            body.extend_from_slice(&0i32.to_le_bytes());
        }
        body.extend_from_slice(&1_700_000_000i32.to_le_bytes());
        body.extend_from_slice(&0i32.to_le_bytes());
        assert!(UPDATES.set((every, body, usize::MAX)).is_ok());
        }
    }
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
