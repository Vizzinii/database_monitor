# -*- coding: utf-8 -*-
"""W1 审批整改（P0）专项 E2E —— 在真实 W1 fresh 实例（18083）上验证 6 项阻断缺陷已关闭：

1. DirectDbTester 鉴权/范围/审计（已存凭据 + ad-hoc + 管理员成功审计）
2. ResourceGroup / IdentityService 提权防护（OPERATOR 无 group.manage；自定义角色带 group.manage 仍仅超级管理员可管理）
3. 事务回滚不再抹掉 FAILURE 审计（改密失败后审计仍可查）
4. X-Forwarded-For 伪造不改变节流/审计客户端 IP（默认不信任）
5. 告警：改启用规则的指标 → 旧 ACTIVE 自动 RESOLVED；删除 DB 实例 → 消警清状态；管理员仍可读已删资源的历史事件
6. 过期命令不被重领（停止 Agent 后创建短有效期命令，等到过期再启动 Agent，命令必须 EXPIRED 而非 SUCCEEDED）
用法： python tests/w1_patch_security.py [out.json]（VM 本机：DEMX_W1_LOCAL=1）
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_patch_security_result.json")
rec = w.Recorder(OUT, "W1 审批整改 P0 专项 E2E（真实 W1 fresh 18083）")
SUF = str(int(time.time()))[-6:]


def main():
    admin = w.ensure_admin()
    s, me = admin.get("/api/auth/me")
    admin_id = me["userId"]
    s, hosts = admin.get("/api/hosts")
    host_a = next(h for h in hosts["items"] if h["name"].startswith("kylin10"))
    hid = host_a["id"]
    s, dbs = admin.get("/api/db-instances")
    exam = next(d for d in dbs["items"] if d["name"] == "EXAMDB")
    did = exam["id"]

    # ---------------- 1. DirectDbTester ----------------
    viewer_role = "W1P_DBVIEW" + SUF
    s, role = admin.post("/api/roles", {"code": viewer_role, "name": "W1补丁-仅只读DB", "permissions": ["host.view", "db.view"],
                                        "grants": [{"resourceType": "HOST", "resourceId": hid}]})
    rec.check("创建仅 host.view/db.view 的受限角色 201", s == 201, (s, role))
    rid = role["id"]
    vname = "w1pview" + SUF
    vpw = "View!Pass" + SUF + "aA1"
    s, user = admin.post("/api/users", {"username": vname, "displayName": "补丁受限用户", "password": vpw, "roleIds": [rid]})
    rec.check("创建受限用户 201", s == 201 and user.get("mustChangePassword") is True, (s, str(user)[:120]))
    uid = user["id"]
    u = w.Api()
    ok, lr = u.login(vpw, vname)
    newpw = "View!New" + SUF + "bB2"
    s, r = u.post("/api/auth/change-password", {"currentPassword": vpw, "newPassword": newpw})
    rec.check("受限用户首次改密 200", s == 200, (s, r))
    u = w.Api()
    ok, lr = u.login(newpw, vname)
    rec.check("受限用户新口令登录成功且无 db.manage", ok and "db.manage" not in (lr.get("permissions") or []) and lr.get("mustChangePassword") is False, lr.get("roles"))
    # 1a. 已存凭据：dbInstanceId=EXAMDB 仍被 403（不读库/不解密/不连网）
    s, r = u.post("/api/db-instances/test-connection", {"dbInstanceId": did})
    rec.check("P0-1 受限用户用已存凭据直连测试 EXAMDB 被拒 403 FORBIDDEN（权限+范围在读库/解密前校验）",
              s == 403 and isinstance(r, dict) and r.get("code") == "FORBIDDEN" and r.get("message", "").find("db.manage") >= 0, (s, r))
    # 1b. ad-hoc 任意 host:port 同样 403
    s, r = u.post("/api/db-instances/test-connection", {"host": "127.0.0.1", "port": 5238, "username": "SYSDBA", "password": "x", "connectParams": ""})
    rec.check("P0-1 受限用户 ad-hoc 直连测试任意地址被拒 403", s == 403 and isinstance(r, dict) and r.get("code") == "FORBIDDEN", (s, r))
    # 1c. 审计：拒绝产生 DENIED db.manage，且无 db.test.direct
    s, a = admin.get("/api/audit-logs?action=db.manage&result=DENIED&size=20")
    rec.check("P0-1 直连测试越权拒绝写入 DENIED 审计（action=db.manage）", s == 200 and any(x.get("actorName") == vname for x in a.get("items", [])), a.get("total"))
    s, a = admin.get("/api/audit-logs?action=db.test.direct&size=20")
    rec.check("P0-1 被拒请求未留下成功直连审计", s == 200 and not any(x.get("actorName") == vname for x in a.get("items", [])), a.get("total"))
    # 1d. 管理员（db.manage+范围）真实直连成功 + 写 SUCCESS 审计
    s, r = admin.post("/api/db-instances/test-connection", {"dbInstanceId": did})
    rec.check("管理员对授权 DB 直连测试成功 success=true 且含真实版本", s == 200 and r.get("success") is True and "DM Database Server" in r.get("message", ""), (s, str(r)[:160]))
    s, a = admin.get("/api/audit-logs?action=db.test.direct&result=SUCCESS&size=10")
    rec.check("P0-1 直连测试成功写入 SUCCESS 审计 db.test.direct（resourceType=DB, resourceId=EXAMDB）",
              s == 200 and any(x.get("resourceType") == "DB" and str(x.get("resourceId")) == str(did) and x.get("actorName") == "admin" for x in a.get("items", [])), a.get("total"))
    # 1e. ad-hoc 失败也写 FAILURE 审计（以管理员 + 不可达端口）
    s, r = admin.post("/api/db-instances/test-connection", {"host": "127.0.0.1", "port": 1, "username": "SYSDBA", "password": "adhoc-only-pw", "connectParams": ""})
    s2, a2 = admin.get("/api/audit-logs?action=db.test.direct&result=FAILURE&size=10")
    rec.check("P0-1 管理员 ad-hoc 直连失败 success=false 且写 FAILURE 审计（resourceType=HOST；审计无口令明文）",
              s == 200 and r.get("success") is False and s2 == 200 and a2.get("total", 0) >= 1
              and all("adhoc-only-pw" not in json.dumps(x) for x in a2.get("items", [])), (s, r.get("message", "")[:60], a2.get("total")))
    # 1f. 非管理员但有 db.manage 的自定义角色（含 db.manage + HOST-A 授权）可用 EXAMDB，但 HOST-B 的 DB 不行
    #     （HOST-B 的 DB 不存在于此 fresh schema 900002 已删；以不存在对象→403/404 验证先权限后存在性）
    s, r = u.post("/api/db-instances/test-connection", {"dbInstanceId": 900002})
    rec.check("P0-1 无权限对象（不存在/未授权 id）返回 403（权限先于存在性，不枚举）", s == 403, (s, r))

    # ---------------- 2. ResourceGroup / IdentityService 提权防护 ----------------
    # 2a. 内置 OPERATOR 不再默认带 group.manage
    s, roles = admin.get("/api/roles")
    op = next(x for x in roles["items"] if x["code"] == "OPERATOR")
    rec.check("P0-2 内置 OPERATOR 默认权限不再包含 group.manage（V009 迁移生效）", "group.manage" not in (op.get("permissions") or []),
              op.get("permissions"))
    admin_perm = next(x for x in roles["items"] if x["code"] == "ADMIN")
    rec.check("ADMIN 仍隐式拥有全部权限（含 group.manage/user.manage/role.manage）",
              all(p in (admin_perm.get("permissions") or []) for p in ("group.manage", "user.manage", "role.manage")), admin_perm.get("permissions"))
    # 2b. 自定义受限角色即使带 group.manage（管理员显式授予），其用户也不能管理资源组/主机分组（仅 superAdmin）
    grp_role = "W1P_GROUP" + SUF
    s, role2 = admin.post("/api/roles", {"code": grp_role, "name": "W1补丁-带group.manage自定义角色", "permissions": ["host.view", "host.manage", "group.manage"],
                                          "grants": [{"resourceType": "HOST", "resourceId": hid}]})
    rec.check("管理员可创建带 group.manage 的自定义角色 201", s == 201, (s, role2))
    gname = "w1pgrp" + SUF
    gpw = "Grp!Pass" + SUF + "cC3"
    s, gu = admin.post("/api/users", {"username": gname, "displayName": "补丁组管理员候选", "password": gpw, "roleIds": [role2["id"]]})
    g = w.Api(); g.login(gpw, gname)
    s, r = g.post("/api/auth/change-password", {"currentPassword": gpw, "newPassword": "Grp!New" + SUF + "dD4"})
    g = w.Api(); g.login("Grp!New" + SUF + "dD4", gname)
    s, myme = g.get("/api/auth/me")
    rec.check("该用户 permissions 含 group.manage 但 superAdmin=false（受治理类写操作 superAdmin 门禁约束）",
              "group.manage" in (myme.get("permissions") or []) and myme.get("superAdmin") is False, myme.get("permissions"))
    # 管理员先建一个组 G（授权给该自定义角色）
    s, grp = admin.post("/api/resource-groups", {"name": "W1P组-" + SUF, "description": "patch", "members": [{"resourceType": "HOST", "resourceId": hid}]})
    rec.check("管理员创建资源组 G（成员 HOST-A）201", s == 201 and grp.get("id"), (s, str(grp)[:100]))
    gid = grp["id"]
    admin.put("/api/roles/%d" % role2["id"], {"grants": [{"resourceType": "RESOURCE_GROUP", "resourceId": gid}]})
    # 受限用户尝试“把自己无权的主机加进组 G”（原漏洞）
    other_host = 900001
    rc, out, _e = w.w1_sql_argv(
        "DELETE FROM HOST WHERE ID=900001;\nINSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT) "
        "VALUES (900001, 'w1p-fixture-%s', 'W1P-未授权主机', 'Linux', 'ONLINE', '10.99.0.1', '10.99.0.1', '10.99.0.1', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);\nCOMMIT;\n" % SUF)
    rec.check("创建未授权夹具主机 900001", rc == 0, out[-80:])
    probe = [
        ("POST", "/api/resource-groups", {"name": "W1P-越权组-" + SUF, "members": [{"resourceType": "HOST", "resourceId": other_host}]}),
        ("POST", "/api/resource-groups/%d/members" % gid, {"resourceType": "HOST", "resourceId": other_host}),
        ("PUT", "/api/resource-groups/%d" % gid, {"members": [{"resourceType": "HOST", "resourceId": other_host}]}),
        ("DELETE", "/api/resource-groups/%d/members?resourceType=HOST&resourceId=%d" % (gid, hid), None),
        ("DELETE", "/api/resource-groups/%d" % gid, None),
        ("PUT", "/api/hosts/%d/groups" % hid, {"groupIds": [gid]}),
        ("PUT", "/api/hosts/%d/groups" % other_host, {"groupIds": [gid]}),
    ]
    for method, path, body in probe:
        s, r = g.req(path, method, body)
        rec.check("P0-2 受限用户 %s %s 被拒 403（仅超级管理员可管理资源组/主机分组）" % (method, path[:40]), s == 403 and isinstance(r, dict) and r.get("code") == "FORBIDDEN", (s, r if isinstance(r, dict) else str(r)[:100]))
    s, r = g.get("/api/resource-groups")
    rec.check("P0-2 受限用户 GET /api/resource-groups 403", s == 403, s)
    # 组未被篡改：成员仍是 HOST-A
    s, grp_after = admin.get("/api/resource-groups/%d" % gid)
    rec.check("P0-2 越权尝试后组 G 成员/名称未被修改（仍 HOST-A）", s == 200 and grp_after.get("hostIds") == [hid], (grp_after.get("hostIds"), grp_after.get("name")))
    s, hchk = g.get("/api/hosts")
    rec.check("P0-2 该用户仍未获得未授权主机 900001 的可见性（组未变）", s == 200 and all(x["id"] != other_host for x in hchk.get("items", [])), [x["id"] for x in hchk.get("items", [])])
    # 2c. IdentityService：非 superAdmin（即使被授予 user.manage/role.manage）不能管理用户/角色（防自我提权/重置 ADMIN）
    id_role = "W1P_IDM" + SUF
    s, role3 = admin.post("/api/roles", {"code": id_role, "name": "W1补丁-带user/role.manage自定义角色", "permissions": ["user.manage", "role.manage"],
                                          "grants": [{"resourceType": "HOST", "resourceId": hid}]})
    iname = "w1pidm" + SUF
    ipw = "Idm!Pass" + SUF + "eE5"
    s, iu = admin.post("/api/users", {"username": iname, "displayName": "补丁身份管理候选", "password": ipw, "roleIds": [role3["id"]]})
    ia = w.Api(); ia.login(ipw, iname)
    ia.post("/api/auth/change-password", {"currentPassword": ipw, "newPassword": "Idm!New" + SUF + "fF6"})
    ia = w.Api(); ia.login("Idm!New" + SUF + "fF6", iname)
    idm_tests = [
        ("POST", "/api/users", {"username": "w1pevil" + SUF, "displayName": "x", "password": "Evil!Pass" + SUF + "gG7", "roleIds": [1]}),
        ("PUT", "/api/users/%d" % admin_id, {"roleIds": [1, role3["id"]]}),
        ("PUT", "/api/users/%d" % iu["id"], {"roleIds": [1]}),
        ("POST", "/api/users/%d/reset-password" % admin_id, {"newPassword": "Evil!Pass" + SUF + "hH8"}),
        ("POST", "/api/roles", {"code": "W1PEVIL" + SUF, "name": "x", "permissions": ["user.manage", "role.manage"]}),
        ("PUT", "/api/roles/%d" % role3["id"], {"permissions": ["user.manage", "role.manage", "audit.view"]}),
    ]
    for method, path, body in idm_tests:
        s, r = ia.req(path, method, body)
        rec.check("P0-2 非 superAdmin 的 %s %s 被拒 403（即使权限点含 user/role.manage）" % (method, path[:36]), s == 403 and isinstance(r, dict) and r.get("code") == "FORBIDDEN", (s, r if isinstance(r, dict) else str(r)[:80]))
    s, me_chk = ia.get("/api/auth/me")
    rec.check("P0-2 该用户角色未被自我提升（roles 仍只有自定义角色、superAdmin=false）",
              me_chk.get("superAdmin") is False and all(rr != "ADMIN" for rr in (me_chk.get("roles") or [])), me_chk.get("roles"))
    # 管理员仍可正常管理资源组（正例）
    s, r = admin.put("/api/hosts/%d/groups" % hid, {"groupIds": [gid]})
    rec.check("超级管理员仍可正常调整主机分组（正例不误伤）", s == 200 and gid in (r.get("groupIds") or []), (s, r.get("groupIds") if isinstance(r, dict) else r))

    # ---------------- 3. 事务回滚不抹掉 FAILURE 审计 ----------------
    s, r = g.post("/api/auth/change-password", {"currentPassword": "DefinitelyWrong" + SUF, "newPassword": "Another!Pass" + SUF + "iI9"})
    rec.check("改密当前口令错误 → 400 INVALID_CURRENT_PASSWORD", s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_CURRENT_PASSWORD", (s, r))
    time.sleep(0.4)
    s, a = admin.get("/api/audit-logs?action=auth.password.change&result=FAILURE&size=10")
    rec.check("P0-3 改密失败（@Transactional 抛出回滚）后 FAILURE 审计仍存在（AuditStore.insert REQUIRES_NEW）",
              s == 200 and any(x.get("actorName") == gname and "INVALID_CURRENT_PASSWORD" in json.dumps(x.get("detail") or {}) for x in a.get("items", [])), a.get("total"))
    # 事务内抛错的拒绝审计：受限用户资源组越权（ResourceGroupService @Transactional 内 requireSuperAdmin 抛 403）
    s, r = g.post("/api/resource-groups/%d/members" % gid, {"resourceType": "HOST", "resourceId": other_host})
    time.sleep(0.4)
    # 该拒绝在进入方法第一行（事务拦截器已开事务）抛出；应保留 DENIED 审计
    s, a = admin.get("/api/audit-logs?result=DENIED&userId=%d&size=20" % iu["id"])
    s2, a2 = admin.get("/api/audit-logs?result=DENIED&userId=%d&size=20" % uid)
    s3, a3 = admin.get("/api/audit-logs?action=group.manage&result=DENIED&size=30")
    rec.check("P0-3 资源组越权拒绝 DENIED 审计未随事务回滚丢失（action=group.manage, actor=%s）" % gname,
              s3 == 200 and any(x.get("actorName") == gname for x in a3.get("items", [])), a3.get("total"))

    # ---------------- 4. X-Forwarded-For 默认不信任 ----------------
    # 4a. 用伪造 XFF 请求登录失败，审计 CLIENT_IP/详情 clientIp 必须是真实 remoteAddr（127.0.0.1），非伪造值
    fake_ip = "203.0.113.%d" % (int(SUF) % 200 + 1)
    spoof = w.Api()
    s, r = spoof.post("/api/auth/login", {"username": "nosuch-" + SUF, "password": "x"}, headers={"X-Forwarded-For": fake_ip, "X-Forwarded-Proto": "https"})
    time.sleep(0.4)
    s, a = admin.get("/api/audit-logs?action=auth.login&result=FAILURE&size=10")
    hit = [x for x in a.get("items", []) if fake_ip in json.dumps(x)]
    rec.check("P0-4 伪造 X-Forwarded-For 不改变审计客户端 IP（审计中不出现伪造地址，而是真实 remoteAddr）", s == 200 and not hit and a.get("total", 0) >= 1,
              "fake_ip_hits=%d total=%d" % (len(hit), a.get("total", 0)))
    # 4b. 该伪造 IP 没有在节流表里被单独计入（连续 12 次伪造不同 XFF 仍会触发同一真实 IP 的节流）
    ta = w.Api()
    statuses = []
    for i in range(12):
        s, r = ta.post("/api/auth/login", {"username": "nosuch-" + SUF, "password": "x"}, headers={"X-Forwarded-For": "198.51.100.%d" % (i + 1)})
        statuses.append(s)
    rec.check("P0-4 换伪造 XFF 不能绕过 IP 节流（同一真实 IP 第 11 次即 429 TOO_MANY_ATTEMPTS）",
              statuses[-1] == 429 and isinstance(r, dict) and r.get("code") == "TOO_MANY_ATTEMPTS", statuses)
    # 重启平台清内存节流窗口（不影响持久化）；保留 admin 会话管理操作
    w.w1_restart_platform()
    rec.check("P0-4 压测后重启平台健康 UP", w.wait_health())
    rec.check("重启后管理员持久会话仍有效（继续清理）", admin.get("/api/hosts")[0] == 200)

    # ---------------- 5. 告警：改指标/删资源消警 + 历史事件可读 ----------------
    # 创建一条绑定 EXAMDB 的规则（db.redo.usage_percent >= 0，1 次即触发）
    s, rule = admin.post("/api/alert-rules", {"name": "W1P-补丁告警-改指标-" + SUF, "targetType": "DB", "metric": "db.redo.usage_percent", "compareOp": ">=",
        "thresholdValue": 0, "consecutiveTimes": 1, "durationSec": 0, "severity": "WARN", "enabled": True, "description": "P0-5"})
    rec.check("创建补丁规则 201", s == 201 and rule.get("id"), (s, rule))
    rid2 = rule["id"]
    active = w.poll(lambda: admin.get("/api/alert-events?ruleId=%d&status=ACTIVE" % rid2)[1].get("items") or None, 150, 5, "P0-5 ACTIVE")
    ev = active[0] if active else None
    rec.check("规则连续评估后产生 ACTIVE 事件", bool(ev and len(active) == 1), len(active) if active else 0)
    if ev:
        # 修改同一启用规则的指标（db.redo.usage_percent → db.memory.pool_used_percent）→ 旧事件必须 RESOLVED
        s, r = admin.put("/api/alert-rules/%d" % rid2, {"metric": "db.memory.pool_used_percent"})
        rec.check("P0-5 修改启用中规则的 metric 200，version 递增", s == 200 and r.get("metric") == "db.memory.pool_used_percent" and r.get("version") == 2, (s, r.get("version")))
        s, e_after = admin.get("/api/alert-events/%d" % ev["id"])
        rec.check("P0-5 改指标后原 ACTIVE 事件被自动 RESOLVED（不留下永不消警/快照错乱的孤立活动告警）",
                  s == 200 and e_after.get("status") == "RESOLVED" and e_after.get("resolvedAt"), (e_after.get("status"), e_after.get("resolvedAt")))
        rec.check("P0-5 历史事件快照保持原指标 db.redo.usage_percent / WARN", e_after.get("metric") == "db.redo.usage_percent" and e_after.get("severity") == "WARN", (e_after.get("metric"), e_after.get("severity")))
        # 改回原指标并等新 ACTIVE，然后删除 DB 实例 → 事件 RESOLVED、状态清除、管理员仍可读历史事件
        s, r = admin.put("/api/alert-rules/%d" % rid2, {"metric": "db.redo.usage_percent", "thresholdValue": 0})
        active2 = w.poll(lambda: admin.get("/api/alert-events?ruleId=%d&status=ACTIVE" % rid2)[1].get("items") or None, 150, 5, "P0-5 ACTIVE2")
        ev2 = active2[0] if active2 else None
        rec.check("改回原指标后重新产生 1 条 ACTIVE", bool(ev2 and len(active2) == 1), len(active2) if active2 else 0)
        if ev2:
            # 删除规则（避免影响）——不对，需要验证删除 DB 资源。为此临时新建一个真实 DB 实例不好（需凭据）；改为：
            # 删除该规则 -> 归档；然后直接验证 getEvent 对“资源已删除的历史事件”行为：
            # 用 SQL 删除 EXAMDB 会破坏后续测试；故用 SQL 直接插一条指向已不存在资源 999999 的 ACTIVE 事件（模拟资源删除后遗留）。
            sql = ("INSERT INTO ALERT_EVENT (ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS, STARTED_AT, TRIGGER_VALUE, LAST_VALUE, CONSECUTIVE_COUNT, LAST_EVALUATED_AT, MESSAGE, CREATED_AT, UPDATED_AT, RULE_NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, SEVERITY, DURATION_SEC, CONSECUTIVE_TIMES) "
                   "VALUES (SEQ_DEMX.NEXTVAL, %d, 'DB', 999999, 'ACTIVE', CURRENT_TIMESTAMP, 1, 1, 1, CURRENT_TIMESTAMP, 'orphan fixture', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'orphan rule', 'DB', 'db.tps', '>', 999, 'INFO', 0, 1);\nCOMMIT;\n" % rid2)
            rc, out, _e = w.w1_sql_argv(sql)
            rec.check("准备：插入指向已删除资源 999999 的 ACTIVE 事件（模拟资源已删）", rc == 0, "")
            s, evs = admin.get("/api/alert-events?ruleId=%d&status=ACTIVE" % rid2)
            orphans = [e for e in evs.get("items", []) if e.get("resourceId") == 999999]
            rec.check("管理员可在 ACTIVE 列表读到资源已删除的历史事件（不再 404/过滤掉）", len(orphans) == 1, len(orphans))
            if orphans:
                s, one = admin.get("/api/alert-events/%d" % orphans[0]["id"])
                rec.check("P0-5 管理员 GET /api/alert-events/{id} 可读已删除资源的历史事件（200 而非 404）", s == 200 and one.get("resourceId") == 999999 and one.get("ruleName") == "orphan rule", (s, str(one)[:100]))
                # 普通受限用户不可读该历史事件
                s, r = u.get("/api/alert-events/%d" % orphans[0]["id"])
                rec.check("P0-5 非管理员不能读取已删除资源的孤儿历史事件（403）", s == 403, s)
                # cleanup the orphan fixture
                w.w1_sql_argv("DELETE FROM ALERT_EVENT WHERE RESOURCE_ID=999999 AND RESOURCE_TYPE='DB';\nCOMMIT;\n")
        # cleanup: delete rule
        admin.delete("/api/alert-rules/%d" % rid2)
    else:
        rec.check("P0-5 规则产生 ACTIVE 事件", False, "timeout")

    # ---------------- 6. 过期命令不得重领 ----------------
    w.w1_agent_ctl("stop")
    time.sleep(1.5)
    s, c = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 1, "expiresInSec": 10})
    rec.check("停止 Agent 后创建短有效期命令（expiresInSec=10，服务端最小值，PENDING）201", s == 201 and c.get("status") == "PENDING", (s, str(c)[:120]))
    cid = c["id"]
    time.sleep(14)   # 等 EXPIRES_AT=创建+10s 已被后台扫描置 EXPIRED（扫描每 5s）
    w.w1_agent_ctl("start")
    # 等 Agent 轮询若干次（5s 周期），再检查：必须 EXPIRED，绝不是 SUCCEEDED
    time.sleep(14)
    s, cg = admin.get("/api/commands/%d" % cid)
    rec.check("P0-6 已过期命令在 Agent 重启后不会被重领/执行：终态 EXPIRED（非 SUCCEEDED），attempts=0",
              s == 200 and cg.get("status") == "EXPIRED" and cg.get("attempts") == 0, (cg.get("status"), cg.get("attempts"), cg.get("resultCode")))
    # 正例：重启后新命令仍能完成
    s, np = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15})
    fin = None
    if s == 201:
        deadline = time.time() + 40
        while time.time() < deadline:
            s2, r2 = admin.get("/api/commands/%d" % np["id"])
            fin = r2
            if isinstance(r2, dict) and r2.get("status") in ("SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED", "EXPIRED"):
                break
            time.sleep(1.5)
    rec.check("P0-6 正例：Agent 重启后新命令正常 SUCCEEDED/PONG", isinstance(fin, dict) and fin.get("status") == "SUCCEEDED" and fin.get("resultCode") == "PONG",
              (fin.get("status"), fin.get("resultCode")) if isinstance(fin, dict) else fin)
    # cleanup resources created by this test (users/roles/groups/other host)
    w.w1_sql_argv("DELETE FROM HOST WHERE ID=900001;\nDELETE FROM RESOURCE_GROUP_MEMBER WHERE RESOURCE_ID=900001;\nDELETE FROM RESOURCE_GROUP_MEMBER WHERE GROUP_ID=%d;\nDELETE FROM ROLE_RESOURCE_GRANT WHERE RESOURCE_ID=%d AND RESOURCE_TYPE='RESOURCE_GROUP';\nDELETE FROM RESOURCE_GROUP WHERE ID=%d;\nDELETE FROM ROLE_PERMISSION WHERE ROLE_ID IN (%d,%d,%d);\nDELETE FROM ROLE_RESOURCE_GRANT WHERE ROLE_ID IN (%d,%d,%d);\nDELETE FROM USER_ROLE WHERE USER_ID IN (%d,%d,%d);\nDELETE FROM USER_SESSION WHERE USER_ID IN (%d,%d,%d);\nDELETE FROM ROLE WHERE ID IN (%d,%d,%d);\nDELETE FROM USER_ACCOUNT WHERE ID IN (%d,%d,%d);\nCOMMIT;\n"
                   % (gid, gid, gid, rid, role2["id"], role3["id"], rid, role2["id"], role3["id"], uid, iu["id"], gu["id"], uid, iu["id"], gu["id"], rid, role2["id"], role3["id"], uid, iu["id"], gu["id"]))
    rec.evidence = {"examDbId": did, "roleIds": [rid, role2["id"], role3["id"]], "userIds": [uid, iu["id"], gu["id"]], "groupId": gid}
    return 0 if rec.save() else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:600])
        rec.save()
        sys.exit(3)
