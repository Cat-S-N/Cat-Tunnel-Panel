package com.admin.service.impl;

import com.admin.common.lang.R;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.*;
import com.admin.mapper.*;
import com.admin.common.task.UserNodeNameStore;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class InboundLineDiagnosticsTest {
    private InboundServiceImpl service;
    private InboundUserMapper iuMapper;
    private InboundMapper inboundMapper;
    private ForwardMapper forwardMapper;
    private NodeMapper nodeMapper;
    private UserMapper userMapper;
    private InboundLineMapper lineMapper;
    private LandingMapper landingMapper;

    @BeforeEach
    void setup() {
        service = spy(new InboundServiceImpl());
        iuMapper = mock(InboundUserMapper.class);
        inboundMapper = mock(InboundMapper.class);
        forwardMapper = mock(ForwardMapper.class);
        nodeMapper = mock(NodeMapper.class);
        userMapper = mock(UserMapper.class);
        lineMapper = mock(InboundLineMapper.class);
        landingMapper = mock(LandingMapper.class);
        ReflectionTestUtils.setField(service, "inboundUserMapper", iuMapper);
        ReflectionTestUtils.setField(service, "baseMapper", inboundMapper);
        ReflectionTestUtils.setField(service, "forwardMapper", forwardMapper);
        ReflectionTestUtils.setField(service, "nodeMapper", nodeMapper);
        ReflectionTestUtils.setField(service, "userMapper", userMapper);
        ReflectionTestUtils.setField(service, "inboundLineMapper", lineMapper);
        ReflectionTestUtils.setField(service, "landingMapper", landingMapper);
        UserNodeNameStore names = mock(UserNodeNameStore.class);
        when(names.load(anyLong())).thenReturn(com.admin.common.utils.SubNames.UserNames.EMPTY);
        ReflectionTestUtils.setField(service, "nodeNameStore", names);
        lenient().when(lineMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.emptyList());
        lenient().when(iuMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.emptyList());
        lenient().when(inboundMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());
        lenient().when(userMapper.updateById(any(User.class))).thenReturn(1);
        JwtUtil jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secretKey", "line-diagnostics-test-secret");
        jwt.init();
    }

    @Test
    void reportsStoppedAndActiveLineRecordsWithoutCredentials() {
        User user = new User(); user.setId(4L); user.setRoleId(1); user.setStatus(1); user.setAllSubToken("dummy");
        Inbound in = new Inbound(); in.setId(10L); in.setNodeId(7L); in.setProtocol("vless");
        InboundUser active = new InboundUser(); active.setId(21L); active.setUserId(4L); active.setInboundId(10L); active.setStatus(1); active.setGostForwardId(30L); active.setUuid("private"); active.setPassword("secret"); active.setSubToken("token");
        InboundUser stopped = new InboundUser(); stopped.setId(22L); stopped.setUserId(4L); stopped.setInboundId(10L); stopped.setStatus(0);
        InboundLine line = new InboundLine(); line.setUserId(4L); line.setNodeId(7L); line.setStatus(0); line.setFlow(1L);
        Forward forward = new Forward(); forward.setId(30L); forward.setInFlow(0L); forward.setOutFlow(0L);
        Node node = new Node(); node.setId(7L); node.setName("node-seven");
        when(iuMapper.selectList(any(QueryWrapper.class))).thenReturn(Arrays.asList(active, stopped));
        when(inboundMapper.selectById(10L)).thenReturn(in);
        when(forwardMapper.selectById(30L)).thenReturn(forward);
        when(nodeMapper.selectById(7L)).thenReturn(node);
        when(lineMapper.selectList(any(QueryWrapper.class))).thenReturn(Collections.singletonList(line));
        when(userMapper.selectById(4L)).thenReturn(user);
        when(service.getById(anyLong())).thenReturn(in);

        JSONObject data = (JSONObject) service.getUserLines(4L, true).getData();
        assertEquals(1, data.getJSONArray("lines").size(), "legacy lines must keep their original active-only filter");
        assertEquals(1, data.getJSONArray("lineDiagnostics").size());
        JSONObject diagnostic = data.getJSONArray("lineDiagnostics").getJSONObject(0);
        assertEquals("line_stopped", diagnostic.getString("excludeReason"));
        assertFalse(diagnostic.getBooleanValue("includedByAggregate"));
        assertFalse(diagnostic.containsKey("subToken"));
        assertFalse(diagnostic.containsKey("uuid"));
        assertFalse(diagnostic.containsKey("password"));
    }

    @Test
    void nodeAdminReceivesOnlyManagedNodeDiagnostics() {
        // Node scope is derived from the authenticated node admin's persisted managed_nodes.
        User caller = new User(); caller.setId(9L); caller.setRoleId(1); caller.setManagedNodes("7");
        String token = JwtUtil.generateToken(caller);
        org.springframework.mock.web.MockHttpServletRequest req = new org.springframework.mock.web.MockHttpServletRequest();
        req.addHeader("Authorization", token);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(req));
        try {
            User target = new User(); target.setId(4L); target.setRoleId(1); target.setStatus(1); target.setAllSubToken("dummy");
            Inbound a = new Inbound(); a.setId(10L); a.setNodeId(7L); a.setProtocol("socks");
            Inbound b = new Inbound(); b.setId(11L); b.setNodeId(8L); b.setProtocol("vless");
            InboundUser ua = new InboundUser(); ua.setInboundId(10L); ua.setStatus(0); ua.setUserId(4L);
            InboundUser ub = new InboundUser(); ub.setInboundId(11L); ub.setStatus(0); ub.setUserId(4L);
            InboundLine la = new InboundLine(); la.setUserId(4L); la.setNodeId(7L); la.setStatus(0);
            InboundLine lb = new InboundLine(); lb.setUserId(4L); lb.setNodeId(8L); lb.setStatus(0);
            when(iuMapper.selectList(any(QueryWrapper.class))).thenReturn(Arrays.asList(ua, ub));
            when(inboundMapper.selectBatchIds(any())).thenReturn(Arrays.asList(a, b));
            when(lineMapper.selectList(any(QueryWrapper.class))).thenReturn(Arrays.asList(la, lb));
            when(userMapper.selectById(4L)).thenReturn(target);
            when(userMapper.selectById(9L)).thenReturn(caller);
            JSONObject data = (JSONObject) service.getUserLines(4L, false).getData();
            assertEquals(1, data.getJSONArray("lineDiagnostics").size());
            assertEquals(7L, data.getJSONArray("lineDiagnostics").getJSONObject(0).getLongValue("nodeId"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
}
