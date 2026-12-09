package com.admin.controller;

import com.admin.service.*;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;

public class BaseController {

    @Autowired
    UserService userService;

    @Autowired
    NodeService nodeService;

    @Autowired
    UserTunnelService userTunnelService;

    @Autowired
    TunnelService tunnelService;

    @Autowired
    ForwardService forwardService;

    @Autowired
    ViteConfigService viteConfigService;

    protected Long parseLongParam(Map<String, Object> params, String key) {
        if (params == null) {
            return null;
        }
        Object val = params.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof Number) {
            return ((Number) val).longValue();
        }
        try {
            return Long.valueOf(val.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    protected Integer parseIntParam(Map<String, Object> params, String key) {
        if (params == null) {
            return null;
        }
        Object val = params.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        try {
            return Integer.valueOf(val.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

}
