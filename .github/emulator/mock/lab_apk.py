"""An APK of the app that trusts the mock Telegram instead of the real one: the RSA key in libtmessages is replaced by the test key of the
engine's test server, in place (both keys have 2,048 bits and the exponent 65537, so the texts are equally long). For the classic engine
the key's fingerprint, a constant in the arm64 code of Handshake.cpp, is replaced as well. Only for the lab: the result is signed with a
key made on the spot. Usage: lab_apk.py <engine directory> <in.apk> <out.apk>   (then zipalign and apksigner)"""
import base64
import hashlib
import re
import struct
import sys
import zipfile

FINGERPRINT = 0xd09d1d85de64fd85


def der(tag, b):
    n = len(b)
    return bytes([tag]) + (bytes([n]) if n < 128 else b'\x81' + bytes([n]) if n < 256 else b'\x82' + struct.pack('>H', n)) + b


def test_key(engine):
    s = open(engine + '/crates/mtproto-core/src/test_support/mod.rs', encoding='utf-8').read()
    n = bytes.fromhex(re.search(r'TEST_RSA_N_HEX: &str = "([0-9a-f]+)"', s).group(1))
    e = b'\x01\x00\x01'
    text = base64.b64encode(der(0x30, der(2, (b'\0' if n[0] & 0x80 else b'') + n) + der(2, e))).decode()
    pem = '-----BEGIN RSA PUBLIC KEY-----\n' + '\n'.join(text[i:i + 64] for i in range(0, len(text), 64)) + '\n-----END RSA PUBLIC KEY-----'
    tl = b'\xfe' + struct.pack('<I', len(n))[:3] + n + b'\x03' + e
    return pem.encode(), struct.unpack('<Q', hashlib.sha1(tl).digest()[-8:])[0]


def patch(so, pem, fp):
    old = re.search(rb'-----BEGIN RSA PUBLIC KEY-----\nMIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY.*?-----END RSA PUBLIC KEY-----', so, re.S).group(0)
    assert len(old) == len(pem), (len(old), len(pem))
    keys = so.count(old)
    b = bytearray(so.replace(old, pem))
    # movz/movk Xd, #imm16, lsl #(16*hw): four instructions close together that build the fingerprint.
    words = {}
    want = [(FINGERPRINT >> (16 * h)) & 0xffff for h in range(4)]
    for h in range(4):
        for base in (0xd2800000, 0xf2800000):
            for rd in range(31):
                words[struct.pack('<I', base | h << 21 | want[h] << 5 | rd)] = (h, base, rd)
    found = 0
    at = {}
    for k, (h, base, rd) in words.items():
        p = b.find(k)
        while p >= 0:
            if p % 4 == 0:
                at.setdefault(rd, []).append((p, h, base))
            p = b.find(k, p + 1)
    for rd, hits in at.items():
        hits.sort()
        for p, h, base in hits:
            near = {x[1]: x for x in hits if abs(x[0] - p) <= 64}
            if h == 0 and len(near) == 4:
                for q, g, bs in near.values():
                    b[q:q + 4] = struct.pack('<I', bs | g << 21 | ((fp >> (16 * g)) & 0xffff) << 5 | rd)
                found += 1
    pool = bytes(b).count(struct.pack('<Q', FINGERPRINT))
    b = bytearray(bytes(b).replace(struct.pack('<Q', FINGERPRINT), struct.pack('<Q', fp)))
    print('keys replaced:', keys, '| fingerprints in code:', found, '| in data:', pool)
    assert keys and (found or pool)
    return bytes(b)


if __name__ == '__main__':
    pem, fp = test_key(sys.argv[1])
    print('test key fingerprint %016x' % fp)
    src = zipfile.ZipFile(sys.argv[2])
    with zipfile.ZipFile(sys.argv[3], 'w') as out:
        for i in src.infolist():
            if i.filename.startswith('META-INF/') and i.filename.endswith(('.RSA', '.SF', '.MF')):
                continue
            data = src.read(i.filename)
            if re.fullmatch(r'lib/[^/]+/libtmessages[^/]*\.so', i.filename):
                print(i.filename, len(data), 'stored' if i.compress_type == 0 else 'deflated')
                data = patch(data, pem, fp)
            z = zipfile.ZipInfo(i.filename, i.date_time)
            z.compress_type, z.external_attr = i.compress_type, i.external_attr
            out.writestr(z, data)
    print('written', sys.argv[3])
