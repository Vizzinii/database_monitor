# apps/web — W0-B 阶段二前端（React + TypeScript + Vite）

- 状态：阶段二已实现（2026-12-18）。React 18.3.1 / TypeScript 5.6 / Vite 5.4 / react-router-dom 6.28；无 UI 组件库、无图表库（趋势线为自绘 SVG sparkline）。
- 测试机无 Node/npm：**依赖安装、`npm run build`、Playwright 均在宿主机执行**；产物 `apps/web/dist` 由 Maven 作为资源打进 `apps/southgrid-dem-server.jar` 的 `classpath:/static`，测试机只跑 jar。
- 页面与入口（只渲染已实现模块）：
  - `/login` 登录（单管理员；错误提示；登录后回原路径）
  - `/` 首页：告警总览、数据库总览、主机总览、最新告警实例（数据源 `/api/dashboard` + `/api/alert-events?status=ACTIVE`）
  - `/hosts` 主机列表（真实指标、连接状态、告警数、配置网络）；`/hosts/:id` 主机详情（基础信息/代理信息/已采 12 项指标/趋势/健康度/告警）
  - `/databases` 数据库列表（真实指标、告警数、添加/编辑/删除）；`/databases/:id` 数据库详情（已采 20 项指标/表空间/归档/监控配置/健康度/告警）
  - 添加/编辑实例弹窗：字段按 W0-A 清单（站点类型/主机/端口/用户名/密码/连接参数/名称/启用/服务名/实例名/描述/监控配置 4 个频率）；测试下拉（直连测试 → `POST /api/db-instances/test-connection`；代理测试 → `POST /api/probes` 同步等 12s）；未实现字段在表单底部标注转 W1/W2。
  - `/alerts` 告警事件（活动/已恢复、级别、对象、指标/条件、触发值/最新值、连续次数、时间、消息）；`/alerts/rules` 告警规则（增删改启停）
  - `/system` 系统配置最小页（service_key 掩码显示、修改不回显；阈值/刷新频率可改并立即生效）
- 统一请求封装：`src/api.ts`（Cookie 会话、401 广播回登录页、错误消息提取）。
- 自动刷新：首页用 `dashboard_refresh_freq`（默认 10s），其余页面用 `dem_page_refresh_freq`（默认 60s）；可暂停/继续；刷新/保存等操作后立即刷新。失联（非 ONLINE）时数值显示 `—`，不显示过期缓存。
- 构建/开发（宿主机）：

```powershell
cd southgrid-dem/apps/web
npm install
npm run build        # tsc --noEmit && vite build → dist/
# 本地开发（平台已在 127.0.0.1:18080 运行，并经 SSH 隧道转发）
npm run dev          # vite 代理 /api → http://127.0.0.1:18080
```

- 目录：`src/pages/*`（各页面）、`src/Shell.tsx`（侧边导航/顶栏/自动刷新/PageTabs）、`src/ui.tsx`（Toast/Modal/表格小组件/进度条/Sparkline/useAsync）、`src/format.ts`（单位/状态/指标标签/健康度口径）、`src/types.ts`、`src/styles.css`。
- W0-B 不做（已记录于 `docs/acceptance/W0B-M2-页面对照清单_20261218.md`）：深色主题、ROLES/用户/审计页面、巡检/负载分析/实时监控/进程监控、告警处置流（认领/忽略/关闭）、主机编辑/删除/分组、导入导出/推送测试、官方品牌图片素材。
