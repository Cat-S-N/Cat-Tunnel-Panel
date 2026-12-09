package com.admin.controller;


import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import javax.servlet.http.HttpServletResponse;

import com.admin.common.utils.Md5Util;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.service.InboundService;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Objects;

@RestController
@CrossOrigin
@RequestMapping("/api/v1/open_api")
public class OpenApiController extends BaseController {

    @Autowired
    private InboundService inboundService;

    @Autowired(required = false)
    private com.admin.common.utils.SubAccessStore subAccessStore;

    /** Quantumult X 订阅源（由 OpenResty quanx.lua 鉴权后拉取转换） */
    @GetMapping(value = "/quanx-source", produces = "text/plain; charset=utf-8")
    public ResponseEntity<String> quantumultXSource(@RequestParam("token") String token,
                                                    javax.servlet.http.HttpServletRequest request) {
        if (!inboundService.quantumultXAllowed(token)) {
            return ResponseEntity.status(403).header("Cache-Control", "no-store").body("");
        }
        if (subAccessStore != null) {
            subAccessStore.record(token, "quanx", request);
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(inboundService.buildSubscription(token));
    }

    /** 订阅:按 token 返回该用户所有协议链接的 base64(客户端订阅用,免登录) */
    @GetMapping("/sub")
    public ResponseEntity<String> sub(@RequestParam("token") String token,
                      javax.servlet.http.HttpServletRequest request) {
        if (subAccessStore != null) {
            subAccessStore.record(token, "sub", request);
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(inboundService.buildSubscription(token));
    }

    /**
     * Clash / Mihomo 订阅(YAML)。用独立路径而不是靠 User-Agent 猜 ——
     * 有些客户端的 UA 不带 clash 字样,猜错就发错格式,排查起来还很费劲。
     * 3x-ui 和 s-ui 也都是独立路径。
     */
    @GetMapping(value = "/clash", produces = "text/yaml; charset=utf-8")
    public ResponseEntity<String> clash(@RequestParam("token") String token,
                        javax.servlet.http.HttpServletRequest request) {
        if (subAccessStore != null) {
            subAccessStore.record(token, "clash", request);
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(inboundService.buildClashSubscription(token));
    }

    /** 仅 Google 与 ChatGPT 相关域名走节点的 FlClash / Mihomo 预设。 */
    @GetMapping(value = "/clash/google-chatgpt", produces = "text/yaml; charset=utf-8")
    public ResponseEntity<String> flClashPreset(@RequestParam("token") String token,
                                javax.servlet.http.HttpServletRequest request) {
        if (subAccessStore != null) {
            subAccessStore.record(token, "clash", request);
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(inboundService.buildFlClashPreset(token));
    }

    @LogAnnotation
    @GetMapping("/sub_store")
    public Object create(
            @RequestParam("user") String user,
            @RequestParam("pwd") String pwd,
            @RequestParam(value = "tunnel", required = false, defaultValue = "-1") String tunnel,
            HttpServletResponse response) {
        JSONObject result = new JSONObject();
        result.put("upload", 0);
        result.put("download", 0);
        result.put("total", 0);
        result.put("expire", 0);
        // 校验 user 是否为空
        String cleanUser = user == null ? "" : user.trim();
        if (cleanUser.isEmpty()) {
            return R.err("用户不能为空");
        }
        if (pwd == null || pwd.isEmpty()) {
            return R.err("密码不能为空");
        }

        User userInfo = userService.getOne(new QueryWrapper<User>().eq("user", cleanUser));
        if (userInfo == null) {
            return R.err("鉴权失败");
        }

        String pwdMd5 = Md5Util.md5(pwd);
        if (!Objects.equals(pwdMd5, userInfo.getPwd())) {
            return R.err("鉴权失败");
        }

        long now = System.currentTimeMillis();
        if (com.admin.common.utils.AccountLimits.disabled(userInfo.getStatus())
                || com.admin.common.utils.AccountLimits.expired(userInfo.getExpTime(), now)) {
            return R.err("账户已停用或已到期");
        }

        final long GIGA = 1024L * 1024L * 1024L;
        String headerValue;

        if ("-1".equals(tunnel)) {
            long outFlow = userInfo.getOutFlow() == null ? 0L : userInfo.getOutFlow();
            long inFlow = userInfo.getInFlow() == null ? 0L : userInfo.getInFlow();
            long quotaGb = userInfo.getFlow() == null || userInfo.getFlow() <= 0 ? 0L : userInfo.getFlow();
            long totalBytes = quotaGb > Long.MAX_VALUE / GIGA ? Long.MAX_VALUE : quotaGb * GIGA;
            headerValue = buildSubscriptionHeader(
                    outFlow,
                    inFlow,
                    totalBytes,
                    // 没设到期就报 0(订阅协议里 expire=0 = 不过期);别直接拆箱,老数据里可能是 null
                    userInfo.getExpTime() == null || userInfo.getExpTime() <= 0 ? 0L : userInfo.getExpTime() / 1000
            );
        } else {
            Integer tunnelId;
            try {
                tunnelId = Integer.valueOf(tunnel.trim());
            } catch (NumberFormatException e) {
                return R.err("隧道不存在");
            }
            UserTunnel tunnelInfo = userTunnelService.getById(tunnelId);
            if (tunnelInfo == null || tunnelInfo.getUserId() == null || userInfo.getId() == null) {
                return R.err("隧道不存在");
            }
            if (!Objects.equals(tunnelInfo.getUserId().longValue(), userInfo.getId())) {
                return R.err("隧道不存在");
            }
            if (com.admin.common.utils.AccountLimits.disabled(tunnelInfo.getStatus())
                    || com.admin.common.utils.AccountLimits.expired(tunnelInfo.getExpTime(), now)) {
                return R.err("隧道权限已停用或已到期");
            }
            long outFlow = tunnelInfo.getOutFlow() == null ? 0L : tunnelInfo.getOutFlow();
            long inFlow = tunnelInfo.getInFlow() == null ? 0L : tunnelInfo.getInFlow();
            long quotaGb = tunnelInfo.getFlow() == null || tunnelInfo.getFlow() <= 0 ? 0L : tunnelInfo.getFlow();
            long totalBytes = quotaGb > Long.MAX_VALUE / GIGA ? Long.MAX_VALUE : quotaGb * GIGA;
            headerValue = buildSubscriptionHeader(
                    outFlow,
                    inFlow,
                    totalBytes,
                    tunnelInfo.getExpTime() == null || tunnelInfo.getExpTime() <= 0 ? 0L : tunnelInfo.getExpTime() / 1000
            );
        }

        response.setHeader("subscription-userinfo", headerValue);
        return headerValue;
    }



    private String buildSubscriptionHeader(long upload, long download, long total, long expire) {
        return String.format("upload=%d; download=%d; total=%d; expire=%d", download, upload, total, expire);
    }


}
