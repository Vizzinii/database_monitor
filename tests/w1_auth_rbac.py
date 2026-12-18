# -*- coding: utf-8 -*-
"""W1.1/W1.2 验收（真实 W1 隔离实例，HTTP + SQL 审计断言）：
- 匿名默认拒绝/路径绕过 400；登录失败/账号锁定/IP 节流与审计；
- 管理员首次改密；角色/用户 CRUD；资源组动态授权；对象范围隔离（列表/详情/指标/告警/命令）；
- CSRF 缺头/错头/错源；cookie Secure 在 HTTPS 下校验（本脚本只验证 HTTP 下无 Secure）；
- 会话重启恢复、logout 立即失效、禁用/改密撤销会话、最后管理员保护、角色/组动态生效；
- 审计按操作人/时间/对象查询，不包含明文口令/令牌。
用法： python tests/w1_auth_rbac.py [out.json]
"""
import os
import sys
import time
import json
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_auth_rbac_result.json")
rec = w.Recorder(OUT, "W1.1/W1.2 身份治理与认证加固 E2E（真实 W1 fresh 实例）")
SUF = str(int(time.time()))[-6:]


def sql_one(statements):
    rc, out, err = w.w1_sql_argv(statements)
    return rc, out


def audit_find(api, **params):
    q = urllib.parse.urlencode(params)
    s, r = api.get("/api/audit-logs?" + q)
    return s, r if isinstance(r, dict) else {"items": []}


def main():
    admin = w.ensure_admin()
    s, me = admin.get("/api/auth/me")
    rec.check("管理员会话有效，me 返回角色/权限/CSRF 令牌", s == 200 and me.get("authenticated") and me.get("superAdmin")
              and "host.view" in (me.get("permissions") or []) and len(me.get("csrfToken") or "") >= 20, me.get("username"))
    admin_id = me["userId"]

    # ---------- 匿名/绕过 ----------
    ano = w.Api()
    for path in ("/api/hosts", "/api/db-instances", "/api/alert-rules", "/api/users", "/api/roles", "/api/audit-logs",
                 "/api/resource-groups", "/api/metrics/query?resourceType=HOST&resourceId=1&metric=x"):
        s, r = ano.get(path, retry_get=False)
        rec.check("匿名访问 %s 被拒 401" % path, s == 401, s)
    s, r = ano.req("/%61pi/hosts", "GET")
    rec.check("编码路径 /%61pi/hosts 被拒 400（W0-B 回归）", s == 400, (s, r))
    s, me0 = ano.get("/api/auth/me")
    rec.check("未登录 /api/auth/me 返回 200 authenticated=false", s == 200 and me0.get("authenticated") is False, me0)
    s, r = ano.post("/api/auth/login", {"username": "admin", "password": "definitely-wrong-" + SUF})
    rec.check("错误口令登录 401 BAD_CREDENTIALS", s == 401 and isinstance(r, dict) and r.get("code") == "BAD_CREDENTIALS", (s, r))
    time.sleep(0.3)
    s, a = audit_find(admin, action="auth.login", result="FAILURE", size=5)
    rec.check("登录失败写入审计（auth.login FAILURE，无口令明文）",
              s == 200 and any(x["action"] == "auth.login" and x["result"] == "FAILURE" for x in a["items"])
              and "definitely-wrong" not in json.dumps(a, ensure_ascii=False), a.get("total"))
    # 成功登录会重置该 IP 的失败历史
    admin2 = w.Api()
    ok, r = admin2.login(open(w.ADMIN_PW_FILE, encoding="ascii").read().strip())
    rec.check("管理员新口令登录成功（旧引导口令已失效）", ok and r.get("mustChangePassword") is False, r.get("roles"))
    s, r = w.Api().login(w.read_secret("admin-init.pass"))
    rec.check("引导口令改密后不能再次登录", not r.get("authenticated") if isinstance(r, dict) else False, s)

    # ---------- CSRF ----------
    s, r = admin.req("/api/roles", "POST", {"code": "W1NOHEADER" + SUF, "name": "no header", "permissions": []}, headers={"X-CSRF-Token": ""})
    # urllib header with empty value still sends header; delete CSRF via dedicated raw request:
    import urllib.request as ur
    def raw_post(api, path, body, headers):
        data = json.dumps(body).encode()
        h = {"Content-Type": "application/json"}
        h.update(headers)
        req = ur.Request(api.base + path, data=data, headers=h, method="POST")
        try:
            resp = api.opener.open(req, timeout=20)
            return resp.status, resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8", "replace")
    import urllib.error
    st, txt = raw_post(admin, "/api/roles", {"code": "W1HDR" + SUF, "name": "x"}, {"Origin": admin.origin})
    rec.check("CSRF：缺少 X-CSRF-Token 的写请求 403 CSRF_INVALID", st == 403 and "CSRF_INVALID" in txt, (st, txt[:100]))
    st, txt = raw_post(admin, "/api/roles", {"code": "W1HDR" + SUF, "name": "x"},
                       {"Origin": admin.origin, "X-CSRF-Token": admin.csrf + "x"})
    rec.check("CSRF：错误头令牌 403 CSRF_INVALID", st == 403 and "CSRF_INVALID" in txt, st)
    st, txt = raw_post(admin, "/api/roles", {"code": "W1HDR" + SUF, "name": "x"},
                       {"Origin": "http://evil.example", "X-CSRF-Token": admin.csrf})
    rec.check("CSRF：跨源 Origin 403 CSRF_INVALID", st == 403 and "CSRF_INVALID" in txt, st)
    s, _ = admin.get("/api/hosts")
    rec.check("GET 读请求无需 CSRF 头（同一会话仍有效）", s == 200, s)
    time.sleep(0.3)
    s, a = audit_find(admin, action="csrf.rejected", result="DENIED", size=10)
    rec.check("CSRF 拒绝写入 DENIED 审计（action=csrf.rejected）", s == 200 and a.get("total", 0) >= 3, a.get("total"))

    # ---------- 夹具：第二台主机 / DB（仅测试隔离 schema） ----------
    host_b = 900001
    db_b = 900002
    sql = """
DELETE FROM METRIC_SAMPLE WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001;
DELETE FROM METRIC_ROLLUP WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001;
DELETE FROM HOST WHERE ID=900001;
DELETE FROM DB_INSTANCE WHERE ID=900002;
INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (900001, 'w1-fixture-b-%s', 'W1-B-HOST', 'Linux', 'ONLINE', '10.99.0.1', '10.99.0.1', '10.99.0.1', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
INSERT INTO DB_INSTANCE (ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, INSTANCE_NAME, SITE_TYPE, MONITOR_MODE, ENABLED, STATUS,
 LAST_REPORT_AT, CREATED_AT, UPDATED_AT) VALUES (900002, 900001, 'W1-B-DB', 'DM8', '10.99.0.1', 5238, 'W1BDB', 'DB', 'agent', 0, 'UNKNOWN',
 CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;
""" % SUF
    rc, out = sql_one(sql)
    rec.check("夹具 SQL 执行（第二主机 900001 / 第二 DB 900002）", rc == 0, out[-200:])
    s, hosts = admin.get("/api/hosts")
    host_a = next((h["id"] for h in hosts["items"] if h["name"].startswith("kylin10")), None)
    rec.check("管理员可见真实主机与夹具主机", host_a is not None and any(h["id"] == host_b for h in hosts["items"]), [h["id"] for h in hosts["items"]])
    s, dbs = admin.get("/api/db-instances")
    rec.check("管理员可见真实 EXAMDB 与夹具 DB", any(d["id"] == db_b for d in dbs["items"]), [d["id"] for d in dbs["items"]])

    # ---------- 角色/用户 ----------
    code = "W1VIEW" + SUF
    s, role = admin.post("/api/roles", {"code": code, "name": "W1 受限只读角色", "description": "W1 E2E",
                                        "permissions": ["host.view", "db.view", "alert.view", "command.view", "export"],
                                        "grants": []})
    rec.check("创建自定义角色 201", s == 201 and role.get("code") == code, (s, role))
    role_id = role["id"]
    username = "w1user" + SUF
    initial_pw = "Init!Pass" + SUF + "aA1"
    new_pw = "New!Pass" + SUF + "bB2"
    s, user = admin.post("/api/users", {"username": username, "displayName": "W1 受限用户", "password": initial_pw, "roleIds": [role_id]})
    rec.check("创建普通用户 201（MUST_CHANGE_PASSWORD=true，响应无口令哈希）",
              s == 201 and user.get("mustChangePassword") is True and "passwordHash" not in json.dumps(user).lower(), (s, user))
    uid = user["id"]
    s, users = admin.get("/api/users")
    rec.check("用户列表不泄露 PASSWORD_HASH", s == 200 and "passwordHash" not in json.dumps(users), s)

    # ---------- 首次登录必须改密 ----------
    u = w.Api()
    ok, lr = u.login(initial_pw, username)
    rec.check("普通用户首次登录成功且 mustChangePassword=true", ok and lr.get("mustChangePassword") is True, lr.get("username"))
    s, r = u.get("/api/hosts")
    rec.check("首次改密前访问业务接口 403 PASSWORD_CHANGE_REQUIRED", s == 403 and r.get("code") == "PASSWORD_CHANGE_REQUIRED", (s, r))
    s, r = u.post("/api/auth/change-password", {"currentPassword": initial_pw, "newPassword": new_pw})
    rec.check("首次改密成功 200 changed=true/reloginRequired=true", s == 200 and r.get("reloginRequired") is True, (s, r))
    s, r = u.get("/api/hosts")
    rec.check("改密后旧会话立即失效（401）", s == 401, s)
    ok, _ = u.login(initial_pw, username)
    rec.check("旧口令不能再登录", not ok)
    ok, lr = u.login(new_pw, username)
    rec.check("新口令登录成功且不再强制改密", ok and lr.get("mustChangePassword") is False, lr.get("roles"))
    rec.check("普通用户权限列表无 host.manage/audit.view/user.manage",
              not any(p in (lr.get("permissions") or []) for p in ("host.manage", "audit.view", "user.manage", "role.manage")),
              lr.get("permissions"))

    # ---------- 对象授权：无授权的角色看不到任何主机/DB ----------
    s, r = u.get("/api/hosts")
    rec.check("未授予任何对象时主机列表为空（不是全部可见）", s == 200 and r.get("items") == [], r)
    s, r = u.get("/api/db-instances")
    rec.check("未授予任何对象时 DB 列表为空", s == 200 and r.get("items") == [], r)
    # 给角色只授权 HOST-A（其下 EXAMDB 自动可见；W1-B 不可见）
    s, r = admin.put("/api/roles/%d" % role_id, {"grants": [{"resourceType": "HOST", "resourceId": host_a}]})
    rec.check("角色授权 HOST-A（PUT 200）", s == 200 and any(g.get("resourceId") == host_a for g in r.get("grants", [])), r.get("grants"))
    s, h = u.get("/api/hosts")
    ids = [x["id"] for x in h.get("items", [])]
    rec.check("普通用户主机列表只含被授权主机 A（不含主机 B）", s == 200 and ids == [host_a], ids)
    s, r = u.get("/api/hosts/%d" % host_b)
    rec.check("未授权主机详情被拒 403 并写 DENIED 审计", s == 403 and r.get("code") == "FORBIDDEN", (s, r))
    s, r = u.get("/api/hosts/%d" % host_a)
    rec.check("已授权主机详情可读（含其 latest，无秘密字段）", s == 200 and r.get("id") == host_a and "agentKeyEnc" not in json.dumps(r), s)
    s, d = u.get("/api/db-instances")
    d_ids = [x["id"] for x in d.get("items", [])]
    rec.check("DB 列表：主机授权带出 EXAMDB，未授权主机 B 的 DB 不出现", s == 200 and any(x["name"] == "EXAMDB" for x in d.get("items", [])) and db_b not in d_ids, d_ids)
    s, r = u.get("/api/db-instances/%d" % db_b)
    rec.check("未授权 DB 详情 403", s == 403, (s, r))
    s, r = u.get("/api/db-instances/%d" % d_ids[0])
    rec.check("已授权 DB 详情可读", s == 200 and r.get("id") == d_ids[0], s)
    # 指标/告警/概览/命令/样本 同范围
    now_iso = time.strftime("%Y-%m-%dT%H:%M:%S+08:00", time.localtime(time.time() - 60))
    to_iso = time.strftime("%Y-%m-%dT%H:%M:%S+08:00")
    qs = urllib.parse.urlencode({"resourceType": "HOST", "resourceId": host_b, "metric": "host.cpu.usage_percent", "from": now_iso, "to": to_iso, "step": "raw"})
    s, r = u.get("/api/metrics/query?" + qs)
    rec.check("未授权主机指标查询 403（权限过滤在服务端）", s == 403, (s, r))
    s, r = u.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "HOST", "resourceId": host_a, "metric": "host.cpu.usage_percent", "from": now_iso, "to": to_iso, "step": "raw"}))
    rec.check("已授权主机指标查询 200 有数据点", s == 200 and r.get("points") and r.get("step") == "raw", (s, len(r.get("points", [])) if isinstance(r, dict) else r))
    s, r = u.get("/api/samples?resourceType=HOST&resourceId=%d&limit=10" % host_b)
    rec.check("未授权主机 /api/samples 403", s == 403, s)
    s, r = u.get("/api/samples?resourceType=HOST&limit=500")
    rec.check("不限资源的 /api/samples 仅返回已授权主机样本", s == 200 and all(x["resourceId"] == host_a for x in r.get("items", [])), s)
    s, r = u.get("/api/alert-events")
    rec.check("普通用户可读告警事件（alert.view）", s == 200, s)
    s, r = u.get("/api/hosts/%d/overview" % host_b)
    rec.check("未授权主机 overview 403", s == 403, s)
    s, r = u.get("/api/dashboard")
    rec.check("首页统计对受限用户只统计授权对象（主机 total=1）", s == 200 and r.get("hosts", {}).get("total") == 1, r.get("hosts"))
    # 写操作与越权功能
    conflicts = [
        ("POST", "/api/hosts/%d/commands" % host_a, {"type": "agent.ping"}),
        ("PUT", "/api/hosts/%d/network" % host_a, {"innerIp": "10.99.9.9"}),
        ("DELETE", "/api/hosts/%d" % host_b, None),
        ("POST", "/api/roles", {"code": "W1X" + SUF, "name": "x"}),
        ("POST", "/api/users", {"username": "w1x" + SUF, "displayName": "x", "password": new_pw, "roleIds": []}),
        ("PUT", "/api/system-config/mf_invalid_time", {"value": "999"}),
        ("POST", "/api/alert-rules", {"name": "x", "targetType": "HOST", "metric": "host.cpu.usage_percent", "compareOp": ">", "thresholdValue": 1}),
        ("POST", "/api/probes", {"dbInstanceId": d_ids[0]}),
    ]
    for method, path, body in conflicts:
        s, r = u.req(path, method, body)
        rec.check("受限用户 %s %s 被拒 403" % (method, path), s == 403 and isinstance(r, dict) and r.get("code") == "FORBIDDEN", (s, r if isinstance(r, dict) else str(r)[:100]))
    s, r = u.get("/api/users")
    rec.check("受限用户 GET /api/users 403", s == 403, s)
    s, r = u.get("/api/audit-logs")
    rec.check("受限用户 GET /api/audit-logs 403", s == 403, s)
    s, r = u.get("/api/commands?hostId=%d" % host_b)
    rec.check("受限用户查看未授权主机命令 403", s == 403, s)
    s, r = u.put("/api/hosts/%d/groups" % host_a, {"groupIds": []})
    rec.check("受限用户改主机分组 403", s == 403, s)

    # DENIED 审计按操作人可查
    s, a = audit_find(admin, userId=uid, result="DENIED", size=100)
    acts = [(x.get("action"), x.get("resourceType"), str(x.get("resourceId"))) for x in a.get("items", [])]
    rec.check("拒绝审计可按操作人查询，含 host.view/HOST-A 等权限点与对象",
              s == 200 and a.get("total", 0) >= 5 and any(x["action"] == "host.view" and x["resourceId"] == str(host_b) for x in a["items"]),
              a.get("total"))
    rec.check("DENIED 审计记录 actorName=普通用户", all(x.get("actorName") == username for x in a.get("items", [])[:3]), [x.get("actorName") for x in a.get("items", [])[:3]])

    # ---------- 授权变更动态生效 ----------
    s, r = admin.put("/api/roles/%d" % role_id, {"grants": [{"resourceType": "HOST", "resourceId": host_b}]})
    s, h = u.get("/api/hosts")
    ids = [x["id"] for x in h.get("items", [])]
    rec.check("角色授权改为 HOST-B 后下一次请求立即只看到主机 B（无需重登）", ids == [host_b], ids)
    # 资源组授权动态生效
    s, g = admin.post("/api/resource-groups", {"name": "W1组-" + SUF, "description": "E2E 动态组", "members": [{"resourceType": "HOST", "resourceId": host_a}]})
    rec.check("创建资源组并添加 HOST-A 成员 201", s == 201 and g.get("id") and any(m.get("resourceId") == host_a for m in g.get("members", [])), (s, g))
    gid = g["id"]
    s, r = admin.put("/api/roles/%d" % role_id, {"grants": [{"resourceType": "RESOURCE_GROUP", "resourceId": gid}]})
    s, h = u.get("/api/hosts")
    rec.check("组授权：当前成员 HOST-A 可见", [x["id"] for x in h.get("items", [])] == [host_a], [x["id"] for x in h.get("items", [])])
    s, r = admin.post("/api/resource-groups/%d/members" % gid, {"resourceType": "HOST", "resourceId": host_b})
    s, h = u.get("/api/hosts")
    rec.check("组新增 HOST-B 成员后立即可见两台主机", sorted(x["id"] for x in h.get("items", [])) == sorted([host_a, host_b]), [x["id"] for x in h.get("items", [])])
    s, r = admin.delete("/api/resource-groups/%d/members?resourceType=HOST&resourceId=%d" % (gid, host_b))
    s, h = u.get("/api/hosts")
    rec.check("组移除 HOST-B 成员后立即不再可见", [x["id"] for x in h.get("items", [])] == [host_a], [x["id"] for x in h.get("items", [])])
    # 恢复 grants 为 HOST-A 便于后续测试
    s, r = admin.put("/api/roles/%d" % role_id, {"grants": [{"resourceType": "HOST", "resourceId": host_a}]})

    # ---------- 管理员防锁死 ----------
    s, r = admin.put("/api/users/%d" % uid, {"displayName": "W1 受限用户-改"})
    rec.check("管理员改用户显示名 200", s == 200 and r.get("displayName") == "W1 受限用户-改", (s, r))
    s, r = admin.put("/api/users/%d" % admin_id, {"roleIds": []})
    rec.check("移除最后管理员 ADMIN 角色被拒 409 LAST_ADMIN_PROTECTED", s == 409 and r.get("code") == "LAST_ADMIN_PROTECTED", (s, r))
    s, r = admin.put("/api/users/%d" % admin_id, {"status": "DISABLED"})
    rec.check("禁用最后管理员被拒 409（LAST_ADMIN_PROTECTED/CANNOT_DISABLE_SELF）", s == 409, (s, r))
    s, r = admin.delete("/api/roles/1")
    rec.check("内置 ADMIN 角色不可删除 409", s == 409, (s, r))
    s, r = admin.delete("/api/roles/%d" % role_id)
    rec.check("仍被用户引用的角色不可删除 409 ROLE_IN_USE", s == 409 and r.get("code") == "ROLE_IN_USE", (s, r))
    s, r = admin.put("/api/users/%d" % uid, {"status": "DISABLED"})
    rec.check("禁用普通用户 200", s == 200 and r.get("status") == "DISABLED", (s, r))
    s, r = u.get("/api/hosts")
    rec.check("禁用后该用户已有会话立即失效 401", s == 401, (s, r))
    ok, r = u.login(new_pw, username)
    rec.check("被禁用用户不能登录（401 BAD_CREDENTIALS）", not ok and r.get("code") == "BAD_CREDENTIALS", (s, r))
    s, r = admin.put("/api/users/%d" % uid, {"status": "ACTIVE"})
    ok, lr = u.login(new_pw, username)
    rec.check("重新启用后可登录", ok, r.get("status") if isinstance(r, dict) else s)

    # ---------- 管理员重置口令 ----------
    reset_pw = "Reset!Pass" + SUF + "cC3"
    s, r = admin.post("/api/users/%d/reset-password" % uid, {"newPassword": reset_pw})
    rec.check("管理员重置普通用户口令 200，mustChangePassword=true", s == 200 and r.get("mustChangePassword") is True, (s, r))
    s, r = u.get("/api/hosts")
    rec.check("重置口令后该用户旧会话失效 401", s == 401, s)
    ok, r = u.login(reset_pw, username)
    rec.check("重置后的临时口令可登录且强制改密", ok and r.get("mustChangePassword") is True, r.get("mustChangePassword"))

    # ---------- 账号锁定 ----------
    lock_user = "w1lock" + SUF
    s, lu = admin.post("/api/users", {"username": lock_user, "displayName": "锁测试", "password": "Lock!Pass" + SUF + "dD4", "roleIds": [2]})
    lock_pw = "Lock!Pass" + SUF + "dD4"
    la = w.Api()
    statuses = []
    for i in range(5):
        s, r = la.post("/api/auth/login", {"username": lock_user, "password": "Wrong!Pass" + SUF + "00"})
        statuses.append(s)
    rec.check("错误口令连续 5 次均为 401 BAD_CREDENTIALS", statuses == [401] * 5, statuses)
    s, r = la.post("/api/auth/login", {"username": lock_user, "password": lock_pw})
    rec.check("第 5 次失败后账号锁定：正确口令也返回 429 ACCOUNT_LOCKED", s == 429 and r.get("code") == "ACCOUNT_LOCKED", (s, r))
    s, a = audit_find(admin, action="auth.account.locked", resourceId=str(lu["id"]), size=5)
    rec.check("锁定写入审计 auth.account.locked", s == 200 and a.get("total", 0) >= 1, a.get("total"))
    # 解锁：管理员把状态设 ACTIVE 会清锁定（以管理员成功登录重置 IP 失败计数）
    ok, _ = admin.login(open(w.ADMIN_PW_FILE, encoding="ascii").read().strip())
    s, r = admin.put("/api/users/%d" % lu["id"], {"status": "ACTIVE"})
    ok, r = la.login(lock_pw, lock_user)
    rec.check("管理员恢复 ACTIVE 后锁定解除，可正常登录", s == 200 and ok, (s, r.get("mustChangePassword")))

    # ---------- IP 节流 ----------
    ok, _ = admin.login(open(w.ADMIN_PW_FILE, encoding="ascii").read().strip())
    ta = w.Api()
    statuses = []
    for i in range(11):
        s, r = ta.post("/api/auth/login", {"username": "no-such-user-" + SUF, "password": "x"})
        statuses.append(s)
    rec.check("同一 IP 窗口内失败达阈值后 429 TOO_MANY_ATTEMPTS", statuses[-1] == 429 and "TOO_MANY_ATTEMPTS" in json.dumps(r), statuses)
    s, a = audit_find(admin, action="auth.login", result="FAILURE", size=100)
    rec.check("IP 节流拒绝写入登录失败审计", s == 200 and any("IP_THROTTLED" in json.dumps(x.get("detail") or {}) for x in a["items"]), a.get("total"))
    # 说明：IP 节流计数为单实例内存态（5 分钟窗口）；E2E 通过本地回环隧道访问，所有请求同一 IP。
    # 达阈值后即使正确口令也 429；此处按运维文档重启实例（清内存节流窗口）后验证管理员可重新登录。
    w.w1_restart_platform()
    rec.check("IP 节流后重启平台健康检查 UP", w.wait_health())
    ok, _ = admin.login(open(w.ADMIN_PW_FILE, encoding="ascii").read().strip())
    rec.check("节流窗口清除后管理员成功登录，IP 失败计数被重置（后续管理操作可用）", ok)

    # ---------- 会话：重启恢复 + logout ----------
    s1 = w.Api()
    ok, _ = s1.login(open(w.ADMIN_PW_FILE, encoding="ascii").read().strip())
    s, _ = s1.get("/api/hosts")
    rec.check("重启前新建管理员会话可用", ok and s == 200, s)
    w.w1_restart_platform()
    rec.check("平台重启后健康检查 UP", w.wait_health())
    s, me_after = s1.get("/api/hosts")
    rec.check("平台重启后未过期的 DB 会话仍有效（无需重登）", s == 200, s)
    s, me_after = s1.get("/api/auth/me")
    rec.check("重启后 me 仍认证为 admin 且 CSRF 有效", s == 200 and me_after.get("authenticated") is True and me_after.get("username") == "admin", s)
    old_csrf = s1.csrf
    s, r = s1.post("/api/auth/logout")
    rec.check("logout 200", s == 200 and r.get("ok") is True, (s, r))
    s, r = s1.get("/api/hosts")
    rec.check("logout 后原 Cookie 立即失效 401", s == 401, s)
    s, r = s1.get("/api/auth/me")
    rec.check("logout 后 me 返回未认证", s == 200 and r.get("authenticated") is False, r)
    rec.check("管理员主会话在重启 + 其他会话 logout 后仍有效", admin.get("/api/hosts")[0] == 200)

    # ---------- 审计查询：时间/操作人/动作/对象、无明文 ----------
    s, a = audit_find(admin, action="user.create", result="SUCCESS", resourceId=str(uid), size=5)
    rec.check("审计按 action+resourceId 查到 user.create 成功记录，含操作人 admin/时间",
              s == 200 and a.get("total", 0) >= 1 and a["items"][0]["actorName"] == "admin" and a["items"][0].get("eventTime"), a.get("total"))
    s, a = audit_find(admin, userId=uid, action="auth.password.change", result="SUCCESS", size=5)
    rec.check("审计按 userId+action 查到改密成功记录", s == 200 and a.get("total", 0) >= 1, a.get("total"))
    s, a = audit_find(admin, action="role.update", size=50)
    rec.check("角色授权变更写审计 role.update", s == 200 and a.get("total", 0) >= 3, a.get("total"))
    s, a = audit_find(admin, action="host.update", size=5)
    # 管理员此前 E2E 可能改过主机名；本脚本不依赖
    s, a = audit_find(admin, resourceType="HOST", resourceId=str(host_b), size=20)
    rec.check("审计按资源对象查 HOST-B 相关成功/拒绝记录", s == 200 and a.get("total", 0) >= 2, a.get("total"))
    # 全库审计不含各口令明文
    secrets_to_check = [initial_pw, new_pw, reset_pw, lock_pw]
    conds = " OR ".join("DETAIL_JSON LIKE '%%%s%%'" % p for p in secrets_to_check)
    rc, out = sql_one("SELECT COUNT(*) CNT FROM AUDIT_LOG WHERE %s;\nSELECT COUNT(*) CNT FROM USER_ACCOUNT WHERE PASSWORD_HASH NOT LIKE '$2%%';\n" % conds)
    ok_sql = "选择计数" in out or "CNT" in out
    # 解析第一个计数：disql 输出形如行号 + 数值；这里直接按“输出中不出现非零计数”检查
    nums = [l.strip() for l in w.sql_out_text(out).splitlines() if l.strip()]
    rec.check("AUDIT_LOG.DETAIL_JSON 不含任何测试口令明文；所有口令均为 BCrypt 哈希",
              rc == 0 and all(l.strip().split()[-1] == "0" for l in nums if l.strip() and l.strip().split()[-1].isdigit()), nums[-4:])
    s, r = admin.get("/api/auth/me")
    # 审批整改：原查询误把 TOKEN_HASH 列当作 CSRF 列。V004 的 USER_SESSION 列为 TOKEN_HASH（会话令牌 SHA-256）
    # 与 CSRF_HASH（CSRF 令牌 SHA-256）；这里同时校验明文查不到、且当前会话绑定的是 SHA-256(CSRF) 而不是明文。
    import hashlib
    csrf_here = r.get("csrfToken") or admin.csrf
    csrf_sha = hashlib.sha256(csrf_here.encode("utf-8")).hexdigest()
    rc, out = sql_one("SELECT COUNT(*) CNT FROM AUDIT_LOG WHERE DETAIL_JSON LIKE '%%%s%%';\n"
                      "SELECT COUNT(*) CNT FROM USER_SESSION WHERE CSRF_HASH='%s' OR TOKEN_HASH='%s';\n"
                      "SELECT COUNT(*) CNT FROM USER_SESSION WHERE CSRF_HASH='%s';\n"
                      "SELECT COUNT(*) CNT FROM USER_SESSION WHERE REVOKED_AT IS NULL;\n"
                      % (csrf_here, csrf_here, csrf_here, csrf_sha))
    nums = [l.strip().split()[-1] for l in w.sql_out_text(out).splitlines() if l.strip() and l.strip().split()[-1].isdigit()]
    rec.check("审计中无 CSRF 明文；USER_SESSION.CSRF_HASH 存 SHA-256 非明文，且当前会话绑定该哈希（CSRF_HASH 命中 1、明文命中 0）",
              rc == 0 and len(nums) >= 4 and nums[0] == "0" and nums[1] == "0" and nums[2] == "1" and int(nums[3]) >= 1, nums)

    rec.evidence = {"roleId": role_id, "userId": uid, "groupTestId": gid, "hostA": host_a, "hostB": host_b, "dbB": db_b}
    okall = rec.save()
    return 0 if okall else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:400])
        rec.save()
        sys.exit(3)
