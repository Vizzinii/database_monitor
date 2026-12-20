#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""W4.5：从官方 api.md 逐条提取 action 并与 DemV2Controller.IMPLEMENTED 对照，生成
docs/api/dem-v2-actions.json 与 docs/api/dem-v2-matrix.md（逐 action 完整表）。

用法：
  python scripts/api/build_dem_v2_matrix.py [--api-md PATH] [--controller PATH]
                                                       [--out-json PATH] [--out-md PATH]
默认 api.md 在仓库祖先的 _调研_20261215/api.md（可用 --api-md 或 DEMX_API_MD 指定）。
只读取 api.md 的章节标题/功能说明/生命周期/参数表/请求路径生成摘要，不把整份官方文档抄进仓库。
"""
import argparse
import io
import json
import os
import re
import sys
from collections import Counter
from datetime import datetime, timezone, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# 本轮 W4.5 新增实现的 21 个 action（其余 29 个为 W3.7 已实现）。
W45_NEW = {
    ("audit", "getAuditRecord"), ("resource", "getDatabaseSqls"), ("resource", "getDmIni"),
    ("resource", "deleteMainframe"), ("resource", "createDatabase"), ("resource", "modifyDatabase"),
    ("resource", "deleteDatabase"), ("alert", "getAlertConfigs"), ("alert", "getAlertConfig"),
    ("alert", "setAlertEnable"), ("alert", "markAlertHistories"), ("alert", "getAlertNotifications"),
    ("alert", "createAlertRuleGroup"), ("alert", "modifyAlertRuleGroup"), ("alert", "deleteAlertRuleGroups"),
    ("alert", "addAlertRulesForGroup"), ("alert", "removeAlertRulesFromGroup"), ("ud_sql", "deleteUdSqls"),
    ("ud_script", "deleteUdScripts"), ("user", "createUser"), ("user", "modifyUser"),
}

# 未实现 GA action 的分类：'confirm' = 待用户确认；'no' = 明确 501 不支持。
# 原因写清为什么不能/不宜在本轮直接实现（不伪造成功）。
ALERT_CONFIG_REASON = ("告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；"
    "DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认")
sso_reason = "DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外）"
deploy_reason = "deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署"
cluster_reason = "DEMX 无集群/单机组数据模型，且无真实 DM 集群/DSC/W 测试环境（环境受限 P1 缺口）；不提供伪集群"
CONFIRM = {
    ("base", "modifyCurrentUser"): ("DEMX 有 /api/me/profile 与 /api/auth/change-password，但官方 oldPwd/newPwd 需 encrypt、"
        "且 email/phone 在 USER 表无列；字段兼容映射待确认"),
    ("resource", "setMainframesNetCfg"): ("DEMX 有单机网络配置 API（PUT /api/hosts/{id}/network），但官方批量语义 "
        "targetType/ids/canRepeatedNetCfg 及“全部主机唯一匹配才执行”的原子性未确认"),
    ("role", "createRole"): ("官方角色是数值模块权限（0/3/7：MANAGER/DTS/...），与 DEMX 权限点代码目录不同，映射需确认"),
    ("role", "modifyRole"): ("官方角色是数值模块权限（0/3/7），与 DEMX 权限点代码目录不同，映射需确认"),
    ("role", "deleteRoles"): ("官方角色删除涉及内置角色保护/引用中角色/批量 ids；DEMX 仅单删且有引用保护，需确认语义"),
    ("role", "getDemModules"): ("官方返回 DEM 专有模块权限标识（MANAGER/DTS/...）；DEMX 模块目录不同，"
        "自造映射会误导 → 是否映射 DEMX 模块清单待确认"),
    ("user", "deleteUsers"): ("官方为批量删除用户（ids）；DEMX 无批量删用户 API，且需防误删最后一个 ADMIN/级联会话，"
        "语义待确认"),
    ("resource", "getTopMetricGroups"): ("DEMX 无 TOP 指标采集/数据源（TOP 指标为 DEM 实时监控专有）；CLUSTER 也无模型，不能伪造"),
    ("resource", "getTopMetrics"): ("DEMX 无 TOP 指标采集/数据源；返回 getMetrics 数据冒充 TOP 会误导"),
    ("resource", "getIniFileContent"): ("需 Agent 读取数据库实例 INI 文件内容；当前只有 V$DM_INI 参数快照(INI)，无文件内容采集"),
    ("user", "getSsoUser"): sso_reason, ("user", "getSsoUsers"): sso_reason,
    ("user", "createSsoUser"): sso_reason, ("user", "modifySsoUser"): sso_reason,
    ("user", "deleteSsoUsers"): sso_reason,
    ("deploy", "deployDatabases"): deploy_reason, ("deploy", "startDatabases"): deploy_reason,
    ("deploy", "stopDatabases"): deploy_reason, ("deploy", "modifyInis"): deploy_reason,
    ("deploy", "redeployDatabases"): deploy_reason, ("deploy", "undeployDatabases"): deploy_reason,
    ("resource", "getCluster"): cluster_reason, ("resource", "createCluster"): cluster_reason,
    ("resource", "modifyCluster"): cluster_reason, ("resource", "deleteCluster"): cluster_reason,
}
# 明确 501 不支持（无模型/无环境/危险范围外），无需用户再做实现决策；与“待确认”区分。
NOT_SUPPORTED = {}
for _k in [("user", "getSsoUser"), ("user", "getSsoUsers"), ("user", "createSsoUser"),
           ("user", "modifySsoUser"), ("user", "deleteSsoUsers"),
           ("deploy", "deployDatabases"), ("deploy", "startDatabases"), ("deploy", "stopDatabases"),
           ("deploy", "modifyInis"), ("deploy", "redeployDatabases"), ("deploy", "undeployDatabases"),
           ("resource", "getCluster"), ("resource", "createCluster"), ("resource", "modifyCluster"),
           ("resource", "deleteCluster"), ("resource", "getTopMetricGroups"), ("resource", "getTopMetrics"),
           ("resource", "getIniFileContent")]:
    NOT_SUPPORTED[_k] = CONFIRM.pop(_k)

for a in ("createAlertConfig", "modifyAlertConfig", "deleteAlertConfigs", "addAlertRulesForConfig",
          "removeAlertRulesFromConfig", "addApplyRuleGroups", "removeApplyRuleGroups",
          "setMailNotifyEnable", "setCustomNotifyEnable", "addNotificationUsers",
          "removeNotificationUsers", "addApplyResources", "removeApplyResources"):
    CONFIRM[("alert", a)] = ALERT_CONFIG_REASON
for a in ("getSYSObjectGrants", "addSYSObjectGrants", "deleteSYSObjectGrants"):
    for d in ("role", "user"):
        CONFIRM[(d, a)] = ("官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，"
            "语义不同，需用户确认兼容口径")


def find_api_md(explicit):
    cands = []
    if explicit:
        cands.append(Path(explicit))
    if os.environ.get("DEMX_API_MD"):
        cands.append(Path(os.environ["DEMX_API_MD"]))
    for p in [ROOT, *ROOT.parents]:
        cands.append(p / "_调研_20261215" / "api.md")
        cands.append(p / "api.md")
    for c in cands:
        if c.is_file():
            return c
    raise SystemExit("api.md not found; use --api-md or DEMX_API_MD")


def parse_api_md(path):
    text = io.open(path, encoding="utf-8").read()
    lines = text.splitlines()
    idx = [i for i, l in enumerate(lines) if l.startswith("### ")]
    entries = []
    for n, i in enumerate(idx):
        end = idx[n + 1] if n + 1 < len(idx) else len(lines)
        seg = lines[i:end]
        m = re.match(r"### (\d+\.\d+)\s+(.*)", seg[0])
        if not m:
            continue
        num, title = m.group(1), m.group(2).strip()
        body = "\n".join(seg)
        pm = re.search(r"\*\*请求路径\*\*\s*\n+\s*([^\n]+)", body)
        path = pm.group(1).strip().split()[-1] if pm else ""
        am = re.search(r"\|action\|String\|[^|]*\|([^|]*)\|\|?", body)
        action = am.group(1).strip() if am else ""
        lm = re.search(r"\*\*生命周期阶段\*\*\s*\n+\s*([^\n]+)", body)
        lifecycle = lm.group(1).strip() if lm else ""
        sm = re.search(r"#### [\d.]+\s*功能说明\s*\n+([^\n]+)", body)
        summary = sm.group(1).strip() if sm else ""
        if not action:
            continue
        domain = path.rstrip("/").split("/")[-1] if path else ""
        entries.append({"section": num, "title": title, "domain": domain, "action": action,
                        "lifecycle": lifecycle, "experimental": "Beta" in lifecycle,
                        "summary": clean(summary)})
    return entries


def clean(s):
    s = re.sub(r"<br\s*/?>", " ", s or "")
    s = re.sub(r"\s+", " ", s).strip()
    return s[:200]


def parse_controller(path):
    src = io.open(path, encoding="utf-8").read()
    impl = {}
    for mm in re.finditer(r"for \(String a : List\.of\(([^)]*)\)\) \{\s*IMPLEMENTED\.put\(\"([a-z_]+):\" \+ a",
                          src, re.S):
        for a in re.findall(r'"([A-Za-z0-9_]+)"', mm.group(1)):
            impl[(mm.group(2), a)] = "GA"
    for mm in re.finditer(r'IMPLEMENTED\.put\("([a-z_]+):([A-Za-z0-9_]+)"', src):
        impl[(mm.group(1), mm.group(2))] = "GA"
    km = re.search(r"KNOWN_ACTIONS = Set\.of\((.*?)\);", src, re.S)
    known = set(re.findall(r'"([A-Za-z0-9_]+)"', km.group(1))) if km else set()
    return impl, known


def build(entries, impl, known):
    out = []
    for e in entries:
        key = (e["domain"], e["action"])
        exp = e["experimental"]
        if key in impl:
            code, label = "implemented", "已实现并通过契约测试"
            stage = impl[key]
            if key in W45_NEW:
                evidence = "W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行）"
                reason = "W4.5 新增；dispatch 有对应实现；权限/审计走现有 service"
            else:
                evidence = "W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言）"
                reason = "W3.7 已实现；W4.5 复核路径/参数"
        elif exp:
            code, label, stage = "experimental", "实验或范围外（Beta 🧪）", "-"
            evidence = "api.md 生命周期阶段= Beta，实验性接口"
            reason = "官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED"
        elif key in CONFIRM:
            code, label, stage = "pending-confirmation", "待用户确认（本轮 501）", "-"
            evidence = "KNOWN_ACTIONS 命中 → 501 NOT_IMPLEMENTED"
            reason = CONFIRM[key]
        elif key in NOT_SUPPORTED:
            code, label, stage = "not-supported", "明确 501 不支持", "-"
            evidence = "KNOWN_ACTIONS 命中 → 501 NOT_IMPLEMENTED"
            reason = NOT_SUPPORTED[key]
        else:
            raise SystemExit("unclassified GA action: %s:%s" % key)
        out.append({**e, "implementation": code, "conclusion": label, "http_ok": code == "implemented",
                    "stage": stage, "evidence": evidence, "reason": reason,
                    "in_known_actions": e["action"] in known})
    return out


def render_md(rows, meta):
    c = Counter(r["implementation"] for r in rows)
    L = []
    L.append("# DEM API v2 兼容矩阵（W4.5 全量收口，2026-12-20）")
    L.append("")
    L.append("> 依据：`_调研_20261215/api.md`（官方 API 文档，逐章节机械提取；113 个 `##` 接口条目 = 113 个 `domain:action`，"
         "action 名去重 110，19 条 Beta 🧪）+ `DemV2Controller.IMPLEMENTED` / `KNOWN_ACTIONS` 源码对照。")
    L.append("> 本表由 `scripts/api/build_dem_v2_matrix.py` 从官方文档 + 控制器源码重新生成；"
         "机器可读清单 `docs/api/dem-v2-actions.json` 可按同一脚本重算。**不是凭印象手写 action**。")
    L.append("")
    L.append("- 实现入口：`POST /api/v2/{domain}?action={action}`；鉴权用 `token` 请求头（浏览器 Cookie 不参与）。")
    L.append("- 统一响应外层：`data / successful / timestamp / duration / status / message`（失败带 `code`）；响应头 `X-Api-Stage`（GA 动作 `GA`；501 为 `-`）。")
    L.append("- 状态口径：**已实现并通过契约测试** / **待用户确认（本轮 501）** / **明确 501 不支持** / **实验或范围外（Beta 🧪）**。")
    L.append("- 未实现/实验动作一律 HTTP 501 + `successful=false` + `code=NOT_IMPLEMENTED`；完全未知 action → 400 `UNKNOWN_ACTION`；未知 domain → 400 `INVALID_DOMAIN`；未带/无效 token → 401 `UNAUTHENTICATED`。")
    L.append("")
    L.append("## 汇总（可重算）")
    L.append("")
    L.append("| 指标 | 数值 |")
    L.append("|---|---:|")
    L.append("| api.md 接口条目（`###` 章节，逐 action 一行） | %d |" % len(rows))
    L.append("| 其中 Beta 🧪 实验性接口 | %d |" % c.get("experimental", 0))
    L.append("| action 名去重（跨 domain 同名只计一次） | %d |" % len({r["action"] for r in rows}))
    L.append("| domain:action 去重 | %d |" % len({(r["domain"], r["action"]) for r in rows}))
    L.append("| **已实现**（IMPLEMENTED，GA） | **%d** |" % c.get("implemented", 0))
    L.append("| 其中 W3.7 原有实现 | %d |" % (c.get("implemented", 0) - sum(1 for r in rows if r["implementation"] == "implemented" and (r["domain"], r["action"]) in W45_NEW)))
    L.append("| 其中 W4.5 本轮新增实现 | %d |" % sum(1 for r in rows if r["implementation"] == "implemented" and (r["domain"], r["action"]) in W45_NEW))
    L.append("| **待用户确认**（本轮 501） | %d |" % c.get("pending-confirmation", 0))
    L.append("| **明确 501 不支持** | %d |" % c.get("not-supported", 0))
    L.append("| **实验或范围外（Beta 🧪）** | %d |" % c.get("experimental", 0))
    L.append("| 未实现合计（501） | %d |" % (len(rows) - c.get("implemented", 0)))
    L.append("| KNOWN_ACTIONS 去重 action | %d |" % meta["known_actions"])
    L.append("| IMPLEMENTED 条数 | %d |" % meta["implemented_count"])
    L.append("| 已实现 action 全部在 KNOWN_ACTIONS 中 | %s |" % ("是" if meta["impl_subset_known"] else "否"))
    L.append("")
    L.append("- **契约测试证据**：`apps/server/src/test/java/com/southgrid/demx/web/W4ApiContractTest.java`（18 个测试）本轮"
         "逐一覆盖 W4.5 新增 21 个动作的通道/字段/分页/权限/错误语义；`W4RetentionTest`（6 个测试）覆盖 W4.6 保留清理/扫描上限/配置范围。"
         "server JUnit 211/211 通过（基线 187 + 新增 24）。W3.7 原有 29 个动作沿用 W3 整体验收证据"
         "（W3 JUnit 222/222、W3 E2E 122/122 含 W3.7 段），本轮 W4.5 只做源码复核与既有 e2e 断言更正，未逐 action 另写 HTTP 断言。")
    L.append("- **HTTP 契约脚本**：`tests/w4_api_contract.py`（self-contained 登录/encrypt/token，凭据仅来自 `$DEMX_W3_ROOT/secrets`），"
         "**本轮未对真实运行实例执行**（工作树分支未部署）；lead 部署后按脚本输出 JSON 重算证据。既有 W3.7 `tests/w3_e2e.py` 段已按计划内语义变更更新"
         "（getAuditRecord/501 取样动作）。")
    L.append("- **兼容性风险（沿用 W3-KI-01）**：`encrypt` 密文是自研 AES-256-GCM+用途 AAD 的 hex 编码，未与官方 DEM 黄金样本比对；"
         "只能保证本平台 `encrypt → getToken` 自闭环。时间/状态/字段映射为工程适配口径。")
    L.append("- **W4.5 新增实现说明**："
         "`getAuditRecord` 按 ID 精确查询（新增 `AuditStore.findById`/`AuditService.get`，不存在 404，不扫第一页）；"
         "`getDatabaseSqls`/`getDmIni` 基于最近一次 `SQL_DETAIL`/`INI` 深快照（不虚构历史区间检索）；"
         "`deleteMainframe`/`createDatabase`/`modifyDatabase`/`deleteDatabase` 走 `PlatformService` 现有方法"
         "（createDatabase 仅 `type=DB`，`config`/`backupSeachPath`/`startParam`/`autoRestart=true` 等无对应字段的参数明确 400）；"
         "`getAlertConfigs`/`getAlertConfig`/`setAlertEnable` 走 `AlertPlatformService.listConfigs/getConfig/updateConfig`；"
         "`markAlertHistories` 对 ACTIVE/ACKNOWLEDGED/IGNORED 事件调用 `alertPlatform.close`（≤100 条，幂等跳过已关闭/已恢复）；"
         "`getAlertNotifications` 由 `NotificationService.listRecords` 派生（SMTP/WEBHOOK 通道，userId/userName 无模型 → null）；"
         "`createAlertRuleGroup`/`modifyAlertRuleGroup`/`deleteAlertRuleGroups`/`addAlertRulesForGroup`/`removeAlertRulesFromGroup` "
         "走 `AlertPlatformService` 模板 CRUD；数值 itemId/value2/strFilters/monItemId/gid≠0 明确 400；"
         "`deleteUdSqls`/`deleteUdScripts` 走 `CustomMonitorService.delete`（类型不符 404）；"
         "`createUser`/`modifyUser` 走 `IdentityService`（roleId 单选，pwd 兼容 encrypt 密文或明文；enable=false 为建后禁用/禁用调用；email/phone/description 无列 → 400 UNSUPPORTED_PARAMETER，不静默丢弃）。"
         "`deleteResourcePkgs` 修回官方 `ids`（逗号分隔），保留旧 `id` 兼容。")
    L.append("")
    L.append("## 逐 action 完整表（113 行，与 api.md 一一对应）")
    L.append("")
    L.append("| # | domain | action | 官方功能摘要 | 实验性 | 本次结论 | 原因 / 证据 |")
    L.append("|---|---|---|---|:---:|---|---|")
    for r in rows:
        concl = r["conclusion"]
        detail = r["reason"] if r["implementation"] != "implemented" else r["evidence"]
        L.append("| %s | `%s` | `%s` | %s | %s | %s | %s |" % (
            r["section"], r["domain"], r["action"], r["summary"].replace("|", "\\|"),
            "🧪 Beta" if r["experimental"] else "GA", concl, detail.replace("|", "\\|")))
    L.append("")
    L.append("## 附：W4.6 P1 收尾（同分支，非 API action）")
    L.append("")
    L.append("- **W3-KI-06 保留期清理**：新增 `W3RetentionService`，`W3Scheduler.purgeW3Runs()` 每轮清理"
         "`custom_run_retention_days`（原有，小批量有界）、`inspect_retention_days`（INSPECT_RUN + INSPECT_RESULT + REPORT_FILE + "
         "dataDir/reports/inspection-<id>.html 物理文件）、`batch_run_retention_days`（BATCH_RUN + BATCH_RUN_ITEM）。"
         "只删已结束且过期记录（`STATUS <> 'RUNNING'`，RUNNING 永不删）；每类每 tick 最多 5 批（500/100/200 行）；"
         "幂等；有清理/失败时写 `JOB_RUN_LOG` 与审计 `w3.retention.purge`（actor=system）。报告物理文件删除前校验："
         "REPORT_TYPE=INSPECT_*、文件名 `inspection-<数字>.html`、storagePath 必须 `reports/<filename>`，且位于 dataDir/reports 内、"
         "非符号链接的普通文件；不匹配/越界文件跳过并计数 `reportPhysicalFilesSkipped`，失败计数 `reportPhysicalFilesFailed`。"
         "配置范围校验：`inspect_retention_days`/`batch_run_retention_days` 1–3650，0/3651/非整数 400。")
    L.append("- **BatchService.listRuns 受限用户分页扫描上限**：`MAX_SCOPED_RUN_SCAN_PAGES=50` × 100 行/页（5000 行）；"
         "达到上限即停并返回 `scanTruncated=true`（日志告警），不再无界扫；未受限（superAdmin）路径仍是单次查询 `scanTruncated=false`。")
    L.append("- **P1 三态清单**：见 `docs/acceptance/W4-范围核对.md`。")
    L.append("")
    L.append("*生成时间：%s（Asia/Shanghai）；重新生成：`python scripts/api/build_dem_v2_matrix.py`。*" % meta["generated_at"])
    return "\n".join(L) + "\n"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--api-md")
    ap.add_argument("--controller", default=str(ROOT / "apps/server/src/main/java/com/southgrid/demx/web/DemV2Controller.java"))
    ap.add_argument("--out-json", default=str(ROOT / "docs/api/dem-v2-actions.json"))
    ap.add_argument("--out-md", default=str(ROOT / "docs/api/dem-v2-matrix.md"))
    a = ap.parse_args()
    api_md = find_api_md(a.api_md)
    entries = parse_api_md(api_md)
    impl, known = parse_controller(a.controller)
    rows = build(entries, impl, known)
    missing = [r["action"] for r in rows if not r["in_known_actions"]]
    if missing:
        raise SystemExit("actions in api.md missing from KNOWN_ACTIONS: %s" % sorted(set(missing)))
    print("entries", len(rows), "implemented", sum(1 for r in rows if r["implementation"] == "implemented"),
          "known", len(known), "impl_keys", len(impl))
    tz = timezone(timedelta(hours=8))
    meta = {"generated_at": datetime.now(tz).strftime("%Y-%m-%d %H:%M"),
            "source": "_调研_20261215/api.md (113 sections; action names dedup 110; Beta 19)",
            "api_doc_ref": "_调研_20261215/api.md", "known_actions": len(known), "implemented_count": len(impl),
            "impl_subset_known": all(a in known for _, a in impl)}
    summary = {
        "apiDocumentEntries": len(rows), "distinctActionNames": len({r["action"] for r in rows}),
        "distinctDomainActionPairs": len({(r["domain"], r["action"]) for r in rows}),
        "experimentalBeta": sum(1 for r in rows if r["experimental"]),
        "implemented": sum(1 for r in rows if r["implementation"] == "implemented"),
        "implementedW37": sum(1 for r in rows if r["implementation"] == "implemented" and (r["domain"], r["action"]) not in W45_NEW),
        "implementedW45": sum(1 for r in rows if r["implementation"] == "implemented" and (r["domain"], r["action"]) in W45_NEW),
        "pendingConfirmation": sum(1 for r in rows if r["implementation"] == "pending-confirmation"),
        "explicitlyNotSupported": sum(1 for r in rows if r["implementation"] == "not-supported"),
        "notImplementedTotal501": sum(1 for r in rows if r["implementation"] != "implemented"),
    }
    doc = {"schema": "demx-dem-v2-actions-v1", **meta, "summary": summary, "actions": rows}
    Path(a.out_json).write_text(json.dumps(doc, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    Path(a.out_md).write_text(render_md(rows, meta), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
