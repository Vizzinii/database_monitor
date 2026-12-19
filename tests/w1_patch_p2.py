# -*- coding: utf-8 -*-
"""W1 二次复审 P2 边角项 E2E（18083 真实实例）：
- 删除资源时清理 RESOURCE_GROUP_MEMBER 与 ROLE_RESOURCE_GRANT（不留悬挂直授）
- 删除资源后其告警事件自动 RESOLVED（资源删除消警路径的 E2E 验证）
- 已删除资源的历史事件：superAdmin 在无筛选列表中仍可见、非 superAdmin 不可见（即使曾持有该资源直授）
用法： python tests/w1_patch_p2.py [out.json]（VM 本机：DEMX_W1_LOCAL=1）
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_patch_p2_result.json")
rec = w.Recorder(OUT, "W1 二次复审 P2 边角项 E2E（真实 18083）")
SUF = str(int(time.time()))[-6:]
HID = 900007


def main():
    admin = w.ensure_admin()
    s, hosts = admin.get("/api/hosts")
    real_host = next(h for h in hosts["items"] if h["name"].startswith("kylin10"))
    rcode, out, _e = w.w1_sql_argv(
        "DELETE FROM ALERT_EVENT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM ALERT_STATE WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM RESOURCE_GROUP_MEMBER WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM ROLE_RESOURCE_GRANT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM HOST WHERE ID=%d;\n"
        "INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT) "
        "VALUES (%d, 'w1r2-fixture-%s', 'W1R2-待删主机', 'Linux', 'ONLINE', '10.99.7.7', '10.99.7.7', '10.99.7.7', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);\n"
        "COMMIT;\n" % (HID, HID, HID, HID, HID, HID, SUF))
    rec.check("准备：创建可删夹具主机 900007（无 DB、无 Agent）", rcode == 0, out[-120:])

    role_code = "W1R2_VIEW" + SUF
    s, role = admin.post("/api/roles", {"code": role_code, "name": "W1R2-主机直授只读", "permissions": ["host.view", "alert.view"],
                                        "grants": [{"resourceType": "HOST", "resourceId": HID}]})
    rec.check("创建带 HOST 900007 直授的角色 201", s == 201, (s, str(role)[:100]))
    rid = role["id"]
    uname = "w1r2view" + SUF
    upw = "R2View!Pass" + SUF + "aA1"
    s, user = admin.post("/api/users", {"username": uname, "displayName": "W1R2受限用户", "password": upw, "roleIds": [rid]})
    uid = user.get("id") if isinstance(user, dict) else None
    rec.check("创建受限用户 201", s == 201 and uid, (s, str(user)[:80]))
    u = w.Api(); u.login(upw, uname)
    s, r = u.post("/api/auth/change-password", {"currentPassword": upw, "newPassword": "R2View!New" + SUF + "bB2"})
    u = w.Api(); u.login("R2View!New" + SUF + "bB2", uname)
    s, visible = u.get("/api/hosts")
    rec.check("改密后受限用户凭 HOST 直授可见夹具主机 900007", s == 200 and any(h["id"] == HID for h in visible.get("items", [])), [h["id"] for h in visible.get("items", [])])

    # 为已启用告警规则对应的资源插入一条 ACTIVE 事件（模拟该主机已触发告警），快照字段齐全
    s, rules = admin.get("/api/alert-rules")
    rule = next((x for x in rules.get("items", []) if x.get("targetType") == "HOST" and x.get("enabled")), None)
    rid_rule = rule["id"] if rule else 0
    q = ("INSERT INTO ALERT_EVENT (ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS, STARTED_AT, TRIGGER_VALUE, LAST_VALUE, CONSECUTIVE_COUNT, LAST_EVALUATED_AT, MESSAGE, CREATED_AT, UPDATED_AT, RULE_NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, SEVERITY, DURATION_SEC, CONSECUTIVE_TIMES) "
         "VALUES (SEQ_DEMX.NEXTVAL, %d, 'HOST', %d, 'ACTIVE', CURRENT_TIMESTAMP, 99, 99, 3, CURRENT_TIMESTAMP, 'W1R2 orphan active fixture', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'W1R2 rule', 'HOST', 'host.cpu.usage_percent', '>', 80, 'WARN', 0, 3);\nCOMMIT;\n" % (rid_rule, HID))
    rcode, out, _e = w.w1_sql_argv(q)
    s, evs = admin.get("/api/alert-events?status=ACTIVE&limit=500")
    ev = next((e for e in evs.get("items", []) if e.get("resourceType") == "HOST" and e.get("resourceId") == HID), None)
    rec.check("准备：夹具主机有一条 ACTIVE 告警事件（管理员列表中可见）", rcode == 0 and ev is not None, (rcode, len(evs.get("items", []))))
    s, uevs = u.get("/api/alert-events?limit=500")
    rec.check("主机仍存在时：受限用户凭直授可在无筛选列表看到该主机事件", s == 200 and any(e.get("id") == (ev or {}).get("id") for e in uevs.get("items", [])), len(uevs.get("items", [])))

    # 删除主机（admin）：应清理成员/角色直授、消警清状态
    s, dr = admin.delete("/api/hosts/%d" % HID)
    rec.check("管理员删除夹具主机 200", s == 200 and dr.get("deleted") is True, (s, str(dr)[:100]))
    rcode, out, _e = w.w1_sql_argv(
        "select 'GRANTS='||COUNT(*) from ROLE_RESOURCE_GRANT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "select 'MEMBERS='||COUNT(*) from RESOURCE_GROUP_MEMBER WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "select 'STATES='||COUNT(*) from ALERT_STATE WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "select 'ACTIVE_EVENTS='||COUNT(*) from ALERT_EVENT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d AND STATUS='ACTIVE';\n"
        "select 'EVENT='||STATUS from ALERT_EVENT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\nCOMMIT;\n" % (HID, HID, HID, HID, HID))
    txt = w.sql_out_text(out)
    rec.check("删除主机后：ROLE_RESOURCE_GRANT 直授清理为 0", "GRANTS=0" in txt, txt[-200:])
    rec.check("删除主机后：RESOURCE_GROUP_MEMBER 成员清理为 0", "MEMBERS=0" in txt, "")
    rec.check("删除主机后：ALERT_STATE 连续命中状态清理为 0", "STATES=0" in txt, "")
    rec.check("删除主机后：该主机 ACTIVE 告警事件被自动 RESOLVED（ACTIVE_EVENTS=0, EVENT=RESOLVED）", "ACTIVE_EVENTS=0" in txt and "EVENT=RESOLVED" in txt, txt[-200:])

    # 历史事件可读性
    s, aevs = admin.get("/api/alert-events?limit=500")
    rec.check("管理员无筛选告警事件列表仍包含已删主机的历史事件（审计/追溯保留）",
              s == 200 and any(e.get("resourceType") == "HOST" and e.get("resourceId") == HID for e in aevs.get("items", [])), len(aevs.get("items", [])))
    if ev:
        s, one = admin.get("/api/alert-events/%d" % ev["id"])
        rec.check("管理员 GET /api/alert-events/{id} 可读已删主机历史事件（200, RESOLVED）", s == 200 and one.get("status") == "RESOLVED", (s, one.get("status") if isinstance(one, dict) else str(one)[:80]))
        s, uone = u.get("/api/alert-events/%d" % ev["id"])
        rec.check("非 superAdmin 读取已删主机历史事件被拒 403（即使曾持有该主机直授）", s == 403, (s, str(uone)[:100]))
    s, uevs2 = u.get("/api/alert-events?limit=500")
    rec.check("非 superAdmin 的无筛选事件列表不再出现已删主机事件（canViewEvent 要求资源仍存在或超管；直授已清理）",
              s == 200 and not any(e.get("resourceType") == "HOST" and e.get("resourceId") == HID for e in uevs2.get("items", [])), len(uevs2.get("items", [])))
    s, hs = u.get("/api/hosts")
    rec.check("受限用户主机列表不再包含已删主机 900007", s == 200 and all(h["id"] != HID for h in hs.get("items", [])), [h["id"] for h in hs.get("items", [])])

    # cleanup
    w.w1_sql_argv(
        "DELETE FROM ALERT_EVENT WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM ALERT_STATE WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=%d;\n"
        "DELETE FROM ROLE_RESOURCE_GRANT WHERE ROLE_ID=%d;\n"
        "DELETE FROM ROLE_PERMISSION WHERE ROLE_ID=%d;\n"
        "DELETE FROM USER_ROLE WHERE USER_ID=%d;\n"
        "DELETE FROM USER_SESSION WHERE USER_ID=%d;\n"
        "DELETE FROM ROLE WHERE ID=%d;\n"
        "DELETE FROM USER_ACCOUNT WHERE ID=%d;\nCOMMIT;\n" % (HID, HID, rid, rid, uid, uid, rid, uid))
    rec.evidence = {"hostFixtureId": HID, "roleId": rid, "userId": uid, "eventId": (ev or {}).get("id"), "ruleId": rid_rule}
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
