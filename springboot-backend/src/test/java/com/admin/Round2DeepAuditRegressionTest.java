package com.admin;

import com.admin.common.dto.ForwardUpdateDto;
import com.admin.common.dto.ForwardWithTunnelDto;
import com.admin.common.dto.GostDto;
import com.admin.common.dto.InboundDto;
import com.admin.common.dto.InboundUserDto;
import com.admin.common.dto.NodeUpdateDto;
import com.admin.common.dto.SpeedLimitUpdateDto;
import com.admin.common.dto.TunnelUpdateDto;
import com.admin.common.lang.R;
import com.admin.common.task.AccountLineResume;
import com.admin.common.task.AccountPauseStore;
import com.admin.common.task.CheckExpiryAsync;
import com.admin.common.task.UserNodeNameStore;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.AutoPauseSkips;
import com.admin.common.utils.ClashUtil;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.SingboxUtil;
import com.admin.common.utils.SubNames;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.Inbound;
import com.admin.entity.InboundLine;
import com.admin.entity.InboundUser;
import com.admin.entity.Landing;
import com.admin.entity.Node;
import com.admin.entity.SpeedLimit;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.InboundLineMapper;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.InboundUserMapper;
import com.admin.mapper.LandingMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.SpeedLimitMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.ForwardService;
import com.admin.service.NodeService;
import com.admin.service.SpeedLimitService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.admin.service.UserTunnelService;
import com.admin.service.impl.ForwardServiceImpl;
import com.admin.service.impl.InboundServiceImpl;
import com.admin.service.impl.NodeServiceImpl;
import com.admin.service.impl.SpeedLimitServiceImpl;
import com.admin.service.impl.TunnelServiceImpl;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.yaml.snakeyaml.Yaml;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 第 2 轮纵深业务审计与性能优化回归测试集：
 * 覆盖协议入站/端口分配/重连补偿、自动暂停恢复状态机、多客户端订阅引擎、
 * MyBatis-Plus 字段清空/拖拽排序数据防丢失、长事务剥离与 N+1 批量预加载优化。
 */
class Round2DeepAuditRegressionTest {

    @BeforeAll
    static void initMybatisTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Forward.class);
        TableInfoHelper.initTableInfo(assistant, Tunnel.class);
        TableInfoHelper.initTableInfo(assistant, Node.class);
        TableInfoHelper.initTableInfo(assistant, SpeedLimit.class);
    }

    @BeforeEach
    void initJwt() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secretKey", "round2-deep-audit-test-secret-key-2026");
        jwtUtil.init();
        InboundServiceImpl.clearDirtySingboxNodesForTest();
        WebSocketServer.registerNodeConnectedHook(null);
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        InboundServiceImpl.clearDirtySingboxNodesForTest();
        WebSocketServer.registerNodeConnectedHook(null);
    }

    private static void bindJwtUser(long userId, String username, int roleId) {
        User u = new User();
        u.setId(userId);
        u.setUser(username);
        u.setRoleId(roleId);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", JwtUtil.generateToken(u));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private interface WsHandler {
        JSONObject onRequest(JSONObject req);
    }

    private static final class MockOnlineNode implements AutoCloseable {
        final WebSocketServer ws = new WebSocketServer();
        final WebSocketSession session = mock(WebSocketSession.class);
        final Long nodeId;
        final List<JSONObject> requests = new CopyOnWriteArrayList<>();

        MockOnlineNode(Long nodeId, WsHandler handler) throws Exception {
            this.nodeId = nodeId;
            String secret = "r2-node-secret-" + nodeId;
            Node node = new Node();
            node.setId(nodeId);
            node.setStatus(0);

            NodeService mockNs = mock(NodeService.class);
            when(mockNs.getById(nodeId)).thenReturn(node);
            when(mockNs.updateById(any(Node.class))).thenReturn(true);
            ReflectionTestUtils.setField(ws, "nodeService", mockNs);

            Map<String, Object> attrs = new HashMap<>();
            attrs.put("id", String.valueOf(nodeId));
            attrs.put("type", "1");
            attrs.put("nodeSecret", secret);
            when(session.getId()).thenReturn("ws-r2-" + nodeId);
            when(session.isOpen()).thenReturn(true);
            when(session.getAttributes()).thenReturn(attrs);

            AESCrypto crypto = AESCrypto.create(secret);
            assertNotNull(crypto);
            doAnswer(inv -> {
                TextMessage msg = inv.getArgument(0);
                JSONObject wrap = JSONObject.parseObject(msg.getPayload());
                String plain = wrap.getBooleanValue("encrypted")
                        ? crypto.decryptString(wrap.getString("data"))
                        : msg.getPayload();
                JSONObject req = JSONObject.parseObject(plain);
                requests.add(req);
                JSONObject resp = handler.onRequest(req);
                if (resp != null) {
                    resp.put("requestId", req.getString("requestId"));
                    ws.handleTextMessage(session, new TextMessage(resp.toJSONString()));
                }
                return null;
            }).when(session).sendMessage(any(TextMessage.class));

            ws.afterConnectionEstablished(session);
        }

        @Override
        public void close() {
            ws.afterConnectionClosed(session, CloseStatus.NORMAL);
            WebSocketServer.forgetNodeV6(nodeId);
        }
    }

    @Test
    void forwardListMapperAndDtoPreserveSpeedIdAndExpTime() throws Exception {
        Path xmlPath = Paths.get("src/main/resources/mapper/ForwardMapper.xml");
        String xml = Files.readString(xmlPath, StandardCharsets.UTF_8);

        int firstSelect = xml.indexOf("id=\"selectAllForwardsWithTunnel\"");
        int secondSelect = xml.indexOf("id=\"selectForwardsWithTunnelByUserId\"");
        assertTrue(firstSelect > 0 && secondSelect > firstSelect);

        String adminSql = xml.substring(firstSelect, secondSelect);
        String userSql = xml.substring(secondSelect);
        assertTrue(adminSql.contains("f.speed_id AS speedId"), "管理员转发列表 SQL 必须查询 speedId");
        assertTrue(adminSql.contains("f.exp_time AS expTime"), "管理员转发列表 SQL 必须查询 expTime");
        assertTrue(userSql.contains("f.speed_id AS speedId"), "普通用户转发列表 SQL 必须查询 speedId");
        assertTrue(userSql.contains("f.exp_time AS expTime"), "普通用户转发列表 SQL 必须查询 expTime");

        ForwardWithTunnelDto dto = new ForwardWithTunnelDto();
        dto.setId(101L);
        dto.setSpeedId(8);
        dto.setExpTime(1893456000000L);
        dto.setOutPort(31000);
        dto.setOutIp("198.51.100.8");
        dto.setType(2);
        dto.setProtocol("tls");

        JSONObject json = JSON.parseObject(JSON.toJSONString(dto));
        assertEquals(8, json.getIntValue("speedId"));
        assertEquals(1893456000000L, json.getLongValue("expTime"));
        assertEquals(31000, json.getIntValue("outPort"));
        assertEquals("198.51.100.8", json.getString("outIp"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateForwardOrderUpdatesOnlyInxWithoutWipingSpeedIdOrExpTime() {
        ForwardServiceImpl service = spy(new ForwardServiceImpl());
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        ReflectionTestUtils.setField(service, "baseMapper", forwardMapper);

        bindJwtUser(7L, "alice", 1);
        doReturn(2).when(service).count(any(QueryWrapper.class));
        when(forwardMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        Map<String, Object> params = new HashMap<>();
        List<Map<String, Object>> list = new ArrayList<>();
        Map<String, Object> item1 = new HashMap<>();
        item1.put("id", 10L);
        item1.put("inx", 0);
        Map<String, Object> item2 = new HashMap<>();
        item2.put("id", 11L);
        item2.put("inx", 1);
        list.add(item1);
        list.add(item2);
        params.put("forwards", list);

        R res = service.updateForwardOrder(params);
        assertEquals(0, res.getCode());

        verify(service, never()).updateBatchById(anyList());
        ArgumentCaptor<Wrapper<Forward>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(forwardMapper, times(2)).update(isNull(), captor.capture());
        for (Wrapper<Forward> w : captor.getAllValues()) {
            String sqlSet = w.getSqlSet();
            assertNotNull(sqlSet);
            assertTrue(sqlSet.contains("inx="), "排序更新应仅设置 inx 列: " + sqlSet);
            assertFalse(sqlSet.contains("speed_id"), "严禁拖拽排序将 speed_id 覆写为 NULL: " + sqlSet);
            assertFalse(sqlSet.contains("exp_time"), "严禁拖拽排序将 exp_time 覆写为 NULL: " + sqlSet);
            assertTrue(w.getTargetSql().contains("user_id"), "非管理员排序更新必须带 user_id 条件防越权");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void optionalFieldClearingPersistsNullInDbForForwardTunnelNodeAndSpeedLimit() throws Exception {
        // 1) ForwardServiceImpl.updateForward 清空 interfaceName -> 显式落库置 NULL
        long nodeId = 95001L;
        try (MockOnlineNode ignored = new MockOnlineNode(nodeId, req -> {
            JSONObject ok = new JSONObject();
            ok.put("message", "OK");
            return ok;
        })) {
            ForwardServiceImpl forwardSvc = spy(new ForwardServiceImpl());
            ForwardMapper forwardMapper = mock(ForwardMapper.class);
            TunnelService tunnelService = mock(TunnelService.class);
            NodeService nodeService = mock(NodeService.class);
            UserTunnelService userTunnelService = mock(UserTunnelService.class);
            SpeedLimitService speedLimitService = mock(SpeedLimitService.class);

            ReflectionTestUtils.setField(forwardSvc, "baseMapper", forwardMapper);
            ReflectionTestUtils.setField(forwardSvc, "tunnelService", tunnelService);
            ReflectionTestUtils.setField(forwardSvc, "nodeService", nodeService);
            ReflectionTestUtils.setField(forwardSvc, "userTunnelService", userTunnelService);
            ReflectionTestUtils.setField(forwardSvc, "speedLimitService", speedLimitService);

            bindJwtUser(1L, "admin", 0);

            Forward existingFwd = new Forward();
            existingFwd.setId(55L);
            existingFwd.setUserId(1);
            existingFwd.setTunnelId(3);
            existingFwd.setInPort(21000);
            existingFwd.setRemoteAddr("1.1.1.1:80");
            existingFwd.setInterfaceName("eth0");
            existingFwd.setStatus(1);
            doReturn(existingFwd).when(forwardSvc).getById(55L);
            doReturn(true).when(forwardSvc).updateById(any(Forward.class));
            when(forwardMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

            Tunnel t = new Tunnel();
            t.setId(3L);
            t.setType(1);
            t.setStatus(1);
            t.setInNodeId(nodeId);
            t.setTcpListenAddr("0.0.0.0");
            t.setUdpListenAddr("0.0.0.0");
            when(tunnelService.getById(3)).thenReturn(t);

            Node n = new Node();
            n.setId(nodeId);
            n.setStatus(1);
            n.setPortSta(10000);
            n.setPortEnd(60000);
            when(nodeService.getNodeById(nodeId)).thenReturn(n);

            ForwardUpdateDto fwdDto = new ForwardUpdateDto();
            fwdDto.setId(55L);
            fwdDto.setUserId(1);
            fwdDto.setName("fwd-clean");
            fwdDto.setTunnelId(3);
            fwdDto.setInPort(21000);
            fwdDto.setRemoteAddr("1.1.1.1:80");
            fwdDto.setInterfaceName("   "); // 用户清空出口网卡

            R fwdRes = forwardSvc.updateForward(fwdDto);
            assertEquals(0, fwdRes.getCode());
            ArgumentCaptor<Wrapper<Forward>> fwdWrap = ArgumentCaptor.forClass(Wrapper.class);
            verify(forwardMapper).update(isNull(), fwdWrap.capture());
            assertTrue(fwdWrap.getValue().getSqlSet().contains("interface_name="));

            // 2) TunnelServiceImpl.updateTunnel 清空 interfaceName -> 在 repushForward 前显式置 NULL
            TunnelServiceImpl tunnelSvc = spy(new TunnelServiceImpl());
            TunnelMapper tunnelMapper = mock(TunnelMapper.class);
            ForwardService mockFwdSvc = mock(ForwardService.class);
            ReflectionTestUtils.setField(tunnelSvc, "baseMapper", tunnelMapper);
            ReflectionTestUtils.setField(tunnelSvc, "forwardService", mockFwdSvc);

            Tunnel existingTunnel = new Tunnel();
            existingTunnel.setId(3L);
            existingTunnel.setName("t-main");
            existingTunnel.setStatus(1);
            existingTunnel.setProtocol("tls");
            existingTunnel.setTcpListenAddr("0.0.0.0");
            existingTunnel.setUdpListenAddr("0.0.0.0");
            existingTunnel.setInterfaceName("ens3");
            doReturn(existingTunnel).when(tunnelSvc).getById(3L);
            doReturn(null).when(tunnelSvc).getOne(any(QueryWrapper.class));
            doReturn(true).when(tunnelSvc).updateById(any(Tunnel.class));
            when(tunnelMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
            when(mockFwdSvc.list(any(QueryWrapper.class))).thenReturn(Collections.emptyList());

            TunnelUpdateDto tunDto = new TunnelUpdateDto();
            tunDto.setId(3L);
            tunDto.setName("t-main");
            tunDto.setFlow(1);
            tunDto.setTrafficRatio(BigDecimal.ONE);
            tunDto.setProtocol("tls");
            tunDto.setTcpListenAddr("0.0.0.0");
            tunDto.setUdpListenAddr("0.0.0.0");
            tunDto.setInterfaceName("");

            R tunRes = tunnelSvc.updateTunnel(tunDto);
            assertEquals(0, tunRes.getCode());
            ArgumentCaptor<Wrapper<Tunnel>> tunWrap = ArgumentCaptor.forClass(Wrapper.class);
            verify(tunnelMapper).update(isNull(), tunWrap.capture());
            assertTrue(tunWrap.getValue().getSqlSet().contains("interface_name="));

            // 3) NodeServiceImpl.updateNode 清空 domain -> 显式置 NULL
            NodeServiceImpl nodeSvc = spy(new NodeServiceImpl());
            NodeMapper nodeMapper = mock(NodeMapper.class);
            ReflectionTestUtils.setField(nodeSvc, "baseMapper", nodeMapper);
            ReflectionTestUtils.setField(nodeSvc, "tunnelService", tunnelService);
            when(tunnelService.list(any(QueryWrapper.class))).thenReturn(Collections.emptyList());

            Node existingNode = new Node();
            existingNode.setId(nodeId);
            existingNode.setDomain("old.example.com");
            existingNode.setStatus(0);
            doReturn(existingNode).when(nodeSvc).getById(nodeId);
            doReturn(true).when(nodeSvc).updateById(any(Node.class));
            when(nodeMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

            NodeUpdateDto nodeDto = new NodeUpdateDto();
            nodeDto.setId(nodeId);
            nodeDto.setName("hk-1");
            nodeDto.setIp("203.0.113.1");
            nodeDto.setServerIp("203.0.113.1");
            nodeDto.setDomain("   "); // 清空连接域名
            nodeDto.setPortSta(10000);
            nodeDto.setPortEnd(50000);

            R nodeRes = nodeSvc.updateNode(nodeDto);
            assertEquals(0, nodeRes.getCode());
            ArgumentCaptor<Wrapper<Node>> nodeWrap = ArgumentCaptor.forClass(Wrapper.class);
            verify(nodeMapper).update(isNull(), nodeWrap.capture());
            assertTrue(nodeWrap.getValue().getSqlSet().toLowerCase().contains("domain="));

            // 4) SpeedLimitServiceImpl.updateSpeedLimit 解绑隧道 -> 显式置 NULL 并清理旧节点限速器
            SpeedLimitServiceImpl speedSvc = spy(new SpeedLimitServiceImpl());
            SpeedLimitMapper speedMapper = mock(SpeedLimitMapper.class);
            ReflectionTestUtils.setField(speedSvc, "baseMapper", speedMapper);
            ReflectionTestUtils.setField(speedSvc, "tunnelService", tunnelService);
            ReflectionTestUtils.setField(speedSvc, "nodeService", nodeService);

            SpeedLimit existingLimit = new SpeedLimit();
            existingLimit.setId(9L);
            existingLimit.setName("vip-limit");
            existingLimit.setSpeed(50);
            existingLimit.setTunnelId(3L);
            existingLimit.setTunnelName("t-main");
            doReturn(existingLimit).when(speedSvc).getById(9L);
            doReturn(true).when(speedSvc).updateById(any(SpeedLimit.class));
            when(speedMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
            when(tunnelService.getById(3L)).thenReturn(t);
            when(nodeService.getById(nodeId)).thenReturn(n);

            SpeedLimitUpdateDto slDto = new SpeedLimitUpdateDto();
            slDto.setId(9L);
            slDto.setName("vip-limit");
            slDto.setSpeed(50);
            slDto.setTunnelId(null);
            slDto.setTunnelName("");

            R slRes = speedSvc.updateSpeedLimit(slDto);
            assertEquals(0, slRes.getCode());
            ArgumentCaptor<Wrapper<SpeedLimit>> slWrap = ArgumentCaptor.forClass(Wrapper.class);
            verify(speedMapper).update(isNull(), slWrap.capture());
            String slSqlSet = slWrap.getValue().getSqlSet().toLowerCase();
            assertTrue(slSqlSet.contains("tunnel_id=") && slSqlSet.contains("tunnel_name="));
        }
    }

    @Test
    void inboundPortValidationCollisionPreventionAndDisjointNodePortRangeAllocation() throws Exception {
        long nodeId = 95002L;
        InboundServiceImpl svc = spy(new InboundServiceImpl());
        InboundMapper inboundMapper = mock(InboundMapper.class);
        NodeMapper nodeMapper = mock(NodeMapper.class);
        TunnelMapper tunnelMapper = mock(TunnelMapper.class);
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        ForwardService forwardService = mock(ForwardService.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        LandingMapper landingMapper = mock(LandingMapper.class);

        ReflectionTestUtils.setField(svc, "baseMapper", inboundMapper);

        ReflectionTestUtils.setField(svc, "nodeMapper", nodeMapper);
        ReflectionTestUtils.setField(svc, "tunnelMapper", tunnelMapper);
        ReflectionTestUtils.setField(svc, "forwardMapper", forwardMapper);
        ReflectionTestUtils.setField(svc, "forwardService", forwardService);
        ReflectionTestUtils.setField(svc, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(svc, "userMapper", userMapper);
        ReflectionTestUtils.setField(svc, "landingMapper", landingMapper);

        // 节点允许端口范围 [50000, 50005]，与传统硬编码 [20000, 39999] 完全不相交
        Node disjointNode = new Node();
        disjointNode.setId(nodeId);
        disjointNode.setName("disjoint-node");
        disjointNode.setServerIp("203.0.113.50");
        disjointNode.setPortSta(50000);
        disjointNode.setPortEnd(50005);
        disjointNode.setStatus(1);
        when(nodeMapper.selectById(nodeId)).thenReturn(disjointNode);

        Inbound existing65535 = new Inbound();
        existing65535.setId(1L);
        existing65535.setNodeId(nodeId);
        existing65535.setProtocol("anytls");
        existing65535.setListenPort(65535);
        doReturn(Collections.singletonList(existing65535)).when(svc).list(any(QueryWrapper.class));

        Tunnel nodeTunnel = new Tunnel();
        nodeTunnel.setId(7L);
        nodeTunnel.setInNodeId(nodeId);
        nodeTunnel.setType(1);
        nodeTunnel.setName("inbound-tunnel-node" + nodeId);
        nodeTunnel.setTcpListenAddr("0.0.0.0");
        nodeTunnel.setUdpListenAddr("0.0.0.0");
        when(tunnelMapper.selectList(any(QueryWrapper.class))).thenAnswer(inv -> {
            QueryWrapper<Tunnel> qw = inv.getArgument(0);
            return qw.getSqlSegment().contains("in_node_id")
                    ? Collections.singletonList(nodeTunnel) : Collections.emptyList();
        });
        when(tunnelMapper.selectOne(any(QueryWrapper.class))).thenReturn(nodeTunnel);

        Forward occupiedFwd = new Forward();
        occupiedFwd.setId(300L);
        occupiedFwd.setInPort(50000);
        when(forwardMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.singletonList(occupiedFwd));

        // 1) 越界端口拦截
        InboundDto overMax = new InboundDto();
        overMax.setNodeId(nodeId);
        overMax.setProtocol("anytls");
        overMax.setListenPort(70000);
        assertEquals("监听端口必须在 1-65535 范围内", svc.createInbound(overMax).getMsg());

        // 2) 同节点入站端口与转发占用端口冲突拦截
        InboundDto collideInbound = new InboundDto();
        collideInbound.setNodeId(nodeId);
        collideInbound.setProtocol("anytls");
        collideInbound.setListenPort(65535);
        assertTrue(svc.createInbound(collideInbound).getMsg().contains("已被当前节点其他协议或转发占用"));

        InboundDto collideFwd = new InboundDto();
        collideFwd.setNodeId(nodeId);
        collideFwd.setProtocol("anytls");
        collideFwd.setListenPort(50000);
        assertTrue(svc.createInbound(collideFwd).getMsg().contains("已被当前节点其他协议或转发占用"));

        // 3) 当存在 65535 入站时，自动分配回绕至 40000（绝不越界成 65536），且清洗 vmess wsPath / wsHost
        try (MockOnlineNode ignored = new MockOnlineNode(nodeId, req -> {
            JSONObject ok = new JSONObject();
            ok.put("message", "OK");
            return ok;
        })) {
            doAnswer(inv -> {
                Inbound saved = inv.getArgument(0);
                saved.setId(2L);
                return true;
            }).when(svc).save(any(Inbound.class));

            InboundDto vmessWs = new InboundDto();
            vmessWs.setNodeId(nodeId);
            vmessWs.setProtocol("vmess");
            vmessWs.setTransport("ws");
            vmessWs.setWsPath("api/v1#evil\r\n");
            vmessWs.setWsHost("cdn.example.com/bad?x=1#y");
            R createdRes = svc.createInbound(vmessWs);
            assertEquals(0, createdRes.getCode());
            Inbound created = (Inbound) createdRes.getData();
            assertEquals(40000, created.getListenPort(), "存在 65535 入站时自动分配端口必须安全回绕至 40000");
            JSONObject cfg = JSON.parseObject(created.getConfigJson());
            assertEquals("/api/v1evil", cfg.getString("path"));
            assertEquals("cdn.example.combadx=1y", cfg.getString("host"));

            // 4) 不相交端口范围 [50000, 50005]（且 50000 已占用）下分配用户自动命中 50001
            doReturn(created).when(svc).getById(2L);
            User u = new User();
            u.setId(8L);
            u.setUser("bob");
            u.setStatus(1);
            when(userMapper.selectById(8L)).thenReturn(u);
            when(inboundUserMapper.selectOne(any(QueryWrapper.class))).thenReturn(null);
            when(inboundUserMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.emptyList());
            when(tunnelMapper.selectList(any(QueryWrapper.class))).thenAnswer(inv -> {
                QueryWrapper<Tunnel> qw = inv.getArgument(0);
                return qw.getSqlSegment().contains("in_node_id")
                        ? Collections.singletonList(nodeTunnel) : Collections.emptyList();
            });
            when(forwardService.createForwardForUser(any(), eq(8), eq("bob"))).thenAnswer(inv -> {
                com.admin.common.dto.ForwardDto fdto = inv.getArgument(0);
                Forward f = new Forward();
                f.setId(901L);
                f.setInPort(fdto.getInPort());
                return R.ok(f);
            });

            InboundUserDto assignDto = new InboundUserDto();
            assignDto.setInboundId(2L);
            assignDto.setUserId(8L);
            R assignRes = svc.assignUser(assignDto);
            assertEquals(0, assignRes.getCode());
            JSONObject assignData = (JSONObject) assignRes.getData();
            assertEquals(50001, assignData.getIntValue("port"), "应在节点允许的 [50000,50005] 范围内避开已占用的 50000 选出 50001");
        }
    }

    @Test
    void singboxDirtyTrackingReconnectCompensationAndBatchDeleteSinglePush() throws Exception {
        long nodeId = 95003L;
        InboundServiceImpl svc = spy(new InboundServiceImpl());
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        ForwardService forwardService = mock(ForwardService.class);
        LandingMapper landingMapper = mock(LandingMapper.class);
        UserNodeNameStore nodeNameStore = mock(UserNodeNameStore.class);

        ReflectionTestUtils.setField(svc, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(svc, "forwardMapper", forwardMapper);
        ReflectionTestUtils.setField(svc, "forwardService", forwardService);
        ReflectionTestUtils.setField(svc, "landingMapper", landingMapper);
        ReflectionTestUtils.setField(svc, "nodeNameStore", nodeNameStore);
        svc.registerReconnectCompensation();

        Inbound in1 = new Inbound();
        in1.setId(11L);
        in1.setNodeId(nodeId);
        in1.setProtocol("anytls");
        in1.setListenPort(40011);
        in1.setTag("in-95003-40011");

        Inbound in2 = new Inbound();
        in2.setId(12L);
        in2.setNodeId(nodeId);
        in2.setProtocol("hysteria2");
        in2.setListenPort(40012);
        in2.setTag("in-95003-40012");

        doReturn(Arrays.asList(in1, in2)).when(svc).list(any(QueryWrapper.class));
        when(inboundUserMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.emptyList());

        // 1) 节点离线时推送失败 -> 自动打上 dirty 标记
        R offlinePush = svc.pushNodeConfig(nodeId);
        assertNotEquals(0, offlinePush.getCode());
        assertTrue(InboundServiceImpl.isSingboxDirty(nodeId), "离线推送失败后节点必须被标记为待补偿脏状态");

        // 2) 节点重连上线 -> WebSocketServer 重连钩子自动异步补推 SetSingboxConfig 并清除 dirty 标记
        CountDownLatch pushedOnReconnect = new CountDownLatch(1);
        AtomicInteger setSingboxCalls = new AtomicInteger(0);
        try (MockOnlineNode online = new MockOnlineNode(nodeId, req -> {
            if ("SetSingboxConfig".equals(req.getString("type"))) {
                setSingboxCalls.incrementAndGet();
                pushedOnReconnect.countDown();
            }
            JSONObject ok = new JSONObject();
            ok.put("message", "OK");
            return ok;
        })) {
            assertTrue(pushedOnReconnect.await(3, TimeUnit.SECONDS), "节点重连后应在后台自动触发 SetSingboxConfig 补偿");
            // 等待异步回调完成移除脏标记
            long deadline = System.currentTimeMillis() + 2000L;
            while (InboundServiceImpl.isSingboxDirty(nodeId) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertFalse(InboundServiceImpl.isSingboxDirty(nodeId), "重连补推成功后应自动清除脏标记");
            assertEquals(1, setSingboxCalls.get());

            // 3) 批量清空同一节点多个协议 -> 只在末尾触发 1 次 SetSingboxConfig，避免逐条重启触发 systemd 限流
            setSingboxCalls.set(0);
            doReturn(in1).when(svc).getById(11L);
            doReturn(in2).when(svc).getById(12L);
            doReturn(true).when(svc).removeById(anyLong());

            R clearRes = svc.deleteInboundsByNode(nodeId, false, null);
            assertEquals(0, clearRes.getCode());
            assertEquals(1, setSingboxCalls.get(), "批量清空多条协议只应下发 1 次 SetSingboxConfig");
        }
    }

    @Test
    void accountMasterGateAndAutoPauseResumeStateMachineIntegrity() throws Exception {
        // 1) InboundServiceImpl.updateLine & setLineStatus: 账号被停用时严禁越过账号总闸拉起 gost，但应登记进 accountPauseStore
        InboundServiceImpl svc = spy(new InboundServiceImpl());
        InboundLineMapper inboundLineMapper = mock(InboundLineMapper.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        ForwardService forwardService = mock(ForwardService.class);
        UserMapper userMapper = mock(UserMapper.class);
        SpeedLimitService speedLimitService = mock(SpeedLimitService.class);
        AccountPauseStore accountPauseStore = mock(AccountPauseStore.class);

        ReflectionTestUtils.setField(svc, "inboundLineMapper", inboundLineMapper);
        ReflectionTestUtils.setField(svc, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(svc, "forwardMapper", forwardMapper);
        ReflectionTestUtils.setField(svc, "forwardService", forwardService);
        ReflectionTestUtils.setField(svc, "userMapper", userMapper);
        ReflectionTestUtils.setField(svc, "speedLimitService", speedLimitService);
        ReflectionTestUtils.setField(svc, "accountPauseStore", accountPauseStore);

        long futureExp = System.currentTimeMillis() + 86_400_000L;
        InboundLine line = new InboundLine();
        line.setId(21L);
        line.setUserId(5L);
        line.setNodeId(100L);
        line.setStatus(0);
        line.setExpTime(System.currentTimeMillis() - 10_000L);
        when(inboundLineMapper.selectOne(any(QueryWrapper.class))).thenReturn(line);

        Inbound in = new Inbound();
        in.setId(31L);
        in.setNodeId(100L);
        doReturn(in).when(svc).getById(31L);

        InboundUser iu = new InboundUser();
        iu.setId(41L);
        iu.setUserId(5L);
        iu.setInboundId(31L);
        iu.setGostForwardId(501L);
        when(inboundUserMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.singletonList(iu));

        Forward pausedFwd = new Forward();
        pausedFwd.setId(501L);
        pausedFwd.setUserId(5);
        pausedFwd.setStatus(0);
        pausedFwd.setInFlow(100L);
        pausedFwd.setOutFlow(100L);
        when(forwardService.getById(501L)).thenReturn(pausedFwd);
        when(forwardMapper.selectById(501L)).thenReturn(pausedFwd);

        // 先测未续期直接点启用 -> 必须拒绝启用已到期线路
        R enableExpired = svc.setLineStatus(5L, 100L, null, 1);
        assertNotEquals(0, enableExpired.getCode());
        assertTrue(enableExpired.getMsg().contains("已到期"));

        // 账号处于停用状态(status=0)时给单条线路续期 -> 线路改回 status=1，但不拉起 gost，且重推过的转发保持暂停并记入 accountPauseStore
        User disabledOwner = new User();
        disabledOwner.setId(5L);
        disabledOwner.setUser("charlie");
        disabledOwner.setRoleId(1);
        disabledOwner.setStatus(0);
        when(userMapper.selectById(5L)).thenReturn(disabledOwner);

        R renewUnderBlockedAccount = svc.updateLine(5L, 100L, null, 100L, futureExp, null);
        assertEquals(0, renewUnderBlockedAccount.getCode());
        JSONObject renewData = (JSONObject) renewUnderBlockedAccount.getData();
        assertEquals(1, renewData.getIntValue("status"));
        assertFalse(renewData.getBooleanValue("resumed"), "账号总闸关闭时续费单条线路不得直接标记为已恢复运行");
        verify(forwardService, never()).resumeForward(501L);
        verify(forwardService).pauseForward(501L);
        verify(accountPauseStore).record(eq(pausedFwd), eq(AccountPauseStore.REASON_DISABLED));

        // 2) CheckExpiryAsync: 跳过管理员 + 主动巡检总流量超额账号 + 精确命中 UserTunnel 服务名 {fid}_{uid}_{utId}
        long nodeId = 95004L;
        List<String> pausedServiceNames = new CopyOnWriteArrayList<>();
        try (MockOnlineNode ignored = new MockOnlineNode(nodeId, req -> {
            if ("PauseService".equals(req.getString("type"))) {
                JSONArray svcs = req.getJSONObject("data") != null
                        ? req.getJSONObject("data").getJSONArray("services")
                        : req.getJSONArray("services");
                if (svcs != null) {
                    for (int i = 0; i < svcs.size(); i++) {
                        pausedServiceNames.add(svcs.getString(i));
                    }
                }
            }
            JSONObject ok = new JSONObject();
            ok.put("message", "OK");
            return ok;
        })) {
            CheckExpiryAsync task = new CheckExpiryAsync();
            UserService mockUs = mock(UserService.class);
            ForwardService mockFs = mock(ForwardService.class);
            TunnelService mockTs = mock(TunnelService.class);
            UserTunnelService mockUts = mock(UserTunnelService.class);
            InboundLineMapper mockIlm = mock(InboundLineMapper.class);
            InboundUserMapper mockIum = mock(InboundUserMapper.class);
            InboundMapper mockIm = mock(InboundMapper.class);
            AccountPauseStore mockAps = mock(AccountPauseStore.class);
            AccountLineResume mockAlr = mock(AccountLineResume.class);

            ReflectionTestUtils.setField(task, "userService", mockUs);
            ReflectionTestUtils.setField(task, "forwardService", mockFs);
            ReflectionTestUtils.setField(task, "tunnelService", mockTs);
            ReflectionTestUtils.setField(task, "userTunnelService", mockUts);
            ReflectionTestUtils.setField(task, "inboundLineMapper", mockIlm);
            ReflectionTestUtils.setField(task, "inboundUserMapper", mockIum);
            ReflectionTestUtils.setField(task, "inboundMapper", mockIm);
            ReflectionTestUtils.setField(task, "accountPauseStore", mockAps);
            ReflectionTestUtils.setField(task, "accountLineResume", mockAlr);

            User admin = new User();
            admin.setId(1L);
            admin.setRoleId(0);
            admin.setStatus(1);
            admin.setFlow(1L);
            admin.setInFlow(10L * 1024 * 1024 * 1024);

            User overFlowUser = new User();
            overFlowUser.setId(9L);
            overFlowUser.setUser("dave");
            overFlowUser.setRoleId(1);
            overFlowUser.setStatus(1);
            overFlowUser.setFlow(1L); // 1 GB 配额
            overFlowUser.setInFlow(2L * 1024 * 1024 * 1024); // 已用 2 GB
            overFlowUser.setOutFlow(0L);
            when(mockUs.list()).thenReturn(Arrays.asList(admin, overFlowUser));

            Forward manualFwd = new Forward();
            manualFwd.setId(88L);
            manualFwd.setUserId(9);
            manualFwd.setTunnelId(4);
            manualFwd.setStatus(1);
            when(mockFs.list(any(QueryWrapper.class))).thenReturn(Collections.singletonList(manualFwd));

            Tunnel manualTunnel = new Tunnel();
            manualTunnel.setId(4L);
            manualTunnel.setType(1);
            manualTunnel.setInNodeId(nodeId);
            when(mockTs.getById(4)).thenReturn(manualTunnel);

            UserTunnel ut = new UserTunnel();
            ut.setId(17);
            ut.setUserId(9);
            ut.setTunnelId(4);
            when(mockUts.getOne(any(QueryWrapper.class))).thenReturn(ut);
            when(mockIlm.selectList(any())).thenReturn(Collections.emptyList());
            when(mockAps.userIds()).thenReturn(Collections.emptyList());

            task.run();

            assertTrue(pausedServiceNames.contains("88_9_17_tcp"), "账号巡检应按真实 UserTunnel 服务名 88_9_17 暂停手工转发: " + pausedServiceNames);
            verify(mockFs).updateById(argThat(f -> f.getId().equals(88L) && Integer.valueOf(0).equals(f.getStatus())));
            verify(mockAps).record(eq(manualFwd), eq(AccountPauseStore.REASON_FLOW));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void subscriptionEnginesHandleIpv6BracketsYamlAmbiguousScalarsUriEncodingRelayGuardAndQxFallback() {
        // 1) IPv6 方括号剥离与包裹一致性
        assertSame("203.0.113.5", SingboxUtil.uriHost("203.0.113.5"));
        assertEquals("203.0.113.5", SingboxUtil.uriHost(" 203.0.113.5 "));
        assertEquals("[2001:db8::1]", SingboxUtil.uriHost(" [2001:db8::1] "));
        assertEquals("[2001:db8::1]", SingboxUtil.uriHost("[[2001:db8::1]]"));
        assertEquals("2001:db8::1", SingboxUtil.bareHost(" [2001:db8::1] "));

        String vmessB64 = SingboxUtil.buildVmessLink("u-1", "[2001:db8::9]", 443, "HK-v6").substring("vmess://".length());
        JSONObject vmessJson = JSON.parseObject(new String(Base64.getDecoder().decode(vmessB64), StandardCharsets.UTF_8));
        assertEquals("2001:db8::9", vmessJson.getString("add"), "VMess JSON add 字段必须为不带方括号的裸 IPv6");

        Map<String, Object> clashV6 = ClashUtil.toProxy("vless", "HK-v6", "[2001:db8::9]", 443,
                "u-1", null, "www.apple.com", "pk", "123456e7", null);
        assertNotNull(clashV6);
        assertEquals("2001:db8::9", clashV6.get("server"), "Clash server 字段必须为不带方括号的裸 IPv6");

        // 2) URI 特殊字符编码（密码/pbk/sni 含 @ : # ? & + / = 空格）不破坏 URI 结构
        String specialTrojan = SingboxUtil.buildTrojanRealityLink(
                "p@ss:w#rd?1&2", "2001:db8::1", 20443, "www.apple.com", "ab+cd/ef=", "123456e7", "节点#1");
        assertTrue(specialTrojan.startsWith("trojan://p%40ss%3Aw%23rd%3F1%262@[2001:db8::1]:20443?"));
        assertTrue(specialTrojan.contains("&pbk=ab%2Bcd%2Fef%3D&sid=123456e7&type=tcp#"));

        // 3) Clash YAML 科学计数法 short-id("123456e7")、纯数字密码("12345678")、布尔/空值关键字与特殊符号全部反序列化为 String
        List<Map<String, Object>> proxies = new ArrayList<>();
        proxies.add(ClashUtil.toProxy("vless", "yes", "[2001:db8::1]", 20001,
                "11111111-1111-1111-1111-111111111111", null, "www.apple.com", "pubKey+1/=", "123456e7", null));
        proxies.add(ClashUtil.toProxy("trojan", "- [HK]: #1 \"quote\" 'single' \\slash", "203.0.113.8", 20002,
                null, "12345678", "true", "pubKey2", "00001234", null));
        proxies.add(ClashUtil.toProxy("hysteria2", "~", "203.0.113.9", 20003,
                null, "null", "off", null, null, null));

        String yamlText = ClashUtil.buildConfig(proxies);
        Map<String, Object> parsedYaml = new Yaml().load(yamlText);
        List<Map<String, Object>> loadedProxies = (List<Map<String, Object>>) parsedYaml.get("proxies");
        assertEquals(3, loadedProxies.size());

        Map<String, Object> p0 = loadedProxies.get(0);
        assertInstanceOf(String.class, p0.get("name"));
        assertEquals("yes", p0.get("name"));
        assertEquals("2001:db8::1", p0.get("server"));
        Map<String, Object> r0 = (Map<String, Object>) p0.get("reality-opts");
        assertInstanceOf(String.class, r0.get("short-id"), "科学计数法形态的 8 位 hex short-id 必须保持 String 类型");
        assertEquals("123456e7", r0.get("short-id"));

        Map<String, Object> p1 = loadedProxies.get(1);
        assertEquals("- [HK]: #1 \"quote\" 'single' \\slash", p1.get("name"));
        assertInstanceOf(String.class, p1.get("password"));
        assertEquals("12345678", p1.get("password"));
        assertInstanceOf(String.class, p1.get("sni"));
        assertEquals("true", p1.get("sni"));
        Map<String, Object> r1 = (Map<String, Object>) p1.get("reality-opts");
        assertInstanceOf(String.class, r1.get("short-id"));
        assertEquals("00001234", r1.get("short-id"));

        Map<String, Object> p2 = loadedProxies.get(2);
        assertInstanceOf(String.class, p2.get("name"));
        assertEquals("~", p2.get("name"));
        assertInstanceOf(String.class, p2.get("password"));
        assertEquals("null", p2.get("password"));
        assertInstanceOf(String.class, p2.get("sni"));
        assertEquals("off", p2.get("sni"));

        // 4) SingboxUtil.buildNodeConfig: 中转入站若缺失/损坏落地 JSON 必须拒绝下发该入站（绝不能静默走 direct 泄漏出口 IP）
        Inbound brokenRelay = new Inbound();
        brokenRelay.setId(1L);
        brokenRelay.setTag("in-1-40001");
        brokenRelay.setProtocol("anytls");
        brokenRelay.setListenPort(40001);
        brokenRelay.setLandingId(99L);

        Inbound healthyDirect = new Inbound();
        healthyDirect.setId(2L);
        healthyDirect.setTag("in-1-40002");
        healthyDirect.setProtocol("anytls");
        healthyDirect.setListenPort(40002);

        Inbound dupPortInbound = new Inbound();
        dupPortInbound.setId(3L);
        dupPortInbound.setTag("in-1-40002-dup");
        dupPortInbound.setProtocol("hysteria2");
        dupPortInbound.setListenPort(40002); // 同端口冲突

        Map<Long, String> brokenLandings = new HashMap<>();
        brokenLandings.put(99L, "{corrupted-json");
        JSONObject nodeCfg = SingboxUtil.buildNodeConfig(
                Arrays.asList(brokenRelay, healthyDirect, dupPortInbound), Collections.emptyMap(), brokenLandings);
        JSONArray builtInbounds = nodeCfg.getJSONArray("inbounds");
        assertEquals(1, builtInbounds.size(), "损坏落地的入站与重复端口入站应被安全隔离，只保留健康直连入站");
        assertEquals("in-1-40002", builtInbounds.getJSONObject(0).getString("tag"));

        // 5) quantumultXAllowed 支持首尾空白清洗与 inbound_user.sub_token 兜底反查
        InboundServiceImpl svc = new InboundServiceImpl();
        UserMapper userMapper = mock(UserMapper.class);
        InboundLineMapper inboundLineMapper = mock(InboundLineMapper.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        ReflectionTestUtils.setField(svc, "userMapper", userMapper);
        ReflectionTestUtils.setField(svc, "inboundLineMapper", inboundLineMapper);
        ReflectionTestUtils.setField(svc, "inboundUserMapper", inboundUserMapper);

        String legacyToken = "abcdef0123456789abcdef0123456789";
        when(userMapper.selectOne(any())).thenReturn(null);
        when(inboundLineMapper.selectOne(any())).thenReturn(null);
        InboundUser legacyIu = new InboundUser();
        legacyIu.setUserId(15L);
        legacyIu.setSubToken(legacyToken);
        when(inboundUserMapper.selectOne(any())).thenReturn(legacyIu);

        User qxUser = new User();
        qxUser.setId(15L);
        qxUser.setStatus(1);
        qxUser.setQuantumultXEnabled(1);
        when(userMapper.selectById(15L)).thenReturn(qxUser);

        assertTrue(svc.quantumultXAllowed("  " + legacyToken + "  "));
    }

    @Test
    void batchPreloadingEliminatesNPlusOneQueriesAndRemovesLongTransactions() throws Exception {
        // 1) 校验 updateLine / setLineStatus / deleteLine 已剥离持有数据库连接的 @Transactional
        Method mUpdateLine = InboundServiceImpl.class.getMethod(
                "updateLine", Long.class, Long.class, Long.class, Long.class, Long.class, Integer.class);
        Method mSetLineStatus = InboundServiceImpl.class.getMethod(
                "setLineStatus", Long.class, Long.class, Long.class, Integer.class);
        Method mDeleteLine = InboundServiceImpl.class.getMethod(
                "deleteLine", Long.class, Long.class, Long.class);
        assertNull(mUpdateLine.getAnnotation(Transactional.class), "updateLine 包含远程 WebSocket 调用，不得包裹 @Transactional");
        assertNull(mSetLineStatus.getAnnotation(Transactional.class), "setLineStatus 包含远程 WebSocket 调用，不得包裹 @Transactional");
        assertNull(mDeleteLine.getAnnotation(Transactional.class), "deleteLine 包含远程 WebSocket 调用，不得包裹 @Transactional");

        // 2) 验证 getNodeUsers 面对多用户 × 多协议时走批量查询而非 N+1 selectById
        InboundServiceImpl svc = spy(new InboundServiceImpl());
        InboundMapper inboundMapper = mock(InboundMapper.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        InboundLineMapper inboundLineMapper = mock(InboundLineMapper.class);
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        NodeMapper nodeMapper = mock(NodeMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        LandingMapper landingMapper = mock(LandingMapper.class);
        TunnelMapper tunnelMapper = mock(TunnelMapper.class);
        UserNodeNameStore nodeNameStore = mock(UserNodeNameStore.class);

        ReflectionTestUtils.setField(svc, "baseMapper", inboundMapper);
        ReflectionTestUtils.setField(svc, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(svc, "inboundLineMapper", inboundLineMapper);
        ReflectionTestUtils.setField(svc, "forwardMapper", forwardMapper);
        ReflectionTestUtils.setField(svc, "nodeMapper", nodeMapper);
        ReflectionTestUtils.setField(svc, "userMapper", userMapper);
        ReflectionTestUtils.setField(svc, "landingMapper", landingMapper);
        ReflectionTestUtils.setField(svc, "tunnelMapper", tunnelMapper);
        ReflectionTestUtils.setField(svc, "nodeNameStore", nodeNameStore);
        when(nodeNameStore.load(anyLong())).thenReturn(SubNames.UserNames.EMPTY);

        Node node1 = new Node();
        node1.setId(1L);
        node1.setName("JP-1");
        node1.setServerIp("203.0.113.11");
        when(nodeMapper.selectById(1L)).thenReturn(node1);

        Inbound ib1 = new Inbound();
        ib1.setId(101L);
        ib1.setNodeId(1L);
        ib1.setProtocol("vless");
        ib1.setSni("www.apple.com");
        ib1.setPublicKey("pk1");
        ib1.setShortId("abcd1234");

        Inbound ib2 = new Inbound();
        ib2.setId(102L);
        ib2.setNodeId(1L);
        ib2.setProtocol("hysteria2");
        ib2.setSni("www.bing.com");

        doReturn(Arrays.asList(ib1, ib2)).when(svc).list(any(QueryWrapper.class));
        when(inboundMapper.selectBatchIds(anyCollection())).thenReturn(Arrays.asList(ib1, ib2));

        List<InboundUser> nodeIus = new ArrayList<>();
        List<Forward> batchFwds = new ArrayList<>();
        List<User> batchUsers = new ArrayList<>();
        List<InboundLine> batchLines = new ArrayList<>();
        for (long u = 1; u <= 5; u++) {
            User usr = new User();
            usr.setId(u);
            usr.setUser("user-" + u);
            usr.setStatus(1);
            batchUsers.add(usr);

            InboundLine l = new InboundLine();
            l.setUserId(u);
            l.setNodeId(1L);
            l.setStatus(1);
            l.setSubToken("tok-" + u);
            batchLines.add(l);

            for (long idx = 0; idx < 2; idx++) {
                long fid = u * 100 + idx;
                Forward f = new Forward();
                f.setId(fid);
                f.setInPort((int) (20000 + fid));
                f.setInFlow(1024L);
                f.setOutFlow(2048L);
                batchFwds.add(f);

                InboundUser iu = new InboundUser();
                iu.setId(fid);
                iu.setUserId(u);
                iu.setInboundId(idx == 0 ? 101L : 102L);
                iu.setUuid("11111111-1111-1111-1111-11111111111" + u);
                iu.setPassword("pwd-" + u);
                iu.setGostForwardId(fid);
                iu.setSubToken("tok-" + u);
                iu.setStatus(1);
                nodeIus.add(iu);
            }
        }
        when(inboundUserMapper.selectList(any(QueryWrapper.class))).thenReturn(nodeIus);
        when(forwardMapper.selectBatchIds(anyCollection())).thenReturn(batchFwds);
        when(userMapper.selectBatchIds(anyCollection())).thenReturn(batchUsers);
        when(inboundLineMapper.selectList(any(QueryWrapper.class))).thenReturn(batchLines);

        R nodeUsersRes = svc.getNodeUsers(1L, null);
        assertEquals(0, nodeUsersRes.getCode());
        JSONArray arr = (JSONArray) nodeUsersRes.getData();
        assertEquals(5, arr.size());

        // 5 个用户 × 2 个协议 = 10 条记录：批量优化后严禁出现逐条 selectById N+1 调用
        verify(userMapper, never()).selectById(any());
        verify(forwardMapper, never()).selectById(any());
        verify(inboundLineMapper, never()).selectOne(any());
        verify(userMapper, times(1)).selectBatchIds(anyCollection());
        verify(forwardMapper, times(1)).selectBatchIds(anyCollection());
        verify(inboundLineMapper, times(1)).selectList(any(QueryWrapper.class));
    }
}
