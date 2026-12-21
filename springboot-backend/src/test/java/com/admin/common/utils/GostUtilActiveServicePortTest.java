package com.admin.common.utils;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.admin.common.dto.GostDto;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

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

    @Test
    void confirmsMixedDeleteByRetryingEachServiceName() {
        JSONArray requestedServices = new JSONArray();
        requestedServices.add("missing_tcp");
        requestedServices.add("existing_udp");

        try (MockedStatic<WebSocketServer> webSocket = mockStatic(WebSocketServer.class)) {
            webSocket.when(() -> WebSocketServer.send_msg(eq(41L), any(), eq("DeleteService")))
                    .thenAnswer(invocation -> {
                        JSONObject request = invocation.getArgument(1);
                        JSONArray services = request.getJSONArray("services");
                        if (services.size() > 1 || "missing_tcp".equals(services.getString(0))) {
                            return response(1, "service missing_tcp not found");
                        }
                        return response(0, "OK");
                    });

            assertTrue(GostUtil.deleteServicesAndVerify(41L, requestedServices));
        }
    }

    @Test
    void doesNotConfirmCleanupWhenNodeResponseTimedOut() {
        JSONArray requestedServices = new JSONArray();
        requestedServices.add("forward_tcp");
        requestedServices.add("forward_udp");

        try (MockedStatic<WebSocketServer> webSocket = mockStatic(WebSocketServer.class)) {
            webSocket.when(() -> WebSocketServer.send_msg(eq(41L), any(), eq("DeleteService")))
                    .thenReturn(response(2, "等待响应超时"));

            assertFalse(GostUtil.deleteServicesAndVerify(41L, requestedServices));
        }
    }

    private static GostDto response(int code, String message) {
        GostDto response = new GostDto();
        response.setCode(code);
        response.setMsg(message);
        return response;
    }

    private static JSONObject service(String name, String address) {
        JSONObject service = new JSONObject();
        service.put("name", name);
        service.put("addr", address);
        return service;
    }
}
