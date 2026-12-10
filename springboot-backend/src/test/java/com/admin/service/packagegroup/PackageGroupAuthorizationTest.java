package com.admin.service.packagegroup;

import com.admin.common.annotation.RequireRole;
import com.admin.common.aop.LogAnnotation;
import com.admin.common.aop.RoleAspect;
import com.admin.common.utils.JwtUtil;
import com.admin.controller.PackageGroupController;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PackageGroupAuthorizationTest {

    @Test
    void allThirteenRoutesRejectOrdinaryUsersAndNodeAdmins() throws Exception {
        PackageGroupService service = mock(PackageGroupService.class);
        User ordinary = user(2);
        User nodeAdmin = user(3);
        nodeAdmin.setManagedNodes("21");
        JwtUtil jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secretKey", "package-group-auth-test");
        jwt.init();

        UserMapper mapper = mock(UserMapper.class);
        when(mapper.selectById(3L)).thenReturn(nodeAdmin);
        RoleAspect aspect = new RoleAspect();
        ReflectionTestUtils.setField(aspect, "userMapper", mapper);
        AspectJProxyFactory proxy = new AspectJProxyFactory(new PackageGroupController(service));
        proxy.addAspect(aspect);
        MockMvc mvc = MockMvcBuilders.standaloneSetup((Object) proxy.getProxy()).build();
        var endpoints = Arrays.stream(PackageGroupController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(PostMapping.class)).toList();
        assertEquals(13, endpoints.size());
        for (var method : endpoints) {
            assertFalse(method.getAnnotation(RequireRole.class).allowNodeAdmin());
            for (User user : List.of(ordinary, nodeAdmin)) {
                mvc.perform(post("/api/v1/package-group" + method.getAnnotation(PostMapping.class).value()[0])
                                .header("Authorization", JwtUtil.generateToken(user)).contentType("application/json").content("{}"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(403));
            }
        }
        verifyNoInteractions(service, mapper);
    }

    @Test
    void everyWriteUsesTheOperationAuditAspect() {
        var writes = Set.of("create", "update", "delete", "saveItems", "assignUsers", "unassignUser", "updateBinding", "sync");
        var controller = Arrays.stream(PackageGroupController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(LogAnnotation.class)).map(java.lang.reflect.Method::getName).toList();
        assertEquals(writes, Set.copyOf(controller));
    }

    @Test
    void unlimitedValuesWinOverFiniteValues() {
        assertEquals(0, PackageGroupReconciler.maximum(Arrays.asList(10L, null, 50L)));
        assertEquals(0, PackageGroupReconciler.maximum(List.of(10L, 0L, 50L)));
        assertEquals(50, PackageGroupReconciler.maximum(List.of(10L, 50L, 12L)));
    }

    private static User user(long id) {
        User user = new User();
        user.setId(id);
        user.setUser("用户" + id);
        user.setRoleId(1);
        return user;
    }
}
