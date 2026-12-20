"""Login lock for the viewer (wa-archive). Files live in WA_STATE, mode 600:
  viewer-users.json     {username: scrypt hash of the password}; when it exists, only username+password logins work
  viewer-pin            scrypt hash of the PIN (no file = no lock); used only while there is no viewer-users.json
  viewer-sessions.json  {sha256(session token): expiry}, so restarts keep logins
  api-token             local token for background tools (X-WA-Token header)
wa-archive reads these on every request, so `--set-pin` / `--clear-pin` / `--set-auth` / `--del-auth` apply without a restart."""
import getpass, hashlib, hmac, json, os, re, secrets, sys, threading, time
import waconf

PIN_FILE = os.path.join(waconf.STATE, "viewer-pin")
USERS_FILE = os.path.join(waconf.STATE, "viewer-users.json")
USER_RE = re.compile(r"[A-Za-z0-9._@-]{1,64}")
PW_MIN = 8
SESSIONS_FILE = os.path.join(waconf.STATE, "viewer-sessions.json")
API_TOKEN_FILE = os.path.join(waconf.STATE, "api-token")
COOKIE = "wa_s"
SESSION_SECS = int(waconf.get("WA_SESSION_DAYS", float) * 86400)
MIN_LEN = 4
GLOBAL = "*"  # throttle key shared by all clients
_mu = threading.Lock()
login_mu = threading.Lock()  # one login attempt at a time: parallel guesses can't slip past the throttle
_fails = {}  # throttle key -> [wrong tries in a row, locked until]


def _write_private(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f: f.write(text)
    os.replace(tmp, path)


def _remove(path):
    try: os.remove(path)
    except FileNotFoundError: pass


# ---- PIN ----
def hash_pin(pin):
    salt = secrets.token_bytes(16)
    dk = hashlib.scrypt(pin.encode("utf-8"), salt=salt, n=2**14, r=8, p=1, dklen=32)
    return f"scrypt$16384$8$1${salt.hex()}${dk.hex()}"


def check_pin(pin, stored):
    if not stored or len(pin) > 256: return False
    try:
        alg, n, r, p, salt, want = stored.split("$")
        got = hashlib.scrypt(pin.encode("utf-8"), salt=bytes.fromhex(salt), n=int(n), r=int(r), p=int(p), dklen=len(want) // 2)
    except ValueError: return False
    return alg == "scrypt" and hmac.compare_digest(got, bytes.fromhex(want))


def stored_pin():
    """Stored hash, None when there is no PIN file, '' when the file is empty (fails closed)."""
    try:
        with open(PIN_FILE, encoding="utf-8") as f: return f.read().strip()
    except FileNotFoundError: return None


def pin_set(): return os.path.exists(PIN_FILE)


# ---- username + password ----
def users_set(): return os.path.exists(USERS_FILE)


def auth_set(): return users_set() or pin_set()  # any lock at all -> every route needs a session


def _users():
    """{username: hash}; {} when the file is missing, unreadable or broken (logins then fail: closed)."""
    try:
        with open(USERS_FILE, encoding="utf-8") as f: d = json.load(f)
    except (OSError, ValueError): return {}
    return {k: v for k, v in d.items() if isinstance(k, str) and isinstance(v, str)} if isinstance(d, dict) else {}


_DUMMY = hash_pin(secrets.token_urlsafe(16))  # unknown users cost one scrypt too (no timing hint which names exist)


def check_user(user, password):
    if not isinstance(user, str) or not isinstance(password, str): return False
    stored = _users().get(user.strip().lower())
    ok = check_pin(password, stored or _DUMMY)
    return bool(stored) and ok


def set_user(user, password):
    user = user.strip().lower()
    if not USER_RE.fullmatch(user): raise ValueError("username: 1-64 of a-z 0-9 . _ @ -")
    if len(password) < PW_MIN or len(password) > 256: raise ValueError(f"password: {PW_MIN}-256 characters")
    with _mu:
        d = _users(); d[user] = hash_pin(password)
        _write_private(USERS_FILE, json.dumps(d, indent=1) + "\n")
    clear_sessions()  # a new/changed password logs every device out
    return user


def del_user(user):
    with _mu:
        d = _users()
        if d.pop(user.strip().lower(), None) is None: return False
        _write_private(USERS_FILE, json.dumps(d, indent=1) + "\n")  # an empty file still locks (fail closed)
    clear_sessions()
    return True


# ---- sessions ----
def _sessions():
    try:
        with open(SESSIONS_FILE, encoding="utf-8") as f: d = json.load(f)
        return d if isinstance(d, dict) else {}
    except (FileNotFoundError, ValueError): return {}


def _store(d):
    now = time.time()
    _write_private(SESSIONS_FILE, json.dumps({k: v for k, v in d.items() if v > now}))


def _digest(tok): return hashlib.sha256(tok.encode("utf-8")).hexdigest()


def new_session():
    tok = secrets.token_urlsafe(32)
    with _mu:
        d = _sessions(); d[_digest(tok)] = time.time() + SESSION_SECS; _store(d)
    return tok


def session_ok(tok):
    return bool(tok) and _sessions().get(_digest(tok), 0) > time.time()


def drop_session(tok):
    with _mu:
        d = _sessions(); d.pop(_digest(tok), None); _store(d)


def clear_sessions(): _remove(SESSIONS_FILE)


def cookie_token(header):
    m = re.search(r"(?:^|;)\s*wa_s=([A-Za-z0-9_-]+)", header or "")
    return m.group(1) if m else ""


def set_cookie(value, max_age, https):
    # Lax: opening the installed app / a shared link from another site keeps the session; writes still need same Origin
    return f"{COOKIE}={value}; Path=/; HttpOnly; SameSite=Lax; Max-Age={max_age}" + ("; Secure" if https else "")


# ---- wrong-login throttle: 5 wrong tries in a row (20 for the shared GLOBAL key, so one attacker can't lock
#      the owner out at once) -> lock 30s, doubling, capped at 1h ----
def wait_left(key):
    st = _fails.get(key)
    return max(0.0, st[1] - time.time()) if st else 0.0


def record(key, ok):
    with _mu:
        if ok:
            _fails.pop(key, None); return
        st = _fails.setdefault(key, [0, 0.0])
        st[0] += 1
        lim = 20 if key == GLOBAL else 5
        if st[0] >= lim: st[1] = time.time() + min(3600, 30 * 2 ** min(st[0] - lim, 7))


# ---- local token for tools/avatar-fetcher ----
def api_token():
    try:
        with open(API_TOKEN_FILE, encoding="utf-8") as f: t = f.read().strip()
    except FileNotFoundError: t = ""
    if not t:
        t = secrets.token_urlsafe(32)
        _write_private(API_TOKEN_FILE, t + "\n")
    return t


def _arg_after(argv, flag):
    i = argv.index(flag)
    return argv[i + 1] if i + 1 < len(argv) else None


def cli(argv):
    """`wa-archive --set-pin` / `--clear-pin` / `--set-auth USER [PASSWORD]` / `--del-auth USER` / `--list-auth`.
    --set-auth without PASSWORD reads it from stdin (first line) when piped, else asks twice. Returns the exit code."""
    if "--list-auth" in argv:
        print("\n".join(sorted(_users())) or "(no users)")
        return 0
    if "--del-auth" in argv:
        u = _arg_after(argv, "--del-auth")
        if not u: print("usage: --del-auth USER"); return 2
        ok = del_user(u)
        print("deleted, all devices logged out" if ok else "no such user")
        return 0 if ok else 1
    if "--set-auth" in argv:
        u = _arg_after(argv, "--set-auth")
        if not u or u.startswith("--"): print("usage: --set-auth USER [PASSWORD]   (password from stdin if omitted)"); return 2
        i = argv.index("--set-auth")
        pw = argv[i + 2] if i + 2 < len(argv) and not argv[i + 2].startswith("--") else None
        if pw is None and not sys.stdin.isatty(): pw = sys.stdin.readline().rstrip("\r\n")
        if pw is None:
            pw = getpass.getpass(f"password for {u}: ")
            if pw != getpass.getpass("again: "): print("passwords differ, nothing changed"); return 1
        try: u = set_user(u, pw)
        except ValueError as e: print(f"{e}; nothing changed"); return 1
        print(f"saved user {u!r} ({USERS_FILE}); all devices must log in again")
        return 0
    if "--clear-pin" in argv:
        _remove(PIN_FILE); clear_sessions()
        print("تم إلغاء رمز القفل. العارض صار بدون قفل.")
        return 0
    a = getpass.getpass(f"رمز جديد للعارض ({MIN_LEN} أحرف على الأقل): ")
    if len(a) < MIN_LEN:
        print(f"لازم {MIN_LEN} أحرف على الأقل. ما تغيّر شي.")
        return 1
    if a != getpass.getpass("أعد كتابة الرمز: "):
        print("الرمزين ما تطابقوا. ما تغيّر شي.")
        return 1
    _write_private(PIN_FILE, hash_pin(a) + "\n")
    clear_sessions()
    print("تم حفظ الرمز. كل الأجهزة لازم تسجّل دخول من جديد.")
    return 0


if __name__ == "__main__":  # self-check: python3 tools/viewer_lock.py (touches no files)
    h = hash_pin("abcd")
    assert check_pin("abcd", h) and not check_pin("abce", h) and not check_pin("", h) and not check_pin("abcd", None)
    assert cookie_token("x=1; wa_s=AbC-_9; y=2") == "AbC-_9" and cookie_token(None) == ""
    import tempfile  # users file in a temp dir
    USERS_FILE, SESSIONS_FILE = os.path.join(tempfile.mkdtemp(), "u.json"), os.path.join(tempfile.mkdtemp(), "s.json")
    assert not check_user("a", "x" * 8)
    set_user("Amr", "secret-pw")
    assert check_user("amr", "secret-pw") and check_user(" AMR ", "secret-pw")
    assert not check_user("amr", "secret-px") and not check_user("bob", "secret-pw") and not check_user(None, "secret-pw")
    assert oct(os.stat(USERS_FILE).st_mode & 0o777) == "0o600"
    try: set_user("a b", "secret-pw"); raise AssertionError
    except ValueError: pass
    assert del_user("amr") and users_set() and not check_user("amr", "secret-pw")  # empty file: still locked
    for _ in range(5): record("t", False)
    assert 25 < wait_left("t") <= 30
    record("t", True)
    assert wait_left("t") == 0
    print("viewer_lock: ok")
