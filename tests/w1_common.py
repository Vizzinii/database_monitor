# -*- coding: utf-8 -*-
"""W1 验收脚本公共工具（宿主机执行；默认 W1 fresh 实例 http://127.0.0.1:18083）。

- Api：Cookie 会话 + CSRF 双重提交（登录/me 取得的 csrfToken；写请求自动带 X-CSRF-Token 与 Origin）。
- ensure_admin()：首次引导管理员默认 MUST_CHANGE_PASSWORD=1，这里用非同步目录保存的初始/新口令
  完成一次改密并重新登录；之后所有测试使用新口令。
- 口令文件只位于非同步 ~/.dem-lab/w1/（600），不写入仓库/证据/日志。
"""
import base64
import http.client
import http.cookiejar
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("DEMX_W1_BASE", "http://127.0.0.1:18083")
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
WS = os.path.abspath(os.path.join(REPO, ".."))
KEY = os.environ.get("DEMX_SSH_KEY", os.path.join(os.path.expanduser("~"), ".dem-lab", "ssh", "demx_laptop"))
TOPIC_FILE = os.environ.get("DEMX_NTFY_TOPIC_FILE", os.path.join(os.path.expanduser("~"), ".dem-lab", "tunnel-topic.txt"))
SSH_EXE = os.environ.get("DEMX_SSH_EXE", "ssh.exe")
FRESH_ROOT = os.environ.get("DEMX_W1_ROOT", "/home/demxdev/w1-fresh")
FRESH_ENV = FRESH_ROOT + "/opt/config/server.env"
W1_SECRETS = os.environ.get("DEMX_W1_SECRETS_DIR", os.path.join(os.path.expanduser("~"), ".dem-lab", "w1"))
ADMIN_PW_FILE = os.environ.get("DEMX_W1_ADMIN_PW_FILE", os.path.join(W1_SECRETS, "admin.pass"))


def out_dir():
    return os.environ.get("DEMX_W1_EVIDENCE", os.path.join(REPO, "evidence", "W1"))


class Api:
    def __init__(self, base=None):
        self.base = (base or BASE).rstrip("/")
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))
        self.csrf = None
        parsed = urllib.parse.urlparse(self.base)
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        self.origin = "%s://%s:%d" % (parsed.scheme, parsed.hostname, port)

    def _set_csrf_cookie(self, value):
        if not value:
            return
        for c in list(self.cj):
            if c.name == "DEMX_CSRF":
                self.cj.clear(c.domain, c.path, c.name)
        c = http.cookiejar.Cookie(version=0, name="DEMX_CSRF", value=value, port=None, port_specified=False,
                                  domain=urllib.parse.urlparse(self.base).hostname, domain_specified=True,
                                  domain_initial_dot=False, path="/", path_specified=True, secure=False,
                                  expires=None, discard=True, comment=None, comment_url=None, rest={})
        self.cj.set_cookie(c)

    def req(self, path, method="GET", body=None, timeout=30, headers=None, retry_get=True):
        attempts = 4 if (method == "GET" and retry_get) else 1
        for attempt in range(attempts):
            try:
                return self._req_once(path, method, body, timeout, headers)
            except (urllib.error.URLError, ConnectionError, TimeoutError, http.client.HTTPException, OSError):
                if attempt == attempts - 1:
                    raise
                time.sleep(2)

    def _req_once(self, path, method="GET", body=None, timeout=30, headers=None):
        data = None
        h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            h["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD", "OPTIONS") and self.csrf:
            h.setdefault("X-CSRF-Token", self.csrf)
            h.setdefault("Origin", self.origin)
        r = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        try:
            resp = self.opener.open(r, timeout=timeout)
            status = resp.status
            text = resp.read().decode("utf-8", "replace")
            resp_headers = resp.headers
        except urllib.error.HTTPError as e:
            status = e.code
            text = e.read().decode("utf-8", "replace")
            resp_headers = e.headers
        try:
            parsed = json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            parsed = text
        if isinstance(parsed, dict) and path.startswith("/api/auth/"):
            token = parsed.get("csrfToken")
            if token:
                self.csrf = token
                self._set_csrf_cookie(token)
        if status == 401 and path.startswith("/api/auth/me"):
            pass
        return status, parsed

    def get(self, path, **kw):
        return self.req(path, "GET", **kw)

    def post(self, path, body=None, **kw):
        return self.req(path, "POST", body, **kw)

    def put(self, path, body=None, **kw):
        return self.req(path, "PUT", body, **kw)

    def delete(self, path, body=None, **kw):
        return self.req(path, "DELETE", body, **kw)

    def login(self, pw, user="admin"):
        s, r = self.post("/api/auth/login", {"username": user, "password": pw})
        if s == 200 and isinstance(r, dict):
            if r.get("csrfToken"):
                self.csrf = r["csrfToken"]
        return s == 200 and isinstance(r, dict) and r.get("authenticated") is True, r


def read_secret(name):
    p = os.path.join(W1_SECRETS, name)
    return open(p, encoding="ascii").read().strip()


def ensure_admin(api=None, admin_pw=None):
    """保证 admin 能用新口令登录；若仍为引导口令，则调用 change-password 改密并重新登录。返回 api。"""
    api = api or Api()
    new_pw = admin_pw or (open(ADMIN_PW_FILE, encoding="ascii").read().strip() if os.path.exists(ADMIN_PW_FILE) else read_secret("admin.pass"))
    s, r = api.post("/api/auth/login", {"username": "admin", "password": new_pw})
    if s == 200 and isinstance(r, dict) and r.get("authenticated"):
        api.csrf = r.get("csrfToken")
        return api
    init_pw = read_secret("admin-init.pass") if os.path.exists(os.path.join(W1_SECRETS, "admin-init.pass")) else None
    if init_pw:
        s, r = api.post("/api/auth/login", {"username": "admin", "password": init_pw})
        if s == 200 and isinstance(r, dict):
            api.csrf = r.get("csrfToken")
            if r.get("mustChangePassword"):
                s2, r2 = api.post("/api/auth/change-password", {"currentPassword": init_pw, "newPassword": new_pw})
                if s2 != 200:
                    raise RuntimeError("admin change-password failed: %s %s" % (s2, r2))
                api.cj.clear()
                api.csrf = None
                ok, r3 = api.login(new_pw)
                if not ok:
                    raise RuntimeError("relogin with new admin password failed: %s" % r3)
                return api
    raise RuntimeError("admin login failed: %s %s" % (s, r))


def _endpoint():
    topic = open(TOPIC_FILE, encoding="ascii").read().strip()
    raw = urllib.request.urlopen("https://ntfy.sh/" + topic + "/raw?poll=1", timeout=30).read().decode("utf-8", "replace")
    line = None
    for l in raw.splitlines():
        if re.match(r"^ssh -p (\d+) ", l):
            line = l.strip()
    if not line:
        raise RuntimeError("no endpoint from ntfy")
    m = re.match(r"^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@(.+)$", line)
    if not m:
        raise RuntimeError("unexpected endpoint")
    return m.group(1), m.group(2)


def ssh(script, timeout=180, check=True):
    """执行远程 bash（stdin，经 base64 传 UTF-8 文本；不落远端临时脚本）。"""
    port, host = _endpoint()
    payload = base64.b64encode(script.replace("\r\n", "\n").encode("utf-8"))
    cmd = [SSH_EXE, "-i", KEY, "-p", port, "-o", "IdentitiesOnly=yes", "-o", "StrictHostKeyChecking=no",
           "-o", "UserKnownHostsFile=NUL", "-o", "ConnectTimeout=20", "-o", "BatchMode=yes",
           "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=3", "demxdev@" + host, "base64 -d | bash -s"]
    p = subprocess_run(cmd, payload, timeout)
    out = p[1].decode("utf-8", "replace")
    err = p[2].decode("utf-8", "replace")
    if check and p[0] != 0:
        raise RuntimeError("ssh failed rc=%s out=%s err=%s" % (p[0], out[-500:], err[-300:]))
    return p[0], out, err


def subprocess_run(cmd, stdin_data=None, timeout=180):
    import subprocess
    p = subprocess.run(cmd, input=stdin_data, capture_output=True, timeout=timeout + 30)
    return p.returncode, p.stdout, p.stderr


def w1_sql(statements, timeout=120, user_env=True):
    """在 W1 fresh schema 执行 SQL（经 ssh+disql）；凭据只从测试机 600 的 server.env 读取，不回显。"""
    script = (
        "set -a\n. %s\nset +a\ncd /tmp\n"
        "printf '%%s' '%s' | base64 -d > /tmp/.w1q.sql\n"
        "/dm/dmdbms/bin/disql \"$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237\" <<'SQLEOF'\n"
        "set linesize 400 pagesize 500 feedback off timing off\n"
        "SET CHAR_CODE UTF8\n"
        "@ /tmp/.w1q.sql\n"
        "SQLEOF\nrc=$?\nrm -f /tmp/.w1q.sql\nexit $rc\n"
    ) % (FRESH_ENV, base64.b64encode(statements.encode("utf-8")).decode())
    # disql script file operator: using @ not START; fallback START if needed
    return ssh(script, timeout=timeout, check=False)


def _local_run_bash(script, timeout):
    """在测试机本机直接执行 bash（DEMX_W1_LOCAL=1 时用于 VM 内运行 E2E，绕开免费隧道抖动）。"""
    import subprocess
    p = subprocess.run(["bash", "-s"], input=script.encode("utf-8"), capture_output=True, timeout=timeout + 30)
    return p.returncode, p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace")


def w1_sql_argv(statements, timeout=120):
    """执行 SQL 的稳健版本：把 SQL 从 stdin 交给 disql（通过临时文件 @），保证中文 UTF-8。"""
    b64 = base64.b64encode(statements.encode("utf-8")).decode()
    script = (
        "set -a\n. %s\nset +a\ncd /tmp\n"
        "printf '%%s' '%s' | base64 -d > /tmp/.w1q.sql\n"
        "/dm/dmdbms/bin/disql \"$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237\" <<'SQLEOF'\n"
        "set linesize 400 pagesize 500 feedback off timing off\n"
        "@ /tmp/.w1q.sql\n"
        "SQLEOF\nrc=$?\nrm -f /tmp/.w1q.sql\nexit $rc\n"
    ) % (FRESH_ENV, b64)
    if os.environ.get("DEMX_W1_LOCAL") == "1":
        return _local_run_bash(script, timeout)
    return ssh(script, timeout=timeout, check=False)


def sql_out_text(out):
    """disql 输出提取：去掉提示与计时行，保留数据行。"""
    lines = []
    for l in out.splitlines():
        s = l.rstrip()
        if not s or s.startswith("SQL>") or "已用时间" in s or "执行号" in s or re.match(r"^\s*行号", s):
            continue
        if re.match(r"^[- ]+$", s):
            continue
        lines.append(s)
    return "\n".join(lines)


class Recorder:
    def __init__(self, out_json, title=""):
        self.out_json = out_json
        self.title = title
        self.results = []
        self.evidence = {}
        os.makedirs(os.path.dirname(os.path.abspath(out_json)), exist_ok=True)
        self.saved_at = None

    def check(self, name, ok, detail=""):
        self.results.append({"name": name, "ok": bool(ok), "detail": str(detail)[:1500],
                             "at": time.strftime("%Y-%m-%d %H:%M:%S")})
        print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:300] if detail else ""), flush=True)
        return bool(ok)

    def save(self):
        passed = sum(1 for r in self.results if r["ok"])
        self.saved_at = time.strftime("%Y-%m-%d %H:%M:%S")
        data = {"title": self.title, "passed": passed, "total": len(self.results), "results": self.results,
                "evidence": self.evidence, "savedAt": self.saved_at}
        with open(self.out_json, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        print("TOTAL %d/%d" % (passed, len(self.results)), flush=True)
        return passed == len(self.results)


def poll(fn, timeout, interval=2, desc=""):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            last = fn()
            if last:
                return last
        except Exception:
            last = None
        time.sleep(interval)
    print("  poll timeout: " + desc, flush=True)
    return last


def w1_restart_platform():
    """重启 W1 fresh 实例的平台（不动 Agent/数据库）；返回后等待健康检查 UP。"""
    script = (
        "set -u\nROOT=%s\n"
        "DEMX_HOME=\"$ROOT/opt\" \"$ROOT/opt/bin/stop.sh\" >/dev/null 2>&1 || true\n"
        "sleep 2\n"
        "DEMX_HOME=\"$ROOT/opt\" \"$ROOT/opt/bin/start.sh\" > \"$ROOT/restart-platform.log\" 2>&1 || { tail -30 \"$ROOT/opt/logs/server.out\"; exit 1; }\n"
        "echo restarted pid=$(cat \"$ROOT/opt/run/server.pid\")\n"
    ) % FRESH_ROOT
    if os.environ.get("DEMX_W1_LOCAL") == "1":
        rc, out, err = _local_run_bash(script, 180)
        if rc != 0:
            raise RuntimeError("restart failed: " + out[-300:] + err[-200:])
        return rc, out, err
    return ssh(script, timeout=180, check=True)


def wait_health(base=None, timeout=120):
    base = (base or BASE).rstrip("/")
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            r = urllib.request.urlopen(base + "/api/health", timeout=5)
            if r.status == 200:
                return True
        except Exception as e:
            last = e
        time.sleep(2)
    raise RuntimeError("health check not UP: %s" % last)


def w1_agent_ctl(action, root=None):
    """停止/启动 W1 fresh 实例的 Agent（VM 内运行或经 SSH）；action ∈ stop|start|status。"""
    root = root or FRESH_ROOT
    script = "set -u\nROOT=%s\n\"$ROOT/agent/bin/%s.sh\"\n" % (root, action)
    if os.environ.get("DEMX_W1_LOCAL") == "1":
        rc, out, err = _local_run_bash(script, 60)
        if action == "stop":
            return rc, out, err
        if rc != 0:
            raise RuntimeError("agent %s failed: %s %s" % (action, out[-300:], err[-200:]))
        return rc, out, err
    return ssh(script, timeout=90, check=(action != "stop"))
