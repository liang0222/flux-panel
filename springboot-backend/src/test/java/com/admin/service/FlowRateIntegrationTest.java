package com.admin.service;

import com.admin.common.utils.JwtUtil;
import com.admin.entity.Node;
import com.admin.entity.User;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 实时速率端到端测试：节点上报 → 内存滑动窗口 → 接口，含管理员/普通用户范围与鉴权。
 */
@SpringBootTest
@AutoConfigureMockMvc
class FlowRateIntegrationTest {

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        String dbFile = Paths.get(System.getProperty("java.io.tmpdir"),
                "flux-rate-test-" + UUID.randomUUID() + ".db").toString();
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + dbFile);
        registry.add("spring.sql.init.mode", () -> "always");
        registry.add("jwt-secret", () -> "fixture-only-rate-jwt-key-4f8dbc1bc96375");
        registry.add("log-dir", () -> Paths.get(System.getProperty("java.io.tmpdir"), "flux-rate-test-logs").toString());
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NodeService nodeService;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("节点上报后实时速率可查，且按用户隔离")
    void uploadThenQueryRealtimeRate() throws Exception {
        Node node = new Node();
        node.setName("实时速率测试节点");
        node.setSecret("rate-test-node-secret");
        node.setServerIp("127.0.0.1");
        node.setPort("8000-8100");
        node.setStatus(1);
        node.setCreatedTime(System.currentTimeMillis());
        node.setUpdatedTime(System.currentTimeMillis());
        nodeService.save(node);
        jdbc.update("INSERT INTO user (id, user, pwd, role_id, exp_time, flow, flow_reset_time, num, created_time, status) "
                + "VALUES (9001, 'rate-owner', 'fixture', 1, 9999999999999, 100, 1, 10, 1, 1)");
        createForward(9101, 9001, node.getId());
        jdbc.update("INSERT INTO user_tunnel (id, user_id, tunnel_id, num, flow, flow_reset_time, exp_time, status) "
                + "VALUES (9001, 9001, 9101, 10, 100, 1, 9999999999999, 1)");

        // 节点上报：入站 1000、出站 200（服务名：转发_用户_用户隧道）
        String firstBatch = "[{\"n\":\"9101_9001_9001_tcp\",\"d\":1000,\"u\":200}]";
        String batchId = UUID.randomUUID().toString();
        upload("rate-test-node-secret", firstBatch, batchId);
        upload("rate-test-node-secret", firstBatch, batchId);

        String adminToken = JwtUtil.generateToken(user(1L, 0));
        String selfToken = JwtUtil.generateToken(user(9001L, 1));
        String otherToken = JwtUtil.generateToken(user(9999L, 1));

        // 普通用户只看自己：120 B/s（(1000+200)/10）
        JSONObject self = callCurrentRate(selfToken);
        assertEquals("self", self.getString("scope"));
        assertEquals(120L, self.getLongValue("totalRate"));
        assertEquals(100L, self.getLongValue("inRate"));
        assertEquals(20L, self.getLongValue("outRate"));
        assertEquals(1, self.getIntValue("activeForwardCount"));
        assertEquals(10, self.getIntValue("windowSeconds"));
        assertNotNull(self.getLong("sampleTime"));
        JSONObject topForward = self.getJSONObject("topForward");
        assertEquals(9101L, topForward.getLongValue("forwardId"));
        assertEquals("测试转发", topForward.getString("forwardName"));
        assertTrue(self.get("topUser") == null);

        // 管理员看全部，至少包含刚才的 120 B/s
        JSONObject all = callCurrentRate(adminToken);
        assertEquals("all", all.getString("scope"));
        assertTrue(all.getLongValue("totalRate") >= 120L);
        assertEquals(1, all.getIntValue("activeUserCount"));
        assertNotNull(all.getJSONObject("topUser"));
        assertEquals(9001, all.getJSONObject("topUser").getIntValue("userId"));

        // 其他用户看不到别人的流量
        JSONObject other = callCurrentRate(otherToken);
        assertEquals(0L, other.getLongValue("totalRate"));
        assertEquals(0, other.getIntValue("activeForwardCount"));
        assertTrue(other.get("topForward") == null);
        assertTrue(other.get("sampleTime") == null);

        // 同一窗口内再次上报，速率累加：(1000+500 + 200+100)/10 = 180 B/s
        upload("rate-test-node-secret", "[{\"n\":\"9101_9001_9001_udp\",\"d\":500,\"u\":100}]");
        JSONObject afterSecond = callCurrentRate(selfToken);
        assertEquals(180L, afterSecond.getLongValue("totalRate"));
        assertEquals(150L, afterSecond.getLongValue("inRate"));
        assertEquals(30L, afterSecond.getLongValue("outRate"));
        assertEquals(1500L, jdbc.queryForObject("SELECT in_flow FROM forward WHERE id = 9101", Long.class));
    }

    @Test
    @DisplayName("管理员自己的转发流量也计入管理员视图（不是只统计普通用户）")
    void adminOwnForwardIsVisibleToAdmin() throws Exception {
        Node node = new Node();
        node.setName("管理员自有转发测试节点");
        node.setSecret("rate-admin-own-secret");
        node.setServerIp("127.0.0.1");
        node.setPort("8200-8300");
        node.setStatus(1);
        node.setCreatedTime(System.currentTimeMillis());
        node.setUpdatedTime(System.currentTimeMillis());
        nodeService.save(node);
        createForward(9401, 1, node.getId());

        // 服务名中的用户ID为管理员（1），模拟管理员自建转发的上报
        upload("rate-admin-own-secret", "[{\"n\":\"9401_1_0\",\"d\":30000,\"u\":10000}]");

        String adminToken = JwtUtil.generateToken(user(1L, 0));
        JSONObject all = callCurrentRate(adminToken);

        assertEquals("all", all.getString("scope"));
        // 管理员视图至少包含自己这条转发的 (30000+10000)/10 = 4000 B/s
        // （统计器是单例，同一窗口内可能有其它用例的数据，因此用 >= 与 Top 断言）
        assertTrue(all.getLongValue("totalRate") >= 4000L);
        assertTrue(all.getIntValue("activeForwardCount") >= 1);
        JSONObject topUser = all.getJSONObject("topUser");
        assertNotNull(topUser);
        assertEquals(1, topUser.getIntValue("userId"));
        assertEquals(4000L, topUser.getLongValue("totalRate"));
        assertEquals(9401L, all.getJSONObject("topForward").getLongValue("forwardId"));
    }

    @Test
    @DisplayName("未登录访问实时速率返回 401")
    void unauthorized() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/flow-rate/current"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject body = JSONObject.parseObject(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(401, body.getIntValue("code"));
    }

    @Test
    @DisplayName("非法节点密钥上报被忽略，不产生速率")
    void invalidSecretIsIgnored() throws Exception {
        mockMvc.perform(post("/flow/upload").header("X-Node-Secret", "not-exists-secret")
                        .contentType(MediaType.APPLICATION_JSON).content("[]"))
                .andExpect(status().isUnauthorized());
        JSONObject data = callCurrentRate(JwtUtil.generateToken(user(9002L, 1)));
        assertEquals(0L, data.getLongValue("totalRate"));
    }

    private void upload(String secret, String body) throws Exception {
        mockMvc.perform(post("/flow/upload")
                        .param("secret", secret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private void upload(String secret, String body, String batchId) throws Exception {
        mockMvc.perform(post("/flow/upload").header("X-Node-Secret", secret).header("X-Flow-Batch-Id", batchId)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    private void createForward(long id, long owner, long nodeId) {
        jdbc.update("INSERT INTO tunnel (id, name, type, flow, created_time, updated_time, status) "
                + "VALUES (?, '测试隧道', 1, 1, 1, 1, 1)", id);
        jdbc.update("INSERT INTO forward (id, user_id, user_name, name, tunnel_id, remote_addr, created_time, updated_time, status) "
                + "VALUES (?, ?, 'test', '测试转发', ?, '127.0.0.1:80', 1, 1, 1)", id, owner, id);
        jdbc.update("INSERT INTO forward_port (forward_id, node_id, port) VALUES (?, ?, 8010)", id, nodeId);
    }

    private JSONObject callCurrentRate(String token) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/flow-rate/current")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject body = JSONObject.parseObject(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(0, body.getIntValue("code"));
        return body.getJSONObject("data");
    }

    private User user(long id, int roleId) {
        User user = new User();
        user.setId(id);
        user.setUser("rate-tester" + id);
        user.setRoleId(roleId);
        user.setStatus(1);
        return user;
    }

}
