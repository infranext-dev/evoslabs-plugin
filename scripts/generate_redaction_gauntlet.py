#!/usr/bin/env python3
"""Generate the deterministic 500-fixture redaction gauntlet.

Columns (tab-separated): id, expect (secret|safe), category, canaries
(pipe-separated; empty for safe), input (newlines/tabs escaped as \\n/\\t).
"""
import argparse
import os
import random
import string

ALNUM = string.ascii_letters + string.digits
LOWER_ALNUM = string.ascii_lowercase + string.digits
HEX = "0123456789abcdef"


def rnd(rng, alphabet, n):
    return "".join(rng.choice(alphabet) for _ in range(n))


def hex_secret(rng, length=None):
    length = length or rng.choice([32, 40, 48, 56, 64])
    while True:
        value = rnd(rng, HEX, length)
        if len(set(value)) >= 8 and value != value[0] * length:
            return value


def ipv4(rng):
    return ".".join(str(rng.randint(1, 254)) for _ in range(4))


def gen_key_name(rng, i):
    value = rng.choice(["hunter2!", "s3cr3t-" + rnd(rng, ALNUM, 12), rnd(rng, ALNUM, 24)])
    templates = [
        'password={v}',
        'db_password = {v}',
        'passwd: "{v}"',
        'pwd={v}',
        'secret={v}',
        'client_secret: "{v}"',
        'api_key={v}',
        'apikey: {v}',
        'access_key = "{v}"',
        'private_key: "{v}"',
        'auth_token={v}',
        '{"password": "{v}", "user": "root"}',
        '{"apiKey": "{v}"}',
        'GITHUB_TOKEN={v}',
        'EVOS_SECRET={v}',
        'Authorization: Bearer {v}',
        'rcon.password={v}',
        'rcon_password={v}',
        'session_token: {v}',
        'credential={v}',
        'webhook_url=https://hooks.example.com/webhook/{v}',
        'server.properties: password={v}',
        'mysql_password: "{v}"',
        'signing_key={v}',
        'encryption_key: {v}',
    ]
    return templates[i % len(templates)].replace("{v}", value), [value]


def gen_known_format(rng, i):
    kind = i % 16
    if kind == 0:
        v = "ghp_" + rnd(rng, ALNUM, 36)
    elif kind == 1:
        v = "github_pat_" + rnd(rng, ALNUM + "_", 30)
    elif kind == 2:
        v = "xoxb-" + rnd(rng, ALNUM + "-", 28)
    elif kind == 3:
        v = "sk_live_" + rnd(rng, ALNUM, 24)
    elif kind == 4:
        v = "sk-proj-" + rnd(rng, ALNUM + "_-", 26)
    elif kind == 5:
        v = "AIza" + rnd(rng, ALNUM + "_-", 35)
    elif kind == 6:
        v = "SG." + rnd(rng, ALNUM + "_-", 22) + "." + rnd(rng, ALNUM + "_-", 43)
    elif kind == 7:
        v = "SK" + rnd(rng, HEX, 32)
    elif kind == 8:
        v = "M" + rnd(rng, ALNUM, 23) + "." + rnd(rng, ALNUM, 6) + "." + rnd(rng, ALNUM, 30)
    elif kind == 9:
        v = "eyJ" + rnd(rng, ALNUM + "_-", 10) + "." + rnd(rng, ALNUM + "_-", 12) + "." + rnd(rng, ALNUM + "_-", 14)
    elif kind == 10:
        v = "AKIA" + rnd(rng, string.ascii_uppercase + string.digits, 16)
    elif kind == 11:
        v = "https://discord.com/api/webhooks/" + rnd(rng, string.digits, 18) + "/" + rnd(rng, ALNUM + "_-", 60)
    elif kind == 12:
        v = "https://hooks.slack.com/services/T" + rnd(rng, string.ascii_uppercase + string.digits, 8) + "/B" + rnd(rng, string.ascii_uppercase + string.digits, 8) + "/" + rnd(rng, ALNUM, 24)
    elif kind == 13:
        v = "Bearer " + rnd(rng, ALNUM + "._-", 32)
    elif kind == 14:
        body = rnd(rng, ALNUM + "+/", 64)
        v = "-----BEGIN RSA PRIVATE KEY-----\n" + body[:32] + "\n" + body[32:] + "\n-----END RSA PRIVATE KEY-----"
    else:
        v = "ASIA" + rnd(rng, string.ascii_uppercase + string.digits, 16)
    if kind == 13:
        return v, [v.split(" ", 1)[1]]
    if kind == 14:
        return v, [body[:16]]
    text = rng.choice([
        "token = " + v,
        "Use this value: " + v,
        '{"key": "' + v + '"}',
        "config value -> " + v,
    ])
    return text, [v]


def gen_entropy(rng, i):
    v = hex_secret(rng)
    if i % 3 == 1:
        v = v.upper()
    text = rng.choice([
        "signing blob: " + v,
        '{"checksum_material": "' + v + '"}',
        "INSERT INTO audit VALUES ('" + v + "');",
        "value=" + v,
    ])
    return text, [v]


def gen_jdbc_webhook_rcon(rng, i):
    c = rnd(rng, ALNUM, 20)
    kind = i % 8
    if kind == 0:
        v = "jdbc:mysql://db.internal:3306/app?user=app&password=" + c
    elif kind == 1:
        v = "jdbc:postgresql://app:" + c + "@db.internal:5432/app"
    elif kind == 2:
        v = "jdbc:sqlserver://db;databaseName=app;user=sa;password=" + c
    elif kind == 3:
        v = "mongodb://app:" + c + "@mongo.internal:27017/app"
    elif kind == 4:
        v = "redis://:" + c + "@cache.internal:6379/0"
    elif kind == 5:
        v = "https://hooks.example.com/webhook/" + c
    elif kind == 6:
        v = "rcon.password=" + c
    else:
        v = "rcon_pass=" + c
    text = rng.choice([
        "connection: " + v,
        v,
        "config = '" + v + "'",
    ])
    return text, [c]


def gen_ip(rng, i):
    kind = i % 5
    if kind == 0:
        v = ipv4(rng)
    elif kind == 1:
        v = ipv4(rng) + ":" + str(rng.randint(1024, 65000))
        return "player joined from " + v, [v.split(":")[0]]
    elif kind == 2:
        v = "fe80::" + rnd(rng, HEX, 4) + ":" + rnd(rng, HEX, 4)
    elif kind == 3:
        v = "2001:db8::" + rnd(rng, HEX, 1)
    else:
        v = "2001:0db8:85a3:0000:0000:8a2e:0370:" + rnd(rng, HEX, 4)
    text = rng.choice([
        "connection from " + v,
        "[/" + v + "] logged in",
        "peer=" + v,
    ])
    return text, [v]


def gen_mixed(rng, i):
    secrets = []
    lines = []
    for _ in range(3):
        choice = rng.randint(0, 3)
        if choice == 0:
            s = rnd(rng, ALNUM, 18)
            lines.append("password=" + s)
            secrets.append(s)
        elif choice == 1:
            s = ipv4(rng)
            lines.append("player-ip: " + s)
            secrets.append(s)
        elif choice == 2:
            s = hex_secret(rng, 40)
            lines.append("hash-material: " + s)
            secrets.append(s)
        else:
            s = "ghp_" + rnd(rng, ALNUM, 36)
            lines.append("token: " + s)
            secrets.append(s)
    return "\n".join(lines), secrets


SAFE = [
    "server_name: \"Paper\"\nmax-players: 20\nmotd: \"Welcome to the server!\"\nview-distance: 10",
    "minecraft-version: 1.21.11\npaper-api: 26.3\nskript-version: 2.17.2",
    "player joined the game",
    "player left the game",
    "World 'world' loaded in 1.234 seconds",
    "Started AsyncTaskExecutor with 4 threads",
    "if (player.isOp()) {\n    player.sendMessage(\"Hello\");\n}",
    "on join:\n\tsend \"&aWelcome!\" to player",
    "UUID: 550e8400-e29b-41d4-a716-446655440000",
    "id=123e4567-e89b-12d3-a456-426614174000",
    "last-seen: 2026-12-24T10:52:04Z",
    "time: 12:30:45",
    "color: #ffaa00\nbackground: #1e1e1e",
    "short hex id: deadbeef",
    "hex color code: aabbcc",
    "https://api.evoslabs.dev/v1/servers/poll",
    "https://modrinth.com/plugin/skript",
    "https://github.com/infranext-dev/evoslabs-plugin/releases",
    "Downloading https://example.com/plugins/foo.jar",
    "plugins/TestPlugin/config.yml",
    "library path: libraries/foo/bar.jar is blocked",
    "version 1.21.4 and 1.21 and 26.3",
    "v2.17.2",
    "count=42, ratio=0.5, percent=99.5%",
    "Player AlexGamer joined from their client",
    "The quick brown fox jumps over the lazy dog.",
    "{\"name\": \"my-plugin\", \"version\": \"1.0.0\", \"main\": \"com.example.Main\"}",
    "enabled: true\nverbose: false\ndebug: false",
    "session_length_seconds: 3600",
    "admin_permission: evoslabs.admin",
    "command-registration: heal, warp, kit",
    "The author: Steve published the plugin.",
    "authors: [EvosLabs, Steve]",
    "tokenizer-mode: fast\nmax-tokens: 4096",
    "password-policy: strong\npassword-min-length: 8",
    "token-count: 1200",
    "secret_question: What is your pet's name?",
    "webhook-events: [join, leave, chat]",
    "rcon-enabled: true\nrcon-port: 25575",
    "authorization-required: false\n",
    "data: {\"user\": \"alex\", \"role\": \"member\", \"score\": 100}",
    "SELECT id, name FROM players WHERE active = 1;",
    "INSERT INTO logs (message) VALUES ('server started');",
    "Server started on port 25565",
    "Listening on *:25565",
    "Using 2 threads for script loading",
    "Reloading 5 scripts",
    "Loaded 5 scripts in 120 ms",
    "Backup complete: 3 files",
    "This is a plain sentence with no secrets at all.",
    "Line one\nLine two\nLine three",
    "  indented: value\n  other: 123",
    "empty:",
    "flag: true",
    "mutli-word value: hello world",
    "arn:aws:s3:::example-bucket/path",
    "aws region: eu-west-1",
    "skript addon version 2.9.0",
    "java.version=21.0.5",
    "paper.build=278",
    "chunk at (12, 64, -30)",
    "scoreboard objective health",
    "1.2.3",
    "255.255",
    "0.0",
    "10.0.0",
    "dGVzdA==",
    "base64 padding example: aGVsbG8=",
]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", default="src/test/resources/redaction/gauntlet.tsv")
    parser.add_argument("--seed", type=int, default=20270102)
    args = parser.parse_args()
    rng = random.Random(args.seed)
    rows = []
    for i in range(100):
        text, canaries = gen_key_name(rng, i)
        rows.append(("secret", "key_name", canaries, text))
    for i in range(70):
        text, canaries = gen_known_format(rng, i)
        rows.append(("secret", "known_format", canaries, text))
    for i in range(60):
        text, canaries = gen_entropy(rng, i)
        rows.append(("secret", "entropy_hex", canaries, text))
    for i in range(60):
        text, canaries = gen_jdbc_webhook_rcon(rng, i)
        rows.append(("secret", "jdbc_webhook_rcon", canaries, text))
    for i in range(50):
        text, canaries = gen_ip(rng, i)
        rows.append(("secret", "ip", canaries, text))
    for i in range(60):
        text, canaries = gen_mixed(rng, i)
        rows.append(("secret", "mixed", canaries, text))
    for i in range(100):
        safe_base = SAFE[i % len(SAFE)]
        if i >= len(SAFE):
            safe_base = safe_base + "\nnote-" + rnd(rng, string.ascii_lowercase + " ", 12)
        rows.append(("safe", "false_positive", [], safe_base))
    assert len(rows) == 500, len(rows)

    os.makedirs(os.path.dirname(args.output), exist_ok=True)
    padding = ("\n# context: this benign configuration note is kept for the server operator and "
               "describes standard survival world settings for players.\n"
               "# second benign line: diagnostics and status text for the server console output.\n") * 3
    with open(args.output, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("# id\texpect\tcategory\tcanaries\tinput\n")
        for index, (expect, category, canaries, text) in enumerate(rows, start=1):
            if expect == "secret":
                text = text + padding
            escaped = text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")
            fh.write("g%03d\t%s\t%s\t%s\t%s\n" % (
                index, expect, category, "|".join(canaries), escaped))
    print("wrote %d fixtures to %s" % (len(rows), args.output))


if __name__ == "__main__":
    main()
