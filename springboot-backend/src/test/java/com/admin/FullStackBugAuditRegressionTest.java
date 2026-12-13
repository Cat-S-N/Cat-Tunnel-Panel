package com.admin;

import com.admin.common.aop.LogAspect;
import com.admin.common.dto.FlowDto;
import com.admin.common.dto.GostDto;
import com.admin.common.exception.GlobalExceptionHandler;
import com.admin.common.exception.UnauthorizedException;
import com.admin.common.interceptor.JwtInterceptor;
import com.admin.common.lang.R;
import com.admin.common.task.AccountPauseStore;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.common.task.ResetFlowAsync;
import com.admin.common.task.StatisticsFlowAsync;
import com.admin.common.task.UserNodeNameStore;
import com.admin.common.utils.AlertNotifier;
import com.admin.common.utils.AuditLogStore;
import com.admin.common.utils.ClashUtil;
import com.admin.common.utils.IpUtils;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.LandingUtil;
import com.admin.common.utils.Md5Util;
import com.admin.common.utils.ProtocolForwards;
import com.admin.common.utils.SubAccessStore;
import com.admin.common.utils.VmessTlsIngress;
import com.admin.common.utils.WebSocketServer;
import com.admin.config.WebSocketInterceptor;
import com.admin.controller.FlowController;
import com.admin.controller.ForwardController;
import com.admin.controller.LandingController;
import com.admin.controller.NodeController;
import com.admin.controller.OpenApiController;
import com.admin.controller.SpeedLimitController;
import com.admin.controller.TunnelController;
import com.admin.controller.UserController;
import com.admin.controller.VersionController;
import com.admin.entity.Forward;
import com.admin.entity.Inbound;
import com.admin.entity.InboundLine;
import com.admin.entity.InboundUser;
import com.admin.entity.Landing;
import com.admin.entity.Node;
import com.admin.entity.SpeedLimit;
import com.admin.entity.StatisticsFlow;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.InboundLineMapper;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.InboundUserMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.SpeedLimitMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.monitor.ProbeService;
import com.admin.service.ForwardService;
import com.admin.service.InboundService;
import com.admin.service.LandingService;
import com.admin.service.NodeService;
import com.admin.service.StatisticsFlowService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.admin.service.UserTunnelService;
import com.admin.service.impl.ForwardServiceImpl;
import com.admin.service.impl.InboundServiceImpl;
import com.admin.service.impl.LandingServiceImpl;
import com.admin.service.impl.NodeServiceImpl;
import com.admin.service.impl.SpeedLimitServiceImpl;
import com.admin.service.impl.UserServiceImpl;
import com.admin.service.impl.UserTunnelServiceImpl;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.apache.catalina.connector.ClientAbortException;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.MethodParameter;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * 全栈 Bug 审计后端回归测试集：覆盖定时调度池、空值拆箱、线程池生命周期、鉴权与角色越权、
 * WebSocket 会话竞态/快速失败、订阅停用/到期拦截、协议解析边界及删除级联同步。
 */
class FullStackBugAuditRegressionTest {

    private static final String TEST_JWT_SECRET = "audit-regression-jwt-secret-2026";

    @BeforeEach
    void setUpJwt() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secretKey", TEST_JWT_SECRET);
        jwtUtil.init();
    }

    @AfterEach
    void tearDownContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    private String issueToken(long userId, int roleId) {
        User u = new User();
        u.setId(userId);
        u.setUser("u_" + userId);
        u.setRoleId(roleId);
        return JwtUtil.generateToken(u);
    }

    private void bindHttpToken(long userId, int roleId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", issueToken(userId, roleId));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @Test
    void adminApplicationProvidesMultiThreadedTaskSchedulerAndShutdownHooksExist() throws Exception {
        TaskScheduler bean = new AdminApplication().taskScheduler();
        assertNotNull(bean);
        assertTrue(bean instanceof ThreadPoolTaskScheduler);
        ThreadPoolTaskScheduler scheduler = (ThreadPoolTaskScheduler) bean;
        assertEquals("tms-sched-", scheduler.getThreadNamePrefix());

        for (Class<?> clazz : new Class<?>[]{
                ProbeService.class, AlertNotifier.class, AuditLogStore.class, SubAccessStore.class
        }) {
            boolean hasPreDestroy = Arrays.stream(clazz.getDeclaredMethods())
                    .anyMatch(m -> m.isAnnotationPresent(PreDestroy.class));
            assertTrue(hasPreDestroy, clazz.getSimpleName() + " 应包含 @PreDestroy 关闭线程池钩子");
        }

        AlertNotifier notifier = new AlertNotifier();
        notifier.shutdown();
        ExecutorService exec = (ExecutorService) ReflectionTestUtils.getField(notifier, "executor");
        assertNotNull(exec);
        assertTrue(exec.isShutdown());
    }

    @Test
    void statisticsFlowAsyncHandlesNullFlowsAndSkipsEmptyBatch() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                StatisticsFlow.class);
        StatisticsFlowAsync task = new StatisticsFlowAsync();
        UserService userService = mock(UserService.class);
        StatisticsFlowService statsService = mock(StatisticsFlowService.class);
        ReflectionTestUtils.setField(task, "userService", userService);
        ReflectionTestUtils.setField(task, "statisticsFlowService", statsService);

        // 空列表不触发 saveBatch
        when(userService.list()).thenReturn(Collections.emptyList());
        assertDoesNotThrow(task::statistics_flow);
        verify(statsService, never()).saveBatch(any());

        // 含 null 流量字段与 null 上次总流量的用户不抛 NPE
        User uNull = new User();
        uNull.setId(1L);
        uNull.setInFlow(null);
        uNull.setOutFlow(null);

        User uNormal = new User();
        uNormal.setId(2L);
        uNormal.setInFlow(1000L);
        uNormal.setOutFlow(2500L);

        User uInvalid = new User();
        uInvalid.setId(null);

        StatisticsFlow prevNullTotal = new StatisticsFlow();
        prevNullTotal.setTotalFlow(null);
        StatisticsFlow prevNormal = new StatisticsFlow();
        prevNormal.setTotalFlow(1500L);

        when(userService.list()).thenReturn(Arrays.asList(uNull, uNormal, uInvalid));
        when(statsService.getOne(any())).thenReturn(prevNullTotal, prevNormal);

        assertDoesNotThrow(task::statistics_flow);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<StatisticsFlow>> captor = ArgumentCaptor.forClass(List.class);
        verify(statsService).saveBatch(captor.capture());
        List<StatisticsFlow> saved = captor.getValue();
        assertEquals(2, saved.size());
        assertEquals(0L, saved.get(0).getFlow());
        assertEquals(0L, saved.get(0).getTotalFlow());
        assertEquals(2000L, saved.get(1).getFlow());
        assertEquals(3500L, saved.get(1).getTotalFlow());
    }

    @Test
    void resetFlowAsyncPreventsConcurrentReentrancy() {
        ResetFlowAsync task = new ResetFlowAsync();
        UserService userService = mock(UserService.class);
        ForwardService forwardService = mock(ForwardService.class);
        ReflectionTestUtils.setField(task, "userService", userService);
        ReflectionTestUtils.setField(task, "forwardService", forwardService);

        AtomicBoolean resetRunning = (AtomicBoolean) ReflectionTestUtils.getField(task, "resetRunning");
        AtomicBoolean expiryRunning = (AtomicBoolean) ReflectionTestUtils.getField(task, "forwardExpiryRunning");
        assertNotNull(resetRunning);
        assertNotNull(expiryRunning);

        resetRunning.set(true);
        expiryRunning.set(true);
        task.reset_flow();
        task.forwardExpiry();

        verifyNoInteractions(userService, forwardService);
    }

    @Test
    void globalExceptionHandlerRedactsSecretsAndHandlesEmptyBindingErrorsAndClientAbort() throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        R errRes = handler.Exception(new RuntimeException("DB failed: secret=my-super-secret-123"));
        assertEquals(-2, errRes.getCode());
        assertFalse(errRes.getMsg().contains("my-super-secret-123"), "返回给前端的异常消息必须脱敏敏感凭据");

        Method dummyMethod = OpenApiController.class.getDeclaredMethod(
                "create", String.class, String.class, String.class, HttpServletResponse.class);
        MethodParameter param = new MethodParameter(dummyMethod, 0);
        BeanPropertyBindingResult emptyBinding = new BeanPropertyBindingResult(new Object(), "target");
        MethodArgumentNotValidException validEx = new MethodArgumentNotValidException(param, emptyBinding);
        R validRes = assertDoesNotThrow(() -> handler.MethodArgumentNotValidException(validEx));
        assertEquals("请求参数校验失败", validRes.getMsg());

        assertDoesNotThrow(() -> handler.handleClientAbortException(new ClientAbortException("Broken pipe")));
    }

    @Test
    void logAspectSkipsServletResponseInMultiArgControllerMethods() throws Exception {
        LogAspect aspect = new LogAspect();
        Method dummyMethod = OpenApiController.class.getDeclaredMethod(
                "create", String.class, String.class, String.class, HttpServletResponse.class);

        JoinPoint jp = mock(JoinPoint.class);
        MethodSignature sig = mock(MethodSignature.class);
        when(jp.getSignature()).thenReturn(sig);
        when(sig.getParameterNames()).thenReturn(new String[]{"user", "pwd", "tunnel", "response"});
        when(jp.getArgs()).thenReturn(new Object[]{"alice", "pass123", "-1", new MockHttpServletResponse()});

        String serialized = ReflectionTestUtils.invokeMethod(aspect, "getRequestParams", jp);
        assertNotNull(serialized);
        assertTrue(serialized.contains("\"user\":\"alice\""));
        assertFalse(serialized.contains("获取参数失败"), "不得因 HttpServletResponse 触发序列化失败");
    }

    @Test
    void jwtInterceptorAndWebSocketInterceptorEnforceActiveUserAndSuperAdminBoundaries() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);

        // 1) JwtInterceptor 拦截已停用与已删除用户
        JwtInterceptor jwtInterceptor = new JwtInterceptor();
        ReflectionTestUtils.setField(jwtInterceptor, "userMapper", userMapper);

        User disabledUser = new User();
        disabledUser.setId(101L);
        disabledUser.setStatus(0);
        when(userMapper.selectById(101L)).thenReturn(disabledUser);
        when(userMapper.selectById(102L)).thenReturn(null);

        MockHttpServletRequest reqDisabled = new MockHttpServletRequest();
        reqDisabled.addHeader("Authorization", issueToken(101L, 1));
        assertThrows(UnauthorizedException.class,
                () -> jwtInterceptor.preHandle(reqDisabled, new MockHttpServletResponse(), new Object()));

        MockHttpServletRequest reqDeleted = new MockHttpServletRequest();
        reqDeleted.addHeader("Authorization", issueToken(102L, 0));
        assertThrows(UnauthorizedException.class,
                () -> jwtInterceptor.preHandle(reqDeleted, new MockHttpServletResponse(), new Object()));

        User activeUser = new User();
        activeUser.setId(103L);
        activeUser.setStatus(1);
        when(userMapper.selectById(103L)).thenReturn(activeUser);
        MockHttpServletRequest reqActive = new MockHttpServletRequest();
        reqActive.addHeader("Authorization", issueToken(103L, 1));
        assertTrue(jwtInterceptor.preHandle(reqActive, new MockHttpServletResponse(), new Object()));

        // 2) WebSocketInterceptor 拒绝普通用户、停用超管与空 secret 节点
        NodeService nodeService = mock(NodeService.class);
        WebSocketInterceptor wsInterceptor = new WebSocketInterceptor();
        ReflectionTestUtils.setField(wsInterceptor, "nodeService", nodeService);
        ReflectionTestUtils.setField(wsInterceptor, "userMapper", userMapper);

        MockHttpServletRequest blankNodeReq = new MockHttpServletRequest();
        blankNodeReq.setParameter("type", "1");
        blankNodeReq.setParameter("secret", "   ");
        assertFalse(wsInterceptor.beforeHandshake(
                new ServletServerHttpRequest(blankNodeReq), null, mock(WebSocketHandler.class), new HashMap<>()));
        verifyNoInteractions(nodeService);

        MockHttpServletRequest normalUserWs = new MockHttpServletRequest();
        normalUserWs.setParameter("type", "0");
        normalUserWs.setParameter("secret", issueToken(103L, 1));
        assertFalse(wsInterceptor.beforeHandshake(
                new ServletServerHttpRequest(normalUserWs), null, mock(WebSocketHandler.class), new HashMap<>()),
                "非超级管理员不得订阅全量节点实时监控 WebSocket");

        User disabledAdmin = new User();
        disabledAdmin.setId(104L);
        disabledAdmin.setRoleId(0);
        disabledAdmin.setStatus(0);
        when(userMapper.selectById(104L)).thenReturn(disabledAdmin);
        MockHttpServletRequest disabledAdminWs = new MockHttpServletRequest();
        disabledAdminWs.setParameter("type", "0");
        disabledAdminWs.setParameter("secret", issueToken(104L, 0));
        assertFalse(wsInterceptor.beforeHandshake(
                new ServletServerHttpRequest(disabledAdminWs), null, mock(WebSocketHandler.class), new HashMap<>()));

        User activeAdmin = new User();
        activeAdmin.setId(105L);
        activeAdmin.setRoleId(0);
        activeAdmin.setStatus(1);
        when(userMapper.selectById(105L)).thenReturn(activeAdmin);
        MockHttpServletRequest okAdminWs = new MockHttpServletRequest();
        okAdminWs.setParameter("type", "0");
        okAdminWs.setParameter("secret", issueToken(105L, 0));
        assertTrue(wsInterceptor.beforeHandshake(
                new ServletServerHttpRequest(okAdminWs), null, mock(WebSocketHandler.class), new HashMap<>()));
    }

    @Test
    void webSocketServerSendMsgFailsFastOnBrokenPipeAndPreservesReconnectedSession() throws Exception {
        @SuppressWarnings("unchecked")
        Map<Long, WebSocketSession> nodeSessions =
                (Map<Long, WebSocketSession>) ReflectionTestUtils.getField(WebSocketServer.class, "nodeSessions");
        @SuppressWarnings("unchecked")
        Map<String, CompletableFuture<GostDto>> pendingRequests =
                (Map<String, CompletableFuture<GostDto>>) ReflectionTestUtils.getField(WebSocketServer.class, "pendingRequests");
        assertNotNull(nodeSessions);
        assertNotNull(pendingRequests);

        long nodeId = 99881L;
        try {
            // 1) sendMessage 抛 IOException 时应立即返回 (<1s)，不傻等 10s，且清理 pendingRequests
            WebSocketSession broken = mock(WebSocketSession.class);
            Map<String, Object> attrs = new HashMap<>();
            attrs.put("id", String.valueOf(nodeId));
            attrs.put("type", "1");
            when(broken.getId()).thenReturn("broken-sess-1");
            when(broken.isOpen()).thenReturn(true);
            when(broken.getAttributes()).thenReturn(attrs);
            doThrow(new IOException("Broken pipe")).when(broken).sendMessage(any(TextMessage.class));

            nodeSessions.put(nodeId, broken);
            int beforePending = pendingRequests.size();
            long startMs = System.currentTimeMillis();
            GostDto res = WebSocketServer.send_msg(nodeId, new JSONObject(), "Ping");
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertTrue(elapsedMs < 2000L, "断流写失败应立即返回而非阻塞 10 秒超时，实际耗时: " + elapsedMs + "ms");
            assertNotNull(res.getMsg());
            assertTrue(res.getMsg().contains("发送消息失败"));
            assertEquals(beforePending, pendingRequests.size(), "失败后必须清理 pendingRequests");

            // 2) 旧会话判断断开期间若有新会话重连注册，不得误删新会话
            WebSocketSession stale = mock(WebSocketSession.class);
            WebSocketSession fresh = mock(WebSocketSession.class);
            when(stale.getId()).thenReturn("stale-sess");
            when(stale.isOpen()).thenAnswer(inv -> {
                nodeSessions.put(nodeId, fresh);
                return false;
            });
            nodeSessions.put(nodeId, stale);

            GostDto disconnectedRes = WebSocketServer.send_msg(nodeId, new JSONObject(), "Ping");
            assertEquals("节点连接已断开", disconnectedRes.getMsg());
            assertSame(fresh, nodeSessions.get(nodeId), "清理旧断开会话时不得误驱逐并发重连的新会话");
        } finally {
            nodeSessions.remove(nodeId);
        }
    }

    @Test
    void openApiSubStoreBlocksDisabledExpiredAccountsAndHandlesNullFlowsAndInvalidTunnel() {
        OpenApiController controller = new OpenApiController();
        UserService userService = mock(UserService.class);
        UserTunnelService userTunnelService = mock(UserTunnelService.class);
        ReflectionTestUtils.setField(controller, "userService", userService);
        ReflectionTestUtils.setField(controller, "userTunnelService", userTunnelService);

        User u = new User();
        u.setId(7L);
        u.setUser("bob");
        u.setPwd(Md5Util.md5("secret"));
        u.setStatus(0);
        when(userService.getOne(any())).thenReturn(u);

        // 停用用户拒绝返回配额头
        Object disabledRes = controller.create("bob", "secret", "-1", new MockHttpServletResponse());
        assertTrue(disabledRes instanceof R);
        assertNotEquals(0, ((R) disabledRes).getCode());

        // 到期用户拒绝
        u.setStatus(1);
        u.setExpTime(System.currentTimeMillis() - 60_000L);
        Object expiredRes = controller.create("bob", "secret", "-1", new MockHttpServletResponse());
        assertTrue(expiredRes instanceof R);
        assertNotEquals(0, ((R) expiredRes).getCode());

        // 正常用户但流量与配额字段为 null 时不抛 NPE
        u.setExpTime(null);
        u.setInFlow(null);
        u.setOutFlow(null);
        u.setFlow(null);
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        Object headerVal = controller.create("bob", "secret", "-1", okResp);
        assertEquals("upload=0; download=0; total=0; expire=0", headerVal);
        assertEquals("upload=0; download=0; total=0; expire=0", okResp.getHeader("subscription-userinfo"));

        // 非法非数字 tunnel 参数不抛 NumberFormatException
        Object badTunnelRes = controller.create("bob", "secret", "not-a-number", new MockHttpServletResponse());
        assertTrue(badTunnelRes instanceof R);
        assertEquals("隧道不存在", ((R) badTunnelRes).getMsg());

        // 已停用 UserTunnel 拒绝
        UserTunnel ut = new UserTunnel();
        ut.setId(9);
        ut.setUserId(7);
        ut.setStatus(0);
        when(userTunnelService.getById(9)).thenReturn(ut);
        Object disabledTunnelRes = controller.create("bob", "secret", "9", new MockHttpServletResponse());
        assertTrue(disabledTunnelRes instanceof R);
        assertNotEquals(0, ((R) disabledTunnelRes).getCode());
    }

    @Test
    void ipUtilsLandingUtilVmessTlsIngressAndClashUtilHandleEdgeInputsSafely() {
        // 1) IpUtils: 长度恰好为 15 的多级代理 IP 串 "1.1.1.1,2.2.2.2" 与前置 unknown
        MockHttpServletRequest shortChainReq = new MockHttpServletRequest();
        shortChainReq.addHeader("x-forwarded-for", "1.1.1.1,2.2.2.2");
        assertEquals(15, "1.1.1.1,2.2.2.2".length());
        assertEquals("1.1.1.1", IpUtils.getIpAddr(shortChainReq));

        MockHttpServletRequest unknownPrefixReq = new MockHttpServletRequest();
        unknownPrefixReq.addHeader("x-forwarded-for", "unknown, 8.8.8.8, 1.1.1.1");
        assertEquals("8.8.8.8", IpUtils.getIpAddr(unknownPrefixReq));

        // 2) LandingUtil: 拒绝缺端口 IPv6、非法端口 0/70000、缺 @ 凭据、空主机 vmess
        assertThrows(IllegalArgumentException.class, () -> LandingUtil.parse("vless://uuid@[2001:db8::1]"));
        assertThrows(IllegalArgumentException.class, () -> LandingUtil.parse("trojan://pwd@1.2.3.4:0"));
        assertThrows(IllegalArgumentException.class, () -> LandingUtil.parse("hy2://pwd@1.2.3.4:70000"));
        assertThrows(IllegalArgumentException.class, () -> LandingUtil.parse("vless://1.2.3.4:443"));
        String badVmess = "vmess://" + Base64.getEncoder().encodeToString(
                "{\"add\":\"1.2.3.4\",\"port\":\"0\",\"id\":\"u\"}".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> LandingUtil.parse(badVmess));
        LandingUtil.Parsed okIpv6 = LandingUtil.parse("vless://uuid-1@[2001:db8::1]:443?security=none");
        assertEquals("vless", okIpv6.type);
        assertEquals(443, okIpv6.outbound.getIntValue("server_port"));

        // 3) VmessTlsIngress: 支持 URL-safe 无填充 Base64 + #fragment，坏串原样返回不崩
        JSONObject cfg = new JSONObject();
        cfg.put("net", "ws");
        cfg.put("path", "/ws");
        cfg.put("tlsIngressHost", "cdn.example.com");
        cfg.put("tlsIngressPrefix", "/edge");
        String rawVmessJson = "{\"v\":\"2\",\"ps\":\"hk\",\"add\":\"10.0.0.1\",\"port\":\"10086\",\"id\":\"uuid\",\"net\":\"ws\",\"path\":\"/ws\"}";
        String urlSafeUnpadded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rawVmessJson.getBytes(StandardCharsets.UTF_8));
        String rewritten = VmessTlsIngress.applyLink("vmess://" + urlSafeUnpadded + "#HK-Node", cfg, 23456);
        assertTrue(rewritten.startsWith("vmess://"));
        JSONObject decoded = JSONObject.parseObject(new String(
                Base64.getDecoder().decode(rewritten.substring(8)), StandardCharsets.UTF_8));
        assertEquals("cdn.example.com", decoded.getString("add"));
        assertEquals("/edge/23456/ws", decoded.getString("path"));
        assertEquals("vmess://***not-base64***", VmessTlsIngress.applyLink("vmess://***not-base64***", cfg, 23456));

        // 4) ClashUtil.uniqueName: 剔除换行与控制字符
        Set<String> used = ClashUtil.newNameSet();
        String sanitized = ClashUtil.uniqueName("HK\r\nNode\t01", used);
        assertFalse(sanitized.contains("\r") || sanitized.contains("\n") || sanitized.contains("\t"));
        assertEquals("HK Node 01", sanitized);
    }

    @Test
    void inboundServiceStripsPrivateKeyBlocksDisabledSubscriptionsAndCleansOrphanLines() {
        InboundServiceImpl service = spy(new InboundServiceImpl());
        InboundMapper inboundMapper = mock(InboundMapper.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        InboundLineMapper inboundLineMapper = mock(InboundLineMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        UserNodeNameStore nodeNameStore = mock(UserNodeNameStore.class);

        ReflectionTestUtils.setField(service, "baseMapper", inboundMapper);
        ReflectionTestUtils.setField(service, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(service, "inboundLineMapper", inboundLineMapper);
        ReflectionTestUtils.setField(service, "userMapper", userMapper);
        ReflectionTestUtils.setField(service, "nodeNameStore", nodeNameStore);

        // 1) getInbounds 抹除 Reality privateKey
        Inbound reality = new Inbound();
        reality.setId(11L);
        reality.setProtocol("vless");
        reality.setPublicKey("pub-key");
        reality.setPrivateKey("priv-secret-key");
        doReturn(Collections.singletonList(reality)).when(service).list();

        R listRes = service.getInbounds();
        assertEquals(0, listRes.getCode());
        @SuppressWarnings("unchecked")
        List<Inbound> items = (List<Inbound>) listRes.getData();
        assertNull(items.get(0).getPrivateKey(), "列表接口严禁返回 Reality 私钥");
        assertEquals("pub-key", items.get(0).getPublicKey());

        // 2) 停用/超额用户的聚合订阅与单条线路订阅返回空内容
        User blockedUser = new User();
        blockedUser.setId(22L);
        blockedUser.setStatus(0);
        when(userMapper.selectOne(any())).thenReturn(blockedUser);
        assertEquals("", service.buildSubscription("agg-token-blocked"));
        assertTrue(service.buildClashSubscription("agg-token-blocked").contains("proxies: []"));

        when(userMapper.selectOne(any())).thenReturn(null);
        InboundUser iu = new InboundUser();
        iu.setId(33L);
        iu.setUserId(22L);
        iu.setInboundId(11L);
        iu.setGostForwardId(44L);
        iu.setStatus(1);
        when(inboundUserMapper.selectList(any())).thenReturn(Collections.singletonList(iu));
        when(userMapper.selectById(22L)).thenReturn(blockedUser);
        assertEquals("", service.buildSubscription("line-token-blocked"));
        assertTrue(service.buildClashSubscription("line-token-blocked").contains("proxies: []"));

        // 3) renameInbound 过滤换行符
        Inbound toRename = new Inbound();
        toRename.setId(11L);
        doReturn(toRename).when(service).getById(11L);
        doReturn(true).when(service).updateById(any(Inbound.class));
        service.renameInbound(11L, "JP\r\nLine\tA");
        assertEquals("JP Line A", toRename.getRemark());

        // 4) clearLineAliasIfEmpty 同步删除孤儿 InboundLine 记录
        when(inboundUserMapper.selectList(any())).thenReturn(Collections.emptyList());
        InboundLine orphan = new InboundLine();
        orphan.setId(77L);
        orphan.setUserId(22L);
        orphan.setNodeId(5L);
        when(inboundLineMapper.selectOne(any())).thenReturn(orphan);

        ReflectionTestUtils.invokeMethod(service, "clearLineAliasIfEmpty", 22L, 5L, null);
        verify(inboundLineMapper).deleteById(77L);
    }

    @Test
    void controllersEnforceFieldRedactionRoleRestrictionsAndNullParamSafety() {
        // 1) UserController.readAll 对节点管理员隐藏 allSubToken，对超管保留
        UserController userController = new UserController();
        UserService userService = mock(UserService.class);
        ReflectionTestUtils.setField(userController, "userService", userService);

        User target = new User();
        target.setId(9L);
        target.setAllSubToken("agg-secret-token");
        when(userService.getAllUsers()).thenAnswer(inv -> {
            User copy = new User();
            copy.setId(9L);
            copy.setAllSubToken("agg-secret-token");
            return R.ok(Collections.singletonList(copy));
        });

        bindHttpToken(2L, 1); // NodeAdmin
        @SuppressWarnings("unchecked")
        List<User> forNodeAdmin = (List<User>) userController.readAll().getData();
        assertNull(forNodeAdmin.get(0).getAllSubToken());

        bindHttpToken(1L, 0); // SuperAdmin
        @SuppressWarnings("unchecked")
        List<User> forSuperAdmin = (List<User>) userController.readAll().getData();
        assertEquals("agg-secret-token", forSuperAdmin.get(0).getAllSubToken());

        // 2) LandingController.list 对节点管理员隐藏 link 与 outboundJson
        LandingController landingController = new LandingController();
        LandingService landingService = mock(LandingService.class);
        ReflectionTestUtils.setField(landingController, "landingService", landingService);
        when(landingService.getLandings()).thenAnswer(inv -> {
            Landing l = new Landing();
            l.setId(3L);
            l.setName("HK-Exit");
            l.setLink("socks5://u:p@1.2.3.4:1080");
            l.setOutboundJson("{\"password\":\"p\"}");
            return R.ok(Collections.singletonList(l));
        });

        bindHttpToken(2L, 1);
        @SuppressWarnings("unchecked")
        List<Landing> landingsForNodeAdmin = (List<Landing>) landingController.list().getData();
        assertNull(landingsForNodeAdmin.get(0).getLink());
        assertNull(landingsForNodeAdmin.get(0).getOutboundJson());
        assertEquals("HK-Exit", landingsForNodeAdmin.get(0).getName());

        // 3) VersionController: 普通用户传 refresh=true 不绕过缓存
        VersionController versionController = new VersionController();
        ReflectionTestUtils.setField(VersionController.class, "cachedLatest", "abc1234");
        ReflectionTestUtils.setField(VersionController.class, "cachedAt", System.currentTimeMillis());
        ReflectionTestUtils.setField(VersionController.class, "lastCheckFailed", false);
        bindHttpToken(2L, 1);
        R verRes = versionController.info(true);
        assertEquals(0, verRes.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> verData = (Map<String, Object>) verRes.getData();
        assertEquals("abc1234", verData.get("latest"));

        // 4) Controller 空参/非法 ID 防 NPE 与 NumberFormatException
        ForwardController forwardController = new ForwardController();
        NodeController nodeController = new NodeController();
        TunnelController tunnelController = new TunnelController();
        SpeedLimitController speedLimitController = new SpeedLimitController();

        Map<String, Object> badParams = new HashMap<>();
        badParams.put("id", "not-a-long");
        assertNotEquals(0, forwardController.delete(null).getCode());
        assertNotEquals(0, forwardController.delete(badParams).getCode());
        assertNotEquals(0, nodeController.delete(null).getCode());
        assertNotEquals(0, tunnelController.delete(badParams).getCode());
        assertNotEquals(0, tunnelController.removeUserTunnel(null).getCode());
        assertNotEquals(0, speedLimitController.delete(null).getCode());
        assertNotEquals(0, landingController.delete(null).getCode());
    }

    @Test
    void flowControllerClampsNegativeTrafficAndHandlesNullFieldsWithoutNpe() {
        FlowController controller = new FlowController();
        NodeService nodeService = mock(NodeService.class);
        ForwardService forwardService = mock(ForwardService.class);
        UserService userService = mock(UserService.class);
        TunnelService tunnelService = mock(TunnelService.class);
        UserTunnelService userTunnelService = mock(UserTunnelService.class);
        CheckGostConfigAsync checkGostConfigAsync = mock(CheckGostConfigAsync.class);
        InboundMapper inboundMapper = mock(InboundMapper.class);
        InboundUserMapper inboundUserMapper = mock(InboundUserMapper.class);
        InboundLineMapper inboundLineMapper = mock(InboundLineMapper.class);
        AccountPauseStore accountPauseStore = mock(AccountPauseStore.class);

        ReflectionTestUtils.setField(controller, "nodeService", nodeService);
        ReflectionTestUtils.setField(controller, "forwardService", forwardService);
        ReflectionTestUtils.setField(controller, "userService", userService);
        ReflectionTestUtils.setField(controller, "tunnelService", tunnelService);
        ReflectionTestUtils.setField(controller, "userTunnelService", userTunnelService);
        ReflectionTestUtils.setField(controller, "checkGostConfigAsync", checkGostConfigAsync);
        ReflectionTestUtils.setField(controller, "inboundMapper", inboundMapper);
        ReflectionTestUtils.setField(controller, "inboundUserMapper", inboundUserMapper);
        ReflectionTestUtils.setField(controller, "inboundLineMapper", inboundLineMapper);
        ReflectionTestUtils.setField(controller, "accountPauseStore", accountPauseStore);

        when(nodeService.getOne(any())).thenReturn(new Node());

        // 短畸形服务名与负数流量不抛异常、不扣减已有流量
        Forward fw = new Forward();
        fw.setId(10L);
        fw.setTunnelId(20);
        Tunnel tunnel = new Tunnel();
        tunnel.setId(20L);
        tunnel.setTrafficRatio(null);
        tunnel.setFlow(0);
        when(forwardService.getById("10")).thenReturn(fw);
        when(tunnelService.getById(20)).thenReturn(tunnel);

        FlowDto negativeDto = new FlowDto();
        negativeDto.setN("10_30_0");
        negativeDto.setD(-500L);
        negativeDto.setU(-800L);
        FlowDto scaled = ReflectionTestUtils.invokeMethod(controller, "filterFlowData", negativeDto, tunnel, null);
        assertNotNull(scaled);
        assertEquals(0L, scaled.getD(), "严禁通过负数上报扣减累计流量");
        assertEquals(0L, scaled.getU(), "严禁通过负数上报扣减累计流量");

        assertEquals("ok", controller.uploadFlowData("{\"n\":\"x\",\"u\":null,\"d\":null}", "sec"));
    }

    @Test
    void cascadeAndUsageChecksProtectActiveInboundsForwardsAndSyncDeletedUserNodes() throws Exception {
        // 1) NodeServiceImpl: 节点仍有协议入站时拒绝删除
        NodeServiceImpl nodeService = new NodeServiceImpl();
        NodeMapper nodeMapper = mock(NodeMapper.class);
        TunnelMapper tunnelMapper = mock(TunnelMapper.class);
        InboundMapper inboundMapper = mock(InboundMapper.class);
        ReflectionTestUtils.setField(nodeService, "baseMapper", nodeMapper);
        ReflectionTestUtils.setField(nodeService, "tunnelMapper", tunnelMapper);
        ReflectionTestUtils.setField(nodeService, "inboundMapper", inboundMapper);

        Node node = new Node();
        node.setId(50L);
        when(nodeMapper.selectById(50L)).thenReturn(node);
        when(tunnelMapper.selectCount(any())).thenReturn(0);
        when(inboundMapper.selectCount(any())).thenReturn(2);

        R delNodeRes = nodeService.deleteNode(50L);
        assertNotEquals(0, delNodeRes.getCode());
        assertTrue(delNodeRes.getMsg().contains("协议入站"));

        // 2) SpeedLimitServiceImpl: 限速规则仍被 Forward 引用时拒绝删除
        SpeedLimitServiceImpl speedService = new SpeedLimitServiceImpl();
        SpeedLimitMapper speedMapper = mock(SpeedLimitMapper.class);
        UserTunnelService utSvcForSpeed = mock(UserTunnelService.class);
        ForwardMapper forwardMapper = mock(ForwardMapper.class);
        ReflectionTestUtils.setField(speedService, "baseMapper", speedMapper);
        ReflectionTestUtils.setField(speedService, "userTunnelService", utSvcForSpeed);
        ReflectionTestUtils.setField(speedService, "forwardMapper", forwardMapper);

        SpeedLimit sl = new SpeedLimit();
        sl.setId(60L);
        when(speedMapper.selectById(60L)).thenReturn(sl);
        when(utSvcForSpeed.count(any())).thenReturn(0);
        when(forwardMapper.selectCount(any())).thenReturn(1);

        R delSpeedRes = speedService.deleteSpeedLimit(60L);
        assertNotEquals(0, delSpeedRes.getCode());
        assertTrue(delSpeedRes.getMsg().contains("转发服务"));

        // 3) ForwardServiceImpl: setForwardClientLink 拒绝包含 CR/LF 的链接防订阅行注入
        ForwardServiceImpl forwardService = spy(new ForwardServiceImpl());
        Forward existingFw = new Forward();
        existingFw.setId(70L);
        doReturn(existingFw).when(forwardService).getById(70L);
        R crlfRes = forwardService.setForwardClientLink(70L, "vless://u@1.1.1.1:443\nvless://injected@2.2.2.2:443");
        assertNotEquals(0, crlfRes.getCode());
        verify(forwardService, never()).update(any(UpdateWrapper.class));

        // 4) UserTunnelServiceImpl: removeUserTunnelForwards 排除协议转发并清理 accountPauseStore
        UserTunnelServiceImpl utService = new UserTunnelServiceImpl();
        ForwardService fwSvcMock = mock(ForwardService.class);
        TunnelService tunnelSvcMock = mock(TunnelService.class);
        NodeService nodeSvcMock = mock(NodeService.class);
        UserNodeNameStore nameStore = mock(UserNodeNameStore.class);
        AccountPauseStore pauseStore = mock(AccountPauseStore.class);
        ReflectionTestUtils.setField(utService, "forwardService", fwSvcMock);
        ReflectionTestUtils.setField(utService, "tunnelService", tunnelSvcMock);
        ReflectionTestUtils.setField(utService, "nodeService", nodeSvcMock);
        ReflectionTestUtils.setField(utService, "nodeNameStore", nameStore);
        ReflectionTestUtils.setField(utService, "accountPauseStore", pauseStore);

        Forward manualFw = new Forward();
        manualFw.setId(88L);
        manualFw.setUserId(7);
        manualFw.setTunnelId(9);
        when(fwSvcMock.list(any(QueryWrapper.class))).thenReturn(Collections.singletonList(manualFw));

        ReflectionTestUtils.invokeMethod(utService, "removeUserTunnelForwards", 7, 9);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Forward>> qwCaptor = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(fwSvcMock).list(qwCaptor.capture());
        assertTrue(qwCaptor.getValue().getCustomSqlSegment().contains(ProtocolForwards.IDS_SQL),
                "移除手动隧道授权时必须排除 inbound_user 关联的协议转发");
        verify(pauseStore).remove(88L);

        // 5) UserServiceImpl.deleteUser: 删除用户后重推受影响节点的 sing-box 配置
        UserServiceImpl userService = spy(new UserServiceImpl());
        UserMapper uMapper = mock(UserMapper.class);
        ForwardMapper uFwMapper = mock(ForwardMapper.class);
        UserTunnelMapper uUtMapper = mock(UserTunnelMapper.class);
        StatisticsFlowService statsFlowService = mock(StatisticsFlowService.class);
        InboundUserMapper iuMapper = mock(InboundUserMapper.class);
        InboundLineMapper ilMapper = mock(InboundLineMapper.class);
        InboundMapper inMapper = mock(InboundMapper.class);
        InboundService inService = mock(InboundService.class);
        UserNodeNameStore uNameStore = mock(UserNodeNameStore.class);

        ReflectionTestUtils.setField(userService, "baseMapper", uMapper);
        ReflectionTestUtils.setField(userService, "userMapper", uMapper);
        ReflectionTestUtils.setField(userService, "forwardMapper", uFwMapper);
        ReflectionTestUtils.setField(userService, "userTunnelMapper", uUtMapper);
        ReflectionTestUtils.setField(userService, "statisticsFlowService", statsFlowService);
        ReflectionTestUtils.setField(userService, "inboundUserMapper", iuMapper);
        ReflectionTestUtils.setField(userService, "inboundLineMapper", ilMapper);
        ReflectionTestUtils.setField(userService, "inboundMapper", inMapper);
        ReflectionTestUtils.setField(userService, "inboundService", inService);
        ReflectionTestUtils.setField(userService, "nodeNameStore", uNameStore);
        ReflectionTestUtils.setField(userService, "accountPauseStore", mock(AccountPauseStore.class));

        User toDelete = new User();
        toDelete.setId(300L);
        toDelete.setRoleId(1);
        doReturn(toDelete).when(userService).getById(300L);
        doReturn(true).when(userService).removeById(300L);
        when(uFwMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(uUtMapper.selectList(any())).thenReturn(Collections.emptyList());

        InboundUser assignedIu = new InboundUser();
        assignedIu.setUserId(300L);
        assignedIu.setInboundId(401L);
        when(iuMapper.selectList(any())).thenReturn(Collections.singletonList(assignedIu));
        Inbound assignedIn = new Inbound();
        assignedIn.setId(401L);
        assignedIn.setNodeId(501L);
        when(inMapper.selectById(401L)).thenReturn(assignedIn);

        R delUserRes = userService.deleteUser(300L);
        assertEquals(0, delUserRes.getCode());
        verify(inService).pushNodeConfig(501L);

        // 6) LandingServiceImpl.testLanding: 节点返回 OK 但 data 为 null 时不抛 NPE
        LandingServiceImpl landingService = new LandingServiceImpl();
        Node onlineNode = new Node();
        onlineNode.setId(90991L);
        onlineNode.setStatus(1);
        NodeMapper lNodeMapper = mock(NodeMapper.class);
        when(lNodeMapper.selectById(90991L)).thenReturn(onlineNode);
        ReflectionTestUtils.setField(landingService, "nodeMapper", lNodeMapper);

        @SuppressWarnings("unchecked")
        Map<Long, WebSocketSession> nodeSessions =
                (Map<Long, WebSocketSession>) ReflectionTestUtils.getField(WebSocketServer.class, "nodeSessions");
        @SuppressWarnings("unchecked")
        Map<String, CompletableFuture<GostDto>> pendingRequests =
                (Map<String, CompletableFuture<GostDto>>) ReflectionTestUtils.getField(WebSocketServer.class, "pendingRequests");
        assertNotNull(nodeSessions);
        assertNotNull(pendingRequests);

        WebSocketSession okNullDataSess = mock(WebSocketSession.class);
        Map<String, Object> sessAttrs = new HashMap<>();
        sessAttrs.put("id", "90991");
        sessAttrs.put("type", "1");
        when(okNullDataSess.getId()).thenReturn("ok-null-data-sess");
        when(okNullDataSess.isOpen()).thenReturn(true);
        when(okNullDataSess.getAttributes()).thenReturn(sessAttrs);
        doAnswer(inv -> {
            String payload = ((TextMessage) inv.getArgument(0)).getPayload();
            String reqId = JSONObject.parseObject(payload).getString("requestId");
            CompletableFuture<GostDto> fut = pendingRequests.get(reqId);
            if (fut != null) {
                GostDto dto = new GostDto();
                dto.setMsg("OK");
                dto.setData(null);
                fut.complete(dto);
            }
            return null;
        }).when(okNullDataSess).sendMessage(any(TextMessage.class));

        nodeSessions.put(90991L, okNullDataSess);
        try {
            R nullDataRes = assertDoesNotThrow(() -> landingService.testLanding(90991L, "socks5://1.2.3.4:1080"));
            assertEquals(0, nullDataRes.getCode());
            assertEquals("socks5", ((JSONObject) nullDataRes.getData()).getString("type"));
        } finally {
            nodeSessions.remove(90991L);
        }
    }
}
