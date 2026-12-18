package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.NetworkRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 复审二轮：修改主机内网 IP 时，只拦截“启用中且连接地址正是旧 inner IP”的数据库实例；
 * 指向其他远程地址的实例、已禁用实例不拦截；无论如何都不自动改写 DB_INSTANCE.host。
 */
class PlatformServiceHostNetworkTest {
    private static final long HOST_ID = 1001L;
    private static final String OLD_IP = "192.168.17.129";
    private AgentStore agents;
    private ConfigStore configs;
    private PlatformService service;
    private LocalDateTime now;

    @BeforeEach
    void setUp() {
        agents = mock(AgentStore.class);
        configs = mock(ConfigStore.class);
        DemxProperties p = new DemxProperties();
        now = LocalDateTime.now();
        PlatformTransactionManager tm = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) { }
            @Override public void rollback(TransactionStatus status) { }
        };
        service = new PlatformService(agents, configs, mock(IngestStore.class), mock(ProbeStore.class),
            mock(CryptoService.class), new TimeService(p), mock(AlertEngine.class), tm);
        Host host = new Host(HOST_ID, "agent-1", "kylin10", "Linux", "Kylin", "amd64", 2, 2908L, 36794L, "ONLINE",
            OLD_IP, OLD_IP, OLD_IP, now, now, now, now, now);
        when(agents.findHostById(HOST_ID)).thenReturn(host);
    }

    private DbInstance db(long id, String host, boolean enabled) {
        return new DbInstance(id, HOST_ID, "db" + id, "DM8", host, 5238, "EXAMDB", null, "DB", "agent", enabled,
            "ONLINE", "DM8", null, null, now, null, now, now, now);
    }

    @Test
    void enabledInstanceOnOldInnerIpBlocksInnerIpChangeWithoutRewritingIt() {
        when(configs.listDbsByHost(HOST_ID)).thenReturn(List.of(db(1, OLD_IP, true)));
        ApiException e = assertThrows(ApiException.class,
            () -> service.updateHostNetwork(HOST_ID, new NetworkRequest("10.255.255.1", null, null)));
        assertEquals("HOST_IN_USE_BY_DB", e.code());
        assertEquals(409, e.status().value());
        verify(agents, never()).updateHostNetwork(anyLong(), anyString(), anyString(), anyString(), any());
        verify(agents, never()).updateHostsForDbInstances(anyLong(), anyString(), any());
        verify(configs, never()).bumpConfigVersion(any());
    }

    @Test
    void disabledInstancesAndInstancesOnOtherAddressesDoNotBlock() {
        DbInstance enabledOther = db(2, "10.9.9.9", true);
        DbInstance disabledOld = db(3, OLD_IP, false);
        when(configs.listDbsByHost(HOST_ID)).thenReturn(List.of(enabledOther, disabledOld));
        service.updateHostNetwork(HOST_ID, new NetworkRequest("10.255.255.1", null, null));
        verify(agents).updateHostNetwork(eq(HOST_ID), eq("10.255.255.1"), eq("10.255.255.1"), anyString(), any());
        verify(configs).bumpConfigVersion(any());
        // 不再静默改写 DB 实例连接地址（无论主机上还有无启用实例）
        verify(agents, never()).updateHostsForDbInstances(anyLong(), anyString(), any());
        verify(configs, never()).updateDb(any());
    }

    @Test
    void outerIpOnlyChangeNeverBlocked() {
        when(configs.listDbsByHost(HOST_ID)).thenReturn(List.of(db(1, OLD_IP, true)));
        service.updateHostNetwork(HOST_ID, new NetworkRequest(OLD_IP, "10.255.255.2", null));
        verify(agents).updateHostNetwork(eq(HOST_ID), eq(OLD_IP), eq("10.255.255.2"), anyString(), any());
    }
}
