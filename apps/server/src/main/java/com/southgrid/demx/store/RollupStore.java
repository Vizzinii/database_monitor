package com.southgrid.demx.store;

import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import com.southgrid.demx.model.RollupDtos.RollupWatermark;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * W1.3 汇总/查询/保留期持久化（METRIC_ROLLUP / METRIC_ROLLUP_WATERMARK，读写 METRIC_SAMPLE）。
 *
 * <p>DM8 语法保守：不使用 MERGE / CTE / 分区 / IF NOT EXISTS。upsert 采用
 * “条件 UPDATE → 0 行则 INSERT → 主键冲突（Spring 译为 DataIntegrityViolationException）再 UPDATE”；
 * 查询/清理用已验证的 {@code SELECT * FROM (...) WHERE ROWNUM <= n} 形式。</p>
 */
@Repository
public class RollupStore {
    private static final String ROLLUP_COLS = "RESOURCE_TYPE, RESOURCE_ID, METRIC, GRANULARITY, BUCKET_START, "
        + "AVG_VALUE, MIN_VALUE, MAX_VALUE, LAST_VALUE, LAST_TEXT, OK_COUNT, ERROR_COUNT, NO_DATA_COUNT, "
        + "SAMPLE_COUNT, UPDATED_AT";
    private static final String RAW_COLS = "RESOURCE_TYPE, RESOURCE_ID, METRIC, ID, COLLECTED_AT, VALUE, VALUE_TEXT, STATUS";
    private static final String WM_COLS = "GRANULARITY, WATERMARK, DIRTY_FROM, DIRTY_TO, LAST_RUN_AT, UPDATED_AT, DIRTY_VERSION";

    private static final String UPDATE_ROLLUP = "UPDATE METRIC_ROLLUP SET AVG_VALUE=?, MIN_VALUE=?, MAX_VALUE=?, "
        + "LAST_VALUE=?, LAST_TEXT=?, OK_COUNT=?, ERROR_COUNT=?, NO_DATA_COUNT=?, SAMPLE_COUNT=?, UPDATED_AT=? "
        + "WHERE RESOURCE_TYPE=? AND RESOURCE_ID=? AND METRIC=? AND GRANULARITY=? AND BUCKET_START=?";
    private static final String INSERT_ROLLUP = "INSERT INTO METRIC_ROLLUP (" + ROLLUP_COLS + ") "
        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;

    public RollupStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------ mapping

    public static RawSampleRow mapRaw(ResultSet rs, int rowNum) throws SQLException {
        return new RawSampleRow(rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"), rs.getString("METRIC"),
            rs.getLong("ID"), Rows.ldt(rs, "COLLECTED_AT"), Rows.doubleObj(rs, "VALUE"), rs.getString("VALUE_TEXT"),
            rs.getString("STATUS"));
    }

    private static RollupRow mapRollup(ResultSet rs, int rowNum) throws SQLException {
        return new RollupRow(rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"), rs.getString("METRIC"),
            rs.getString("GRANULARITY"), Rows.ldt(rs, "BUCKET_START"), Rows.doubleObj(rs, "AVG_VALUE"),
            Rows.doubleObj(rs, "MIN_VALUE"), Rows.doubleObj(rs, "MAX_VALUE"), Rows.doubleObj(rs, "LAST_VALUE"),
            rs.getString("LAST_TEXT"), rs.getInt("SAMPLE_COUNT"), rs.getInt("OK_COUNT"), rs.getInt("ERROR_COUNT"),
            rs.getInt("NO_DATA_COUNT"));
    }

    private static RollupWatermark mapWatermark(ResultSet rs, int rowNum) throws SQLException {
        Long dv = null;
        try {
            dv = Rows.longObj(rs, "DIRTY_VERSION");
        } catch (SQLException ignored) {
            // 兼容没有 DIRTY_VERSION 的旧测试结果集（V021 前）
        }
        return new RollupWatermark(rs.getString("GRANULARITY"), Rows.ldt(rs, "WATERMARK"),
            Rows.ldt(rs, "DIRTY_FROM"), Rows.ldt(rs, "DIRTY_TO"), Rows.ldt(rs, "LAST_RUN_AT"),
            Rows.ldt(rs, "UPDATED_AT"), dv == null ? 0L : dv);
    }

    // ------------------------------------------------------------ rollup inputs

    /** 取 [from, to) 内的全部原始样本（5m 汇总输入），按资源/指标/采集时间排序。 */
    public List<RawSampleRow> rawSamples(LocalDateTime from, LocalDateTime to) {
        return jdbc.query("SELECT " + RAW_COLS + " FROM METRIC_SAMPLE WHERE COLLECTED_AT >= ? AND COLLECTED_AT < ? "
                + "ORDER BY RESOURCE_TYPE, RESOURCE_ID, METRIC, COLLECTED_AT, ID",
            RollupStore::mapRaw, Rows.ts(from), Rows.ts(to));
    }

    /** 取 [from, to) 内某一下层粒度的全部汇总行（1h←5m；12h←1h），按资源/指标/桶起点排序。 */
    public List<RollupRow> rollupInputs(String sourceGranularity, LocalDateTime from, LocalDateTime to) {
        return jdbc.query("SELECT " + ROLLUP_COLS + " FROM METRIC_ROLLUP WHERE GRANULARITY=? "
                + "AND BUCKET_START >= ? AND BUCKET_START < ? "
                + "ORDER BY RESOURCE_TYPE, RESOURCE_ID, METRIC, BUCKET_START",
            RollupStore::mapRollup, sourceGranularity, Rows.ts(from), Rows.ts(to));
    }

    // ------------------------------------------------------------ upsert

    private int updateRollup(RollupRow r, LocalDateTime now) {
        return jdbc.update(UPDATE_ROLLUP, r.avg(), r.min(), r.max(), r.last(), r.lastText(), r.okCount(),
            r.errorCount(), r.noDataCount(), r.sampleCount(), Rows.ts(now), r.resourceType(), r.resourceId(),
            r.metric(), r.granularity(), Rows.ts(r.bucketStart()));
    }

    private void insertRollup(RollupRow r, LocalDateTime now) {
        jdbc.update(INSERT_ROLLUP, r.resourceType(), r.resourceId(), r.metric(), r.granularity(),
            Rows.ts(r.bucketStart()), r.avg(), r.min(), r.max(), r.last(), r.lastText(), r.okCount(), r.errorCount(),
            r.noDataCount(), r.sampleCount(), Rows.ts(now));
    }

    /**
     * 幂等 upsert：同一 (RESOURCE_TYPE, RESOURCE_ID, METRIC, GRANULARITY, BUCKET_START) 行重复写入只更新、不重复插入。
     * 并发执行时若 INSERT 撞主键，重试一次 UPDATE（对方已插入，本行值以本次重算为准）。
     */
    public void upsertAll(List<RollupRow> rows, LocalDateTime now) {
        for (RollupRow r : rows) {
            if (updateRollup(r, now) > 0) {
                continue;
            }
            try {
                insertRollup(r, now);
            } catch (DataAccessException race) {
                // 主键冲突（或其方言等价异常）→ 对方已插入，改为 UPDATE；若不是冲突（仍无行）则把原异常抛回。
                if (updateRollup(r, now) == 0) {
                    throw race;
                }
            }
        }
    }

    // ------------------------------------------------------------ query

    /** raw 查询：[from, to) 内按 COLLECTED_AT, ID 升序，最多 maxRows 行。 */
    public List<RawSampleRow> queryRaw(String resourceType, long resourceId, String metric, LocalDateTime from,
                                       LocalDateTime to, int maxRows) {
        int n = Math.max(1, maxRows);
        String sql = "SELECT * FROM (SELECT " + RAW_COLS + " FROM METRIC_SAMPLE WHERE RESOURCE_TYPE=? "
            + "AND RESOURCE_ID=? AND METRIC=? AND COLLECTED_AT >= ? AND COLLECTED_AT < ? "
            + "ORDER BY COLLECTED_AT, ID) T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, RollupStore::mapRaw, resourceType, resourceId, metric, Rows.ts(from), Rows.ts(to));
    }

    /** 粒度查询：[from, to) 内按 BUCKET_START 升序，最多 maxRows 行（调用方用 maxRows+1 判越界）。 */
    public List<RollupRow> queryRollups(String resourceType, long resourceId, String metric, String granularity,
                                        LocalDateTime from, LocalDateTime to, int maxRows) {
        int n = Math.max(1, maxRows);
        String sql = "SELECT * FROM (SELECT " + ROLLUP_COLS + " FROM METRIC_ROLLUP WHERE RESOURCE_TYPE=? "
            + "AND RESOURCE_ID=? AND METRIC=? AND GRANULARITY=? AND BUCKET_START >= ? AND BUCKET_START < ? "
            + "ORDER BY BUCKET_START) T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, RollupStore::mapRollup, resourceType, resourceId, metric, granularity,
            Rows.ts(from), Rows.ts(to));
    }

    /** 资源是否存在（HOST / DB 实例），供查询 API 区分 404 与 403。 */
    public boolean resourceExists(String resourceType, long resourceId) {
        Integer count;
        if ("HOST".equals(resourceType)) {
            count = jdbc.queryForObject("SELECT COUNT(*) FROM HOST WHERE ID=?", Integer.class, resourceId);
        } else if ("DB".equals(resourceType)) {
            count = jdbc.queryForObject("SELECT COUNT(*) FROM DB_INSTANCE WHERE ID=?", Integer.class, resourceId);
        } else if ("PROCESS".equals(resourceType)) {
            count = jdbc.queryForObject("SELECT COUNT(*) FROM PROCESS WHERE ID=?", Integer.class, resourceId);
        } else {
            return false;
        }
        return count != null && count > 0;
    }

    // ------------------------------------------------------------ watermark / dirty range

    public RollupWatermark watermark(String granularity) {
        List<RollupWatermark> list = jdbc.query("SELECT " + WM_COLS + " FROM METRIC_ROLLUP_WATERMARK "
            + "WHERE GRANULARITY=?", RollupStore::mapWatermark, granularity);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 保存水位与最近成功时间：只更新 WATERMARK / LAST_RUN_AT / UPDATED_AT，不碰 DIRTY_FROM/DIRTY_TO
     * （避免覆盖并发到达的迟到标记）。行不存在时插入（不带 dirty），主键冲突再 UPDATE。
     */
    public void saveWatermark(String granularity, LocalDateTime watermark, LocalDateTime now) {
        if (updateWatermark(granularity, watermark, now) > 0) {
            return;
        }
        try {
            jdbc.update("INSERT INTO METRIC_ROLLUP_WATERMARK (" + WM_COLS + ") VALUES (?,?,?,?,?,?,0)",
                granularity, Rows.ts(watermark), null, null, Rows.ts(now), Rows.ts(now));
        } catch (DataAccessException race) {
            if (updateWatermark(granularity, watermark, now) == 0) {
                throw race;
            }
        }
    }

    private int updateWatermark(String granularity, LocalDateTime watermark, LocalDateTime now) {
        return jdbc.update("UPDATE METRIC_ROLLUP_WATERMARK SET WATERMARK=?, LAST_RUN_AT=?, UPDATED_AT=? "
            + "WHERE GRANULARITY=?", Rows.ts(watermark), Rows.ts(now), Rows.ts(now), granularity);
    }

    /**
     * 标记迟到脏区间（桶起点，含端点）：DIRTY_FROM 取更早、DIRTY_TO 取更晚；没有行时插入。
     * 一条 UPDATE 内完成，避免读改写竞态；并发 INSERT 冲突时重试 UPDATE。
     */
    public void markDirty(String granularity, LocalDateTime from, LocalDateTime to, LocalDateTime now) {
        int n = dirtyUpdate(granularity, from, to, now);
        if (n > 0) {
            return;
        }
        try {
            jdbc.update("INSERT INTO METRIC_ROLLUP_WATERMARK (" + WM_COLS + ") VALUES (?,?,?,?,?,?,1)",
                granularity, null, Rows.ts(from), Rows.ts(to), null, Rows.ts(now));
        } catch (DataAccessException race) {
            if (dirtyUpdate(granularity, from, to, now) == 0) {
                throw race;
            }
        }
    }

    private int dirtyUpdate(String granularity, LocalDateTime from, LocalDateTime to, LocalDateTime now) {
        return jdbc.update("UPDATE METRIC_ROLLUP_WATERMARK SET "
                + "DIRTY_FROM = CASE WHEN DIRTY_FROM IS NULL OR DIRTY_FROM > ? THEN ? ELSE DIRTY_FROM END, "
                + "DIRTY_TO = CASE WHEN DIRTY_TO IS NULL OR DIRTY_TO < ? THEN ? ELSE DIRTY_TO END, "
                + "DIRTY_VERSION = COALESCE(DIRTY_VERSION, 0) + 1, "
                + "UPDATED_AT = ? WHERE GRANULARITY = ?",
            Rows.ts(from), Rows.ts(from), Rows.ts(to), Rows.ts(to), Rows.ts(now), granularity);
    }

    /**
     * R2.2：只有 DIRTY_VERSION 仍等于重算前读取到的版本时才清空脏标记。
     * 若重算期间同一桶又 markDirty（区间不变但版本递增）或区间被扩大，条件不成立，脏标记保留给下一轮 → 消除 ABA。
     */
    public boolean clearDirtyIfVersion(String granularity, LocalDateTime now, long expectedVersion) {
        return jdbc.update("UPDATE METRIC_ROLLUP_WATERMARK SET DIRTY_FROM=NULL, DIRTY_TO=NULL, UPDATED_AT=? "
                + "WHERE GRANULARITY=? AND DIRTY_VERSION=?",
            Rows.ts(now), granularity, expectedVersion) > 0;
    }

    /**
     * 脏区间按 chunk 推进 DIRTY_FROM：仅当 DIRTY_VERSION 与 [from,to] 仍是读取时的值时成功。
     * 未跑完整段不提前清脏（DIRTY_TO 保留），下一轮从推进后的 DIRTY_FROM 继续。
     */
    public boolean advanceDirtyFromIfVersion(String granularity, LocalDateTime from, LocalDateTime to,
                                             LocalDateTime newFrom, LocalDateTime now, long expectedVersion) {
        return jdbc.update("UPDATE METRIC_ROLLUP_WATERMARK SET DIRTY_FROM=?, UPDATED_AT=? "
                + "WHERE GRANULARITY=? AND DIRTY_VERSION=? AND DIRTY_FROM=? AND DIRTY_TO=?",
            Rows.ts(newFrom), Rows.ts(now), granularity, expectedVersion, Rows.ts(from), Rows.ts(to)) > 0;
    }

    /** 最早原始样本采集时间（首轮追平的起点）。无样本返回 null。 */
    public LocalDateTime earliestRawCollectedAt() {
        return querySingleTime("SELECT MIN(COLLECTED_AT) FROM METRIC_SAMPLE");
    }

    /** 某粒度最早的汇总桶起点（上层首轮追平起点）。无数据返回 null。 */
    public LocalDateTime earliestBucket(String granularity) {
        return querySingleTime("SELECT MIN(BUCKET_START) FROM METRIC_ROLLUP WHERE GRANULARITY=?", granularity);
    }

    private LocalDateTime querySingleTime(String sql, Object... args) {
        List<LocalDateTime> list = jdbc.query(sql, (rs, i) -> {
            Timestamp ts = rs.getTimestamp(1);
            return ts == null ? null : ts.toLocalDateTime();
        }, args);
        return list.isEmpty() ? null : list.get(0);
    }

    // ------------------------------------------------------------ retention (small batches, time-based only)

    /**
     * 删除某粒度 BUCKET_START &lt; cutoff 的最多 maxBuckets 个桶（整桶删除，按桶起点逐桶执行）。
     *
     * @return 实际删除的汇总行数
     */
    public int deleteRollupBucketsBefore(String granularity, LocalDateTime cutoff, int maxBuckets) {
        int n = Math.max(1, maxBuckets);
        List<LocalDateTime> buckets = jdbc.query("SELECT BUCKET_START FROM (SELECT DISTINCT BUCKET_START "
                + "FROM METRIC_ROLLUP WHERE GRANULARITY=? AND BUCKET_START < ? ORDER BY BUCKET_START) T "
                + "WHERE ROWNUM <= " + n,
            (rs, i) -> Rows.ldt(rs, "BUCKET_START"), granularity, Rows.ts(cutoff));
        int deleted = 0;
        for (LocalDateTime bucket : buckets) {
            deleted += jdbc.update("DELETE FROM METRIC_ROLLUP WHERE GRANULARITY=? AND BUCKET_START=?",
                granularity, Rows.ts(bucket));
        }
        return deleted;
    }

    /**
     * 删除 COLLECTED_AT &lt; cutoff 的最多 maxRows 条原始样本。
     * R2.2：按 ID 批量（IN (...)，每批 500 个）删除，避免逐条长事务。
     *
     * @return 实际删除行数
     */
    public int deleteRawBefore(LocalDateTime cutoff, int maxRows) {
        int n = Math.max(1, maxRows);
        List<Long> ids = jdbc.query("SELECT ID FROM (SELECT ID FROM METRIC_SAMPLE WHERE COLLECTED_AT < ? "
                + "ORDER BY ID) T WHERE ROWNUM <= " + n,
            (rs, i) -> rs.getLong(1), Rows.ts(cutoff));
        int deleted = 0;
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            deleted += jdbc.update("DELETE FROM METRIC_SAMPLE WHERE ID IN (" + marks + ")", chunk.toArray());
        }
        return deleted;
    }
}
