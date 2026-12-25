"""Proxy links (tg://proxy, t.me/proxy) from files or stdin -> "server port secret-hex" lines, each proxy once. The secret is read as
tgnet does: hex if every character is a hex digit, else Base64 (url-safe or not, padding optional)."""
import base64
import re
import sys
import urllib.parse


def secret(s):
    s = s.strip()
    if re.fullmatch(r'[0-9a-fA-F]+', s) and len(s) % 2 == 0:
        return s.lower()
    t = s.replace('-', '+').replace('_', '/').rstrip('=')
    try:
        return base64.b64decode(t + '=' * (-len(t) % 4)).hex()
    except ValueError:
        return None


seen = set()
for line in sys.stdin:
    if 'proxy?' not in line:
        continue
    q = urllib.parse.parse_qs(line.strip().split('?', 1)[1])
    try:
        host, port, key = q['server'][0].strip().rstrip('.'), int(q['port'][0]), secret(q['secret'][0])
    except (KeyError, ValueError):
        continue
    if not key or not host or ' ' in host or not 0 < port < 65536 or (host, port, key) in seen:
        continue
    seen.add((host, port, key))
    print(host, port, key)
