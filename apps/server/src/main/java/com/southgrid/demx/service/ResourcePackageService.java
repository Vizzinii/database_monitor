package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.OpsStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * W3.5 资源包：multipart 上传（大小上限、文件名清洗、临时文件+哈希）、列表、鉴权流式下载、删除。
 * 文件保存于 ${demx.data-dir}/packages/<uuid>.bin；数据库只存元数据与 SHA-256；重启可读。
 * 只接受自研 Agent 安装包/资源，不接入官方 DEM 资产；W4.3 的升级流程从本表消费（W3 不实现升级）。
 */
@Service
public class ResourcePackageService {
    private static final Logger log = LoggerFactory.getLogger(ResourcePackageService.class);
    public static final long MAX_PACKAGE_BYTES = 100L * 1024 * 1024;
    private static final Set<String> PLATFORMS = Set.of("LINUX", "WINDOWS", "ANY");
    private static final Set<String> ARCHS = Set.of("X86_64", "AMD64", "ARM64", "AARCH64", "ANY");
    private static final Set<String> EXTENSIONS = Set.of(".tar.gz", ".tgz", ".zip", ".jar");

    private final OpsStore ops;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;
    private final DemxProperties props;
    private final JdbcTemplate jdbc;

    public ResourcePackageService(OpsStore ops, PermissionService permissions, AuditService audit, TimeService times,
                                  DemxProperties props, JdbcTemplate jdbc) {
        this.ops = ops;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.props = props;
        this.jdbc = jdbc;
    }

    /**
     * R4.1：DELETE 前检查 AGENT_UPGRADE 引用。PENDING/CLAIMED（以及任何非终态）升级记录仍会由 Agent
     * 再次下载/回传，删除包会让在途升级 404；终态（SUCCEEDED/FAILED/ROLLED_BACK/EXPIRED）视为已归档，
     * 不阻止删除（本表无独立 ARCHIVED 列，以终态作为归档口径）。
     */
    private long activeUpgradeRefs(long packageId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM AGENT_UPGRADE WHERE PACKAGE_ID=? "
            + "AND (STATUS IS NULL OR STATUS NOT IN ('SUCCEEDED','FAILED','ROLLED_BACK','EXPIRED'))",
            Long.class, packageId);
        return n == null ? 0L : n;
    }

    private Path packagesDir() {
        return Paths.get(props.getDataDir()).toAbsolutePath().normalize().resolve("packages");
    }

    private static String actor(PermissionService p) {
        PermissionService.CurrentUser u = p.current();
        return u == null ? "system" : u.username();
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        m.remove("storagePath");
        if (m.get("createdAt") instanceof LocalDateTime ldt) {
            m.put("createdAt", times.iso(ldt));
        }
        return m;
    }

    public List<Map<String, Object>> list() {
        permissions.require(PermissionCatalog.PACKAGE_VIEW);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : ops.listPackages()) {
            out.add(view(p));
        }
        return out;
    }

    public Map<String, Object> get(long id) {
        permissions.require(PermissionCatalog.PACKAGE_VIEW);
        return view(requirePackage(id));
    }

    private Map<String, Object> requirePackage(long id) {
        Map<String, Object> p = ops.findPackage(id);
        if (p == null) {
            throw ApiException.notFound("资源包不存在: " + id);
        }
        return p;
    }

    public Map<String, Object> upload(MultipartFile file, String name, String version, String platform, String arch,
                                      String description) {
        // W3 审计整改 P0-1：资源包是全局共享资产（W4.3 升级会消费），写操作仅超级管理员。
        permissions.requireSuperAdmin(PermissionCatalog.PACKAGE_MANAGE);
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("file 必填且不能为空文件");
        }
        if (file.getSize() > MAX_PACKAGE_BYTES) {
            throw ApiException.badRequest("资源包大小超过上限（100MB）");
        }
        String n = requiredField(name, "name", 120);
        String v = requiredField(version, "version", 64);
        String pf = (platform == null || platform.isBlank() ? "LINUX" : platform.trim().toUpperCase(Locale.ROOT));
        String ar = (arch == null || arch.isBlank() ? "ANY" : arch.trim().toUpperCase(Locale.ROOT));
        if (!PLATFORMS.contains(pf)) {
            throw ApiException.badRequest("platform 只能是 LINUX/WINDOWS/ANY");
        }
        if (!ARCHS.contains(ar)) {
            throw ApiException.badRequest("arch 只能是 X86_64/AMD64/ARM64/AARCH64/ANY");
        }
        String original = file.getOriginalFilename();
        String safeName = sanitizeFilename(original);
        // W3 审计整改 P1：空/非法文件名（中文、.. 等）必须先给 400，而不是 hasAllowedExtension(null) NPE 500。
        if (safeName == null) {
            throw ApiException.badRequest("资源包文件名不合法（仅允许 ASCII 字母数字 . _ -，且不能含路径或 ..）");
        }
        if (!hasAllowedExtension(safeName)) {
            throw ApiException.badRequest("资源包文件名扩展名必须是 .tar.gz/.tgz/.zip/.jar");
        }
        if (description != null && description.length() > 1000) {
            throw ApiException.badRequest("description 过长");
        }
        if (ops.packageVersionExists(n, v, pf, ar)) {
            throw ApiException.conflict("PACKAGE_VERSION_EXISTS", "同 name/version/platform/arch 的资源包已存在");
        }
        Path dir = packagesDir();
        Path tmp = null;
        try {
            Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, "upload-", ".tmp");
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream in = file.getInputStream(); OutputStream out = Files.newOutputStream(tmp);
                 DigestInputStream din = new DigestInputStream(in, md)) {
                byte[] buf = new byte[64 * 1024];
                int nread;
                while ((nread = din.read(buf)) > 0) {
                    size += nread;
                    if (size > MAX_PACKAGE_BYTES) {
                        throw ApiException.badRequest("资源包大小超过上限（100MB）");
                    }
                    out.write(buf, 0, nread);
                }
            }
            if (size == 0) {
                throw ApiException.badRequest("上传文件为空");
            }
            String sha = HexFormat.of().formatHex(md.digest());
            String stored = UUID.randomUUID().toString().replace("-", "") + ".bin";
            Path target = dir.resolve(stored).normalize();
            if (!target.startsWith(dir)) {
                throw ApiException.badRequest("非法存储路径");
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            tmp = null;
            long id = ops.nextId();
            LocalDateTime now = times.now().truncatedTo(ChronoUnit.SECONDS);
            // W3 审计整改 P1：存相对 data-dir 的路径（与 REPORT_FILE 一致），换 data-dir 仍可解析。
            String relPath = "packages/" + stored;
            try {
                ops.insertPackage(id, n, v, pf, ar, safeName, relPath, sha, size,
                    description == null ? null : description.trim(), actor(permissions), now);
            } catch (org.springframework.dao.DuplicateKeyException dup) {
                // W3 审计整改二轮 P2：并发同版本上传唯一索引冲突 → 409（此前落入外层 500）。
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                }
                throw ApiException.conflict("PACKAGE_VERSION_EXISTS", "同 name/version/platform/arch 的资源包已存在");
            } catch (RuntimeException dup) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                }
                throw dup;
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", n);
            d.put("version", v);
            d.put("sha256", sha);
            d.put("sizeBytes", size);
            audit.success("package.upload", "RESOURCE_PACKAGE", id, d);
            Map<String, Object> out = view(requirePackage(id));
            out.put("uploadedFilename", original);
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.error("resource package upload failed: {}", e.getMessage());
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "PACKAGE_UPLOAD_FAILED", "资源包上传失败");
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static String sanitizeFilename(String original) {
        if (original == null) {
            return null;
        }
        String s = original.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.trim();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            return null;
        }
        if (s.length() > 200) {
            s = s.substring(s.length() - 200);
        }
        if (s.indexOf('\u0000') >= 0 || s.contains("..")) {
            return null;
        }
        if (!s.matches("[A-Za-z0-9._\\-]+")) {
            return null;
        }
        return s;
    }

    private static boolean hasAllowedExtension(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        for (String e : EXTENSIONS) {
            if (lower.endsWith(e)) {
                return true;
            }
        }
        return false;
    }

    private static String requiredField(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest(field + " 必填");
        }
        String s = raw.trim();
        if (s.length() > max) {
            throw ApiException.badRequest(field + " 过长");
        }
        if (!s.matches("[A-Za-z0-9._\\-]+")) {
            throw ApiException.badRequest(field + " 仅允许字母、数字、. _ -");
        }
        return s;
    }

    /** W3 审计整改 P0-4：不再 readAllBytes 整文件读入堆，改为返回可流式写出的文件元信息。 */
    public PackageFile read(long id) {
        permissions.require(PermissionCatalog.PACKAGE_VIEW);
        Map<String, Object> p = requirePackage(id);
        Path file = resolveStored(String.valueOf(p.get("storagePath")));
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("资源包文件不存在");
        }
        try {
            long size = Files.size(file);
            ops.incrementPackageDownloads(id);
            audit.success("package.download", "RESOURCE_PACKAGE", id, Map.of("filename", String.valueOf(p.get("filename"))));
            return new PackageFile(String.valueOf(p.get("filename")), file, size);
        } catch (IOException e) {
            throw ApiException.notFound("资源包读取失败");
        }
    }

    /** 资源包文件（Path 由 controller 以 Resource 流式写出）。 */
    public record PackageFile(String filename, Path path, long size) {
    }

    /** 解析存储路径：相对路径相对 data-dir；绝对路径必须位于 data-dir 之下。 */
    private Path resolveStored(String storagePath) {
        Path root = Paths.get(props.getDataDir()).toAbsolutePath().normalize();
        Path raw = Paths.get(storagePath);
        Path file = (raw.isAbsolute() ? raw : root.resolve(raw)).normalize();
        if (!file.startsWith(root)) {
            throw ApiException.badRequest("非法资源包路径");
        }
        return file;
    }

    public Map<String, Object> delete(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.PACKAGE_MANAGE);
        Map<String, Object> p = requirePackage(id);
        long refs = activeUpgradeRefs(id);
        if (refs > 0) {
            audit.failure("package.delete", "RESOURCE_PACKAGE", id, Map.of("reason", "PACKAGE_IN_USE",
                "activeUpgradeRefs", refs));
            throw ApiException.conflict("PACKAGE_IN_USE",
                "资源包仍被 " + refs + " 条未归档的 Agent 升级记录引用，不能删除");
        }
        ops.deletePackage(id);
        try {
            Files.deleteIfExists(resolveStored(String.valueOf(p.get("storagePath"))));
        } catch (IOException e) {
            log.warn("package file delete failed id={}: {}", id, e.getMessage());
        }
        audit.success("package.delete", "RESOURCE_PACKAGE", id, Map.of("name", String.valueOf(p.get("name"))));
        return Map.of("deleted", true, "id", id);
    }
}