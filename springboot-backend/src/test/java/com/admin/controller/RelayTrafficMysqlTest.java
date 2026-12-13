package com.admin.controller;

import com.admin.common.aop.RoleAspect;
import com.admin.common.dto.ForwardDto;
import com.admin.common.dto.InboundUserDto;
import com.admin.common.lang.R;
import com.admin.common.task.SchemaMigration;
import com.admin.common.task.UserNodeNameStore;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.SubNames;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.InboundUser;
import com.admin.mapper.*;
import com.admin.service.RelayTrafficStore;
import com.admin.service.impl.*;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@EnabledIfEnvironmentVariable(named = "RELAY_RATIO_MYSQL_URL",
        matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/relay_ratio_test(?:\\?.*)?")
class RelayTrafficMysqlTest {
    private static final String FIRST_STREAM = "00000000000000000001";
    private static final String RESET_STREAM = "00000000000000000002";
    private static final long EXPIRY = 4_102_444_800_000L;
    private static final long GB = 1L << 30;
    private static final String REPORT = "/flow/upload";
    private static final String RATE = "/api/v1/inbound/relay-traffic-ratio";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static JdbcTemplate jdbc;
    private static SqlSessionTemplate sql;
    private static SchemaMigration migration;
    private static TransactionTemplate transactions;

    private MockMvc mvc;
    private InboundServiceImpl inbound;
    private NodeServiceImpl nodes;
    private WebSocketServer socket;
    private WebSocketSession session;
    private String admin;
    private String customer;

    @BeforeAll
    static void initialize() throws Exception {
        DriverManagerDataSource source = new DriverManagerDataSource(System.getenv("RELAY_RATIO_MYSQL_URL"),
                System.getenv("RELAY_RATIO_MYSQL_USER"), System.getenv("RELAY_RATIO_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(source);
        try (Connection connection = source.getConnection()) {
            assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("5.7."));
            if (number("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()") == 0L) {
                ScriptUtils.executeSqlScript(connection,
                        new EncodedResource(new FileSystemResource("../gost.sql"), StandardCharsets.UTF_8));
            }
        }
        migration = new SchemaMigration();
        ReflectionTestUtils.setField(migration, "dataSource", source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(ForwardMapper.class, UserMapper.class, UserTunnelMapper.class,
                InboundMapper.class, InboundUserMapper.class, InboundLineMapper.class, NodeMapper.class,
                TunnelMapper.class, LandingMapper.class)) {
            config.addMapper(mapper);
        }
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(source);
        sql = new SqlSessionTemplate(factory.getObject());
    }

    @BeforeEach
    void seedBeforeUpgrade() {
        jdbc.execute("DROP TABLE IF EXISTS relay_traffic_ratio, traffic_report_cursor");
        for (String table : List.of("inbound_user", "inbound_line", "inbound", "forward", "user_tunnel",
                "tunnel", "node", "landing")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("DELETE FROM `user` WHERE id <> 1");
        for (int user : List.of(2, 3)) {
            jdbc.update("""
                    INSERT INTO `user` (id,user,pwd,role_id,exp_time,flow,flow_reset_time,num,created_time,status)
                    VALUES (?,?,'test',1,?,100,1,1,1,1)
                    """, user, "relay-fixture-" + user, EXPIRY);
        }
        jdbc.update("UPDATE `user` SET in_flow=1117,out_flow=2250,all_sub_token='aggregate' WHERE id=2");
        for (int node : List.of(21, 22)) {
            jdbc.update("""
                    INSERT INTO node (id,name,secret,server_ip,port_sta,port_end,created_time,status)
                    VALUES (?,?,?,'192.0.2.21',20000,20100,1,1)
                    """, node, "node-" + node, "relay-secret-" + node);
            jdbc.update("""
                    INSERT INTO tunnel (id,name,in_node_id,in_ip,out_node_id,out_ip,type,flow,traffic_ratio,
                    tcp_listen_addr,udp_listen_addr,created_time,updated_time,status)
                    VALUES (?,?,?,'127.0.0.1',?,'127.0.0.1',1,1,1,'0.0.0.0','0.0.0.0',1,1,1)
                    """, node, "inbound-tunnel-node" + node, node, node);
        }
        for (int landing : List.of(7, 8, 9)) {
            jdbc.update("INSERT INTO landing (id,name,type,created_time,outbound_json) VALUES (?,?,'socks5',1,?)",
                    landing, "landing-" + landing, "{\"type\":\"socks\",\"server\":\"192.0.2.9\",\"server_port\":1080}");
        }
        seedProtocol(101, 21, null, "direct", true);
        seedProtocol(102, 21, 7, "relay-a", true);
        seedProtocol(103, 21, 8, "relay-b", true);
        seedProtocol(104, 22, 7, "other-node", true);
        seedProtocol(105, 21, 9, "inherited", true);
        seedProtocol(106, 21, 7, "relay-a", false);
    }

    private void seedProtocol(int id, int node, Integer landing, String token, boolean assigned) {
        jdbc.update("""
                INSERT INTO inbound (id,node_id,landing_id,tag,protocol,listen_port,security,config_json,created_time)
                VALUES (?,?,?,?,'vmess',?,'none',?,1)
                """, id, node, landing, "in-" + id, 40000 + id,
                "{\"type\":\"vmess\",\"tag\":\"in-" + id + "\",\"listen\":\"127.0.0.1\",\"listen_port\":" + (40000 + id) + "}");
        if (!assigned) return;
        jdbc.update("""
                INSERT INTO forward (id,user_id,user_name,name,tunnel_id,in_port,remote_addr,
                    created_time,updated_time,status,in_flow,out_flow,exp_time)
                VALUES (?,2,'relay-fixture-2',?,?,?, ?,1,1,1,?, ?,?)
                """, id, "fixture-" + id, node, 20000 + id - 100, "127.0.0.1:" + (40000 + id),
                id + 120, id + 347, EXPIRY);
        jdbc.update("""
                INSERT INTO inbound_user (inbound_id,user_id,uuid,gost_forward_id,sub_token,created_time)
                VALUES (?,2,'00000000-0000-4000-8000-000000000123',?,?,1)
                """, id, id, token);
        jdbc.update("""
                INSERT INTO inbound_line (user_id,node_id,landing_id,sub_token,flow,exp_time,created_time,updated_time,status)
                VALUES (2,?,?,?,1,?,1,1,1)
                """, node, landing, token, EXPIRY);
    }

    private void upgrade() {
        migration.run(null);
        migration.run(null);
        RelayTrafficStore store = new RelayTrafficStore(jdbc, transactions);
        nodes = mapperService(new NodeServiceImpl(), NodeMapper.class);
        inbound = mapperService(new InboundServiceImpl(), InboundMapper.class);
        UserNodeNameStore names = mock(UserNodeNameStore.class);
        when(names.load(anyLong())).thenReturn(SubNames.UserNames.EMPTY);
        Map.ofEntries(
                Map.entry("inboundUserMapper", mapper(InboundUserMapper.class)),
                Map.entry("inboundLineMapper", mapper(InboundLineMapper.class)),
                Map.entry("forwardMapper", mapper(ForwardMapper.class)),
                Map.entry("nodeMapper", mapper(NodeMapper.class)),
                Map.entry("userMapper", mapper(UserMapper.class)),
                Map.entry("landingMapper", mapper(LandingMapper.class)),
                Map.entry("tunnelMapper", mapper(TunnelMapper.class)),
                Map.entry("nodeNameStore", names)
        ).forEach((field, bean) -> ReflectionTestUtils.setField(inbound, field, bean));
        FlowController flow = new FlowController();
        Map.of("nodeService", nodes,
                "forwardService", mapperService(new ForwardServiceImpl(), ForwardMapper.class),
                "userService", mapperService(new UserServiceImpl(), UserMapper.class),
                "userTunnelService", mapperService(new UserTunnelServiceImpl(), UserTunnelMapper.class),
                "tunnelService", mapperService(new TunnelServiceImpl(), TunnelMapper.class),
                "inboundMapper", mapper(InboundMapper.class), "inboundLineMapper", mapper(InboundLineMapper.class),
                "inboundUserMapper", mapper(InboundUserMapper.class), "relayTraffic", store
        ).forEach((field, bean) -> ReflectionTestUtils.setField(flow, field, bean));
        OpenApiController open = new OpenApiController();
        ReflectionTestUtils.setField(open, "inboundService", inbound);
        AspectJProxyFactory billing = new AspectJProxyFactory(new RelayTrafficController(store));
        billing.addAspect(new RoleAspect());
        mvc = MockMvcBuilders.standaloneSetup(flow, billing.getProxy(), open).build();

        JwtUtil jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secretKey", "relay-ratio-integration-secret");
        jwt.init();
        admin = JwtUtil.generateToken(mapper(UserMapper.class).selectById(1L));
        customer = JwtUtil.generateToken(mapper(UserMapper.class).selectById(2L));
    }

    @AfterEach
    void disconnect() {
        if (socket != null) socket.afterConnectionClosed(session, CloseStatus.NORMAL);
        InboundServiceImpl.clearDirtySingboxNodesForTest();
    }

    @Test
    void existingAndNewAssignmentsAreIsolatedAcrossProtocolTunnelWithProspectiveRates() throws Exception {
        upgrade();
        connectNode();
        Map<String, Object> existingLine = line("relay-a");
        String subA = subscription("relay-a");
        String subB = subscription("relay-b");
        String directSub = subscription("direct");
        String aggregate = subscription("aggregate");
        assertFalse(subA.isBlank());
        assertNotEquals(subA, subB);
        assertEquals(0, countOverrides());
        assertEquals(1117, number("SELECT in_flow FROM `user` WHERE id=2"));
        assertUsage(102, 222, 449);

        assertEquals(403, rateResponse(customer, 21, 7, "2").get("code").asInt());
        assertNotEquals(0, rateResponse(admin, 22, 8, "2").get("code").asInt());
        assertNotEquals(0, rateResponse(admin, 21, 7, "2.01").get("code").asInt());
        long aAt = setRate(21, 7, "2");
        long bAt = setRate(21, 8, "2");
        assertEquals(2, countOverrides());

        // Old node still inherits. The first modern sequence can follow an old panel's acknowledgements.
        assertEquals("ok", upload(21, "{\"n\":\"102_2_0_tcp\",\"d\":10,\"u\":5}"));
        String delayedA = sample(102, 2, "tcp", FIRST_STREAM, 7, aAt - 1, 10, 5);
        assertEquals("ok", upload(21, delayedA));
        assertUsage(102, 242, 459);
        assertEquals("ok", uploadEncrypted(21, sample(102, 2, "tcp", FIRST_STREAM, 8, aAt, 10, 5)));
        assertEquals("ok", upload(21, sample(103, 2, "tcp", FIRST_STREAM, 1, bAt, 10, 5)));
        assertUsage(102, 262, 469);
        assertUsage(103, 243, 460);

        long changed = setRate(21, 7, "3");
        // This delayed interval belongs to the previous 2× rate; retry it after 3× is saved.
        String previousA = sample(102, 2, "tcp", FIRST_STREAM, 9, changed - 1, 10, 5);
        assertEquals("ok", upload(21, previousA));
        assertEquals("ok", upload(21, previousA));
        assertEquals("ok", upload(21, delayedA));
        assertEquals("ok", upload(21, sample(102, 2, "tcp", FIRST_STREAM, 10, changed, 10, 5)));
        // UDP is separate. Reset/recreate starts a fresh stream even though its sequence goes back to 1.
        assertEquals("ok", upload(21, sample(102, 2, "udp", FIRST_STREAM, 1, changed, 10, 5)));
        assertEquals("ok", upload(21, sample(102, 2, "tcp", RESET_STREAM, 1, changed, 1, 1)));
        assertEquals("ok", upload(21, sample(103, 2, "tcp", FIRST_STREAM, 2, changed, 10, 5)));
        assertEquals("ok", upload(21, sample(101, 2, "tcp", FIRST_STREAM, 1, changed, 10, 5)));
        assertEquals("ok", upload(22, sample(104, 2, "tcp", FIRST_STREAM, 1, changed, 10, 5)));
        assertEquals("ok", upload(21, sample(105, 2, "tcp", FIRST_STREAM, 1, changed, 10, 5)));
        assertEquals("ok", upload(22, sample(102, 2, "tcp", FIRST_STREAM, 11, changed, 90, 90)));
        assertEquals("ok", upload(21, sample(102, 3, "tcp", FIRST_STREAM, 11, changed, 90, 90)));
        assertEquals("ok", upload(21, sample(102, 2, "tls", FIRST_STREAM, 11, changed, 90, 90)));
        assertUsage(102, 345, 512);
        assertUsage(103, 263, 470);
        assertUsage(101, 231, 453);
        assertUsage(104, 234, 456);
        assertUsage(105, 235, 457);
        assertEquals(1310, number("SELECT in_flow FROM `user` WHERE id=2"));
        assertEquals(2348, number("SELECT out_flow FROM `user` WHERE id=2"));
        assertEquals(existingLine, line("relay-a"));
        assertEquals(subA, subscription("relay-a"));
        assertEquals(subB, subscription("relay-b"));
        assertEquals(directSub, subscription("direct"));
        assertEquals(aggregate, subscription("aggregate"));
        assertEquals(1, number("SELECT traffic_ratio FROM tunnel WHERE id=21"));

        InboundUserDto request = new InboundUserDto();
        request.setNodeId(21L);
        request.setLandingId(7L);
        request.setUserId(3L);
        request.setRelay(true);
        request.setFlow(2L);
        request.setExpTime(EXPIRY);
        request.setInboundIds(List.of(106L));
        mockNodeForwardCreation();
        R assigned = inbound.assignAllToUser(request);
        assertEquals(0, assigned.getCode(), assigned.getMsg());
        InboundUser grant = mapper(InboundUserMapper.class).selectOne(new QueryWrapper<InboundUser>().eq("user_id", 3));
        long newForward = grant.getGostForwardId();
        assertEquals(21, number("SELECT tunnel_id FROM forward WHERE id=?", newForward));
        assertFalse(subscription(grant.getSubToken()).isBlank());
        assertEquals(EXPIRY, number("SELECT exp_time FROM inbound_line WHERE user_id=3"));
        assertEquals(2, number("SELECT flow FROM inbound_line WHERE user_id=3"));
        assertEquals("ok", upload(21, sample(newForward, 3, "tcp", FIRST_STREAM, 1, changed, 10, 5)));
        assertUsage(newForward, 30, 15);

        long restored = setRate(21, 7, "null");
        assertEquals(1, countOverrides());
        assertEquals("ok", upload(21, sample(102, 2, "tcp", RESET_STREAM, 2, restored, 10, 5)));
        assertUsage(102, 355, 517);
        assertEquals(subA, subscription("relay-a"));
    }

    @Test
    void cursorAndUsageCommitTogetherWhileQuotaExpiryAndLegacyTunnelStillApply() throws Exception {
        upgrade();
        connectNode();
        jdbc.update("UPDATE tunnel SET traffic_ratio=2 WHERE id=21");
        assertEquals("ok", upload(21, sample(105, 2, "tcp", FIRST_STREAM, 1, System.currentTimeMillis(), 3, 2)));
        assertUsage(105, 231, 456);
        jdbc.update("UPDATE tunnel SET traffic_ratio=1 WHERE id=21");
        long changed = setRate(21, 7, "2");

        String quota = sample(102, 2, "tcp", FIRST_STREAM, 1, changed, GB / 2, 5);
        jdbc.update("UPDATE `user` SET in_flow=? WHERE id=2", Long.MAX_VALUE);
        assertThrows(Exception.class, () -> upload(21, quota));
        assertUsage(102, 222, 449);
        assertEquals(0, number("SELECT COUNT(*) FROM traffic_report_cursor WHERE service_name='102_2_0_tcp'"));
        jdbc.update("UPDATE `user` SET in_flow=0 WHERE id=2");

        CountDownLatch simultaneous = new CountDownLatch(1);
        try (var callers = Executors.newFixedThreadPool(2)) {
            var first = callers.submit(() -> { simultaneous.await(); return upload(21, quota); });
            var second = callers.submit(() -> { simultaneous.await(); return upload(21, quota); });
            simultaneous.countDown();
            assertEquals("ok", first.get(20, TimeUnit.SECONDS));
            assertEquals("ok", second.get(20, TimeUnit.SECONDS));
        }
        assertUsage(102, GB + 222, 459);
        assertEquals(GB, number("SELECT in_flow FROM `user` WHERE id=2"));
        assertEquals(0, line("relay-a").get("status"));
        assertEquals(1L, line("relay-a").get("flow"));
        assertEquals(EXPIRY, line("relay-a").get("exp_time"));
        assertTrue(subscription("relay-a").isBlank());
        assertFalse(subscription("direct").isBlank());
        assertFalse(subscription("relay-b").isBlank());

        jdbc.update("UPDATE inbound_line SET exp_time=1 WHERE sub_token='relay-b'");
        assertEquals("ok", upload(21, sample(103, 2, "tcp", FIRST_STREAM, 1, changed, 1, 1)));
        assertEquals(0, line("relay-b").get("status"));
        assertEquals(1L, line("relay-b").get("exp_time"));
        assertTrue(subscription("relay-b").isBlank());
        assertFalse(subscription("inherited").isBlank());

        // The legacy user_tunnel path keeps its directional multiplier and rounding.
        jdbc.update("UPDATE tunnel SET flow=2, traffic_ratio=1.5 WHERE id=21");
        jdbc.update("""
                INSERT INTO user_tunnel (id,user_id,tunnel_id,flow,num,flow_reset_time,exp_time,status)
                VALUES (51,2,21,10,1,1,0,1)
                """);
        assertEquals("ok", upload(21, "{\"n\":\"101_2_51_tcp\",\"d\":3,\"u\":1}"));
        assertUsage(101, 229, 450);
        assertEquals(8, number("SELECT in_flow FROM user_tunnel WHERE id=51"));
        assertEquals(2, number("SELECT out_flow FROM user_tunnel WHERE id=51"));
    }

    private void mockNodeForwardCreation() {
        ForwardServiceImpl transport = mock(ForwardServiceImpl.class);
        when(transport.createForwardForUser(any(), anyInt(), anyString())).thenAnswer(invocation -> {
            ForwardDto dto = invocation.getArgument(0);
            Forward forward = new Forward();
            forward.setUserId(invocation.getArgument(1));
            forward.setUserName(invocation.getArgument(2));
            forward.setName(dto.getName());
            forward.setTunnelId(dto.getTunnelId());
            forward.setInPort(dto.getInPort());
            forward.setRemoteAddr(dto.getRemoteAddr());
            forward.setExpTime(dto.getExpTime());
            forward.setStatus(1);
            forward.setCreatedTime(1L);
            forward.setUpdatedTime(1L);
            mapper(ForwardMapper.class).insert(forward);
            return R.ok(forward);
        });
        ReflectionTestUtils.setField(inbound, "forwardService", transport);
    }

    private void connectNode() throws Exception {
        socket = new WebSocketServer();
        ReflectionTestUtils.setField(socket, "nodeService", nodes);
        session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("relay-ratio-node-21");
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(Map.of("id", "21", "type", "1", "nodeSecret", "relay-secret-21"));
        doAnswer(call -> {
            TextMessage message = call.getArgument(0);
            JSONObject request = JSONObject.parseObject(message.getPayload());
            if (request.getBooleanValue("encrypted")) {
                request = JSONObject.parseObject(AESCrypto.create("relay-secret-21").decryptString(request.getString("data")));
            }
            JSONObject reply = new JSONObject();
            reply.put("requestId", request.getString("requestId"));
            reply.put("message", "OK");
            socket.handleTextMessage(session, new TextMessage(reply.toJSONString()));
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        socket.afterConnectionEstablished(session);
    }

    private long setRate(int node, int landing, String ratio) throws Exception {
        JsonNode response = rateResponse(admin, node, landing, ratio);
        assertEquals(0, response.get("code").asInt(), response.toString());
        return number("SELECT MAX(effective_at) FROM relay_traffic_ratio WHERE node_id=? AND landing_id=?", node, landing);
    }

    private JsonNode rateResponse(String token, int node, int landing, String ratio) throws Exception {
        var response = mvc.perform(post(RATE + "/update").header("Authorization", token).contentType("application/json")
                .content("{\"nodeId\":" + node + ",\"landingId\":" + landing + ",\"trafficRatio\":" + ratio + "}"))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return JSON.readTree(response.getContentAsString());
    }

    private int countOverrides() throws Exception {
        return JSON.readTree(mvc.perform(post(RATE + "/list").header("Authorization", admin))
                .andReturn().getResponse().getContentAsString()).get("data").size();
    }

    private String subscription(String token) throws Exception {
        var response = mvc.perform(get("/api/v1/open_api/sub").param("token", token)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return response.getContentAsString();
    }

    private String upload(int node, String json) throws Exception {
        var response = mvc.perform(post(REPORT).param("secret", "relay-secret-" + node)
                .contentType("application/json").content(json)).andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return response.getContentAsString();
    }

    private String uploadEncrypted(int node, String json) throws Exception {
        String encrypted = AESCrypto.create("relay-secret-" + node).encrypt(json.getBytes(StandardCharsets.UTF_8));
        return upload(node, "{\"encrypted\":true,\"data\":\"" + encrypted + "\"}");
    }

    private static String sample(long forward, int user, String transport, String stream, int seq,
                                 long start, long down, long up) {
        return """
                {"n":"%d_%d_0_%s","stream":"%s","seq":%d,"startedAt":%d,"d":%d,"u":%d}
                """.formatted(forward, user, transport, stream, seq, start, down, up);
    }

    private static Map<String, Object> line(String token) {
        return jdbc.queryForMap("SELECT * FROM inbound_line WHERE sub_token=?", token);
    }

    private static void assertUsage(long id, long down, long up) {
        assertEquals(down, number("SELECT in_flow FROM forward WHERE id=?", id), "forward " + id + " down");
        assertEquals(up, number("SELECT out_flow FROM forward WHERE id=?", id), "forward " + id + " up");
    }

    private static long number(String query, Object... parameters) {
        return jdbc.queryForObject(query, Long.class, parameters);
    }

    private static <T> T mapper(Class<T> type) {
        return sql.getMapper(type);
    }

    private static <T> T mapperService(T bean, Class<?> type) {
        ReflectionTestUtils.setField(bean, "baseMapper", mapper(type));
        return bean;
    }
}
