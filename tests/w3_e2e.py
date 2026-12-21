# -*- coding: utf-8 -*-
"""W3 综合 E2E：系统管理/巡检/自定义监控/批量/资源包/导入导出/DEM API v2（P0）。

默认在 W3 fresh 实例本机（VM）执行： DEMX_W3_BASE=http://127.0.0.1:18086。
口令/密钥只从 $DEMX_W3_ROOT/secrets 读取，不写入证据/日志。
"""
import hashlib
import http.cookiejar
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("DEMX_W3_BASE", "http://127.0.0.1:18086").rstrip("/")
ROOT = os.environ.get("DEMX_W3_ROOT", "/home/demxdev/w3-fresh")
EXAM_PW = os.environ.get("DEMX_EXAM_PASSWORD", "")
RESULTS = []
TAG = os.environ.get("DEMX_W3_TAG", str(int(time.time())))
MIGRATION_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "deploy", "db", "migrations"))
MIGRATION_RE = re.compile(r"^V([0-9][0-9A-Za-z_.-]*)__.*\.sql$")


def latest_migration_version():
    """与 SchemaMigrator 同一排序规则，版本号随当前仓库 migrations 动态计算。"""
    names = sorted(name for name in os.listdir(MIGRATION_DIR) if MIGRATION_RE.match(name))
    if not names:
        raise RuntimeError("no V*.sql migration found under " + MIGRATION_DIR)
    return MIGRATION_RE.match(names[-1]).group(1)


def secret(name):
    with open(os.path.join(ROOT, "secrets", name), encoding="ascii") as f:
        return f.read().strip()


class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))
        self.csrf = None
        p = urllib.parse.urlparse(BASE)
        self.origin = "%s://%s:%s" % (p.scheme, p.hostname, p.port or 80)

    def req(self, path, method="GET", body=None, timeout=40, headers=None, raw=False):
        data = None
        h = dict(headers or {})
        if body is not None:
            if isinstance(body, (bytes, bytearray)):
                data = body
            else:
                data = json.dumps(body).encode("utf-8")
                h["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD", "OPTIONS") and self.csrf:
            h.setdefault("X-CSRF-Token", self.csrf)
            h.setdefault("Origin", self.origin)
        r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
        try:
            resp = self.opener.open(r, timeout=timeout)
            status = resp.status
            raw_bytes = resp.read()
            rh = dict(resp.headers)
        except urllib.error.HTTPError as e:
            status = e.code
            raw_bytes = e.read()
            rh = dict(e.headers)
        self.last_headers = rh
        text = raw_bytes.decode("utf-8", "replace")
        if raw:
            return status, raw_bytes, rh
        try:
            parsed = json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            parsed = text
        if isinstance(parsed, dict) and path.startswith("/api/auth/"):
            if parsed.get("csrfToken"):
                self.csrf = parsed["csrfToken"]
        return status, parsed

    def get(self, p, **kw): return self.req(p, "GET", **kw)
    def post(self, p, body=None, **kw): return self.req(p, "POST", body, **kw)
    def put(self, p, body=None, **kw): return self.req(p, "PUT", body, **kw)
    def delete(self, p, body=None, **kw): return self.req(p, "DELETE", body, **kw)


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:500]})
    print(("PASS " if cond else "FAIL ") + name + ((" :: " + str(detail)[:200]) if detail and not cond else ""))


def ensure_admin():
    api = Api()
    admin_pw = secret("admin.pass")
    init_pw = secret("admin-init.pass")
    s, r = api.post("/api/auth/login", {"username": "admin", "password": admin_pw})
    if not (s == 200 and isinstance(r, dict) and r.get("authenticated")):
        s, r = api.post("/api/auth/login", {"username": "admin", "password": init_pw})
        if s == 200 and isinstance(r, dict) and r.get("authenticated"):
            if r.get("user", {}).get("mustChangePassword") or r.get("mustChangePassword"):
                s2, r2 = api.post("/api/auth/change-password", {"currentPassword": init_pw, "newPassword": admin_pw})
                check("admin bootstrap change-password", s2 == 200, (s2, r2))
                s, r = api.post("/api/auth/login", {"username": "admin", "password": admin_pw})
                check("admin login after change", s == 200 and r.get("authenticated") is True, (s, r))
    else:
        check("admin login", True)
    return api


def main():
    run_started = time.strftime("%Y-%m-%dT%H:%M:%S")
    api = ensure_admin()
    s, me = api.get("/api/auth/me")
    check("admin me superAdmin", s == 200 and me.get("superAdmin") is True, me)

    # ---------- W3.1 system status / config ----------
    s, st = api.get("/api/system/status")
    check("W3.1 system status 200", s == 200, s)
    expected_schema = latest_migration_version()
    check("W3.1 system status db up + schema max V%s (all current migrations applied)" % expected_schema,
          s == 200 and st.get("database", {}).get("connected") is True
          and str(st.get("database", {}).get("schemaVersion", "")) == expected_schema, st.get("database"))
    check("W3.1 system status no secrets", "master" not in json.dumps(st).lower() and "password" not in json.dumps(st).lower())
    s, cfg = api.put("/api/system-config/agent_script_enabled", {"value": "9"})
    check("W3.1 config out-of-range 400", s == 400, (s, cfg))
    s, cfg = api.put("/api/system-config/dem_page_refresh_freq", {"value": "61"})
    check("W3.1 config valid update", s == 200, (s, cfg))
    s, cfg = api.put("/api/system-config/dem_page_refresh_freq", {"value": "60"})

    # ---------- DB instance + host ----------
    s, hosts = api.get("/api/hosts")
    check("hosts list", s == 200 and len(hosts.get("items", [])) >= 1, s)
    host = hosts["items"][0]
    host_id = host["id"]
    for attempt in range(30):
        s, h = api.get("/api/hosts/%d" % host_id)
        if s == 200 and h.get("status") == "ONLINE":
            break
        time.sleep(1)
    check("fresh agent registered host ONLINE", s == 200 and h.get("status") == "ONLINE", h.get("status"))
    s, dbs = api.get("/api/db-instances")
    db_id = None
    for d in dbs.get("items", []):
        if d.get("name") == "W3_EXAMDB":
            db_id = d.get("id")
    if not db_id:
        s, d = api.post("/api/db-instances", {"hostId": host_id, "name": "W3_EXAMDB", "dbType": "DM8",
            "port": 5238, "host": "127.0.0.1", "username": "SYSDBA", "password": EXAM_PW,
            "instanceName": "EXAMDB", "connectParams": "", "enabled": True})
        check("create EXAMDB db instance", s == 201, (s, d))
        db_id = d.get("id") if isinstance(d, dict) else None
    check("db instance id present", bool(db_id), db_id)

    # ---------- W3.2 inspections ----------
    s, tpls = api.get("/api/inspect-templates")
    builtin = [t for t in tpls.get("items", []) if t.get("builtin")]
    check("W3.2 builtin inspection template seeded", s == 200 and len(builtin) >= 1, s)
    s, tpl = api.post("/api/inspect-templates", {"name": "W3-E2E-巡检模板-" + TAG, "description": "e2e", "enabled": True,
        "items": [
            {"name": "安全常量", "sql": "SELECT 1 FROM DUAL", "expectType": "EQ", "expectValue": "1", "severity": "FAIL", "timeoutMs": 5000},
            {"name": "写语句注入应被拒绝", "sql": "DELETE FROM V$SESSIONS", "expectType": "NONE", "severity": "FAIL", "timeoutMs": 5000},
        ]})
    check("W3.2 template create with write SQL rejected 400", s == 400, (s, tpl))
    s, tpl = api.post("/api/inspect-templates", {"name": "W3-E2E-巡检模板-" + TAG, "description": "e2e", "enabled": True,
        "items": [
            {"name": "安全常量", "sql": "SELECT 1 FROM DUAL", "expectType": "EQ", "expectValue": "1", "severity": "FAIL", "timeoutMs": 5000},
            {"name": "会话数", "sql": "SELECT COUNT(*) FROM V$SESSIONS", "expectType": "NONE", "severity": "WARN", "timeoutMs": 5000},
            {"name": "XSS 载荷转义", "sql": "SELECT '<script>w3xss</script>' AS X FROM DUAL", "expectType": "NONE", "severity": "WARN", "timeoutMs": 5000},
            {"name": "不存在表", "sql": "SELECT * FROM NO_SUCH_TABLE_W3_E2E", "expectType": "NONE", "severity": "FAIL", "timeoutMs": 5000},
        ]})
    check("W3.2 template create valid", s == 201, (s, tpl))
    tpl_id = tpl.get("id") if isinstance(tpl, dict) else None
    s, plan = api.post("/api/inspect-plans", {"name": "W3-E2E-巡检计划-" + TAG, "templateId": tpl_id, "targetType": "DB",
                                             "targetId": db_id, "cron": "0 0 3 * * ?", "enabled": True})
    check("W3.2 create plan", s == 201, (s, plan))
    plan_id = plan.get("id") if isinstance(plan, dict) else None
    s, run = api.post("/api/inspect-plans/%s/run" % plan_id, {})
    check("W3.2 manual run 200", s == 200, s)
    results = run.get("results", []) if isinstance(run, dict) else []
    check("W3.2 run has isolated results", s == 200 and len(results) == 4, [r.get("status") for r in results])
    check("W3.2 pass/warn/error counts", s == 200 and run.get("passCount") == 3 and run.get("warnCount") == 0 and run.get("errorCount") == 1,
          run.get("summary") if isinstance(run, dict) else None)
    check("W3.2 result includes sql text for detail view", bool(results) and all(r.get("sql") for r in results))
    check("W3.2 failure isolation total completed", s == 200 and run.get("status") in ("ERROR", "FAIL"), run.get("status"))
    run_id = run.get("id") if isinstance(run, dict) else None
    s, raw, rh = api.req("/api/inspect-runs/%s/report" % run_id, raw=True)
    html = raw.decode("utf-8", "replace") if raw else ""
    check("W3.2 report HTML view", s == 200 and "<html" in html and "联机巡检" in html, s)
    s, raw2, rh2 = api.req("/api/inspect-runs/%s/report/download" % run_id, raw=True)
    check("W3.2 report download attachment", s == 200 and "attachment" in str(rh2.get("Content-Disposition", "")), rh2.get("Content-Disposition"))
    check("W3.2 report escapes XSS payload", "&lt;script&gt;w3xss&lt;/script&gt;" in html and "<script>w3xss</script>" not in html)
    check("W3.2 report security headers", str(rh.get("X-Content-Type-Options", "")).lower() == "nosniff"
          and "default-src" in str(rh.get("Content-Security-Policy", "")) and "charset=utf-8" in str(rh.get("Content-Type", "")).lower(),
          (rh.get("X-Content-Type-Options"), rh.get("Content-Security-Policy"), rh.get("Content-Type")))

    # ---------- W3.3 custom monitor ----------
    s, cm = api.post("/api/custom-monitors", {"name": "W3-E2E-自定义SQL-" + TAG, "monitorType": "SQL", "targetType": "DB",
                                              "targetId": db_id, "definition": "SELECT 42 FROM DUAL",
                                              "intervalSec": 10, "timeoutMs": 5000, "enabled": True})
    check("W3.3 create custom monitor SQL 201", s == 201, (s, cm))
    cm_id = cm.get("id") if isinstance(cm, dict) else None
    got = None
    if cm_id:
        deadline = time.time() + 60
        while time.time() < deadline:
            s, runs = api.get("/api/custom-monitors/%s/runs?limit=10" % cm_id)
            items = runs.get("items", []) if isinstance(runs, dict) else []
            if items:
                got = items[0]
                break
            time.sleep(2)
    check("W3.3 agent EXECUTED custom SQL and reported result", got is not None and got.get("status") == "SUCCESS", got)
    check("W3.3 custom result value 42", got is not None and (got.get("value") == 42 or "42" in str(got.get("resultText"))), got)

    # ---------- W3.4 batch ----------
    s, bt = api.post("/api/batch-tasks", {"name": "W3-E2E-批量SQL-" + TAG, "taskType": "SQL",
                                          "content": "SELECT 1 FROM DUAL", "parallelism": 1, "timeoutMs": 15000,
                                          "enabled": True, "description": "e2e"})
    check("W3.4 create batch task SQL", s == 201, (s, bt))
    bt_id = bt.get("id") if isinstance(bt, dict) else None
    s, run = api.post("/api/batch-tasks/%s/run" % bt_id, {"targetIds": [db_id]})
    check("W3.4 start batch run 200", s == 200, (s, run))
    br_id = run.get("id") if isinstance(run, dict) else None
    detail = run
    deadline = time.time() + 40
    while time.time() < deadline and detail.get("status") in ("RUNNING", "PENDING"):
        time.sleep(1)
        s, detail = api.get("/api/batch-runs/%s" % br_id)
    check("W3.4 batch SQL run SUCCESS", detail.get("status") == "SUCCESS" and detail.get("okCount") == 1, detail.get("status"))
    s, det = api.get("/api/batch-runs/%s" % br_id)
    items = det.get("items", [])
    check("W3.4 batch item result visible", bool(items) and "1" in str(items[0].get("resultText")), items[:1])

    # SSH path without credential -> explicit failure (not fake success)
    s, ssh_task = api.post("/api/batch-tasks", {"name": "W3-E2E-批量SSH-无凭据-" + TAG, "taskType": "SSH",
                                                "content": "echo w3-ssh", "parallelism": 1, "timeoutMs": 5000, "enabled": True})
    if s == 201:
        s, r = api.post("/api/batch-tasks/%s/run" % ssh_task["id"], {"targetIds": [host_id]})
        r_id = r.get("id")
        deadline = time.time() + 20
        d = r
        while time.time() < deadline and d.get("status") in ("RUNNING", "PENDING"):
            time.sleep(1)
            s, d = api.get("/api/batch-runs/%s" % r_id)
        check("W3.4 SSH without credential fails explicitly (no fake success)", d.get("status") == "FAILED", d.get("status"))
    else:
        check("W3.4 SSH task create", False, s)

    # ---- W3 审计整改：SSH 成功路径（本机 127.0.0.1:2222 MINA SSHD fixture）----
    import socket as _socket
    def _port_open(port):
        try:
            sck = _socket.create_connection(("127.0.0.1", port), timeout=2)
            sck.close()
            return True
        except OSError:
            return False
    if _port_open(2222):
        s, cred = api.put("/api/hosts/%s/ssh-credential" % host_id,
                          {"port": 2222, "username": "w3ssh", "password": "W3Ssh#Test"})
        check("W3.4 ssh credential save 200 (encrypted at rest)", s == 200 and cred.get("hasCredential") is True, (s, cred))
        s, cv = api.get("/api/hosts/%s/ssh-credential" % host_id)
        check("W3.4 ssh credential view masks password", s == 200 and cv.get("configured") is True
              and "password" not in json.dumps(cv).lower() and cv.get("username") == "w3ssh", cv)
        s, stask2 = api.post("/api/batch-tasks", {"name": "W3-E2E-SSH成功-" + TAG, "taskType": "SSH",
                                                  "content": "echo w3-ssh-test", "parallelism": 1,
                                                  "timeoutMs": 10000, "enabled": True})
        check("W3.4 create SSH task", s == 201, (s, stask2))
        if s == 201:
            s, sr = api.post("/api/batch-tasks/%s/run" % stask2["id"], {"targetIds": [host_id]})
            srid = sr.get("id") if isinstance(sr, dict) else None
            sd = sr
            deadline = time.time() + 30
            while time.time() < deadline and sd.get("status") in ("RUNNING", "PENDING"):
                time.sleep(1)
                s, sd = api.get("/api/batch-runs/%s" % srid)
            check("W3.4 SSH success path run SUCCESS", sd.get("status") == "SUCCESS" and sd.get("okCount") == 1,
                  (sd.get("status"), sd.get("failCount")))
            sitems = sd.get("items", [])
            check("W3.4 SSH success output visible", bool(sitems) and "w3-ssh-ok: echo w3-ssh-test" in str(sitems[0].get("resultText")),
                  sitems[0].get("resultText") if sitems else None)
        s, cv2 = api.get("/api/hosts/%s/ssh-credential" % host_id)
        fp = cv2.get("hostKeyFingerprint") if isinstance(cv2, dict) else None
        check("W3.4 SSH TOFU host key fingerprint recorded", bool(fp) and str(fp).startswith("SHA256:"), fp)

        # SSH 超时：fixture 的 sleep 命令 4 秒；timeoutMs 1000 → TIMEOUT
        s, ttask = api.post("/api/batch-tasks", {"name": "W3-E2E-SSH超时-" + TAG, "taskType": "SSH",
                                                 "content": "sleep", "parallelism": 1, "timeoutMs": 1000, "enabled": True})
        if s == 201:
            s, trr = api.post("/api/batch-tasks/%s/run" % ttask["id"], {"targetIds": [host_id]})
            trid = trr.get("id") if isinstance(trr, dict) else None
            td = trr
            deadline = time.time() + 30
            while time.time() < deadline and td.get("status") in ("RUNNING", "PENDING"):
                time.sleep(1)
                s, td = api.get("/api/batch-runs/%s" % trid)
            ty = td.get("items", [{}])[0].get("status") if td.get("items") else None
            check("W3.4 SSH timeout -> item TIMEOUT", ty == "TIMEOUT", (td.get("status"), ty))
        # SSH 大输出：fixture bigoutput 写 ~1MB，平台应只保留有界长度（MaxOOL 不炸）
        s, btask = api.post("/api/batch-tasks", {"name": "W3-E2E-SSH大输出-" + TAG, "taskType": "SSH",
                                                 "content": "bigoutput", "parallelism": 1, "timeoutMs": 20000, "enabled": True})
        if s == 201:
            s, brr = api.post("/api/batch-tasks/%s/run" % btask["id"], {"targetIds": [host_id]})
            bridb = brr.get("id") if isinstance(brr, dict) else None
            bd = brr
            deadline = time.time() + 40
            while time.time() < deadline and bd.get("status") in ("RUNNING", "PENDING"):
                time.sleep(1)
                s, bd = api.get("/api/batch-runs/%s" % bridb)
            bout = str(bd.get("items", [{}])[0].get("resultText") or "") if bd.get("items") else ""
            check("W3.4 SSH large output bounded (no OOM; truncated marker)", len(bout) <= 4600 and "truncated" in bout,
                  len(bout))
        # 用错口令：显式 FAILED
        s, bcred = api.put("/api/hosts/%s/ssh-credential" % host_id,
                           {"port": 2222, "username": "w3ssh", "password": "WrongPassword#1"})
        s, wtask = api.post("/api/batch-tasks", {"name": "W3-E2E-SSH错误口令-" + TAG, "taskType": "SSH",
                                                 "content": "echo x", "parallelism": 1, "timeoutMs": 5000, "enabled": True})
        if s == 201:
            s, wrr = api.post("/api/batch-tasks/%s/run" % wtask["id"], {"targetIds": [host_id]})
            wrid = wrr.get("id") if isinstance(wrr, dict) else None
            wd2 = wrr
            deadline = time.time() + 30
            while time.time() < deadline and wd2.get("status") in ("RUNNING", "PENDING"):
                time.sleep(1)
                s, wd2 = api.get("/api/batch-runs/%s" % wrid)
            check("W3.4 SSH wrong password -> FAILED (no fake success)", wd2.get("status") == "FAILED", wd2.get("status"))
        # cleanup credential
        api.delete("/api/hosts/%s/ssh-credential" % host_id)
    else:
        check("W3.4 SSH fixture reachable on 127.0.0.1:2222", False, "fixture not running")

    # script path: disabled first -> 400; enable -> success via Agent script.run
    api.put("/api/system-config/agent_script_enabled", {"value": "0"})
    s, stask = api.post("/api/batch-tasks", {"name": "W3-E2E-批量脚本-" + TAG, "taskType": "SCRIPT",
                                             "content": "echo w3-script-ok", "parallelism": 1, "timeoutMs": 15000, "enabled": True})
    check("W3.4 script task blocked while agent_script_enabled=0", s == 400, (s, stask))
    api.put("/api/system-config/agent_script_enabled", {"value": "1"})
    s, stask = api.post("/api/batch-tasks", {"name": "W3-E2E-批量脚本-" + TAG, "taskType": "SCRIPT",
                                             "content": "echo w3-script-ok", "parallelism": 1, "timeoutMs": 15000, "enabled": True})
    check("W3.4 script task create when enabled", s == 201, (s, stask))
    if s == 201:
        s, r = api.post("/api/batch-tasks/%s/run" % stask["id"], {"targetIds": [host_id]})
        r_id = r.get("id")
        d = r
        deadline = time.time() + 60
        while time.time() < deadline and d.get("status") in ("RUNNING", "PENDING"):
            time.sleep(2)
            s, d = api.get("/api/batch-runs/%s" % r_id)
        check("W3.4 SCRIPT via Agent succeeded", d.get("status") == "SUCCESS", (d.get("status"), d.get("failCount")))
        if d.get("items"):
            check("W3.4 script output visible", "w3-script-ok" in str(d["items"][0].get("resultText")), d["items"][0].get("resultText"))

    # ---------- W3.5 resource package ----------
    content_bytes = b"demx w3 resource package e2e payload\n"
    boundary = "----W3E2EBoundary" + str(int(time.time()))
    def field(name, value):
        return ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n").encode("utf-8")
    body = field("name", "w3-e2e-pack-" + TAG) + field("version", "1.0.0") + field("platform", "LINUX") + field("arch", "X86_64") + field("description", "e2e package")
    body += ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"w3-e2e-pack-" + TAG + ".tar.gz\"\r\nContent-Type: application/gzip\r\n\r\n").encode("utf-8")
    body += content_bytes + ("\r\n--" + boundary + "--\r\n").encode("utf-8")
    s, pkg = api.req("/api/resource-packages", "POST", body, headers={"Content-Type": "multipart/form-data; boundary=" + boundary})
    check("W3.5 upload resource package", s == 201, (s, pkg))
    pkg_id = pkg.get("id") if isinstance(pkg, dict) else None
    check("W3.5 upload sha256 matches", isinstance(pkg, dict) and pkg.get("sha256") == hashlib.sha256(content_bytes).hexdigest(), pkg.get("sha256") if isinstance(pkg, dict) else None)
    s, raw, rh = api.req("/api/resource-packages/%s/download" % pkg_id, raw=True)
    check("W3.5 download content equals upload", s == 200 and raw == content_bytes, (s, len(raw or b"")))
    if pkg_id:
        s, dd = api.delete("/api/resource-packages/%s" % pkg_id)
        check("W3.5 delete resource package", s == 200 and dd.get("deleted") is True, (s, dd))

    # ---- W3 审计整改二轮：multipart 配置真实生效（>1MB 资源包上传）----
    big_bytes = (b"DEMX-BIG-PACKAGE-" + str(int(time.time())).encode() + b"\n") * 55000
    big_bytes = big_bytes[:1500000]
    boundary2 = "----W3BigBoundary" + str(int(time.time()))
    def field2(name, value):
        return ("--" + boundary2 + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n").encode("utf-8")
    body2 = field2("name", "w3-big-pack-" + TAG) + field2("version", "1.5.0") + field2("platform", "LINUX") + field2("arch", "X86_64") + field2("description", "1.5MB upload test")
    body2 += ("--" + boundary2 + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"w3-big-pack-" + TAG + ".tar.gz\"\r\nContent-Type: application/gzip\r\n\r\n").encode("utf-8")
    body2 += big_bytes + ("\r\n--" + boundary2 + "--\r\n").encode("utf-8")
    s, bigpkg = api.req("/api/resource-packages", "POST", body2, headers={"Content-Type": "multipart/form-data; boundary=" + boundary2}, timeout=120)
    check("W3.5 >1MB (1.5MB) resource package upload accepted (spring.servlet.multipart effective)",
          s == 201 and isinstance(bigpkg, dict) and bigpkg.get("sizeBytes") == len(big_bytes), (s, bigpkg.get("message") if isinstance(bigpkg, dict) else bigpkg))
    bigpkg_id = bigpkg.get("id") if isinstance(bigpkg, dict) else None
    if bigpkg_id:
        check("W3.5 >1MB upload sha256 matches", bigpkg.get("sha256") == hashlib.sha256(big_bytes).hexdigest(), bigpkg.get("sha256"))
        s, rawb, rhb = api.req("/api/resource-packages/%s/download" % bigpkg_id, raw=True, timeout=120)
        check("W3.5 >1MB download stream bytes equal", s == 200 and rawb == big_bytes, (s, len(rawb or b"")))
        s, dbg = api.delete("/api/resource-packages/%s" % bigpkg_id)
        check("W3.5 >1MB package delete", s == 200 and dbg.get("deleted") is True, (s, dbg))

    # ---------- W3.6 csv / config export import ----------
    s, raw, rh = api.req("/api/export/hosts.csv", raw=True)
    ok_csv = s == 200 and raw[:3] == b"\xef\xbb\xbf" and b"name" in raw
    check("W3.6 hosts CSV with UTF-8 BOM", ok_csv, s)
    s, exp = api.get("/api/config/export")
    check("W3.6 config export schema", s == 200 and exp.get("schema") == "demx-config-v1", s)
    exp_text = json.dumps(exp)
    check("W3.6 config export no secrets", "service_key" not in exp_text and "password" not in exp_text.lower(), None)
    s, imp = api.post("/api/config/import?dryRun=true", exp)
    check("W3.6 config import dry-run", s == 200 and imp.get("dryRun") is True and imp.get("rejected") == 0, (s, imp.get("created"), imp.get("rejected")))
    s, bad = api.post("/api/config/import?dryRun=true", {"schema": "unknown-v9"})
    check("W3.6 config import bad schema 400", s == 400, s)
    s, au = api.get("/api/audit-logs?action=inspect.run&page=1&size=5")
    check("W3.6 audit filter by action works", s == 200 and au.get("total", 0) >= 1, s)

    # ---------- W3.7 DEM API v2 ----------
    def v2(domain, action, token=None, body=None, qs=""):
        url = "/api/v2/" + domain + "?action=" + action + (("&" + qs) if qs else "")
        h = {"token": token} if token else {}
        st, b = api.req(url, "POST", body if body is not None else {}, headers=h, raw=False)
        return st, b, api.last_headers
    api_pw = secret("admin.pass")
    st, enc, rh_enc = v2("sysconfig", "encrypt", None, {}, "content=" + urllib.parse.quote(api_pw))
    check("W3.7 encrypt returns data + GA stage", st == 200 and enc.get("successful") is True and enc.get("data") and rh_enc.get("X-Api-Stage") == "GA", st)
    enc_pw = enc.get("data") if isinstance(enc, dict) else ""
    st, tok, rh_tok = v2("sysconfig", "getToken", None, {}, "demUser=admin&demPwd=" + urllib.parse.quote(enc_pw) + "&validTime=600")
    check("W3.7 getToken with encrypted password", st == 200 and tok.get("successful") is True and tok.get("data"), (st, tok.get("message")))
    token = tok.get("data") if isinstance(tok, dict) else None
    st, mf, rh_mf = v2("resource", "getMainframes", token)
    check("W3.7 getMainframes with token", st == 200 and mf.get("successful") is True and isinstance(mf.get("data"), list), (st, mf.get("message")))
    st, dbs, rh_db = v2("resource", "getDatabases", token)
    check("W3.7 getDatabases with token", st == 200 and dbs.get("successful") is True and "standalones" in dbs.get("data", {}), (st, dbs.get("message")))
    st, sts, rh_st = v2("sysstat", "getSYSStatus", token)
    check("W3.7 getSYSStatus with token", st == 200 and sts.get("successful") is True and isinstance(sts.get("data"), dict), (st, sts.get("message")))
    st, cfg2, _ = v2("sysconfig", "getSYSConfig", token)
    check("W3.7 getSYSConfig with token", st == 200 and cfg2.get("successful") is True and isinstance(cfg2.get("data"), list), (st, cfg2.get("message")))
    st, noauth, _ = v2("resource", "getMainframes", None)
    check("W3.7 no token -> 401 structured", st == 401 and noauth.get("successful") is False, (st, noauth.get("message")))
    st, badtok, _ = v2("resource", "getMainframes", "not-a-token")
    check("W3.7 invalid token -> 401", st == 401 and badtok.get("successful") is False, st)
    # W4.5：createAlertRuleGroup 已实现（见 w4_api_contract.py）；用仍未实现的 createAlertConfig 验证 501 语义。
    st, notimpl, rh_ni = v2("alert", "createAlertConfig", token, {})
    check("W3.7/W4.5 unimplemented -> 501 structured, no fake success", st == 501 and notimpl.get("successful") is False, (st, notimpl.get("message")))
    # browser session cookie must not authorize /api/v2 without token: no token call already 401 even though cookie jar has session

    # ---------- permissions: viewer 403 ----------
    # W3 整改回归：每轮使用唯一的 viewer 用户名，避免上一轮的锁定/改密状态影响幂等
    viewer_username = "w3viewer" + TAG[-6:]
    s, u = api.post("/api/users", {"username": viewer_username, "displayName": "W3 Viewer", "password": "W3Viewer#Passw0rd!", "roleIds": [3]})
    check("W3 create viewer user", s == 201, (s, u))
    viewer = Api()
    s, vr = viewer.post("/api/auth/login", {"username": viewer_username, "password": "W3Viewer#Passw0rd!"})
    if not (s == 200 and isinstance(vr, dict) and vr.get("authenticated")):
        check("viewer login (initial)", False, (s, vr))
    s, vme = viewer.get("/api/auth/me")
    if vme.get("mustChangePassword"):
        s2, r2 = viewer.post("/api/auth/change-password", {"currentPassword": "W3Viewer#Passw0rd!", "newPassword": "W3Viewer#Passw0rd2!"})
        s, vr = viewer.post("/api/auth/login", {"username": viewer_username, "password": "W3Viewer#Passw0rd2!"})
    check("viewer login", s == 200, (s, vr if not isinstance(vr, dict) else list(vr.keys())))
    s, x = viewer.get("/api/system/status")
    check("ordinary user cannot access system status (403)", s == 403, s)
    s, x = viewer.get("/api/audit-logs")
    check("viewer cannot access audit logs (403)", s == 403, s)
    s, x = viewer.get("/api/inspect-templates")
    check("viewer can view inspect templates (200)", s == 200, s)
    s, x = viewer.post("/api/inspect-plans", {"name": "x", "templateId": 1, "targetType": "DB", "targetId": db_id, "cron": "0 0 1 * * ?"})
    check("viewer cannot create inspect plan (403)", s == 403, s)

    # ==================================================================
    # W3 审计整改回归（P0-1..P0-5 / P1）
    # ==================================================================

    # ---- P0-1: 全局资产写收口（有 manage 权限点的受限角色也 403）+ 对象范围 ----
    s, roles_all = api.get("/api/roles")
    w3_role_code = "W3SCOPE" + TAG
    w3_role = next((x for x in roles_all.get("items", []) if x.get("code") == w3_role_code), None)
    if not w3_role:
        s, w3_role = api.post("/api/roles", {"code": w3_role_code, "name": "W3 scope e2e " + TAG,
                                             "description": "scope-only operator for W3 remediation e2e",
                                             "permissions": ["inspect.view", "inspect.manage", "batch.view",
                                                             "batch.manage", "custom.view"],
                                             "grants": []})
        check("remediation create scope-only operator role", s == 201, (s, w3_role))
    w3_role_id = w3_role.get("id") if isinstance(w3_role, dict) else None
    w3_user_name = "w3scope" + TAG[-6:]
    s, allusers = api.get("/api/users?page=1&size=200")
    w3_user = next((u for u in allusers.get("items", []) if u.get("username") == w3_user_name), None)
    if not w3_user:
        s, w3_user = api.post("/api/users", {"username": w3_user_name, "displayName": "W3 Scope",
                                              "password": "W3Scope#Passw0rd!", "roleIds": [w3_role_id]})
        check("remediation create scope-only user", s == 201, (s, w3_user))
    w3scope = Api()
    s, sr = w3scope.post("/api/auth/login", {"username": w3_user_name, "password": "W3Scope#Passw0rd2!"})
    if not (s == 200 and isinstance(sr, dict) and sr.get("authenticated")):
        s, sr = w3scope.post("/api/auth/login", {"username": w3_user_name, "password": "W3Scope#Passw0rd!"})
        if s == 200 and isinstance(sr, dict) and sr.get("authenticated"):
            s, sme = w3scope.get("/api/auth/me")
            if sme.get("mustChangePassword"):
                s2, _r2 = w3scope.post("/api/auth/change-password",
                                       {"currentPassword": "W3Scope#Passw0rd!", "newPassword": "W3Scope#Passw0rd2!"})
                s, sr = w3scope.post("/api/auth/login", {"username": w3_user_name, "password": "W3Scope#Passw0rd2!"})
    check("remediation scope-only user login", s == 200 and isinstance(sr, dict) and sr.get("authenticated") is True, s)
    s, sr_list = w3scope.get("/api/batch-runs")
    check("P0-1 scope-only user sees no batch runs (list filtered)", s == 200 and sr_list.get("items") == [], (s, len(sr_list.get("items", [])) if isinstance(sr_list, dict) else sr_list))
    s, x = w3scope.get("/api/batch-runs/%s" % br_id)
    check("P0-1 batch run detail out-of-scope -> 403", s == 403, s)
    s, x = w3scope.post("/api/batch-runs/%s/cancel" % br_id, {})
    check("P0-1 batch run cancel out-of-scope -> 403", s == 403, s)
    s, x = w3scope.get("/api/inspect-runs")
    check("P0-1 scope-only user sees no inspection runs", s == 200 and x.get("items") == [], (s, len(x.get("items", [])) if isinstance(x, dict) else x))
    s, x = w3scope.get("/api/inspect-runs/%s" % run_id)
    check("P0-1 inspection run detail out-of-scope -> 403", s == 403, s)
    s, x = w3scope.post("/api/batch-tasks", {"name": "W3-scope-task-" + TAG, "taskType": "SQL",
                                              "content": "SELECT 1 FROM DUAL", "parallelism": 1, "timeoutMs": 5000})
    check("P0-1 global batch task write requires superAdmin -> 403", s == 403, s)
    s, x = w3scope.post("/api/inspect-templates", {"name": "W3-scope-tpl-" + TAG, "enabled": True,
                                                    "items": [{"name": "x", "sql": "SELECT 1 FROM DUAL", "expectType": "NONE"}]})
    check("P0-1 global inspect template write requires superAdmin -> 403", s == 403, s)
    s, x = w3scope.post("/api/inspect-plans", {"name": "W3-scope-plan-" + TAG, "templateId": tpl_id,
                                                 "targetType": "DB", "targetId": db_id, "cron": "0 0 1 * * ?", "enabled": True})
    check("P0-1 inspection plan on unauthorized DB -> 403", s == 403, s)

    # ---- P0-2: getToken 第一次改密门禁 / 节流锁定 / token 吊销 ----
    first_name = "w3first" + TAG[-6:]
    s, ufirst = api.post("/api/users", {"username": first_name, "displayName": "W3 First",
                                         "password": "W3First#Passw0rd!", "roleIds": [3]})
    st, enc_first, _ = v2("sysconfig", "encrypt", None, {}, "content=" + urllib.parse.quote("W3First#Passw0rd!"))
    st, tok_first, _ = v2("sysconfig", "getToken", None, {},
                          "demUser=" + first_name + "&demPwd=" + urllib.parse.quote(str(enc_first.get("data"))) + "&validTime=300")
    check("P0-2 getToken rejects mustChangePassword account (403)", st == 403 and tok_first.get("code") == "PASSWORD_CHANGE_REQUIRED",
          (st, tok_first.get("code")))

    st, enc_v, _ = v2("sysconfig", "encrypt", None, {}, "content=" + urllib.parse.quote("W3Viewer#Passw0rd2!"))
    st, tok_v, _ = v2("sysconfig", "getToken", None, {},
                      "demUser=" + viewer_username + "&demPwd=" + urllib.parse.quote(str(enc_v.get("data"))) + "&validTime=300")
    check("P0-2 getToken for viewer 200", st == 200 and tok_v.get("successful") is True, (st, tok_v.get("message")))
    vtoken = tok_v.get("data") if isinstance(tok_v, dict) else None
    st, mm, _ = v2("resource", "getMainframes", vtoken)
    check("P0-2 viewer token inherits user permissions", st == 200 and mm.get("successful") is True, st)
    s, tl = viewer.get("/api/api-tokens")
    titems = tl.get("items", []) if isinstance(tl, dict) else []
    check("P0-2 GET /api/api-tokens lists own tokens", s == 200 and len(titems) >= 1, s)
    if titems:
        s, rv = viewer.delete("/api/api-tokens/%s" % titems[0]["id"])
        check("P0-2 revoke own token", s == 200 and rv.get("revoked") is True, (s, rv))
        st, mm2, _ = v2("resource", "getMainframes", vtoken)
        check("P0-2 revoked token -> 401", st == 401, st)

    # brute force via getToken must hit account lock (not bypass login throttle)
    st, enc_bad, _ = v2("sysconfig", "encrypt", None, {}, "content=" + urllib.parse.quote("WrongPass#W3"))
    lock_codes = []
    for _i in range(6):
        st, lb, _ = v2("sysconfig", "getToken", None, {},
                       "demUser=" + viewer_username + "&demPwd=" + urllib.parse.quote(str(enc_bad.get("data"))) + "&validTime=300")
        lock_codes.append(st)
    check("P0-2 getToken 5 failures -> locked 429 ACCOUNT_LOCKED",
          lock_codes[:5] == [401, 401, 401, 401, 401] and lock_codes[5] == 429 and lb.get("code") == "ACCOUNT_LOCKED",
          lock_codes)
    s, allusers2 = api.get("/api/users?page=1&size=200")
    uid_viewer = next(u["id"] for u in allusers2.get("items", []) if u.get("username") == viewer_username)
    s, uu = api.put("/api/users/%s" % uid_viewer, {"status": "ACTIVE"})
    check("P0-2 admin unlocks viewer AFTER getToken lockout", s == 200, (s, uu.get("status") if isinstance(uu, dict) else uu))
    st, tok_v2, _ = v2("sysconfig", "getToken", None, {},
                       "demUser=" + viewer_username + "&demPwd=" + urllib.parse.quote(str(enc_v.get("data"))) + "&validTime=300")
    check("P0-2 getToken works after unlock", st == 200 and tok_v2.get("successful") is True, st)
    vtoken2 = tok_v2.get("data") if isinstance(tok_v2, dict) else None
    st, mm, _ = v2("resource", "getMainframes", vtoken2)
    check("P0-2 new viewer token works", st == 200, st)
    s, rp = api.post("/api/users/%s/reset-password" % uid_viewer, {"newPassword": "W3Viewer#Passw0rd3!"})
    check("P0-2 admin reset viewer password", s == 200, s)
    st, mm3, _ = v2("resource", "getMainframes", vtoken2)
    check("P0-2 password reset revokes existing API tokens -> 401", st == 401, st)

    # ---- P0-5 DEM v2 硬 Bug 回归 ----
    st, udq, _ = v2("ud_sql", "getUdSql", token, {}, "id=%s" % cm_id)
    check("P0-5 getUdSql returns single object by id", st == 200 and isinstance(udq.get("data"), dict)
          and int(udq["data"].get("id", 0)) == cm_id, (st, type(udq.get("data")).__name__))
    tz_q = urllib.parse.urlencode({"type": "MF", "id": host_id, "startTime": "2020-01-01 00:00:00",
                                   "endTime": "2030-01-01 00:00:00", "metricKeys": "host.cpu.usage_percent"})
    st, mt, _ = v2("resource", "getMetrics", token, {}, tz_q)
    mdata = mt.get("data") if isinstance(mt, dict) else None
    ts_ok = isinstance(mdata, list) and all(isinstance(x.get("timestamp"), (str, type(None))) for x in mdata)
    check("P0-5 getMetrics timestamp is string/null not labels object", st == 200 and ts_ok,
          (st, type(mdata[0].get("timestamp")).__name__ if isinstance(mdata, list) and mdata else mdata))
    st, mn, _ = v2("resource", "getMainframes", token, {"keyword": None})
    check("P0-5 JSON null body value not coerced to 'null'", st == 200 and isinstance(mn.get("data"), list)
          and len(mn["data"]) >= 1, (st, len(mn.get("data") or [])))
    st, ars, _ = v2("audit", "getAuditRecords", token)
    aele = (ars.get("data") or {}).get("elements", [{}]) if isinstance(ars.get("data"), dict) else [{}]
    check("P0-5 getAuditRecords timestamp numeric (not null)", st == 200 and bool(aele)
          and isinstance(aele[0].get("timestamp"), (int, float)), (st, aele[0].get("timestamp") if aele else None))
    # W4.5：getAuditRecord 已按 ID 精确实现（原 P0-5 的 501 断言随计划内语义变更改为更强的精确命中/404 断言）。
    if aele and aele[0].get("id") is not None:
        st_ar, ar, _ = v2("audit", "getAuditRecord", token, {}, "id=%s" % aele[0]["id"])
        check("W4.5 getAuditRecord exact id returns same record (200, GA)",
              st_ar == 200 and isinstance(ar.get("data"), dict) and ar["data"].get("id") == aele[0]["id"]
              and ar["data"].get("operation") == aele[0].get("operation"), (st_ar, ar.get("data") if isinstance(ar, dict) else None))
        st_nf, ar_nf, _ = v2("audit", "getAuditRecord", token, {}, "id=9223372036854775807")
        check("W4.5 getAuditRecord missing id -> 404 structured",
              st_nf == 404 and ar_nf.get("successful") is False and ar_nf.get("code") == "NOT_FOUND", st_nf)
    st, bad_dom, _ = v2("nosuchdomain", "getMainframes", token)
    check("P0-5 unknown domain -> 400 INVALID_DOMAIN", st == 400 and bad_dom.get("code") == "INVALID_DOMAIN", (st, bad_dom.get("code")))
    check("P0-5 unimplemented X-Api-Stage not Deprecated", str(rh_ni.get("X-Api-Stage")) == "-", rh_ni.get("X-Api-Stage"))
    st, mg, _ = v2("resource", "getMetricGroups", token, {}, "type=MF")
    check("P0-5 getMetricGroups type=MF 200", st == 200 and mg.get("successful") is True, st)

    # ---- W3.2 定时巡检到点执行（Gate #1 缺口）----
    s, splan = api.post("/api/inspect-plans", {"name": "W3-E2E-定时巡检-" + TAG, "templateId": tpl_id,
                                                "targetType": "DB", "targetId": db_id,
                                                "cron": "*/5 * * * * ?", "enabled": True})
    check("W3.2 create scheduled plan (*/5)", s == 201, (s, splan))
    sched_plan_id = splan.get("id") if isinstance(splan, dict) else None
    sched_run = None
    deadline = time.time() + 90
    while time.time() < deadline and sched_plan_id:
        s, rr = api.get("/api/inspect-runs?planId=%s&limit=5" % sched_plan_id)
        rrs = rr.get("items", []) if isinstance(rr, dict) else []
        hits = [x for x in rrs if x.get("triggerType") == "SCHEDULE"]
        if hits:
            sched_run = hits[0]
            break
        time.sleep(3)
    check("W3.2 scheduler executes due plan (triggerType SCHEDULE)", sched_run is not None,
          sched_run.get("id") if sched_run else None)
    if sched_plan_id:
        api.put("/api/inspect-plans/%s" % sched_plan_id, {"name": "W3-E2E-定时巡检-" + TAG, "templateId": tpl_id,
            "targetType": "DB", "targetId": db_id, "cron": "0 0 4 * * ?", "enabled": False})

    # ---- W3.4 批量取消 + 全局并发上限 ----
    s, ctask = api.post("/api/batch-tasks", {"name": "W3-E2E-取消测试-" + TAG, "taskType": "SCRIPT",
                                             "content": "sleep 40", "parallelism": 1, "timeoutMs": 15000,
                                             "enabled": True})
    check("W3.4 create cancel-test script task", s == 201, (s, ctask))
    if s == 201:
        s, crun = api.post("/api/batch-tasks/%s/run" % ctask["id"], {"targetIds": [host_id]})
        crid = crun.get("id") if isinstance(crun, dict) else None
        time.sleep(1.5)
        s, cres = api.post("/api/batch-runs/%s/cancel" % crid, {})
        check("W3.4 cancel running batch run 200", s == 200, (s, cres))
        cdetail = cres if isinstance(cres, dict) else {}
        deadline = time.time() + 70
        while time.time() < deadline and cdetail.get("status") in ("RUNNING", "PENDING"):
            time.sleep(2)
            s, cdetail = api.get("/api/batch-runs/%s" % crid)
        check("W3.4 cancelled run ends CANCELLED (not SUCCESS)", cdetail.get("status") == "CANCELLED", cdetail.get("status"))
        citems = cdetail.get("items", [])
        check("W3.4 cancelled item not SUCCESS", bool(citems) and citems[0].get("status") in ("CANCELLED", "TIMEOUT", "FAILED"),
              citems[:1])

    # concurrency: start 2 long script runs; 3rd must be rejected 429
    s, ltask = api.post("/api/batch-tasks", {"name": "W3-E2E-并发测试-" + TAG, "taskType": "SCRIPT",
                                             "content": "sleep 40", "parallelism": 1, "timeoutMs": 15000, "enabled": True})
    conc_ids = []
    if s == 201:
        s1, lr1 = api.post("/api/batch-tasks/%s/run" % ltask["id"], {"targetIds": [host_id]})
        s2, lr2 = api.post("/api/batch-tasks/%s/run" % ltask["id"], {"targetIds": [host_id]})
        s3, lr3 = api.post("/api/batch-tasks/%s/run" % ltask["id"], {"targetIds": [host_id]})
        conc_ids = [x.get("id") for x in (lr1, lr2) if isinstance(x, dict) and x.get("id")]
        check("W3.4 global batch concurrency limit -> 429 TOO_MANY_RUNS",
              s1 == 200 and s2 == 200 and s3 == 429 and lr3.get("code") == "TOO_MANY_RUNS", (s1, s2, s3))
        for cid in conc_ids:
            api.post("/api/batch-runs/%s/cancel" % cid, {})
        stop_by = time.time() + 70
        for cid in conc_ids:
            while time.time() < stop_by:
                s, cd = api.get("/api/batch-runs/%s" % cid)
                if cd.get("status") not in ("RUNNING", "PENDING"):
                    break
                time.sleep(2)

    # ---- W3 审计整改二轮：job_run_log_retention_days 落库且 PUT 持久生效 ----
    s, cfgs_all = api.get("/api/system-config")
    ckeys = [c.get("configKey") for c in cfgs_all.get("items", [])] if isinstance(cfgs_all, dict) else []
    check("W3 二轮: job_run_log_retention_days 出现在 system-config 列表", s == 200 and "job_run_log_retention_days" in ckeys, len(ckeys))
    s, jr = api.put("/api/system-config/job_run_log_retention_days", {"value": "8"})
    check("W3 二轮: job_run_log_retention_days 更新 200", s == 200 and jr.get("configValue") == 8, (s, jr))
    s, cfgs_all2 = api.get("/api/system-config")
    jv = next((c.get("configValue") for c in cfgs_all2.get("items", []) if c.get("configKey") == "job_run_log_retention_days"), None)
    check("W3 二轮: job_run_log_retention_days 更新已持久（读到 8）", str(jv) == "8", jv)
    s, jr = api.put("/api/system-config/job_run_log_retention_days", {"value": "7"})
    check("W3 二轮: job_run_log_retention_days 恢复 7", s == 200 and jr.get("configValue") == 7, (s, jr))

    # ---- W3 审计整改二轮：批量子线程审计操作人（不是 system）----
    s, au_items = api.get("/api/audit-logs?action=batch.run.item&page=1&size=50")
    AI_ALL = au_items.get("items", []) if isinstance(au_items, dict) else []
    # 仅看本次运行开始后的记录（历史在修复前的记录为 system，属旧数据）
    AI = [a for a in AI_ALL if str(a.get("eventTime", "")) >= run_started]
    check("W3 二轮: batch.run.item 审计操作人为真实发起人（非 system）",
          s == 200 and len(AI) >= 1 and all(a.get("actorName") not in (None, "", "system") for a in AI),
          [a.get("actorName") for a in AI[:5]])
    s, au_cmd = api.get("/api/audit-logs?action=command.create&page=1&size=50")
    AC = au_cmd.get("items", []) if isinstance(au_cmd, dict) else []
    AC = [a for a in AC if str(a.get("eventTime", "")) >= run_started]
    bc = [a for a in AC if "script.run" == str((a.get("detail") or {}).get("type"))]
    check("W3 二轮: 批量脚本命令 command.create 审计操作人非 system",
          len(bc) >= 1 and all(a.get("actorName") not in (None, "", "system") for a in bc), [a.get("actorName") for a in bc[:5]])

    api.put("/api/system-config/agent_script_enabled", {"value": "0"})

    # ---------- audit coverage ----------
    s, au = api.get("/api/audit-logs?page=1&size=200")
    actions = [a.get("action") for a in au.get("items", [])]
    check("audit records include inspect.run", "inspect.run" in actions, actions[:20])
    check("audit records include custom.monitor.create", "custom.monitor.create" in actions)
    check("audit records include batch.run.create", "batch.run.create" in actions)
    check("audit records include package.upload", "package.upload" in actions)
    check("audit records include system.config.update", "system.config.update" in actions)

    passed = sum(1 for r in RESULTS if r["pass"])
    total = len(RESULTS)
    out = {"suite": "w3_e2e", "base": BASE, "passed": passed, "total": total, "results": RESULTS}
    out_path = sys.argv[1] if len(sys.argv) > 1 else "w3_e2e_result.json"
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("W3_E2E %d/%d" % (passed, total))
    sys.exit(0 if passed == total else 1)


if __name__ == "__main__":
    main()
