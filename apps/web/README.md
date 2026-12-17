# apps/web（阶段二占位）

W0-B 阶段一“数据通道打通”**不做页面**，本目录仅占位。

阶段二（按执行计划 §2.1 起）在此建立：React + TypeScript + Vite 前端；**测试机无 Node/npm，前端安装、`npm run build` 与 Playwright 统一在宿主机执行**，构建后的静态包上传到测试机由平台后端（`/opt/demx/app/southgrid-dem-server.jar`）提供。
- 导航按官方 DEM：开发/迁移/巡检/部署/监控/告警/运维/系统管理（W0 只渲染已实现入口，不出现灰掉/报错空壳）。
- 页面/字段以 `../../../_调研_20261216/w0a/ui-field-checklist.md` 与 `screens/` 为准；数据全部来自阶段一真实样本/配置。
- 阶段二最小登录（`demx.auth.enabled=true`、单管理员）与系统配置最小页、主机网络配置页一并实现。
- 后端阶段一已提供 `/api/**` 管理接口（`/api/health`、`/api/agents`、`/api/hosts`、`/api/db-instances`、`/api/collect-config`、`/api/samples`、`/api/collect-health`、`/api/ingest-batches`、`/api/probes`），阶段二页面直接复用；新增接口再补充文档与测试。
