# -*- coding: utf-8 -*-
"""W3 综合 E2E：系统管理/巡检/自定义监控/批量/资源包/导入导出/DEM API v2（P0）。

默认在 W3 fresh 实例本机（VM）执行： DEMX_W3_BASE=http://127.0.0.1:18086。
口令/密钥只从 $DEMX_W3_ROOT/secrets 读取，不写入证据/日志。
"""
import hashlib
import http.cookiejar
import json
import os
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
    api = ensure_admin()
    s, me = api.get("/api/auth/me")
    check("admin me superAdmin", s == 200 and me.get("superAdmin") is True, me)

    # ---------- W3.1 system status / config ----------
    s, st = api.get("/api/system/status")
    check("W3.1 system status 200", s == 200, s)
    check("W3.1 system status db up + schema V016", s == 200 and st.get("database", {}).get("connected") is True
          and str(st.get("database", {}).get("schemaVersion", "")).endswith("016"), st.get("database"))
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
            {"name": "会话数", "sql": "SELECT COUNT(*) FROM V$SESSIONS", "expectType": "NONE", "severity": "WARN", "timeoutMs": 5000},
            {"name": "不存在表（应 ERROR 而不拖垮其他项）", "sql": "SELECT * FROM NO_SUCH_TABLE_W3_E2E", "expectType": "NONE", "severity": "FAIL", "timeoutMs": 5000},
            {"name": "写语句注入应被拒绝", "sql": "DELETE FROM V$SESSIONS", "expectType": "NONE", "severity": "FAIL", "timeoutMs": 5000},
        ]})
    check("W3.2 create template with read-only gate", s in (201, 400), (s, tpl))
    if s != 201:
        # template create rejects write-SQL item -> expected: create a valid template without it
        s, tpl = api.post("/api/inspect-templates", {"name": "W3-E2E-巡检模板-" + TAG, "description": "e2e", "enabled": True,
            "items": [
                {"name": "安全常量", "sql": "SELECT 1 FROM DUAL", "expectType": "EQ", "expectValue": "1", "severity": "FAIL", "timeoutMs": 5000},
                {"name": "会话数", "sql": "SELECT COUNT(*) FROM V$SESSIONS", "expectType": "NONE", "severity": "WARN", "timeoutMs": 5000},
                {"name": "不存在表", "sql": "SELECT * FROM NO_SUCH_TABLE_W3_E2E", "expectType": "NONE", "severity": "FAIL", "timeoutMs": 5000},
            ]})
        check("W3.2 template create valid (after write-SQL reject)", s == 201, (s, tpl))
    tpl_id = tpl.get("id") if isinstance(tpl, dict) else None
    s, plan = api.post("/api/inspect-plans", {"name": "W3-E2E-巡检计划-" + TAG, "templateId": tpl_id, "targetType": "DB",
                                             "targetId": db_id, "cron": "0 0 3 * * ?", "enabled": True})
    check("W3.2 create plan", s == 201, (s, plan))
    plan_id = plan.get("id") if isinstance(plan, dict) else None
    s, run = api.post("/api/inspect-plans/%s/run" % plan_id, {})
    check("W3.2 manual run 200", s == 200, s)
    results = run.get("results", []) if isinstance(run, dict) else []
    check("W3.2 run has isolated results", s == 200 and len(results) == 3, [r.get("status") for r in results])
    check("W3.2 one success, one none, one error", s == 200 and run.get("passCount") == 2 and run.get("errorCount") == 1,
          run.get("summary") if isinstance(run, dict) else None)
    check("W3.2 failure isolation total completed", s == 200 and run.get("status") in ("ERROR", "FAIL"), run.get("status"))
    run_id = run.get("id") if isinstance(run, dict) else None
    s, raw, rh = api.req("/api/inspect-runs/%s/report" % run_id, raw=True)
    html = raw.decode("utf-8", "replace") if raw else ""
    check("W3.2 report HTML view", s == 200 and "<html" in html and "联机巡检" in html, s)
    s, raw2, rh2 = api.req("/api/inspect-runs/%s/report/download" % run_id, raw=True)
    check("W3.2 report download attachment", s == 200 and "attachment" in str(rh2.get("Content-Disposition", "")), rh2.get("Content-Disposition"))
    check("W3.2 report escapes SQL", "DELETE FROM V$SESSIONS" not in html or "&lt;" in html)

    # ---------- W3.3 custom monitor ----------
    s, cm = api.post("/api/custom-monitors", {"name": "W3-E2E-自定义SQL-" + TAG, "monitorType": "SQL", "targetType": "DB",
                                              "targetId": db_id, "definition": "SELECT 42 FROM DUAL",
                                              "intervalSec": 10, "timeoutMs": 5000, "enabled": True})
    check("W3.3 create custom monitor SQL", s in (201, 400), s)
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
    st, notimpl, rh_ni = v2("alert", "createAlertRuleGroup", token, {})
    check("W3.7 unimplemented -> 501 structured, no fake success", st == 501 and notimpl.get("successful") is False, (st, notimpl.get("message")))
    # browser session cookie must not authorize /api/v2 without token: no token call already 401 even though cookie jar has session

    # ---------- permissions: viewer 403 ----------
    s, users = api.get("/api/users?page=1&size=100")
    viewer_exists = any(u.get("username") == "w3viewer" for u in users.get("items", []))
    if not viewer_exists:
        s, u = api.post("/api/users", {"username": "w3viewer", "displayName": "W3 Viewer", "password": "W3Viewer#Passw0rd!", "roleIds": [3]})
        check("W3 create viewer user", s == 201, (s, u))
    viewer = Api()
    s, vr = viewer.post("/api/auth/login", {"username": "w3viewer", "password": "W3Viewer#Passw0rd2!"})
    if not (s == 200 and isinstance(vr, dict) and vr.get("authenticated")):
        s, vr = viewer.post("/api/auth/login", {"username": "w3viewer", "password": "W3Viewer#Passw0rd!"})
        # if mustChangePassword, the account is new: get /api/auth/me and change password
        if s == 200 and isinstance(vr, dict) and vr.get("authenticated"):
            s, vme = viewer.get("/api/auth/me")
            if vme.get("mustChangePassword"):
                s2, r2 = viewer.post("/api/auth/change-password", {"currentPassword": "W3Viewer#Passw0rd!", "newPassword": "W3Viewer#Passw0rd2!"})
                s, vr = viewer.post("/api/auth/login", {"username": "w3viewer", "password": "W3Viewer#Passw0rd2!"})
    check("viewer login", s == 200, (s, vr if not isinstance(vr, dict) else list(vr.keys())))
    s, x = viewer.get("/api/system/status")
    check("ordinary user cannot access system status (403)", s == 403, s)
    s, x = viewer.get("/api/audit-logs")
    check("viewer cannot access audit logs (403)", s == 403, s)
    s, x = viewer.get("/api/inspect-templates")
    check("viewer can view inspect templates (200)", s == 200, s)
    s, x = viewer.post("/api/inspect-plans", {"name": "x", "templateId": 1, "targetType": "DB", "targetId": db_id, "cron": "0 0 1 * * ?"})
    check("viewer cannot create inspect plan (403)", s == 403, s)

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
