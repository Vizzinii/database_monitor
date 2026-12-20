package com.southgrid.demx.agent;

import java.util.List;

/**
 * W4.4 OS 适配层：主机指标采集统一接口（指标名/单位/OK-ERROR-NO_DATA 语义与指标字典一致，不按 OS 分叉业务）。
 * <p>Linux → {@link HostCollector}（/proc）；Windows → {@link WindowsHostCollector}（OSHI）。
 * 由 AgentMain 构造时按 {@link HostFacts#isWindows()} 选择一处。</p>
 */
public interface HostMetricsCollector {
    List<AgentSample> collect(long hostId) throws Exception;
}
