package com.admin.service.packagegroup;

import com.admin.common.aop.RoleAspect;
import com.admin.common.dto.ForwardDto;
import com.admin.common.dto.InboundUserDto;
import com.admin.common.lang.R;
import com.admin.common.task.AccountPauseStore;
import com.admin.common.task.SchemaMigration;
import com.admin.common.task.UserNodeNameStore;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.SubNames;
import com.admin.common.utils.WebSocketServer;
import com.admin.controller.PackageGroupController;
import com.admin.controller.InboundController;
import com.admin.entity.Forward;
import com.admin.entity.InboundUser;
import com.admin.entity.Node;
import com.admin.entity.User;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.InboundLineMapper;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.InboundUserMapper;
import com.admin.mapper.LandingMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.PackageGroupItemMapper;
import com.admin.mapper.PackageGroupLineGrantMapper;
import com.admin.mapper.PackageGroupMapper;
import com.admin.mapper.SpeedLimitMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserPackageGroupMapper;
import com.admin.service.ForwardService;
import com.admin.service.NodeService;
import com.admin.service.SpeedLimitService;
import com.admin.service.impl.InboundServiceImpl;
import com.admin.service.packagegroup.PackageGroupStore.LineKey;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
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
import org.springframework.dao.DuplicateKeyException;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@EnabledIfEnvironmentVariable(named = "PACKAGE_GROUP_MYSQL_URL", matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/package_group_test(?:\\?.*)?")
class PackageGroupMysqlTest {
    private static final List<String> PACKAGE_TABLES = List.of(
            "package_group_line_grant", "user_package_group", "package_group_item", "package_group");
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static SqlSessionTemplate sql;
    private static SchemaMigration migration;

    private final ObjectMapper json = new ObjectMapper();
    private final InboundServiceImpl inbound = new InboundServiceImpl();
    private final ForwardService forwardService = mock(ForwardService.class);
    private final SpeedLimitService speedLimit = mock(SpeedLimitService.class);
    private final List<OnlineNode> agents = new ArrayList<>();
    private PackageGroupService service;
    private MockMvc mvc;
    private String adminToken;
    private String userToken;

    @BeforeAll
    static void initializeLocalMysql() throws Exception {
        dataSource = new DriverManagerDataSource(System.getenv("PACKAGE_GROUP_MYSQL_URL"),
                System.getenv("PACKAGE_GROUP_MYSQL_USER"), System.getenv("PACKAGE_GROUP_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        try (Connection connection = dataSource.getConnection()) {
            assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("5.7."));
            if (jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",
                    Integer.class) == 0) {
                ScriptUtils.executeSqlScript(connection,
                        new EncodedResource(new FileSystemResource("../gost.sql"), StandardCharsets.UTF_8));
            }
        }
        migration = new SchemaMigration();
        ReflectionTestUtils.setField(migration, "dataSource", dataSource);
        migration.run(null);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(PackageGroupMapper.class, PackageGroupItemMapper.class,
                PackageGroupLineGrantMapper.class, UserPackageGroupMapper.class, InboundMapper.class,
                InboundUserMapper.class, InboundLineMapper.class, ForwardMapper.class, LandingMapper.class,
                UserMapper.class, SpeedLimitMapper.class, NodeMapper.class, TunnelMapper.class)) {
            configuration.addMapper(mapper);
        }
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        sql = new SqlSessionTemplate(factory.getObject());
    }

    @BeforeEach
    void configurePanel() {
        for (String table : PACKAGE_TABLES) jdbc.update("DELETE FROM " + table);
        for (String table : List.of("inbound_user", "inbound_line", "inbound", "forward", "tunnel", "node", "landing", "speed_limit")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("DELETE FROM `user` WHERE id <> 1");
        for (int id = 2; id <= 13; id++) {
            jdbc.update("INSERT INTO `user` (id,user,pwd,role_id,exp_time,flow,flow_reset_time,num,created_time,status) "
                    + "VALUES (?,?,'test',1,0,100,1,1,1,1)", id, "车友" + id);
        }
        jdbc.update("INSERT INTO landing (id,name,type,created_time,outbound_json) VALUES (7,'中转落地','socks5',1,?)",
                "{\"type\":\"socks\",\"server\":\"198.51.100.10\",\"server_port\":1080}");
        node(21, 20020);
        node(22, 20020);
        protocol(101, 21, null, "vless");
        protocol(102, 21, null, "vmess");
        protocol(103, 21, 7, "trojan");
        protocol(104, 22, null, "vless");
        jdbc.update("INSERT INTO speed_limit (id,name,speed,tunnel_name,created_time,status) VALUES "
                + "(501,'慢',5,'',1,1),(502,'快',50,'',1,1)");

        PackageGroupStore store = new PackageGroupStore(mapper(PackageGroupMapper.class), mapper(PackageGroupItemMapper.class),
                mapper(UserPackageGroupMapper.class), mapper(PackageGroupLineGrantMapper.class));
        NodeMapper nodes = mapper(NodeMapper.class);
        UserMapper users = mapper(UserMapper.class);
        InboundMapper inbounds = mapper(InboundMapper.class);
        SpeedLimitMapper speeds = mapper(SpeedLimitMapper.class);
        LandingMapper landings = mapper(LandingMapper.class);
        ForwardMapper forwards = mapper(ForwardMapper.class);
        UserNodeNameStore names = mock(UserNodeNameStore.class);
        when(names.load(anyLong())).thenReturn(SubNames.UserNames.EMPTY);
        Map<String, Object> dependencies = Map.ofEntries(Map.entry("baseMapper", inbounds),
                Map.entry("inboundUserMapper", mapper(InboundUserMapper.class)),
                Map.entry("inboundLineMapper", mapper(InboundLineMapper.class)), Map.entry("forwardMapper", forwards),
                Map.entry("packageGroupStore", store), Map.entry("nodeMapper", nodes), Map.entry("userMapper", users),
                Map.entry("landingMapper", landings), Map.entry("tunnelMapper", mapper(TunnelMapper.class)),
                Map.entry("forwardService", forwardService), Map.entry("speedLimitService", speedLimit),
                Map.entry("nodeNameStore", names), Map.entry("accountPauseStore", mock(AccountPauseStore.class)));
        dependencies.forEach((name, value) -> ReflectionTestUtils.setField(inbound, name, value));

        when(speedLimit.pushUserLimiter(anyInt(), anyLong(), anyLong())).thenReturn(R.ok());
        when(forwardService.createForwardForUser(any(), anyInt(), anyString())).thenAnswer(invocation -> {
            ForwardDto dto = invocation.getArgument(0);
            Forward f = new Forward();
            f.setUserId(invocation.getArgument(1));
            f.setUserName(invocation.getArgument(2));
            f.setName(dto.getName());
            f.setTunnelId(dto.getTunnelId());
            f.setInPort(dto.getInPort());
            f.setRemoteAddr(dto.getRemoteAddr());
            f.setSpeedId(dto.getSpeedId());
            f.setExpTime(dto.getExpTime());
            f.setStatus(1);
            f.setCreatedTime(1L);
            f.setUpdatedTime(1L);
            forwards.insert(f);
            return R.ok(f);
        });
        when(forwardService.pauseForwardAsSystem(anyLong())).thenAnswer(invocation -> {
            jdbc.update("UPDATE forward SET status=0 WHERE id=?", (Long) invocation.getArgument(0));
            return R.ok();
        });
        when(forwardService.repushPackageForward(any())).thenReturn(R.ok());
        when(forwardService.deleteForwardAsSystem(anyLong())).thenAnswer(invocation -> {
            forwards.deleteById((Long) invocation.getArgument(0));
            return R.ok();
        });

        PackageGroupReconciler reconciler = new PackageGroupReconciler(store, inbound, inbounds, nodes, users, speeds, speedLimit);
        service = new PackageGroupService(store, reconciler, new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                inbound, inbounds, nodes, landings, speeds, users);
        InboundController legacy = new InboundController();
        ReflectionTestUtils.setField(legacy, "inboundService", inbound);
        ReflectionTestUtils.setField(legacy, "userMapper", users);
        mvc = MockMvcBuilders.standaloneSetup(roleProxy(new PackageGroupController(service)), roleProxy(legacy)).build();
        JwtUtil jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secretKey", "package-group-integration-secret");
        jwt.init();
        adminToken = JwtUtil.generateToken(users.selectById(1L));
        userToken = JwtUtil.generateToken(users.selectById(2L));
    }

    @AfterEach
    void dispose() {
        agents.forEach(OnlineNode::close);
        InboundServiceImpl.clearDirtySingboxNodesForTest();
        if (service != null) service.shutdown();
    }

    @Test
    void allManagementRoutesRoundTripAndExposeContract() throws Exception {
        OnlineNode online = online(21);
        long group = create("基础", 501, 30, 2);
        JsonNode available = call("available-lines", "{}");
        assertEquals(3, available.size());
        assertEquals("机器21 · 直连", available.get(0).get("lineLabel").asText());
        assertEquals("relay", available.get(1).get("lineType").asText());
        assertEquals(21, available.get(1).get("availablePortCount").asInt());
        assertEquals(1, available.get(0).get("nodeStatus").asInt());
        assertEquals(0, available.get(2).get("nodeStatus").asInt());
        save(group, "{\"nodeId\":21,\"landingId\":0,\"protocolMode\":\"selected\",\"protocols\":[\"vless\"]}");
        JsonNode assigned = call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[2,3]}");
        assertFalse(assigned.get("async").asBoolean());
        assertEquals(2, assigned.get("results").size());
        assertEquals(1, assigned.at("/results/0/createdLines").asInt());
        assertEquals("synced", assigned.at("/results/0/syncStatus").asText(), assigned.toString());
        assertEquals(1, online.pushes.get());
        assertEquals(2, call("list", "{\"keyword\":\"基础\",\"status\":1}").get(0).get("activeMemberCount").asInt());
        JsonNode detail = call("detail", "{\"id\":" + group + "}");
        assertEquals("慢", detail.at("/group/defaultSpeedName").asText());
        assertTrue(detail.at("/items/0/landingName").isNull());
        assertEquals("vless", detail.at("/items/0/protocols/0").asText());
        assertEquals(2, detail.at("/items/0/availableProtocols").size());
        assertTrue(detail.at("/members/0/expTime").asLong() > System.currentTimeMillis());
        long binding = detail.at("/members/0/id").asLong();
        JsonNode updated = call("user-binding/update", "{\"id\":" + binding + ",\"expTime\":0,\"speedId\":0,\"lineFlow\":0}");
        assertEquals(0, updated.get("effectiveLineFlow").asInt());
        assertEquals(0, updated.get("effectiveSpeedId").asInt());
        assertEquals("基础", call("user-groups", "{\"userId\":2}").at("/0/groupName").asText());
        assertEquals(1, call("user-groups", "{\"userId\":2}").at("/0/itemCount").asInt());
        assertEquals("基础", call("user-badges", "{\"userIds\":[2,9]}").at("/2/0/groupName").asText());
        assertEquals(0, call("user-badges", "{\"userIds\":[2,9]}").get("9").size());
        assertEquals(1, call("sync", "{\"bindingId\":" + binding + "}").get("triggeredCount").asInt());
        assertTrue(call("update", "{\"id\":" + group + ",\"name\":\"基础新版\",\"defaultSpeedId\":null,\"defaultLineFlow\":40}")
                .get("syncTriggered").asBoolean());
        assertTrue(call("detail", "{\"id\":" + group + "}").at("/group/defaultSpeedId").isNull());
        updated = call("user-binding/update", "{\"groupId\":" + group + ",\"userId\":2,\"lineFlow\":null,\"speedId\":null,\"expTime\":null}");
        assertTrue(updated.get("lineFlow").isNull());
        assertTrue(updated.get("expTime").isNull());
        assertEquals(40, updated.get("effectiveLineFlow").asInt());
        assertEquals(1, call("unassign-user", "{\"groupId\":" + group + ",\"userId\":2}").get("releasedLines").asInt());
        assertEquals(1, call("delete", "{\"id\":" + group + "}").get("unassignedUsers").asInt());
        assertEquals(0, call("list", "{}").size());
    }

    @Test
    void sharedLinesAggregateProtocolsExpiryFlowAndNodeLimiterWithoutChangingCredentials() throws Exception {
        online(21);
        long a = create("直连套餐", 501, 20, 0);
        long b = create("高配套餐", 502, 90, 0);
        long c = create("不限速", 0, 0, 0);
        save(a, selected(21, 0, "vless"));
        save(b, selected(21, 0, "vmess") + "," + selected(21, 7, "trojan"));
        save(c, selected(21, 7, "trojan"));
        long soon = System.currentTimeMillis() + 60_000;
        long later = soon + 60_000;
        assign(a, 2, soon);
        InboundServiceImpl.PackageLineSnapshot before = line(2, 21, 0);
        InboundUser old = before.assignments().get(101L);
        Forward oldForward = before.forwards().get(old.getGostForwardId());
        jdbc.update("UPDATE forward SET in_flow=1234 WHERE id=?", oldForward.getId());
        assign(b, 2, later);
        verify(speedLimit).pushUserLimiter(502, 900000002L, 21L);
        InboundServiceImpl.PackageLineSnapshot shared = line(2, 21, 0);
        assertEquals(List.of(101L, 102L), shared.assignments().keySet().stream().sorted().toList());
        assertEquals(later, shared.line().getExpTime());
        assertEquals(90, shared.line().getFlow());
        assertEquals(900000002, shared.forwards().get(oldForward.getId()).getSpeedId());
        assertEquals(old.getUuid(), shared.assignments().get(101L).getUuid());
        assertEquals(oldForward.getInPort(), shared.forwards().get(oldForward.getId()).getInPort());
        assertEquals(1234, shared.forwards().get(oldForward.getId()).getInFlow());
        assign(c, 2, 0);
        assertEquals(0, line(2, 21, 7).line().getExpTime());
        assertEquals(0, line(2, 21, 7).line().getFlow());
        assertNull(line(2, 21, 0).forwards().get(oldForward.getId()).getSpeedId());
        assertEquals(1, call("unassign-user", "{\"groupId\":" + a + ",\"userId\":2}").get("keptSharedLines").asInt());
        InboundServiceImpl.PackageLineSnapshot after = line(2, 21, 0);
        assertEquals(0, after.assignments().get(101L).getStatus());
        assertEquals(1, after.assignments().get(102L).getStatus());
        assertEquals(old.getUuid(), after.assignments().get(101L).getUuid());
        assertEquals(100L, jdbc.queryForObject("SELECT flow FROM `user` WHERE id=2", Long.class));
    }

    @Test
    void manualAndLegacyAssignmentsKeepTheirCredentialsWhenPackageIsRemoved() throws Exception {
        online(21);
        long group = create("手工线路兼容", 0, 0, 0);
        save(group, selected(21, 0, "vmess"));
        InboundUserDto manual = new InboundUserDto();
        manual.setUserId(2L);
        manual.setInboundId(101L);
        assertEquals(0, inbound.assignUser(manual).getCode());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM package_group_line_grant WHERE source_type='manual'", Integer.class));
        // 模拟上线前已存在的线路。
        jdbc.update("DELETE FROM package_group_line_grant");
        InboundUser historical = line(2, 21, 0).assignments().get(101L);
        assign(group, 2, 0);
        assertEquals(1, call("unassign-user", "{\"groupId\":" + group + ",\"userId\":2}").get("keptSharedLines").asInt());
        InboundServiceImpl.PackageLineSnapshot kept = line(2, 21, 0);
        assertEquals(historical.getUuid(), kept.assignments().get(101L).getUuid());
        assertEquals(1, kept.assignments().get(101L).getStatus());
        assertEquals(0, kept.assignments().get(102L).getStatus());
        assign(group, 3, 0);
        manual.setUserId(3L);
        manual.setNodeId(21L);
        manual.setInboundIds(List.of(102L));
        assertEquals(0, inbound.assignAllToUser(manual).getCode());
        assertEquals(1, call("unassign-user", "{\"groupId\":" + group + ",\"userId\":3}").get("keptSharedLines").asInt());
        assertEquals(1, line(3, 21, 0).assignments().get(102L).getStatus());
    }

    @Test
    void expiryDisableAndReleaseModesPauseOrDeleteAndExposeDiagnostics() throws Exception {
        online(21);
        long group = create("期限套餐", 501, 50, 0);
        save(group, selected(21, 0, "vless"));
        long binding = assign(group, 2, 0);
        InboundServiceImpl.PackageLineSnapshot original = line(2, 21, 0);
        long forwardId = original.assignments().get(101L).getGostForwardId();
        jdbc.update("UPDATE user_package_group SET exp_time=1 WHERE id=?", binding);
        service.reconcileExpiredPackageGroups();
        assertEquals(0, line(2, 21, 0).line().getStatus());
        assertEquals(0, line(2, 21, 0).forwards().get(forwardId).getStatus());
        for (boolean self : List.of(false, true)) {
            JsonNode lines = endpoint(self ? "inbound/my-lines" : "inbound/user-lines",
                    "{\"userId\":2}", self ? userToken : adminToken);
            assertEquals("期限套餐", lines.at("/packageGroups/0/groupName").asText());
            assertEquals("package_expired", lines.at("/lines/0/packageBlockedReason").asText());
            assertEquals("package_expired", lines.at("/lineDiagnostics/0/packageBlockedReason").asText());
            assertEquals("期限套餐", lines.at("/lines/0/grantedByPackages/0").asText());
            assertFalse(lines.at("/lines/0/hasManualGrant").asBoolean());
        }
        JsonNode users = endpoint("inbound/node-users", "{\"nodeId\":21}", adminToken);
        assertEquals("期限套餐", users.at("/0/grantedByPackages/0").asText());
        assertFalse(users.at("/0/hasManualGrant").asBoolean());
        call("user-binding/update", "{\"id\":" + binding + ",\"expTime\":0}");
        assertEquals(1, line(2, 21, 0).forwards().get(forwardId).getStatus());
        call("update", "{\"id\":" + group + ",\"name\":\"期限套餐\",\"status\":0}");
        assertEquals("package_disabled", endpoint("inbound/user-lines", "{\"userId\":2}", adminToken)
                .at("/lineDiagnostics/0/packageBlockedReason").asText());
        call("update", "{\"id\":" + group + ",\"name\":\"期限套餐\",\"status\":1}");
        call("unassign-user", "{\"groupId\":" + group + ",\"userId\":2,\"releaseMode\":\"pause\"}");
        assertEquals(0, line(2, 21, 0).line().getStatus());
        assign(group, 2, 0);
        assertEquals(original.line().getSubToken(), line(2, 21, 0).line().getSubToken());
        assertEquals(forwardId, line(2, 21, 0).assignments().get(101L).getGostForwardId());
        save(group, "");
        assertFalse(line(2, 21, 0).exists());
    }

    @Test
    void offlineNodeIsPartialOtherNodeBatchesOnceAndRetryRestores() throws Exception {
        OnlineNode online = online(21);
        long group = create("两台", 0, 0, 0);
        save(group, selected(21, 0, "vless") + "," + selected(22, 0, "vless"));
        JsonNode assigned = call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[2,3]}");
        assertEquals("partial", assigned.at("/results/0/syncStatus").asText());
        assertTrue(assigned.at("/results/0/error").asText().contains("节点 22"));
        assertTrue(line(2, 21, 0).exists());
        assertEquals(1, online.pushes.get());
        OnlineNode restored = online(22);
        jdbc.update("UPDATE user_package_group SET retry_after=0");
        service.retryPendingPackageSyncs();
        assertEquals(1, restored.pushes.get());
        assertEquals("synced", call("user-groups", "{\"userId\":2}").at("/0/syncStatus").asText());
        assertTrue(line(3, 22, 0).exists());
        restored.close();
        JsonNode release = call("unassign-user", "{\"groupId\":" + group + ",\"userId\":2}");
        assertEquals(1, release.get("releasedLines").asInt());
        assertEquals(1, release.get("failedLines").asInt());
        assertEquals(0, line(2, 22, 0).line().getStatus());
        OnlineNode recovered = online(22);
        jdbc.update("UPDATE package_group_line_grant SET retry_after=0 WHERE release_mode IS NOT NULL");
        service.retryPendingPackageSyncs();
        assertEquals(1, recovered.pushes.get());
        assertFalse(line(2, 22, 0).exists());
    }

    @Test
    void largeBatchReportsPendingAndPortPreflightPreservesExistingAssignments() throws Exception {
        OnlineNode online = online(21);
        long group = create("批量", 0, 0, 0);
        save(group, selected(21, 0, "vless"));
        JsonNode assigned = call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[2,3,4,5,6,7,8,9,10,11,12]}");
        assertTrue(assigned.get("async").asBoolean());
        assertEquals("pending", assigned.at("/results/0/syncStatus").asText());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && countSynced() < 11) Thread.sleep(25);
        assertEquals(11, countSynced());
        assertEquals(1, online.pushes.get());
        jdbc.update("UPDATE node SET port_end=20010 WHERE id=21");
        JsonNode result = call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[13]}");
        assertEquals("failed", result.at("/results/0/syncStatus").asText());
        assertTrue(result.at("/results/0/error").asText().contains("公网端口不足"));
        assertEquals(11, jdbc.queryForObject("SELECT COUNT(*) FROM forward", Integer.class));
    }

    @Test
    void legacyLineActionsCannotRestoreDisabledPackageOrDeleteStillGrantedProtocol() throws Exception {
        online(21);
        long group = create("套餐线路保护", 0, 0, 0);
        save(group, selected(21, 0, "vless"));
        long binding = assign(group, 2, 0);
        long assignment = line(2, 21, 0).assignments().get(101L).getId();
        assertNotEquals(0, inbound.unassignUser(assignment).getCode());
        assertEquals(assignment, line(2, 21, 0).assignments().get(101L).getId());
        call("user-binding/update", "{\"id\":" + binding + ",\"status\":0}");
        assertNotEquals(0, inbound.setLineStatus(2L, 21L, null, 1).getCode());
        assertNotEquals(0, inbound.updateLine(2L, 21L, null, 100L, 0L, null).getCode());
        assertEquals(0, line(2, 21, 0).line().getStatus());
    }

    @Test
    void removingTheLastManualProtocolLetsTheRemainingPackageReleaseTheLine() throws Exception {
        online(21);
        long group = create("套餐回收", 0, 0, 0);
        save(group, selected(21, 0, "vmess"));
        InboundUserDto manual = new InboundUserDto();
        manual.setUserId(2L);
        manual.setInboundId(101L);
        assertEquals(0, inbound.assignUser(manual).getCode());
        assign(group, 2, 0);
        long manualProtocol = line(2, 21, 0).assignments().get(101L).getId();
        when(forwardService.deleteForward(anyLong())).thenAnswer(invocation -> {
            mapper(ForwardMapper.class).deleteById((Long) invocation.getArgument(0));
            return R.ok();
        });
        assertEquals(0, inbound.unassignUser(manualProtocol).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM package_group_line_grant WHERE source_type='manual'", Integer.class));
        assertEquals(1, call("unassign-user", "{\"groupId\":" + group + ",\"userId\":2}").get("releasedLines").asInt());
        assertFalse(line(2, 21, 0).exists());
    }

    @Test
    void deferredItemSaveUsesChosenReleaseModeAndReusesBothProtocolsOnReadd() throws Exception {
        OnlineNode online = online(21);
        long group = create("延迟同步", 0, 0, 0);
        save(group, selected(21, 0, "vless"));
        long binding = assign(group, 2, 0);
        var original = line(2, 21, 0);
        long forward = original.assignments().get(101L).getGostForwardId();
        JsonNode pending = call("items/save", "{\"groupId\":" + group
                + ",\"items\":[],\"releaseMode\":\"pause\",\"syncMembers\":false}");
        assertFalse(pending.get("syncTriggered").asBoolean());
        assertEquals(1, online.pushes.get());
        assertEquals(1, line(2, 21, 0).line().getStatus());
        call("sync", "{\"bindingId\":" + binding + "}");
        assertEquals(0, line(2, 21, 0).line().getStatus());
        save(group, "{\"nodeId\":21,\"landingId\":0,\"protocolMode\":\"all\"}");
        var line = line(2, 21, 0);
        assertEquals(original.line().getSubToken(), line.line().getSubToken());
        assertEquals(forward, line.assignments().get(101L).getGostForwardId());
        assertEquals(2, line.assignments().size());
        JsonNode retried = call("sync", "{\"groupId\":" + group + ",\"onlyFailed\":true}");
        assertEquals(0, retried.get("triggeredCount").asInt());
        assertEquals(0, call("sync", "{\"bindingId\":" + binding + "}").at("/results/0/updatedLines").asInt());
    }

    @Test
    void protocolRemovalStillAppliesWhenItsReplacementLacksAPort() throws Exception {
        online(21);
        long group = create("端口不足", 0, 0, 0);
        save(group, selected(21, 0, "vless"));
        assign(group, 2, 0);
        jdbc.update("UPDATE node SET port_end=20000 WHERE id=21");
        save(group, selected(21, 0, "vmess"));
        assertEquals(0, line(2, 21, 0).assignments().get(101L).getStatus());
        assertEquals("failed", call("user-groups", "{\"userId\":2}").at("/0/syncStatus").asText());
        jdbc.update("UPDATE node SET port_end=20020 WHERE id=21");
        assertEquals("synced", call("sync", "{\"groupId\":" + group + ",\"onlyFailed\":true}")
                .at("/results/0/syncStatus").asText());
        assertEquals(1, line(2, 21, 0).assignments().get(102L).getStatus());
    }

    @Test
    void clearingDirectInboundsCleansOnlyTheDirectPackageItemAndGrant() throws Exception {
        long group = create("同机直连中转", 0, 0, 0);
        save(group, selected(21, 0, "vless") + "," + selected(21, 7, "trojan"));
        call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[2]}");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM package_group_line_grant", Integer.class));
        assertEquals(0, inbound.deleteInboundsByNode(21L, false, null).getCode());
        JsonNode detail = call("detail", "{\"id\":" + group + "}");
        assertEquals(1, detail.get("items").size());
        assertEquals(7, detail.at("/items/0/landingId").asInt());
        assertEquals(7, jdbc.queryForObject("SELECT landing_id FROM package_group_line_grant", Integer.class));
    }

    @Test
    void mysql57BootstrapAndUpgradeMatchAndAreIdempotent() throws Exception {
        Map<String, String> bootstrap = showTables();
        for (String table : PACKAGE_TABLES) jdbc.execute("DROP TABLE " + table);
        migration.run(null);
        migration.run(null);
        assertEquals(bootstrap, showTables());
        for (String definition : bootstrap.values()) {
            assertTrue(definition.contains("ENGINE=InnoDB"));
            assertTrue(definition.contains("COLLATE=utf8mb4_unicode_ci"));
        }
        jdbc.update("INSERT INTO package_group_line_grant (user_id,node_id,source_type,created_time) VALUES (2,21,'manual',1)");
        assertEquals(0, jdbc.queryForObject("SELECT landing_id FROM package_group_line_grant", Integer.class));
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                "INSERT INTO package_group_line_grant (user_id,node_id,source_type,created_time) VALUES (2,21,'manual',1)"));
    }

    private Map<String, String> showTables() {
        Map<String, String> definitions = new HashMap<>();
        for (String table : PACKAGE_TABLES) {
            definitions.put(table, jdbc.queryForMap("SHOW CREATE TABLE " + table).get("Create Table")
                    .toString().replaceAll(" AUTO_INCREMENT=\\d+", ""));
        }
        return definitions;
    }

    private int countSynced() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_package_group WHERE sync_status='synced'", Integer.class);
    }

    private void node(long id, int endPort) {
        jdbc.update("INSERT INTO node (id,name,secret,server_ip,port_sta,port_end,created_time,status) "
                + "VALUES (?,?,?,'203.0.113.10',20000,?,1,1)", id, "机器" + id, "secret-" + id, endPort);
        jdbc.update("INSERT INTO tunnel (name,in_node_id,in_ip,out_node_id,out_ip,type,flow,tcp_listen_addr,udp_listen_addr,"
                + "created_time,updated_time,status) VALUES (?,?,'127.0.0.1',?,'127.0.0.1',1,1,'0.0.0.0','0.0.0.0',1,1,1)",
                "inbound-tunnel-node" + id, id, id);
    }

    private void protocol(long id, long node, Integer landing, String protocol) {
        jdbc.update("INSERT INTO inbound (id,node_id,landing_id,tag,protocol,listen_port,security,config_json,created_time) "
                + "VALUES (?,?,?,?,?,?,'none',?,1)", id, node, landing, "in-" + id, protocol, 40000 + id,
                "{\"type\":\"" + protocol + "\",\"tag\":\"in-" + id + "\",\"listen\":\"127.0.0.1\",\"listen_port\":" + (40000 + id) + "}");
    }

    private long create(String name, long speed, long flow, int days) throws Exception {
        return call("create", "{\"name\":\"" + name + "\",\"defaultSpeedId\":" + speed + ",\"defaultLineFlow\":" + flow
                + ",\"defaultDurationDays\":" + days + "}").get("id").asLong();
    }

    private static String selected(long node, int landing, String protocol) {
        return "{\"nodeId\":" + node + ",\"landingId\":" + landing + ",\"protocolMode\":\"selected\",\"protocols\":[\"" + protocol + "\"]}";
    }

    private void save(long group, String items) throws Exception {
        call("items/save", "{\"groupId\":" + group + ",\"items\":[" + items + "]}");
    }

    private long assign(long group, long user, long expiry) throws Exception {
        JsonNode response = call("assign-users", "{\"groupId\":" + group + ",\"userIds\":[" + user + "],\"expTime\":" + expiry + "}");
        assertEquals("synced", response.at("/results/0/syncStatus").asText(), response.toString());
        return response.at("/results/0/bindingId").asLong();
    }

    private InboundServiceImpl.PackageLineSnapshot line(long user, long node, long landing) {
        return inbound.packageLineSnapshot(user, new LineKey(node, landing));
    }

    private static Object roleProxy(Object controller) {
        AspectJProxyFactory proxy = new AspectJProxyFactory(controller);
        proxy.addAspect(new RoleAspect());
        return proxy.getProxy();
    }

    private JsonNode call(String path, String input) throws Exception {
        return endpoint("package-group/" + path, input, adminToken);
    }

    private JsonNode endpoint(String path, String input, String token) throws Exception {
        var response = mvc.perform(post("/api/v1/" + path).header("Authorization", token)
                .contentType("application/json").content(input)).andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
        JsonNode body = json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(0, body.get("code").asInt(), body.toString());
        assertEquals("操作成功", body.get("msg").asText());
        return body.get("data");
    }

    private static <T> T mapper(Class<T> type) {
        return sql.getMapper(type);
    }

    private OnlineNode online(long id) throws Exception {
        OnlineNode online = new OnlineNode(id);
        agents.add(online);
        return online;
    }

    private static class OnlineNode implements AutoCloseable {
        private final long id;
        private final AtomicInteger pushes = new AtomicInteger();
        private final WebSocketServer endpoint = new WebSocketServer();
        private final WebSocketSession session = mock(WebSocketSession.class);
        private boolean open = true;

        OnlineNode(long id) throws Exception {
            this.id = id;
            String secret = "package-test-agent-" + id;
            NodeService service = mock(NodeService.class);
            Node node = mapper(NodeMapper.class).selectById(id);
            when(service.getById(id)).thenReturn(node);
            when(service.updateById(any(Node.class))).thenReturn(true);
            ReflectionTestUtils.setField(endpoint, "nodeService", service);
            when(session.getId()).thenReturn("package-test-" + id);
            when(session.isOpen()).thenAnswer(call -> open);
            when(session.getAttributes()).thenReturn(new HashMap<>(Map.of("id", String.valueOf(id), "type", "1",
                    "nodeSecret", secret)));
            AESCrypto crypto = AESCrypto.create(secret);
            doAnswer(call -> {
                TextMessage message = call.getArgument(0);
                JSONObject wrapper = JSONObject.parseObject(message.getPayload());
                JSONObject request = wrapper.getBooleanValue("encrypted")
                        ? JSONObject.parseObject(crypto.decryptString(wrapper.getString("data"))) : wrapper;
                if ("SetSingboxConfig".equals(request.getString("type"))) pushes.incrementAndGet();
                JSONObject response = new JSONObject();
                response.put("requestId", request.getString("requestId"));
                response.put("message", "OK");
                endpoint.handleTextMessage(session, new TextMessage(response.toJSONString()));
                return null;
            }).when(session).sendMessage(any(TextMessage.class));
            endpoint.afterConnectionEstablished(session);
            assertTrue(WebSocketServer.isNodeOnline(id));
        }

        @Override
        public void close() {
            if (!open) return;
            open = false;
            endpoint.afterConnectionClosed(session, CloseStatus.NORMAL);
            WebSocketServer.forgetNodeV6(id);
        }
    }
}
