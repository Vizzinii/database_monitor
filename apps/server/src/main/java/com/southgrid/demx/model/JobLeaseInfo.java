package com.southgrid.demx.model;

import java.time.LocalDateTime;

/** JOB_LEASE 一行（命名租约，供后台任务互斥/续跑）。 */
public record JobLeaseInfo(String jobName, String owner, LocalDateTime leaseUntil, LocalDateTime updatedAt) {
}
