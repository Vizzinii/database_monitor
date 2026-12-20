package com.southgrid.demx.agent;

import java.util.List;
import java.util.Set;

/**
 * W4.4 OS 适配层：受管进程采集统一接口。Linux → {@link ProcessCollector}（/proc）；Windows → {@link WindowsProcessCollector}（OSHI）。
 * 匹配语义（NAME/COMMAND/PID + argsFilter）、PROCESS 指标名与 OK/NO_DATA/ERROR 语义保持一致。
 */
public interface ProcessMetricsCollector {
    List<AgentSample> collect(long processId, String matchType, String matchValue, String argsFilter, long hostId)
        throws Exception;

    void retain(Set<Long> validIds);
}
