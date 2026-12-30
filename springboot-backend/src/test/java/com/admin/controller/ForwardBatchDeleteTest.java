package com.admin.controller;

import com.admin.common.utils.GostUtil;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.User;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class ForwardBatchDeleteTest {
    @TempDir static Path tempDir;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void fixtureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("batch.db"));
        registry.add("jwt-secret", UUID.randomUUID()::toString);
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM forward_port");
        jdbc.update("DELETE FROM forward");
        jdbc.update("DELETE FROM chain_tunnel");
        jdbc.update("DELETE FROM tunnel");
        jdbc.update("DELETE FROM user_tunnel");
        jdbc.update("DELETE FROM user");
        jdbc.update("""
                INSERT INTO user (id, user, pwd, role_id, exp_time, flow, flow_reset_time, num, created_time, status)
                VALUES (21, 'owner', '', 1, ?, 10, 0, 3, 0, 1)
                """, Long.MAX_VALUE);
        jdbc.update("""
                INSERT INTO user_tunnel (id, user_id, tunnel_id, num, flow, flow_reset_time, exp_time, status)
                VALUES (31, 21, 41, 2, 10, 0, ?, 1), (32, 22, 41, 2, 10, 0, ?, 1)
                """, Long.MAX_VALUE, Long.MAX_VALUE);
        jdbc.update("""
                INSERT INTO tunnel (id, name, type, flow, created_time, updated_time, status)
                VALUES (41, 'one', 1, 1, 0, 0, 1), (42, 'two', 1, 1, 0, 0, 1)
                """);
        jdbc.update("INSERT INTO chain_tunnel (tunnel_id, chain_type, node_id) VALUES (41, 1, 51), (42, 1, 52)");
        jdbc.update("""
                INSERT INTO forward (id, user_id, user_name, name, tunnel_id, remote_addr, created_time, updated_time, status)
                VALUES (1, 21, 'owner', 'a', 41, 'localhost:1', 0, 0, 1),
                       (2, 21, 'owner', 'b', 41, 'localhost:2', 0, 0, 0),
                       (3, 22, 'other', 'c', 41, 'localhost:3', 0, 0, 1),
                       (4, 21, 'owner', 'd', 42, 'localhost:4', 0, 0, 1)
                """);
        jdbc.update("INSERT INTO forward_port (forward_id, node_id, port) VALUES (1,51,1), (2,51,2), (3,51,3), (4,52,4)");
    }

    private JSONObject delete(int role, List<Long> ids) throws Exception {
        User user = new User();
        user.setId(role == 0 ? 20L : 21L);
        user.setUser(role == 0 ? "admin" : "owner");
        user.setRoleId(role);
        String body = mvc.perform(post("/api/v1/forward/batch-delete")
                        .header("Authorization", JwtUtil.generateToken(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSONObject.toJSONString(Map.of("ids", ids))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JSONObject.parseObject(body);
    }

    private void assertRemaining(Long... ids) {
        assertEquals(List.of(ids), jdbc.queryForList("SELECT id FROM forward ORDER BY id", Long.class));
        assertEquals(List.of(ids), jdbc.queryForList("SELECT forward_id FROM forward_port ORDER BY forward_id", Long.class));
    }

    @Test
    void fullQuotaOwnerCanDeleteOnlyTheirAuthorizedForwards() throws Exception {
        try (var gost = mockStatic(GostUtil.class)) {
            gost.when(() -> GostUtil.deleteServicesAndVerify(eq(51L), any())).thenReturn(true);
            JSONArray results = delete(1, List.of(2L, 1L, 2L, 3L, 4L, 5L)).getJSONArray("data");
            assertEquals(5, results.size());
            assertEquals(2, results.getJSONObject(0).getIntValue("id"));
            for (int i = 0; i < results.size(); i++) {
                assertEquals(i < 2, results.getJSONObject(i).getBooleanValue("success"));
            }
            gost.verify(() -> GostUtil.deleteServicesAndVerify(51L,
                    JSONArray.of("1_21_31_tcp", "1_21_31_udp", "2_21_31_tcp", "2_21_31_udp")));
            gost.verifyNoMoreInteractions();
            assertRemaining(3L, 4L);
        }
    }

    @Test
    void adminUsesEachOwnersServiceNameAndRetainsUnconfirmedPorts() throws Exception {
        try (var gost = mockStatic(GostUtil.class)) {
            gost.when(() -> GostUtil.deleteServicesAndVerify(eq(51L), any())).thenReturn(true);
            JSONArray results = delete(0, List.of(3L, 4L, 1L)).getJSONArray("data");
            assertTrue(results.getJSONObject(0).getBooleanValue("success"));
            assertFalse(results.getJSONObject(1).getBooleanValue("success"));
            assertTrue(results.getJSONObject(2).getBooleanValue("success"));
            gost.verify(() -> GostUtil.deleteServicesAndVerify(51L, JSONArray.of("3_22_32_tcp", "3_22_32_udp")));
            gost.verify(() -> GostUtil.deleteServicesAndVerify(52L, JSONArray.of("4_21_0_tcp", "4_21_0_udp")));
            assertRemaining(2L, 4L);
        }
    }

    @Test
    void recordFailureRollsBackPortRemoval() throws Exception {
        jdbc.execute("CREATE TRIGGER fail_delete BEFORE DELETE ON forward BEGIN SELECT RAISE(ABORT, 'fixture'); END");
        try (var gost = mockStatic(GostUtil.class)) {
            gost.when(() -> GostUtil.deleteServicesAndVerify(eq(51L), any())).thenReturn(true);
            JSONArray results = delete(1, List.of(1L, 2L)).getJSONArray("data");
            assertFalse(results.getJSONObject(0).getBooleanValue("success"));
            assertRemaining(1L, 2L, 3L, 4L);
        } finally {
            jdbc.execute("DROP TRIGGER fail_delete");
        }
    }

    @Test
    void rejectsInvalidBatchesBeforeIssuingCommands() throws Exception {
        try (var gost = mockStatic(GostUtil.class)) {
            assertNotEquals(0, delete(0, List.of()).getIntValue("code"));
            assertNotEquals(0, delete(0, List.of(1L, 0L)).getIntValue("code"));
            assertNotEquals(0, delete(0, LongStream.rangeClosed(1, 101).boxed().toList()).getIntValue("code"));
            gost.verifyNoInteractions();
            assertRemaining(1L, 2L, 3L, 4L);
        }
    }
}
