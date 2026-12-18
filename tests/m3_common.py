# -*- coding: utf-8 -*-
"""W0-B 阶段三（M3）验收脚本公共工具（宿主机执行）。

默认针对 **全新隔离验收实例**（测试机 127.0.0.1:18081，经 SSH 隧道转发到宿主机 18081）：
  - 平台目录 /home/demxdev/m3-fresh/opt ，元数据库模式 DEMX_M3（DEMXDB 5237）
  - Agent 目录 /home/demxdev/m3-fresh/agent
  - 管理员口令文件在宿主机非同步目录（默认 C:\\Users\\10951\\.dem-lab\\m3-admin.pass）
不打印/不写入任何口令或密钥；SSH 只传脚本与读取输出。
"""
import base64
import http.client
import http.cookiejar
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("DEMX_M3_BASE", "http://127.0.0.1:18081")
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
WS = os.path.abspath(os.path.join(REPO, ".."))
# 2026-12-18 返工：SSH 私钥与 ntfy 发现主题不得放同步盘/仓库。都从非同步的 ~/.dem-lab 读取，
# 也可用环境变量覆盖。仓库内不再出现私钥路径或 ntfy 主题字面量。
KEY = os.environ.get("DEMX_SSH_KEY", os.path.join(os.path.expanduser("~"), ".dem-lab", "ssh", "demx_laptop"))
TOPIC_FILE = os.environ.get("DEMX_NTFY_TOPIC_FILE", os.path.join(os.path.expanduser("~"), ".dem-lab", "tunnel-topic.txt"))
SSH_EXE = os.environ.get("DEMX_SSH_EXE", "ssh.exe")

FRESH_ROOT = "/home/demxdev/m3-fresh"
FRESH_ENV = FRESH_ROOT + "/opt/config/server.env"
FRESH_OPT = FRESH_ROOT + "/opt"
FRESH_AGENT = FRESH_ROOT + "/agent"
FRESH_PORT = 18081


def admin_pw():
    path = os.environ.get("DEMX_M3_ADMIN_PW_FILE", r"C:\Users\10951\.dem-lab\m3-admin.pass")
    return open(path, encoding="ascii").read().strip()


class Api:
    """带 Cookie 会话的极简 JSON 客户端。"""

    def __init__(self, base=None):
        self.base = (base or BASE).rstrip("/")
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))

    def req(self, path, method="GET", body=None, timeout=40, headers=None):
        """发 HTTP 请求。2026-12-18 复审：测试经 Pinggy 免费隧道，隧道约每小时轮换会让本地转发端口短暂断开
        （ConnectionReset/RemoteDisconnected/timeout）。GET 遇到这类传输层错误时做短重试（约 40s 窗口），
        不把隧道抖动误判为被测系统失败；HTTP 4xx/5xx 响应不重试。写请求（POST/PUT）不自动重试，保持原语义。"""
        attempts = 8 if method == "GET" else 1
        for attempt in range(attempts):
            try:
                return self._req_once(path, method, body, timeout, headers)
            except (urllib.error.URLError, ConnectionError, TimeoutError, http.client.HTTPException, OSError) as e:
                if attempt == attempts - 1:
                    raise
                time.sleep(3 + attempt)

    def _req_once(self, path, method="GET", body=None, timeout=40, headers=None):
        data = None
        h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            h["Content-Type"] = "application/json"
        # W1（2026-12-18）：新平台会话 Cookie 的写操作要求 CSRF 双重提交 + 同源 Origin。
        # 这里由测试客户端从 CookieJar 读取登录时下发的 DEMX_CSRF 并附加；不改变任何断言。
        if method not in ("GET", "HEAD", "OPTIONS"):
            csrf = next((c.value for c in self.cj if c.name == "DEMX_CSRF"), None)
            if csrf:
                h.setdefault("X-CSRF-Token", csrf)
                h.setdefault("Origin", self.base if self.base.startswith("http") else BASE)
        r = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        try:
            resp = self.opener.open(r, timeout=timeout)
            text = resp.read().decode("utf-8", "replace")
            try:
                return resp.status, json.loads(text) if text and text[0] in "[{" else text
            except Exception:
                return resp.status, text
        except urllib.error.HTTPError as e:
            text = e.read().decode("utf-8", "replace")
            try:
                return e.code, json.loads(text) if text and text[0] in "[{" else text
            except Exception:
                return e.code, text

    def login(self, pw=None, user="admin"):
        s, r = self.req("/api/auth/login", "POST", {"username": user, "password": pw if pw is not None else admin_pw()})
        return s == 200 and isinstance(r, dict) and r.get("authenticated") is True, r

    def get(self, path, **kw):
        return self.req(path, "GET", **kw)

    def post(self, path, body=None, **kw):
        return self.req(path, "POST", body, **kw)

    def put(self, path, body=None, **kw):
        return self.req(path, "PUT", body, **kw)

    def delete(self, path, **kw):
        return self.req(path, "DELETE", **kw)


_values = {}


def ids(api=None):
    """返回 fresh 实例的 hostId / dbInstanceId / agentId / hostName 等（只读 API）。"""
    if _values:
        return _values
    a = api or Api()
    s, h = a.get("/api/hosts")
    host = (h.get("items") or [None])[0]
    s, d = a.get("/api/db-instances")
    db = next((x for x in (d.get("items") or []) if x.get("name") == "EXAMDB"), None)
    s, ag = a.get("/api/agents")
    agent = (ag.get("items") or [None])[0]
    if host is None or agent is None:
        raise RuntimeError("fresh instance has no registered host/agent yet")
    _values.update({
        "host_id": host["id"], "db_id": db["id"] if db else None, "agent_id": agent["agentId"],
        "host_name": host.get("name"), "inner_ip": host.get("innerIp"),
        "host": host, "db": db, "agent": agent,
    })
    return _values


def reset_ids():
    _values.clear()


def _endpoint():
    topic = open(TOPIC_FILE, encoding="ascii").read().strip()
    if not topic:
        raise RuntimeError("ntfy topic file is empty: " + TOPIC_FILE)
    raw = urllib.request.urlopen("https://ntfy.sh/" + topic + "/raw?poll=1", timeout=40).read().decode("utf-8", "replace")
    line = None
    for l in raw.splitlines():
        if re.match(r"^ssh -p (\d+) ", l):
            line = l.strip()
    if not line:
        raise RuntimeError("no endpoint from ntfy")
    m = re.match(r"^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@(.+)$", line)
    if not m:
        raise RuntimeError("unexpected endpoint: " + line[:80])
    return m.group(1), m.group(2)


def ssh(script, timeout=180, remote_path="/tmp/m3_cmd.sh", check=True):
    """在测试机 demxdev 上执行 bash 脚本；返回 (rc, stdout, stderr)（文本）。
    2026-12-18 返工：脚本经 stdin（bash -s）传入，不再写入远端 /tmp 临时文件，避免把含密钥的脚本留在磁盘。"""
    port, host = _endpoint()
    content = script.replace("\r\n", "\n")
    cmd = [SSH_EXE, "-i", KEY, "-p", port, "-o", "IdentitiesOnly=yes", "-o", "StrictHostKeyChecking=no",
           "-o", "UserKnownHostsFile=NUL", "-o", "ConnectTimeout=20", "-o", "BatchMode=yes",
           "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=3", "demxdev@" + host, "bash -s"]
    p = subprocess.run(cmd, input=content.encode("utf-8"), capture_output=True, timeout=timeout + 60)
    out = p.stdout.decode("utf-8", "replace")
    err = p.stderr.decode("utf-8", "replace")
    if check and p.returncode != 0:
        raise RuntimeError("ssh failed rc=%s stdout=%s stderr=%s" % (p.returncode, out[-600:], err[-400:]))
    return p.returncode, out, err


def fresh_sql(statements, timeout=90):
    """在 fresh 模式（DEMX_M3，5237）执行 SQL；口令只从测试机 600 权限 env 读取，不回显。"""
    script = (
        "set -a\n. %s\nset +a\ncd /tmp\n"
        "/dm/dmdbms/bin/disql \"$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237\" <<'SQLEOF'\n"
        "set linesize 260 pagesize 200\n%s\nSQLEOF\n" % (FRESH_ENV, statements)
    )
    rc, out, err = ssh(script, timeout=timeout, check=False)
    return rc, out, err


def sql_rows(out, marker_re):
    """从 disql 输出中粗略抽取数据行（不含表头/统计行）。"""
    lines = []
    for l in out.splitlines():
        m = re.match(r"^\s*(\d+)\s+(.*)$", l)
        if m and marker_re.search(l):
            lines.append(l.strip())
    return lines


def fresh_cmd(cmd, timeout=90):
    """在测试机执行普通命令（非 SQL）。"""
    return ssh(cmd, timeout=timeout, check=False)


def poll(fn, timeout, interval=3, desc=""):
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


class Recorder:
    def __init__(self, out_json, title=""):
        self.out_json = out_json
        self.title = title
        self.results = []
        self.evidence = {}
        os.makedirs(os.path.dirname(os.path.abspath(out_json)), exist_ok=True)

    def check(self, name, ok, detail=""):
        self.results.append({"name": name, "ok": bool(ok), "detail": str(detail)[:800],
                             "at": time.strftime("%Y-%m-%d %H:%M:%S")})
        print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:300] if detail else ""), flush=True)
        return ok

    def save(self):
        passed = sum(1 for r in self.results if r["ok"])
        data = {"title": self.title, "passed": passed, "total": len(self.results), "results": self.results,
                "evidence": self.evidence, "savedAt": time.strftime("%Y-%m-%d %H:%M:%S")}
        with open(self.out_json, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        print("TOTAL %d/%d" % (passed, len(self.results)), flush=True)
        return passed == len(self.results)


def out_dir():
    return os.environ.get("DEMX_M3_EVIDENCE", os.path.join(REPO, "evidence", "M3"))
