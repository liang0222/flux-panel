package com.admin.common.utils;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GostUtilActiveServicePortTest {

    @Test
    void readsActivePortsAndCanIgnoreServicesBeingUpdated() {
        JSONObject data = new JSONObject();
        JSONArray services = new JSONArray();
        services.add(service("6_tls", "0.0.0.0:13921"));
        services.add(service("18_2_4_tcp", "[::]:13922"));
        services.add(service("18_2_4_udp", "0.0.0.0:13922"));
        data.put("services", services);

        assertEquals(Set.of(13921), GostUtil.parseActiveServicePorts(data, "18_"));
        assertEquals(Set.of(13921, 13922), GostUtil.parseActiveServicePorts(data, null));
    }

    @Test
    void ignoresAddressesWithoutAValidTcpOrUdpPort() {
        assertNull(GostUtil.parseListenerPort("unix:///run/flux.sock"));
        assertNull(GostUtil.parseListenerPort("0.0.0.0:70000"));
        assertNull(GostUtil.parseListenerPort("0.0.0.0:not-a-port"));
    }

    private static JSONObject service(String name, String address) {
        JSONObject service = new JSONObject();
        service.put("name", name);
        service.put("addr", address);
        return service;
    }
}
