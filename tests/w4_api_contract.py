# -*- coding: utf-8 -*-
"""W4.5 DEM API v2 契约脚本（对已部署实例执行；只读为主 + 可清理的告警模板写测）。

环境变量沿用 w3_e2e：
  DEMX_W3_BASE  default http://127.0.0.1:18086
  DEMX_W3_ROOT  default /home/demxdev/w3-fresh ；口令文件 $ROOT/secrets/admin.pass（不回显/不入证据）
  DEMX_W4_TAG   本轮唯一后缀（默认时间戳）
  DEMX_W4_RESULT_JSON  可选：把 JSON 结果写入该文件
不硬编码凭据。全部检查结果以 PASS/FAIL 打印，并在结尾输出机器可读 JSON（含 checks/total/passed/failed）。
"""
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
TAG = os.environ.get("DEMX_W4_TAG", str(int(time.time())))
RESULTS = []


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

    def req(self, path, method="GET", body=None, timeout=60, headers=None):
        data = None
        h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            h["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD", "OPTIONS") and self.csrf:
            h.setdefault("X-CSRF-Token", self.csrf)
            h.setdefault("Origin", self.origin)
        r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
        try:
            resp = self.opener.open(r, timeout=timeout)
            status = resp.status
            text = resp.read().decode("utf-8", "replace")
            rh = dict(resp.headers)
        except urllib.error.HTTPError as e:
            status = e.code
            text = e.read().decode("utf-8", "replace")
            rh = dict(e.headers)
        self.last_headers = rh
        try:
            parsed = json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            parsed = text
        if isinstance(parsed, dict) and path.startswith("/api/auth/") and parsed.get("csrfToken"):
            self.csrf = parsed["csrfToken"]
        return status, parsed

    def get(self, p, **kw): return self.req(p, "GET", **kw)
    def post(self, p, body=None, **kw): return self.req(p, "POST", body, **kw)
    def put(self, p, body=None, **kw): return self.req(p, "PUT", body, **kw)


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:500]})
    print(("PASS " if cond else "FAIL ") + name + ((" :: " + str(detail)[:250]) if detail and not cond else ""))


def ensure_admin():
    api = Api()
    admin_pw = secret("admin.pass")
    s, r = api.post("/api/auth/login", {"username": "admin", "password": admin_pw})
    if not (s == 200 and isinstance(r, dict) and r.get("authenticated")):
        init_pw = secret("admin-init.pass")
        s, r = api.post("/api/auth/login", {"username": "admin", "password": init_pw})
        if s == 200 and isinstance(r, dict) and r.get("authenticated"):
            if r.get("user", {}).get("mustChangePassword") or r.get("mustChangePassword"):
                s2, r2 = api.post("/api/auth/change-password",
                                  {"currentPassword": init_pw, "newPassword": admin_pw})
                check("admin bootstrap change-password", s2 == 200, (s2, r2))
                s, r = api.post("/api/auth/login", {"username": "admin", "password": admin_pw})
    check("admin login for contract run", s == 200 and isinstance(r, dict) and r.get("authenticated") is True,
          (s, r if not isinstance(r, dict) else list(r.keys())))
    return api, admin_pw


def v2(api, domain, action, token=None, body=None, qs=""):
    url = "/api/v2/" + domain + "?action=" + action + (("&" + qs) if qs else "")
    h = {"token": token} if token else {}
    st, b = api.req(url, "POST", body if body is not None else {}, headers=h)
    return st, b, api.last_headers


def main():
    api, admin_pw = ensure_admin()
    # ---- token：encrypt → getToken（自研闭环；官方密文逐字节兼容仍未验证，见矩阵 W3-KI-01）
    st, enc, rh = v2(api, "sysconfig", "encrypt", None, {}, "content=" + urllib.parse.quote(admin_pw))
    check("W4.5 encrypt returns data + GA stage", st == 200 and isinstance(enc, dict) and enc.get("successful") is True
          and enc.get("data") and rh.get("X-Api-Stage") == "GA", (st, enc))
    enc_pw = enc.get("data") if isinstance(enc, dict) else ""
    q = urllib.parse.urlencode({"demUser": "admin", "demPwd": enc_pw, "validTime": "900"})
    st, tok, _ = v2(api, "sysconfig", "getToken", None, {}, q)
    token = tok.get("data") if isinstance(tok, dict) else None
    check("W4.5 getToken returns token", st == 200 and isinstance(token, str) and len(token) >= 32,
          (st, tok if not isinstance(tok, dict) else tok.get("message")))
    if not token:
        return finish()

    # ---- envelope / 鉴权 / 未知 / 501 负例
    st, noauth, _ = v2(api, "resource", "getMainframes", None)
    check("W4.5 no token -> 401 structured", st == 401 and noauth.get("successful") is False, st)
    st, badtok, _ = v2(api, "resource", "getMainframes", "not-a-real-token")
    check("W4.5 invalid token -> 401", st == 401 and badtok.get("successful") is False, st)
    st, unknown, _ = v2(api, "alert", "definitelyNotAnAction", token)
    check("W4.5 unknown action -> 400 UNKNOWN_ACTION", st == 400 and unknown.get("code") == "UNKNOWN_ACTION", (st, unknown))
    st, badnow, _ = v2(api, "nosuchdomain", "getMainframes", token)
    check("W4.5 unknown domain -> 400 INVALID_DOMAIN", st == 400 and badnow.get("code") == "INVALID_DOMAIN", st)
    for domain, action in [("alert", "createAlertConfig"), ("alert", "setMailNotifyEnable"),
                            ("alert", "addApplyResources"), ("role", "getDemModules"),
                            ("user", "deleteUsers"), ("deploy", "deployDatabases"),
                            ("development", "executeSelect"), ("resource", "getTopMetrics"),
                            ("audit", "nope")]:
        if action == "nope":
            continue
        st, b, rh = v2(api, domain, action, token)
        check("W4.5 unimplemented %s:%s -> 501 structured" % (domain, action),
              st == 501 and b.get("successful") is False and b.get("code") == "NOT_IMPLEMENTED"
              and rh.get("X-Api-Stage") == "-", (st, b.get("code") if isinstance(b, dict) else b))

    # ---- audit:getAuditRecord（W4.5）
    st, ars, rh = v2(api, "audit", "getAuditRecords", token, {}, "pageNum=1&pageSize=5")
    els = (ars.get("data") or {}).get("elements", []) if isinstance(ars, dict) and isinstance(ars.get("data"), dict) else []
    check("W4.5 getAuditRecords -> 200 elements", st == 200 and isinstance(els, list) and len(els) >= 1,
          (st, ars.get("message") if isinstance(ars, dict) else ars))
    if els:
        aid = els[0].get("id")
        st, ar, rh = v2(api, "audit", "getAuditRecord", token, {}, "id=%s" % aid)
        d = ar.get("data") if isinstance(ar, dict) else None
        check("W4.5 getAuditRecord exact id -> 200 GA + same record",
              st == 200 and rh.get("X-Api-Stage") == "GA" and isinstance(d, dict) and d.get("id") == aid
              and d.get("operation") == els[0].get("operation"), (st, d))
        check("W4.5 getAuditRecord timestamp numeric (official Long)",
              isinstance(d, dict) and isinstance(d.get("timestamp"), (int, float)), d.get("timestamp") if isinstance(d, dict) else None)
    st, nf, _ = v2(api, "audit", "getAuditRecord", token, {}, "id=9223372036854775807")
    check("W4.5 getAuditRecord missing -> 404 NOT_FOUND",
          st == 404 and nf.get("successful") is False and nf.get("code") == "NOT_FOUND", (st, nf.get("code")))
    st, badid, _ = v2(api, "audit", "getAuditRecord", token)
    check("W4.5 getAuditRecord missing id -> 400", st == 400, st)

    # ---- resource: SQL detail / DM INI（用实例上的第一个数据库；无数据库则跳过数据断言）
    st, dbs, _ = v2(api, "resource", "getDatabases", token)
    standalones = (dbs.get("data") or {}).get("standalones", []) if isinstance(dbs, dict) and isinstance(dbs.get("data"), dict) else []
    check("W4.5 getDatabases readable for snapshot tests", st == 200 and isinstance(standalones, list), (st, dbs.get("message") if isinstance(dbs, dict) else dbs))
    if standalones:
        dbid = standalones[0].get("id")
        st, ini, rh = v2(api, "resource", "getDmIni", token, {}, "dbId=%s&pageNum=1&pageSize=2" % dbid)
        di = ini.get("data") if isinstance(ini, dict) else None
        check("W4.5 getDmIni -> 200 GA colNames/elements/page",
              st == 200 and rh.get("X-Api-Stage") == "GA" and isinstance(di, dict)
              and isinstance(di.get("colNames"), list) and isinstance(di.get("elements"), list)
              and isinstance(di.get("page"), dict) and len(di.get("elements", [])) <= 2, (st, ini.get("message") if isinstance(ini, dict) else ini))
        st, bad, _ = v2(api, "resource", "getDmIni", token, {}, "dbId=%s&pageSize=2001" % dbid)
        check("W4.5 getDmIni pageSize>2000 -> 400", st == 400, st)
        now = time.time()
        fmt = lambda t: time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(t))
        qs = urllib.parse.urlencode({"dbId": str(dbid), "startTime": fmt(now - 86400), "endTime": fmt(now + 60),
                                     "pageNum": "1", "pageSize": "10"})
        st, sqls, rh = v2(api, "resource", "getDatabaseSqls", token, {}, qs)
        ds = sqls.get("data") if isinstance(sqls, dict) else None
        check("W4.5 getDatabaseSqls -> 200 GA elements/page/dbId",
              st == 200 and rh.get("X-Api-Stage") == "GA" and isinstance(ds, dict)
              and isinstance(ds.get("elements"), list) and isinstance(ds.get("page"), dict)
              and ds.get("dbId") == dbid, (st, sqls.get("message") if isinstance(sqls, dict) else sqls))
        qmiss = urllib.parse.urlencode({"dbId": str(dbid), "startTime": fmt(now - 86400)})
        st, _, _ = v2(api, "resource", "getDatabaseSqls", token, {}, qmiss)
        check("W4.5 getDatabaseSqls missing endTime -> 400", st == 400, st)
        qrev = urllib.parse.urlencode({"dbId": str(dbid), "startTime": fmt(now + 60), "endTime": fmt(now - 86400)})
        st, _, _ = v2(api, "resource", "getDatabaseSqls", token, {}, qrev)
        check("W4.5 getDatabaseSqls start>end -> 400", st == 400, st)
        qerr = urllib.parse.urlencode({"dbId": str(dbid), "startTime": fmt(now - 86400), "endTime": fmt(now),
                                       "analysisType": "3"})
        st, _, _ = v2(api, "resource", "getDatabaseSqls", token, {}, qerr)
        check("W4.5 getDatabaseSqls analysisType=3 unsupported -> 400", st == 400, st)

    # ---- alert configs / notifications / mark (read + validation only for state-changing calls)
    st, cfgs, rh = v2(api, "alert", "getAlertConfigs", token, {}, "pageNum=1&pageSize=20")
    dc = cfgs.get("data") if isinstance(cfgs, dict) else None
    cels = dc.get("elements", []) if isinstance(dc, dict) else []
    check("W4.5 getAlertConfigs -> 200 GA elements/page",
          st == 200 and rh.get("X-Api-Stage") == "GA" and isinstance(cels, list) and isinstance(dc.get("page"), dict),
          (st, cfgs.get("message") if isinstance(cfgs, dict) else cfgs))
    if cels:
        cid = cels[0].get("id")
        for key in ("id", "name", "enable", "ruleGroups", "resources", "users", "mailNotification", "customNotification"):
            if key not in cels[0]:
                check("W4.5 getAlertConfigs element has " + key, False, list(cels[0].keys()))
        st, cfg, _ = v2(api, "alert", "getAlertConfig", token, {}, "id=%s" % cid)
        check("W4.5 getAlertConfig -> 200", st == 200 and isinstance(cfg.get("data"), dict) and cfg["data"].get("id") == cid,
              (st, cfg.get("message") if isinstance(cfg, dict) else cfg))
    st, bad, _ = v2(api, "alert", "getAlertConfig", token, {}, "id=9223372036854775807")
    check("W4.5 getAlertConfig missing -> 404", st == 404, st)
    st, bad, _ = v2(api, "alert", "setAlertEnable", token, {}, "id=1")
    check("W4.5 setAlertEnable without enable -> 400 (no implicit default)", st == 400, st)
    many = ",".join(str(i) for i in range(1, 102))
    st, bad, _ = v2(api, "alert", "markAlertHistories", token, {}, "ids=" + many)
    check("W4.5 markAlertHistories >100 ids -> 400", st == 400, st)
    st, _, _ = v2(api, "alert", "markAlertHistories", token)
    check("W4.5 markAlertHistories missing ids -> 400", st == 400, st)
    st, notes, rh = v2(api, "alert", "getAlertNotifications", token, {}, "alertHistoryId=1")
    check("W4.5 getAlertNotifications -> 200 GA list",
          st == 200 and rh.get("X-Api-Stage") == "GA" and isinstance(notes.get("data"), list),
          (st, notes.get("message") if isinstance(notes, dict) else notes))

    # ---- alert rule group write (create → get → add → remove → delete; fully cleaned up)
    st, items, _ = v2(api, "alert", "getAlertRuleItems", token)
    item_list = items.get("data") if isinstance(items, dict) else []
    pick = None
    for it in item_list or []:
        ops = it.get("operators") or []
        if ops and ">" in ops and isinstance(it.get("id"), str):
            pick = it
            break
    if pick is None:
        for it in item_list or []:
            if it.get("operators") and it.get("id") is not None:
                pick = it
                break
    if pick:
        gname = "w4-api-contract-" + TAG
        rule1 = {"itemId": pick["id"], "operation": pick["operators"][0], "value1": "1",
                 "level": "info", "customMessage": "w4 contract"}
        body = {"name": gname, "gid": 0, "desc": "w4 contract temp template", "rules": [rule1]}
        st, created, _ = v2(api, "alert", "createAlertRuleGroup", token, body)
        cd = created.get("data") if isinstance(created, dict) else None
        gid = cd.get("id") if isinstance(cd, dict) else None
        check("W4.5 createAlertRuleGroup -> 200 with rules",
              st == 200 and isinstance(cd, dict) and isinstance(cd.get("rules"), list) and len(cd["rules"]) == 1
              and cd["rules"][0].get("itemId") == pick["id"], (st, created))
        if gid is not None:
            st, got, _ = v2(api, "alert", "getAlertRuleGroup", token, {}, "id=%s" % gid)
            check("W4.5 getAlertRuleGroup reads created template",
                  st == 200 and isinstance(got.get("data"), dict) and got["data"].get("name") == gname,
                  (st, got.get("message") if isinstance(got, dict) else got))
            rule2 = dict(rule1)
            rule2["value1"] = "2"
            st, added, _ = v2(api, "alert", "addAlertRulesForGroup", token, {"id": gid, "rules": [rule2]})
            ad = added.get("data") if isinstance(added, dict) else None
            check("W4.5 addAlertRulesForGroup -> 200 with 2 rules",
                  st == 200 and isinstance(ad, dict) and len(ad.get("rules", [])) == 2, (st, added))
            if isinstance(ad, dict) and len(ad.get("rules", [])) == 2:
                rid = ad["rules"][1].get("id")
                st, removed, _ = v2(api, "alert", "removeAlertRulesFromGroup", token, {},
                                      "id=%s&ruleIds=%s" % (gid, rid))
                rd = removed.get("data") if isinstance(removed, dict) else None
                check("W4.5 removeAlertRulesFromGroup -> 200 with 1 rule",
                      st == 200 and isinstance(rd, dict) and len(rd.get("rules", [])) == 1, (st, removed))
            # 明确不支持字段：400，而不是假成功
            bad_rule = dict(rule1)
            bad_rule["value2"] = "2"
            st, bad, _ = v2(api, "alert", "createAlertRuleGroup", token,
                            {"name": gname + "-bad", "rules": [bad_rule]})
            check("W4.5 createAlertRuleGroup value2 unsupported -> 400", st == 400, st)
            st, deleted, _ = v2(api, "alert", "deleteAlertRuleGroups", token, {},
                                 "ids=%s" % gid)
            check("W4.5 deleteAlertRuleGroups cleans up temp template", st == 200, (st, deleted))
            st, gone, _ = v2(api, "alert", "getAlertRuleGroup", token, {}, "id=%s" % gid)
            check("W4.5 deleted alert rule group -> 404", st == 404, st)
    else:
        check("W4.5 alert rule items available for template write test", False, "no pickable item")

    # ---- parameter validation negatives (no state mutation)
    st, _, _ = v2(api, "ud_sql", "deleteUdSqls", token)
    check("W4.5 deleteUdSqls missing ids -> 400", st == 400, st)
    st, _, _ = v2(api, "user", "createUser", token, {"loginName": "x", "realName": "x", "roleId": 1})
    check("W4.5 createUser missing pwd -> 400", st == 400, st)
    st, _, _ = v2(api, "user", "modifyUser", token, {"id": 1})
    check("W4.5 modifyUser without any change field -> 400", st == 400, st)
    st, _, _ = v2(api, "resource", "createDatabase", token, {"mfId": 1, "port": 5236, "userName": "SYSDBA",
                                                   "password": "x", "config": "x=1"})
    check("W4.5 createDatabase unsupported config -> 400 UNSUPPORTED_PARAMETER", st == 400, st)
    return finish()


def finish():
    passed = sum(1 for r in RESULTS if r["pass"])
    failed = len(RESULTS) - passed
    out = {"suite": "w4_api_contract", "base": BASE, "tag": TAG, "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%S"),
           "total": len(RESULTS), "passed": passed, "failed": failed, "checks": RESULTS}
    path = os.environ.get("DEMX_W4_RESULT_JSON")
    if path:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=1)
    print("W4_API_CONTRACT_JSON " + json.dumps(out, ensure_ascii=False))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
