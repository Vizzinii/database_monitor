# -*- coding: utf-8 -*-
"""W1.7 主机管理 API E2E（真实 W1 实例）：编辑、分组、删除约束与审计。

- PUT /api/hosts/{id} 修改名称/系统信息（随后恢复原名）；
- 资源组 CRUD 与 GET/PUT /api/hosts/{id}/groups：主机分组替换只影响该主机，不触碰 DB 成员；
- DELETE 有 DB 实例的主机 → 409 HOST_HAS_DB（不静默丢数据）；删除夹具主机 → 200，主机/Agent/组成员清理；
- 审计 host.update、host.delete、group.membership.replace。
用法：python tests/w1_host_admin.py [out.json]
"""
import os
import sys
import time
import json
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_host_admin_result.json")
rec = w.Recorder(OUT, "W1.7 主机编辑/分组/删除约束 E2E")
SUF = str(int(time.time()))[-6:]


def main():
    admin = w.ensure_admin()
    s, hosts = admin.get("/api/hosts")
    real_host = next(h for h in hosts["items"] if h["name"].startswith("kylin10"))
    hid = real_host["id"]
    old_name = real_host["name"]
    s, dbs = admin.get("/api/db-instances")
    exam = next(d for d in dbs["items"] if d["name"] == "EXAMDB")

    # ---- 编辑 ----
    new_name = old_name + "-编辑"
    s, r = admin.put("/api/hosts/%d" % hid, {"name": new_name, "osVersion": real_host.get("osVersion") or "Kylin"})
    rec.check("PUT /api/hosts/{id} 改名称 200 并返回新名称", s == 200 and r.get("name") == new_name, (s, r.get("name") if isinstance(r, dict) else r))
    s, r = admin.put("/api/hosts/%d" % hid, {"name": old_name})
    rec.check("恢复原主机名称 200", s == 200 and r.get("name") == old_name, r.get("name") if isinstance(r, dict) else s)
    s, r = admin.put("/api/hosts/%d" % hid, {"name": ""})
    rec.check("空名称被拒 400（校验）", s == 400, s)
    s, r = admin.put("/api/hosts/%d" % hid, {"cpuCores": 0})
    rec.check("非法 cpuCores=0 被拒 400", s == 400, s)
    s, r = admin.get("/api/hosts/%d" % hid)
    rec.check("主机详情在编辑后回显（含 groups/groupIds 字段，IP 不变）", s == 200 and r.get("name") == old_name and r.get("innerIp") == real_host.get("innerIp")
              and isinstance(r.get("groups"), list) and isinstance(r.get("groupIds"), list), (r.get("groups"), r.get("innerIp")))

    # ---- 分组 ----
    s, g = admin.post("/api/resource-groups", {"name": "W1-主机管理组-" + SUF, "description": "host admin e2e", "members": [{"resourceType": "DB", "resourceId": exam["id"]}]})
    rec.check("创建资源组（含 DB 成员）201", s == 201 and g.get("id") and g.get("dbIds") == [exam["id"]], (s, g))
    gid = g["id"]
    s, hg0 = admin.get("/api/hosts/%d/groups" % hid)
    rec.check("GET /api/hosts/{id}/groups 返回 items/groupIds", s == 200 and isinstance(hg0.get("groupIds"), list) and isinstance(hg0.get("items"), list), hg0)
    old_group_ids = hg0.get("groupIds", [])
    target = sorted(set(old_group_ids) | {gid})
    s, r = admin.put("/api/hosts/%d/groups" % hid, {"groupIds": target})
    rec.check("PUT /api/hosts/{id}/groups 加入新组 200", s == 200 and gid in (r.get("groupIds") or []), (s, r.get("groupIds") if isinstance(r, dict) else r))
    s, h = admin.get("/api/hosts/%d" % hid)
    rec.check("主机详情 groups/groupIds 反映新分组", gid in (h.get("groupIds") or []) and any(x.get("id") == gid for x in h.get("groups", [])), h.get("groups"))
    s, gl = admin.get("/api/resource-groups/%d" % gid)
    rec.check("主机分组替换不触碰该组原有 DB 成员（仅替换 HOST 成员）", s == 200 and gl.get("dbIds") == [exam["id"]], gl.get("dbIds"))
    rec.check("资源组中 HOST 成员包含该主机（hostIds）", s == 200 and hid in (gl.get("hostIds") or []), gl.get("hostIds"))
    s, r = admin.put("/api/hosts/%d/groups" % hid, {"groupIds": old_group_ids})
    rec.check("PUT groups 恢复原分组集合 200", s == 200 and sorted(r.get("groupIds") or []) == sorted(old_group_ids), r.get("groupIds") if isinstance(r, dict) else s)
    s, r = admin.put("/api/hosts/%d/groups" % hid, {"groupIds": [999999999]})
    rec.check("不存在的组 ID 被拒 400（GROUP_NOT_FOUND）", s == 400 and isinstance(r, dict) and r.get("code") == "GROUP_NOT_FOUND", (s, r.get("code") if isinstance(r, dict) else r))
    s, r = admin.put("/api/hosts/%d/groups" % hid, {"groupIds": [gid, gid]})
    rec.check("重复组 ID 去重后保存（结果只含一次）", s == 200 and sum(1 for x in r.get("groupIds", []) if x == gid) == 1, r.get("groupIds") if isinstance(r, dict) else s)
    admin.put("/api/hosts/%d/groups" % hid, {"groupIds": old_group_ids})

    # ---- 删除约束 ----
    s, r = admin.delete("/api/hosts/%d" % hid)
    rec.check("有 DB 实例的主机 DELETE 被拒 409 HOST_HAS_DB（不级联静默删 DB）", s == 409 and isinstance(r, dict) and r.get("code") == "HOST_HAS_DB", (s, r.get("code") if isinstance(r, dict) else r))
    s, dcheck = admin.get("/api/db-instances/%d" % exam["id"])
    rec.check("被拒后 DB 实例仍存在（未被级联删除）", s == 200 and dcheck.get("id") == exam["id"], s)
    # 独立的新夹具主机（专用 ID 900003，无 DB_INSTANCE、无 Agent 行；加入同一资源组）→ 允许删除
    fx_id = 900003
    rc, out, _e = w.w1_sql_argv(
        "DELETE FROM HOST WHERE ID=900003;\nDELETE FROM RESOURCE_GROUP_MEMBER WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=900003;\n"
        "INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT) "
        "VALUES (900003, 'w1-del-fixture-%s', 'W1-临时可删主机', 'Linux', 'ONLINE', '10.99.0.3', '10.99.0.3', '10.99.0.3', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);\n"
        "INSERT INTO RESOURCE_GROUP_MEMBER (ID, GROUP_ID, RESOURCE_TYPE, RESOURCE_ID, CREATED_AT) VALUES (SEQ_DEMX.NEXTVAL, %d, 'HOST', 900003, CURRENT_TIMESTAMP);\nCOMMIT;\n" % (SUF, gid))
    s, fx = admin.get("/api/hosts/900003")
    rec.check("准备独立可删夹具主机 900003（无 DB 实例、属于临时资源组）", rc == 0 and s == 200, (rc, s))
    if s == 200:
        sdel, rdel = admin.delete("/api/hosts/900003")
        rec.check("无 DB 实例的主机 DELETE 200（同时清理 Agent 注册）", sdel == 200 and isinstance(rdel, dict) and rdel.get("deleted") is True, (sdel, rdel))
        s, after = admin.get("/api/hosts/900003")
        rec.check("删除后主机详情 404、列表不再出现", s == 404 and all(h["id"] != 900003 for h in admin.get("/api/hosts")[1].get("items", [])), s)
        s, ga = admin.get("/api/resource-groups/%d" % gid)
        rec.check("删除主机后其资源组成员关系被清理；组内 DB 成员不受影响", s == 200 and 900003 not in (ga.get("hostIds") or []) and ga.get("dbIds") == [exam["id"]], (ga.get("hostIds"), ga.get("dbIds")))
    else:
        rec.check("无 DB 实例的主机 DELETE 200（同时清理 Agent 注册）", False, "fixture host 900003 missing")

    # ---- 审计 ----
    s, a = admin.get("/api/audit-logs?action=host.update&resourceType=HOST&resourceId=%d&size=5" % hid)
    rec.check("host.update 审计按资源对象可查（含操作人 admin）", s == 200 and a.get("total", 0) >= 2 and all(x.get("actorName") == "admin" for x in a.get("items", [])), a.get("total"))
    s, a = admin.get("/api/audit-logs?action=group.membership.replace&resourceType=HOST&resourceId=%d&size=5" % hid)
    rec.check("group.membership.replace 审计存在", s == 200 and a.get("total", 0) >= 1, a.get("total"))
    s, a = admin.get("/api/audit-logs?action=host.delete&result=SUCCESS&size=5")
    rec.check("host.delete 成功审计存在", s == 200 and a.get("total", 0) >= 1, a.get("total"))
    s, a = admin.get("/api/audit-logs?action=host.delete&result=FAILURE&size=10")
    rec.check("HOST_HAS_DB 拒绝写入 host.delete FAILURE 审计（含 reason=HOST_HAS_DB）",
              s == 200 and a.get("total", 0) >= 1
              and any(x.get("result") == "FAILURE" and "HOST_HAS_DB" in json.dumps(x.get("detail") or {}) for x in a.get("items", [])),
              [(x.get("result"), str(x.get("detail"))[:80]) for x in a.get("items", [])[:2]])
    # 清理临时组
    admin.delete("/api/resource-groups/%d" % gid)
    rec.evidence = {"hostId": hid, "groupId": gid}
    return 0 if rec.save() else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:400])
        rec.save()
        sys.exit(3)
