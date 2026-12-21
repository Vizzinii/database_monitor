package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.store.ConfigStore;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

/**
 * 系统配置最小页：service_key 等配置项掩码显示、修改不回显；关键阈值/刷新频率读取自 SYSTEM_CONFIG。
 * 真实值（masked=1）只写入、不读出：任何接口都只返回 "******"。
 *
 * <p>W0-B 返工（2026-12-18）：service_key 不再明文落库。写库前用服务端主密钥
 * AES-256-GCM + 用途 AAD 加密并以 {@code enc:v2:} 前缀标识；启动时把历史明文行与
 * 无 AAD 的 {@code enc:v1:} 行迁移为 v2 密文（不打印值）；迁移失败则拒绝继续启动（不静默吞错）。
 * 本类不提供解密后的 HTTP 读取路径（W1 RPC 使用时由服务端内部解密）。
 */
@Service
public class SystemConfigService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SystemConfigService.class);
    public static final String MASK = "******";
    public static final String ENC_PREFIX = "enc:v2:";
    private static final String ENC_PREFIX_V1 = "enc:v1:";
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();
    private static final Map<String, int[]> NUMERIC_BOUNDS = new LinkedHashMap<>();
    private static final Map<String, String> GROUP = new LinkedHashMap<>();

    static {
        DEFAULTS.put("mf_invalid_time", "180");
        DEFAULTS.put("db_invalid_time", "300");
        DEFAULTS.put("process_invalid_time", "300");
        DEFAULTS.put("dem_page_refresh_freq", "60");
        DEFAULTS.put("dashboard_refresh_freq", "10");
        DEFAULTS.put("metric_raw_retention_days", "7");
        DEFAULTS.put("metric_5m_retention_days", "30");
        DEFAULTS.put("metric_1h_retention_days", "365");
        DEFAULTS.put("metric_12h_retention_days", "1095");
        DEFAULTS.put("service_key", MASK);
        DEFAULTS.put("notify_max_attempts", "5");
        DEFAULTS.put("notify_retry_base_sec", "30");
        DEFAULTS.put("snapshot_retention_days", "30");
        DEFAULTS.put("agent_script_enabled", "0");
        DEFAULTS.put("agent_process_enabled", "0");
        DEFAULTS.put("agent_process_services", "");
        DEFAULTS.put("inspect_retention_days", "90");
        DEFAULTS.put("custom_run_retention_days", "90");
        DEFAULTS.put("batch_run_retention_days", "90");
        DEFAULTS.put("api_token_max_ttl_sec", "86400");
        DEFAULTS.put("api_token_default_ttl_sec", "3600");
        DEFAULTS.put("job_run_log_retention_days", "7");
        NUMERIC_BOUNDS.put("mf_invalid_time", new int[] {10, 86400});
        NUMERIC_BOUNDS.put("db_invalid_time", new int[] {10, 86400});
        NUMERIC_BOUNDS.put("process_invalid_time", new int[] {10, 86400});
        NUMERIC_BOUNDS.put("dem_page_refresh_freq", new int[] {5, 3600});
        NUMERIC_BOUNDS.put("dashboard_refresh_freq", new int[] {5, 3600});
        NUMERIC_BOUNDS.put("metric_raw_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("metric_5m_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("metric_1h_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("metric_12h_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("notify_max_attempts", new int[] {1, 20});
        NUMERIC_BOUNDS.put("notify_retry_base_sec", new int[] {1, 3600});
        NUMERIC_BOUNDS.put("snapshot_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("agent_script_enabled", new int[] {0, 1});
        NUMERIC_BOUNDS.put("agent_process_enabled", new int[] {0, 1});
        NUMERIC_BOUNDS.put("inspect_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("custom_run_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("batch_run_retention_days", new int[] {1, 3650});
        NUMERIC_BOUNDS.put("api_token_max_ttl_sec", new int[] {60, 604800});
        NUMERIC_BOUNDS.put("api_token_default_ttl_sec", new int[] {60, 604800});
        NUMERIC_BOUNDS.put("job_run_log_retention_days", new int[] {1, 365});
        GROUP.put("agent_script_enabled", "日常运维与安全");
        GROUP.put("agent_process_enabled", "日常运维与安全");
        GROUP.put("agent_process_services", "日常运维与安全");
        GROUP.put("inspect_retention_days", "日常运维与安全");
        GROUP.put("custom_run_retention_days", "日常运维与安全");
        GROUP.put("batch_run_retention_days", "日常运维与安全");
        GROUP.put("api_token_max_ttl_sec", "DEM API 兼容");
        GROUP.put("api_token_default_ttl_sec", "DEM API 兼容");
        GROUP.put("job_run_log_retention_days", "日常运维与安全");
        GROUP.put("notify_max_attempts", "通知与深度监控");
        GROUP.put("notify_retry_base_sec", "通知与深度监控");
        GROUP.put("snapshot_retention_days", "通知与深度监控");
        GROUP.put("service_key", "8.其他功能");
        for (String k : List.of("mf_invalid_time", "db_invalid_time", "process_invalid_time", "dem_page_refresh_freq",
            "dashboard_refresh_freq", "metric_raw_retention_days", "metric_5m_retention_days",
            "metric_1h_retention_days", "metric_12h_retention_days")) {
            GROUP.put(k, "失联与刷新");
        }
    }

    private final ConfigStore configs;
    private final TimeService times;
    private final DemxProperties props;
    private final CryptoService crypto;
    private final SecureRandom random = new SecureRandom();
    private final PermissionService permissions;
    private final AuditService audit;

    public SystemConfigService(ConfigStore configs, TimeService times, DemxProperties props, CryptoService crypto) {
        this(configs, times, props, crypto, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SystemConfigService(ConfigStore configs, TimeService times, DemxProperties props, CryptoService crypto,
                               PermissionService permissions, AuditService audit) {
        this.configs = configs;
        this.times = times;
        this.props = props;
        this.crypto = crypto;
        this.permissions = permissions;
        this.audit = audit;
    }

    /**
     * 启动时确保 service_key 有真实随机值（默认配置/迁移占位时生成），不记录值到日志。
     * 2026-12-18 复审：迁移/加密失败绝不静默吞掉——抛错让应用启动失败，避免带着明文 key 继续运行。
     */
    @Override
    public void run(ApplicationArguments args) {
        try {
            ensureSealed();
            ensureConfigDefaults();
        } catch (RuntimeException e) {
            log.error("service_key bootstrap failed: {}", e.getMessage());
            throw new IllegalStateException("service_key 加密/迁移失败，拒绝以明文状态继续启动: " + e.getMessage(), e);
        }
    }

    /**
     * W3 审计整改二轮：启动时幂等补齐 DEFAULTS 中尚未落库的已知配置键（如 job_run_log_retention_days 新增时
     * 没有对应迁移行）。否则 GET /api/system-config 看不到它，PUT 走纯 UPDATE 命中 0 行却返回 200。
     */
    private void ensureConfigDefaults() {
        LocalDateTime now = times.now();
        int inserted = 0;
        for (Map.Entry<String, String> e : DEFAULTS.entrySet()) {
            String key = e.getKey();
            if ("service_key".equals(key)) {
                continue;
            }
            if (configs.systemConfig(key) == null) {
                configs.insertSystemConfig(key, e.getValue(), false, defaultDescription(key), now);
                inserted++;
            }
        }
        if (inserted > 0) {
            log.info("System config defaults seeded: {} missing keys inserted (values=defaults)", inserted);
        }
    }

    private static String defaultDescription(String key) {
        if ("job_run_log_retention_days".equals(key)) {
            return "JOB_RUN_LOG 后台任务执行日志保留天数（默认 7）";
        }
        return key + "（默认 " + DEFAULTS.get(key) + "）";
    }

    private void ensureSealed() {
        LocalDateTime now = times.now();
        String current = configs.systemConfig("service_key");
        if (current == null) {
            configs.insertSystemConfig("service_key", seal(randomSecret()), true,
                "远程RPC服务调用时所使用的校验key（W0-B 仅掩码展示/修改不回显；W1 RPC 使用）", now);
            log.info("System config service_key initialized (masked, value not logged)");
        } else if (current.startsWith("__PENDING") || current.isBlank() || MASK.equals(current)) {
            configs.updateSystemConfig("service_key", seal(randomSecret()), now);
            log.info("System config service_key generated (masked, value not logged)");
        } else if (current.startsWith(ENC_PREFIX)) {
            // 已是带 AAD 的 v2 密文：启动时做一次可解密自检（失败则抛错，不吞）
            String plain = crypto.decryptSystemConfig(current.substring(ENC_PREFIX.length()));
            if (plain == null || plain.isBlank()) {
                throw new IllegalStateException("service_key 密文解密结果为空");
            }
        } else if (current.startsWith(ENC_PREFIX_V1)) {
            // 2026-12-18 首版返工的 v1 密文（无 AAD，主密钥直接 GCM）：解密后用带 AAD 的 v2 重封
            String plain = crypto.decryptMaster(current.substring(ENC_PREFIX_V1.length()));
            configs.updateSystemConfig("service_key", seal(plain), now);
            log.info("System config service_key re-sealed to AAD-bound ciphertext (value not logged)");
        } else {
            // 历史版本明文落库：启动时原地迁移为密文（值不变），不打印明文。
            configs.updateSystemConfig("service_key", seal(current), now);
            log.info("System config service_key migrated to encrypted-at-rest (value not logged)");
        }
    }

    private String randomSecret() {
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }

    /** AES-256-GCM（主密钥 + 用途 AAD）封装，带格式版本前缀；解密仅限服务端内部（本版本无调用方）。 */
    private String seal(String plaintext) {
        return ENC_PREFIX + crypto.encryptSystemConfig(plaintext);
    }

    public static boolean isSealed(String stored) {
        return stored != null && stored.startsWith(ENC_PREFIX);
    }

    public boolean isKnownKey(String key) {
        return key != null && DEFAULTS.containsKey(key);
    }

    /** 当前生效的配置值（仅非服务端秘密；service_key 返回掩码）。 */
    public String effectiveValue(String key) {
        if (!isKnownKey(key)) {
            return null;
        }
        if ("service_key".equals(key)) {
            return MASK;
        }
        String v = configs.systemConfig(key);
        return v == null ? DEFAULTS.get(key) : v;
    }

    public List<Map<String, Object>> list() {
        if (permissions != null) {
            permissions.require("system.config");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : configs.listSystemConfig()) {
            String key = (String) row.get("configKey");
            boolean masked = Boolean.TRUE.equals(row.get("masked")) || "service_key".equals(key);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("configKey", key);
            m.put("configValue", masked ? MASK : row.get("configValue"));
            m.put("masked", masked);
            m.put("defaultValue", DEFAULTS.getOrDefault(key, ""));
            m.put("description", row.get("description"));
            m.put("group", GROUP.getOrDefault(key, "其他"));
            m.put("editable", true);
            m.put("type", masked ? "SECRET" : ("agent_script_enabled".equals(key) || "agent_process_enabled".equals(key)
                ? "BOOL" : ("agent_process_services".equals(key) ? "STRING" : "INT")));
            int[] bounds = NUMERIC_BOUNDS.get(key);
            if (bounds != null) {
                m.put("min", bounds[0]);
                m.put("max", bounds[1]);
            }
            m.put("effective", "立即生效");
            m.put("updatedAt", times.iso((LocalDateTime) row.get("updatedAt")));
            out.add(m);
        }
        return out;
    }

    /** W3 整改 P1：配置导入 dry-run 用——与 update() 相同的键/范围/长度校验，但不写库。 */
    public void validateValue(String key, String value) {
        if (key == null || !DEFAULTS.containsKey(key)) {
            throw ApiException.notFound("配置项不存在: " + key);
        }
        if (value == null) {
            throw ApiException.badRequest("value 必填");
        }
        String v = value.trim();
        if ("service_key".equals(key)) {
            if (v.isEmpty() || MASK.equals(v)) {
                throw ApiException.badRequest("请填写新的 service_key（不能为空或仅星号）");
            }
            if (v.length() < 8 || v.length() > 128) {
                throw ApiException.badRequest("service_key 长度需为 8-128 字符");
            }
            return;
        }
        if ("agent_process_services".equals(key)) {
            validateServiceList(v);
            return;
        }
        int[] bounds = NUMERIC_BOUNDS.get(key);
        int number;
        try {
            number = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("配置项 " + key + " 必须为整数");
        }
        if (number < bounds[0] || number > bounds[1]) {
            throw ApiException.badRequest(key + " 取值范围 " + bounds[0] + "-" + bounds[1]);
        }
    }

    /** 该键是否为掩码/秘密项（service_key）；导入导出不得处理。 */
    public boolean isMaskedKey(String key) {
        return key != null && MASK.equals(DEFAULTS.get(key));
    }

    public Map<String, Object> update(String key, SystemConfigUpdateRequest req) {
        if (permissions != null) {
            // R1.1：系统配置可改 Agent 脚本/进程开关、service_key 与令牌 TTL 等全域安全参数；
            // 仅持 system.config 权限点的非超管角色不得修改（先权限点再超管，均 403+DENIED）。
            permissions.requireSuperAdmin("system.config");
        }
        if (key == null || !DEFAULTS.containsKey(key)) {
            throw ApiException.notFound("配置项不存在: " + key);
        }
        if (req == null || req.value() == null) {
            throw ApiException.badRequest("value 必填");
        }
        String value = req.value().trim();
        LocalDateTime now = times.now();
        if ("service_key".equals(key)) {
            if (value.isEmpty() || MASK.equals(value)) {
                throw ApiException.badRequest("请填写新的 service_key（不能为空或仅星号）");
            }
            if (value.length() < 8 || value.length() > 128) {
                throw ApiException.badRequest("service_key 长度需为 8-128 字符");
            }
            // service_key 行由启动时 ensureSealed() 保证存在；既有单测（rotation...）断言走 updateSystemConfig，保持原语义。
            configs.updateSystemConfig(key, seal(value), now);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("configKey", key);
            resp.put("masked", true);
            resp.put("saved", true);
            resp.put("updatedAt", times.iso(now));
            log.info("System config updated: key=service_key (value hidden)");
            if (audit != null) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("configKey", key);
                d.put("masked", true);
                audit.success("system.config.update", "SYSTEM_CONFIG", key, d);
            }
            return resp;
        }
        if ("agent_process_services".equals(key)) {
            // W4.2 服务白名单（字符串配置）：仅允许 systemd unit 名（无 shell 元字符），逗号分隔、最多 32 项。
            validateServiceList(value);
            String normalized = normalizeServiceList(value);
            if (configs.systemConfig(key) == null) {
                configs.insertSystemConfig(key, normalized, false, defaultDescription(key), now);
            } else {
                configs.updateSystemConfig(key, normalized, now);
            }
            configs.bumpConfigVersion(now);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("configKey", key);
            resp.put("configValue", normalized);
            resp.put("saved", true);
            resp.put("updatedAt", times.iso(now));
            if (audit != null) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("configKey", key);
                d.put("configValue", normalized);
                audit.success("system.config.update", "SYSTEM_CONFIG", key, d);
            }
            return resp;
        }
        int[] bounds = NUMERIC_BOUNDS.get(key);
        int number;
        try {
            number = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("配置项 " + key + " 必须为整数");
        }
        if (number < bounds[0] || number > bounds[1]) {
            throw ApiException.badRequest(key + " 取值范围 " + bounds[0] + "-" + bounds[1]);
        }
        if (configs.systemConfig(key) == null) {
            // 健壮性：万一运行期内键缺失，用 insert 而非纯 UPDATE（否则 0 行静默成功）。
            configs.insertSystemConfig(key, Integer.toString(number), false, defaultDescription(key), now);
        } else {
            configs.updateSystemConfig(key, Integer.toString(number), now);
        }
        if ("agent_script_enabled".equals(key) || "agent_process_enabled".equals(key)) {
            // W3 审计整改 P0-3：脚本总开关变化必须 bump configVersion，Agent 下一次心跳即重取配置。
            configs.bumpConfigVersion(now);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("configKey", key);
        resp.put("configValue", number);
        resp.put("saved", true);
        resp.put("updatedAt", times.iso(now));
        if ("mf_invalid_time".equals(key)) {
            // 探针离线阈值读取 SYSTEM_CONFIG.mf_invalid_time（无需额外同步）
            log.info("mf_invalid_time updated to {}s (applies to agent probe offline check and liveness scheduler)", number);
        }
        if (audit != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("configKey", key);
            d.put("configValue", number);
            audit.success("system.config.update", "SYSTEM_CONFIG", key, d);
        }
        return resp;
    }

    private static final String PROCESS_SERVICE_REGEX = "[A-Za-z0-9][A-Za-z0-9_.@-]{0,79}";

    private static String normalizeServiceList(String raw) {
        if (raw == null) {
            return "";
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return String.join(",", out);
    }

    private static void validateServiceList(String raw) {
        if (raw == null) {
            throw ApiException.badRequest("agent_process_services 不能为空值");
        }
        java.util.List<String> items = new java.util.ArrayList<>();
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                items.add(s);
            }
        }
        if (items.size() > 32) {
            throw ApiException.badRequest("agent_process_services 最多 32 个服务名");
        }
        for (String s : items) {
            if (!s.matches(PROCESS_SERVICE_REGEX)) {
                throw ApiException.badRequest("agent_process_services 含非法服务名（仅允许字母数字 _ . @ -，首字符字母/数字，<=80）");
            }
        }
    }
}
