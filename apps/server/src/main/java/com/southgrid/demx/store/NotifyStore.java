package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** W2.3 通知渠道 / 配置渠道关联 / 通知 outbox+历史（V011）。 */
@Repository
public class NotifyStore {
    public record ChannelRow(long id, String name, String type, String configEnc, boolean enabled,
                             Long createdBy, String createdByName, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record RecordRow(long id, Long eventId, long channelId, String transition, String status, int attempts,
                            LocalDateTime nextAttemptAt, String lastError, LocalDateTime createdAt,
                            LocalDateTime sentAt, Long durationMs, String dedupKey, String payloadJson) {
    }

    private static final String CH_COLS = "ID, NAME, TYPE, CONFIG_ENC, ENABLED, CREATED_BY, CREATED_BY_NAME, "
        + "CREATED_AT, UPDATED_AT";
    private static final String REC_COLS = "ID, EVENT_ID, CHANNEL_ID, TRANSITION, STATUS, ATTEMPTS, NEXT_ATTEMPT_AT, "
        + "LAST_ERROR, CREATED_AT, SENT_AT, DURATION_MS, DEDUP_KEY, PAYLOAD_JSON";
    private final JdbcTemplate jdbc;

    public NotifyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    private static ChannelRow mapChannel(ResultSet rs, int i) throws SQLException {
        return new ChannelRow(rs.getLong("ID"), rs.getString("NAME"), rs.getString("TYPE"),
            rs.getString("CONFIG_ENC"), Rows.bool(rs, "ENABLED"), Rows.longObj(rs, "CREATED_BY"),
            rs.getString("CREATED_BY_NAME"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    private static RecordRow mapRecord(ResultSet rs, int i) throws SQLException {
        return new RecordRow(rs.getLong("ID"), Rows.longObj(rs, "EVENT_ID"), rs.getLong("CHANNEL_ID"),
            rs.getString("TRANSITION"), rs.getString("STATUS"), rs.getInt("ATTEMPTS"),
            Rows.ldt(rs, "NEXT_ATTEMPT_AT"), rs.getString("LAST_ERROR"), Rows.ldt(rs, "CREATED_AT"),
            Rows.ldt(rs, "SENT_AT"), Rows.longObj(rs, "DURATION_MS"), rs.getString("DEDUP_KEY"),
            rs.getString("PAYLOAD_JSON"));
    }

    public List<ChannelRow> listChannels() {
        return jdbc.query("SELECT " + CH_COLS + " FROM NOTIFY_CHANNEL WHERE DELETED_AT IS NULL ORDER BY ID",
            NotifyStore::mapChannel);
    }

    public ChannelRow findChannel(long id) {
        List<ChannelRow> list = jdbc.query("SELECT " + CH_COLS
            + " FROM NOTIFY_CHANNEL WHERE ID=? AND DELETED_AT IS NULL", NotifyStore::mapChannel, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public ChannelRow findChannelByName(String name) {
        List<ChannelRow> list = jdbc.query("SELECT " + CH_COLS
            + " FROM NOTIFY_CHANNEL WHERE NAME=? AND DELETED_AT IS NULL", NotifyStore::mapChannel, name);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertChannel(long id, String name, String type, String configEnc, boolean enabled,
                              Long createdBy, String createdByName, LocalDateTime now) {
        jdbc.update("INSERT INTO NOTIFY_CHANNEL (ID, NAME, TYPE, CONFIG_ENC, ENABLED, CREATED_BY, "
                + "CREATED_BY_NAME, CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?)",
            id, name, type, configEnc, enabled ? 1 : 0, createdBy, createdByName, Rows.ts(now), Rows.ts(now));
    }

    public int updateChannel(long id, String name, String type, String configEnc, boolean enabled,
                             LocalDateTime now) {
        return jdbc.update("UPDATE NOTIFY_CHANNEL SET NAME=?, TYPE=?, CONFIG_ENC=?, ENABLED=?, UPDATED_AT=? "
            + "WHERE ID=? AND DELETED_AT IS NULL", name, type, configEnc, enabled ? 1 : 0, Rows.ts(now), id);
    }

    public int deleteChannel(long id, LocalDateTime now) {
        jdbc.update("DELETE FROM ALERT_CONFIG_CHANNEL WHERE CHANNEL_ID=?", id);
        return jdbc.update("UPDATE NOTIFY_CHANNEL SET DELETED_AT=?, ENABLED=0, UPDATED_AT=? "
            + "WHERE ID=? AND DELETED_AT IS NULL", Rows.ts(now), Rows.ts(now), id);
    }

    public List<Long> channelIdsForConfig(long configId) {
        return jdbc.queryForList("SELECT CHANNEL_ID FROM ALERT_CONFIG_CHANNEL WHERE CONFIG_ID=? ORDER BY CHANNEL_ID",
            Long.class, configId);
    }

    public void replaceConfigChannels(long configId, Collection<Long> channelIds, LocalDateTime now) {
        jdbc.update("DELETE FROM ALERT_CONFIG_CHANNEL WHERE CONFIG_ID=?", configId);
        if (channelIds == null) {
            return;
        }
        for (Long cid : channelIds) {
            jdbc.update("INSERT INTO ALERT_CONFIG_CHANNEL (ID, CONFIG_ID, CHANNEL_ID, CREATED_AT) VALUES (?,?,?,?)",
                nextId(), configId, cid, Rows.ts(now));
        }
    }

    public List<ChannelRow> enabledChannelsForConfig(long configId) {
        return jdbc.query("SELECT C.ID, C.NAME, C.TYPE, C.CONFIG_ENC, C.ENABLED, C.CREATED_BY, C.CREATED_BY_NAME, "
                + "C.CREATED_AT, C.UPDATED_AT FROM NOTIFY_CHANNEL C JOIN ALERT_CONFIG_CHANNEL AC "
                + "ON AC.CHANNEL_ID=C.ID WHERE AC.CONFIG_ID=? AND C.ENABLED=1 AND C.DELETED_AT IS NULL ORDER BY C.ID",
            NotifyStore::mapChannel, configId);
    }

    public boolean existsDedup(String dedupKey) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM NOTIFY_RECORD WHERE DEDUP_KEY=?", Long.class, dedupKey);
        return n != null && n > 0;
    }

    public void insertRecord(long id, Long eventId, long channelId, String transition, String status, int attempts,
                             LocalDateTime nextAttemptAt, String lastError, LocalDateTime createdAt,
                             LocalDateTime sentAt, Long durationMs, String dedupKey, String payloadJson) {
        jdbc.update("INSERT INTO NOTIFY_RECORD (" + REC_COLS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            id, eventId, channelId, transition, status, attempts, Rows.ts(nextAttemptAt), lastError,
            Rows.ts(createdAt), Rows.ts(sentAt), durationMs, dedupKey, payloadJson);
    }

    public RecordRow findRecord(long id) {
        List<RecordRow> list = jdbc.query("SELECT " + REC_COLS + " FROM NOTIFY_RECORD WHERE ID=?",
            NotifyStore::mapRecord, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<RecordRow> listRecords(String status, Long channelId, Long eventId, int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT " + REC_COLS + " FROM NOTIFY_RECORD WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append(" AND STATUS=?");
            args.add(status.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (channelId != null) {
            sql.append(" AND CHANNEL_ID=?");
            args.add(channelId);
        }
        if (eventId != null) {
            sql.append(" AND EVENT_ID=?");
            args.add(eventId);
        }
        sql.append(" ORDER BY ID DESC) T WHERE ROWNUM <= ").append(n);
        return jdbc.query(sql.toString(), NotifyStore::mapRecord, args.toArray());
    }

    public List<Long> dueRecordIds(LocalDateTime now, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        return jdbc.queryForList("SELECT ID FROM (SELECT ID FROM NOTIFY_RECORD WHERE STATUS IN ('PENDING','SENDING') "
            + "AND NEXT_ATTEMPT_AT <= ? ORDER BY NEXT_ATTEMPT_AT, ID) T WHERE ROWNUM <= " + n, Long.class,
            Rows.ts(now));
    }

    /** 原子领取：PENDING 立即领取；SENDING 仅当租约到期（NEXT_ATTEMPT_AT 到）才可重领。 */
    public int claimRecord(long id, LocalDateTime now, LocalDateTime leaseUntil) {
        return jdbc.update("UPDATE NOTIFY_RECORD SET STATUS='SENDING', ATTEMPTS=ATTEMPTS+1, NEXT_ATTEMPT_AT=? "
                + "WHERE ID=? AND STATUS IN ('PENDING','SENDING') AND NEXT_ATTEMPT_AT <= ?",
            Rows.ts(leaseUntil), id, Rows.ts(now));
    }

    public void markSent(long id, LocalDateTime now, long durationMs) {
        // R3.1：只允许把当前仍由本派发者持有的 SENDING 记录标记为 SENT，避免迟到结果覆写已被重置的记录。
        jdbc.update("UPDATE NOTIFY_RECORD SET STATUS='SENT', SENT_AT=?, DURATION_MS=?, LAST_ERROR=NULL, "
            + "NEXT_ATTEMPT_AT=? WHERE ID=? AND STATUS='SENDING'", Rows.ts(now), durationMs, Rows.ts(now), id);
    }

    public void markRetry(long id, String status, LocalDateTime nextAt, String error) {
        // R3.1：WHERE 加 AND STATUS='SENDING'：并发/迟到写入不能覆盖已被重置或已终结的记录。
        jdbc.update("UPDATE NOTIFY_RECORD SET STATUS=?, NEXT_ATTEMPT_AT=?, LAST_ERROR=? WHERE ID=? AND STATUS='SENDING'",
            status, Rows.ts(nextAt), error == null ? null : (error.length() > 2000 ? error.substring(0, 2000) : error),
            id);
    }

    /**
     * R3.1：租约到期的 SENDING 记录若 ATTEMPTS 已 >= maxAttempts，直接收割为 FAILED（不再 claim 使 attempts+1 重发）。
     * 条件更新保证与并发派发者/人工重试不会互相覆写。返回受影响行数（1=已收割）。
     */
    public int failExpiredSending(long id, LocalDateTime now, int maxAttempts, String error) {
        return jdbc.update("UPDATE NOTIFY_RECORD SET STATUS='FAILED', NEXT_ATTEMPT_AT=?, LAST_ERROR=? "
                + "WHERE ID=? AND STATUS='SENDING' AND ATTEMPTS >= ?",
            Rows.ts(now), error == null ? null : (error.length() > 2000 ? error.substring(0, 2000) : error),
            id, maxAttempts);
    }

    public int resetForRetry(long id, LocalDateTime now) {
        // R3.1：只允许手工重试 FAILED 记录（SENDING 在途禁止重置，避免并发重复发送）。
        return jdbc.update("UPDATE NOTIFY_RECORD SET STATUS='PENDING', ATTEMPTS=0, NEXT_ATTEMPT_AT=?, "
            + "LAST_ERROR=NULL, SENT_AT=NULL WHERE ID=? AND STATUS='FAILED'",
            Rows.ts(now), id);
    }

    /** W2.1 静默语义：静默仅抑制通知入队，事件仍按正常状态机生成/更新。 */
    public boolean isSilenced(String resourceType, long resourceId, Long configId, LocalDateTime now) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM ALERT_SILENCE WHERE CANCELLED_AT IS NULL "
            + "AND START_AT <= ? AND END_AT > ? AND (SCOPE_TYPE='GLOBAL' "
            + "OR (SCOPE_TYPE='CONFIG' AND SCOPE_ID=?) "
            + "OR (SCOPE_TYPE='RESOURCE' AND RESOURCE_TYPE=? AND SCOPE_ID=?))", Long.class,
            Rows.ts(now), Rows.ts(now), configId, resourceType, resourceId);
        return n != null && n > 0;
    }
}
