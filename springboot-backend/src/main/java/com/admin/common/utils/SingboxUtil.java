package com.admin.common.utils;

import com.admin.common.dto.GostDto;
import com.admin.entity.Inbound;
import com.admin.entity.InboundUser;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * sing-box 配置生成 + 下发(合体面板 · 协议侧)。
 * 与 GostUtil 对称:GostUtil 管转发/限速的下发,SingboxUtil 管协议的下发。
 * 节点端 x/socket/singbox.go 收到 SetSingboxConfig 后写文件 + systemd 起 sing-box。
 * 约束:入站一律 listen 127.0.0.1,公网口交给 gost 转发并限速。
 */
public class SingboxUtil {

    /**
     * 生成某节点的完整 sing-box 配置(汇总该节点上所有入站),并通过 WebSocket 下发。
     *
     * @param nodeId          节点ID
     * @param inbounds        该节点上的入站列表
     * @param usersByInbound  入站ID -> 该入站下的用户凭证列表
     * @param mirror          国内 GitHub 镜像前缀(如 https://ghfast.top/),可为 null
     */
    public static GostDto SetSingboxConfig(Long nodeId, List<Inbound> inbounds,
                                           Map<Long, List<InboundUser>> usersByInbound,
                                           Map<Long, String> landingOutbounds, String mirror) {
        JSONObject payload = new JSONObject();
        payload.put("config", buildNodeConfig(inbounds, usersByInbound, landingOutbounds));
        if (mirror != null && !mirror.isEmpty()) {
            payload.put("mirror", mirror);
        }
        return WebSocketServer.send_msg(nodeId, payload, "SetSingboxConfig");
    }

    /** 关掉某节点的 sing-box */
    public static GostDto DeleteSingbox(Long nodeId) {
        return WebSocketServer.send_msg(nodeId, new JSONObject(), "DeleteSingbox");
    }

    /**
     * 中转:让【前置机节点】用给定的 socks 落地拨号测一下,回显出口 IP + 延迟。
     * outbound = LandingUtil 解出的 sing-box 出站(socks:server/server_port/username/password)。
     * 返回 GostDto.data = {ok, exitIp, latencyMs}(节点端 handleTestOutbound)。
     */
    public static GostDto TestOutbound(Long nodeId, JSONObject outbound) {
        JSONObject payload = new JSONObject();
        payload.put("type", outbound.getString("type"));
        payload.put("server", outbound.getString("server"));
        payload.put("port", outbound.getInteger("server_port"));
        if (outbound.containsKey("username")) {
            payload.put("username", outbound.getString("username"));
        }
        if (outbound.containsKey("password")) {
            payload.put("password", outbound.getString("password"));
        }
        return WebSocketServer.send_msg(nodeId, payload, "TestOutbound");
    }

    /**
     * 让节点用 sing-box 生成 Reality 密钥对。
     * 返回的 GostDto.data = {"privateKey": "...", "publicKey": "..."}(节点端 handleGenerateRealityKeypair)。
     */
    public static GostDto GenerateRealityKeypair(Long nodeId, String mirror) {
        JSONObject payload = new JSONObject();
        if (mirror != null && !mirror.isEmpty()) {
            payload.put("mirror", mirror);
        }
        return WebSocketServer.send_msg(nodeId, payload, "GenerateRealityKeypair");
    }

    /**
     * 生成 VLESS-Reality 客户端分享链接。
     * 地址填的是该用户的【gost 公网端口】(被限速/计流量/到期),不是 sing-box 本机口。
     */
    public static String buildVlessRealityLink(String uuid, String serverIp, Integer port,
                                               String sni, String publicKey, String shortId, String remark) {
        String frag;
        try {
            frag = java.net.URLEncoder.encode(remark == null ? "" : remark, "UTF-8");
        } catch (Exception e) {
            frag = "";
        }
        return "vless://" + encodeUriComponent(uuid) + "@" + uriHost(serverIp) + ":" + port
                + "?encryption=none&flow=xtls-rprx-vision&security=reality"
                + "&sni=" + encodeUriComponent(sni)
                + "&fp=chrome"
                + "&pbk=" + encodeUriComponent(publicKey)
                + "&sid=" + encodeUriComponent(shortId)
                + "&type=tcp#" + frag;
    }

    /**
     * 汇总一个节点的完整 sing-box 配置(log + 所有入站 + direct 出站 + 中转的落地出站/路由)。
     * landingOutbounds: 落地ID -> 该落地的 sing-box outbound JSON(不含 tag);入站带 landing_id 时按此路由出网。
     */
    public static JSONObject buildNodeConfig(List<Inbound> inbounds,
                                             Map<Long, List<InboundUser>> usersByInbound,
                                             Map<Long, String> landingOutbounds) {
        JSONObject log = new JSONObject();
        log.put("level", "warn");

        JSONArray inboundArr = new JSONArray();
        JSONArray outbounds = new JSONArray();
        JSONArray routeRules = new JSONArray();
        java.util.Set<Long> addedLandings = new java.util.HashSet<>();
        java.util.Set<Integer> usedListenPorts = new java.util.HashSet<>();

        JSONObject direct = new JSONObject();
        direct.put("type", "direct");
        direct.put("tag", "direct");
        outbounds.add(direct);

        if (inbounds != null) {
            for (Inbound in : inbounds) {
                if (in == null || (in.getStatus() != null && in.getStatus() == 0)) {
                    continue; // 停用的入站不下发
                }
                Integer lp = in.getListenPort();
                if (lp == null || lp < 1 || lp > 65535 || !usedListenPorts.add(lp)) {
                    continue; // 越界或同机撞口的脏记录跳过,避免拖垮整机 sing-box
                }
                Long lid = in.getLandingId();
                JSONObject parsedLanding = null;
                if (lid != null) {
                    String obJson = landingOutbounds != null ? landingOutbounds.get(lid) : null;
                    parsedLanding = parseLandingOutbound(obJson);
                    if (parsedLanding == null) {
                        // 中转入站缺少合法落地出站时严禁静默落入 final=direct 直连出网
                        continue;
                    }
                }
                List<InboundUser> users = usersByInbound != null ? usersByInbound.get(in.getId()) : null;
                JSONObject inboundJson = buildInbound(in, users);
                if (inboundJson == null) {
                    usedListenPorts.remove(lp);
                    continue;
                }
                inboundArr.add(inboundJson);

                // 中转:该入站有落地 → 加落地出站(去重)+ 路由(该入站 tag → 落地出站)
                if (lid != null && parsedLanding != null) {
                    String tag = "landing-" + lid;
                    if (addedLandings.add(lid)) {
                        parsedLanding.put("tag", tag);
                        outbounds.add(parsedLanding);
                    }
                    JSONObject rule = new JSONObject();
                    JSONArray inTags = new JSONArray();
                    inTags.add(in.getTag());
                    rule.put("inbound", inTags);
                    rule.put("outbound", tag);
                    routeRules.add(rule);
                }
            }
        }

        JSONObject config = new JSONObject();
        config.put("log", log);
        config.put("inbounds", inboundArr);
        config.put("outbounds", outbounds);
        // 有中转入站才写 route(纯直连节点保持原样,不影响协议管理)
        if (!routeRules.isEmpty()) {
            JSONObject route = new JSONObject();
            route.put("rules", routeRules);
            route.put("final", "direct");
            config.put("route", route);
        }
        return config;
    }

    /** 按协议生成单个 sing-box 入站 */
    public static JSONObject buildInbound(Inbound in, List<InboundUser> users) {
        String protocol = in.getProtocol() == null ? "" : in.getProtocol().toLowerCase();
        switch (protocol) {
            case "vless":
                return buildVlessReality(in, users);
            case "trojan":
                return buildTrojanReality(in, users);
            case "vmess":
                return buildVmess(in, users);
            case "shadowsocks":
                return buildShadowsocks(in);
            case "hysteria2":
                return buildHysteria2(in, users);
            case "tuic":
                return buildTuic(in, users);
            case "anytls":
                return buildAnyTls(in, users);
            case "socks":
                return buildSocks(in, users);
            case "http":
                return buildHttp(in, users, false);
            case "https":
                return buildHttp(in, users, true);
            default:
                return null;
        }
    }

    /**
     * Shadowsocks-2022 入站(无 TLS、不依赖客户端指纹,绕开 reality 的后量子坑)。
     * 单密码,用户靠各自的 gost 公网口区分/限速;method+password 存在 inbound.configJson。
     */
    private static JSONObject buildShadowsocks(Inbound in) {
        JSONObject cfg = parseConfig(in.getConfigJson());
        JSONObject inbound = new JSONObject();
        inbound.put("type", "shadowsocks");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        inbound.put("method", cfg.getString("method"));
        inbound.put("password", cfg.getString("password"));
        return inbound;
    }

    /** 生成 Shadowsocks 客户端分享链接(SIP002:ss://base64url(method:password)@ip:port#remark)。地址=gost 公网口 */
    public static String buildShadowsocksLink(String serverIp, Integer port, String method, String password, String remark) {
        String userinfo = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((method + ":" + password).getBytes(StandardCharsets.UTF_8));
        return "ss://" + userinfo + "@" + uriHost(serverIp) + ":" + port + "#" + urlEncode(remark);
    }

    private static JSONObject parseConfig(String configJson) {
        if (configJson == null || configJson.isEmpty()) {
            return new JSONObject();
        }
        try {
            return JSON.parseObject(configJson);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject parseLandingOutbound(String obJson) {
        if (obJson == null || obJson.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = JSON.parseObject(obJson);
            return (obj == null || obj.isEmpty()) ? null : obj;
        } catch (Exception e) {
            return null;
        }
    }

    /** 剥除首尾空白与外层方括号，供 VMess JSON(add) / Clash YAML(server) 使用裸地址 */
    public static String bareHost(String host) {
        if (host == null) return null;
        String h = host.trim();
        while (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1).trim();
        }
        return h;
    }

    /**
     * 分享链接里的主机名:IPv6 字面量要包方括号(vless://uuid@[2001:db8::1]:443),
     * 否则客户端把最后一段冒号当端口,解析成错的地址。IPv4 / 域名原样返回 —— 老链接一个字都不变。
     * 粉丝反馈「v6 机器 TMS 出的节点不通、S-UI 的能通」(2026-10-28)。
     */
    public static String uriHost(String host) {
        if (host == null) return null;
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            String inner = bareHost(h);
            return inner.equals(h.substring(1, h.length() - 1)) ? h : "[" + inner + "]";
        }
        if (h.indexOf(':') >= 0) return "[" + bareHost(h) + "]";
        return h;
    }

    /** 节点地址是不是 IPv6 字面量(含冒号、或已带方括号)。域名 / IPv4 都是 false */
    public static boolean isIpv6Literal(String host) {
        if (host == null) return false;
        String h = host.trim();
        return h.indexOf(':') >= 0 || h.startsWith("[");
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * RFC 3986 URI 组件百分号编码（用于 userinfo 与 query 参数值）：
     * 保留非保留字符 [A-Za-z0-9._~-] 原样不变，将空格编码为 %20，并转义 @ : # ? & + / = % 等分隔符。
     */
    public static String encodeUriComponent(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        boolean allSafe = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isUnreservedUriChar(c)) {
                allSafe = false;
                break;
            }
        }
        if (allSafe) {
            return s;
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        final char[] hex = "0123456789ABCDEF".toCharArray();
        for (byte b : bytes) {
            int u = b & 0xFF;
            if (u < 0x80 && isUnreservedUriChar((char) u)) {
                sb.append((char) u);
            } else {
                sb.append('%').append(hex[u >>> 4]).append(hex[u & 0x0F]);
            }
        }
        return sb.toString();
    }

    private static boolean isUnreservedUriChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }

    /** VLESS + Reality 入站(无域名);listen 一律 127.0.0.1,公网口交给 gost 限速 */
    private static JSONObject buildVlessReality(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "vless");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());

        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getUuid() == null || u.getUuid().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("uuid", u.getUuid());
                uj.put("flow", "xtls-rprx-vision");
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        inbound.put("tls", buildRealityTls(in));
        return inbound;
    }

    /** Trojan + Reality 入站(无域名);和 VLESS-Reality 同一套 reality,凭证是 password */
    private static JSONObject buildTrojanReality(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "trojan");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());

        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getPassword() == null || u.getPassword().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        inbound.put("tls", buildRealityTls(in));
        return inbound;
    }

    /** VMess 入站(TCP,无 TLS,无域名);凭证是 uuid */
    private static JSONObject buildVmess(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "vmess");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        // 传输层:configJson 里存了 net=ws 才写 transport,否则保持原来的裸 TCP。
        // 【为什么 gost 那一跳不用管】它是裸字节转发(handler=relay),
        // 而 ws 握手本质就是 HTTP over TCP,原样透得过去。
        JSONObject vcfg = parseConfig(in.getConfigJson());
        if ("ws".equalsIgnoreCase(vcfg.getString("net"))) {
            JSONObject tr = new JSONObject();
            tr.put("type", "ws");
            String p = vcfg.getString("path");
            if (p != null && !p.isEmpty()) tr.put("path", p);
            String h = vcfg.getString("host");
            if (h != null && !h.isEmpty()) {
                JSONObject headers = new JSONObject();
                headers.put("Host", h);
                tr.put("headers", headers);
            }
            inbound.put("transport", tr);
        }

        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getUuid() == null || u.getUuid().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("uuid", u.getUuid());
                uj.put("alterId", 0);
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        return inbound;
    }

    /** Reality over TLS 配置块(VLESS / Trojan 共用) */
    private static JSONObject buildRealityTls(Inbound in) {
        JSONObject handshake = new JSONObject();
        handshake.put("server", in.getDest());
        handshake.put("server_port", 443);

        JSONArray shortIds = new JSONArray();
        shortIds.add(in.getShortId() == null ? "" : in.getShortId());

        JSONObject reality = new JSONObject();
        reality.put("enabled", true);
        reality.put("handshake", handshake);
        reality.put("private_key", in.getPrivateKey());
        reality.put("short_id", shortIds);

        JSONObject tls = new JSONObject();
        tls.put("enabled", true);
        tls.put("server_name", in.getSni());
        tls.put("reality", reality);
        return tls;
    }

    /** VMess 客户端链接(vmess://base64(json)) */
    public static String buildVmessLink(String uuid, String serverIp, Integer port, String remark) {
        return buildVmessLink(uuid, serverIp, port, remark, null, null);
    }

    /**
     * VMess 客户端链接。net=ws 时把 path/host 填进去 ——
     * 这几个字段本来就在下面的 JSON 里当空占位,填上即可,不用改结构。
     */
    public static String buildVmessLink(String uuid, String serverIp, Integer port, String remark,
                                        String net, String path) {
        return buildVmessLink(uuid, serverIp, port, remark, net, path, null);
    }

    public static String buildVmessLink(String uuid, String serverIp, Integer port, String remark,
                                        String net, String path, String host) {
        JSONObject v = new JSONObject();
        v.put("v", "2");
        v.put("ps", remark == null ? "" : remark);
        v.put("add", bareHost(serverIp));
        v.put("port", String.valueOf(port));
        v.put("id", uuid);
        v.put("aid", "0");
        v.put("scy", "auto");
        boolean ws = "ws".equalsIgnoreCase(net);
        v.put("net", ws ? "ws" : "tcp");
        v.put("type", "none");
        v.put("host", ws && host != null ? host : "");
        v.put("path", ws && path != null ? path : "");
        v.put("tls", "");
        v.put("sni", "");
        String b64 = Base64.getEncoder().encodeToString(v.toJSONString().getBytes(StandardCharsets.UTF_8));
        return "vmess://" + b64;
    }

    /** Trojan + Reality 客户端链接 */
    public static String buildTrojanRealityLink(String password, String serverIp, Integer port,
                                                String sni, String publicKey, String shortId, String remark) {
        return "trojan://" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "?security=reality"
                + "&sni=" + encodeUriComponent(sni)
                + "&fp=chrome"
                + "&pbk=" + encodeUriComponent(publicKey)
                + "&sid=" + encodeUriComponent(shortId)
                + "&type=tcp#" + urlEncode(remark);
    }

    // ---- 自签证书类协议(Hysteria2 / TUIC / AnyTLS,无域名,客户端 insecure)----
    // 证书由节点端自动生成,固定路径;面板配置直接引用。
    private static final String SELF_CERT = "/etc/gost/certs/self.crt";
    private static final String SELF_KEY = "/etc/gost/certs/self.key";

    /** 自签 TLS 配置块 */
    private static JSONObject buildSelfTls(Inbound in) {
        JSONObject tls = new JSONObject();
        tls.put("enabled", true);
        tls.put("server_name", (in.getSni() == null || in.getSni().isEmpty()) ? "www.bing.com" : in.getSni());
        tls.put("certificate_path", SELF_CERT);
        tls.put("key_path", SELF_KEY);
        return tls;
    }

    /** Hysteria2 入站(QUIC/UDP,自签证书);凭证是 password */
    private static JSONObject buildHysteria2(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "hysteria2");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getPassword() == null || u.getPassword().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        inbound.put("tls", buildSelfTls(in));
        return inbound;
    }

    /** TUIC 入站(QUIC/UDP,自签证书,alpn h3);凭证是 uuid + password */
    private static JSONObject buildTuic(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "tuic");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        inbound.put("congestion_control", "bbr");
        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getUuid() == null || u.getUuid().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("uuid", u.getUuid());
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        JSONObject tls = buildSelfTls(in);
        JSONArray alpn = new JSONArray();
        alpn.add("h3");
        tls.put("alpn", alpn);
        inbound.put("tls", tls);
        return inbound;
    }

    /** AnyTLS 入站(TCP/TLS,自签证书);凭证是 password */
    private static JSONObject buildAnyTls(Inbound in, List<InboundUser> users) {
        JSONObject inbound = new JSONObject();
        inbound.put("type", "anytls");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getPassword() == null || u.getPassword().isEmpty()) continue;
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                JSONObject uj = new JSONObject();
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        inbound.put("users", userArr);
        inbound.put("tls", buildSelfTls(in));
        return inbound;
    }

    /** Hysteria2 客户端链接 */
    public static String buildHysteria2Link(String password, String serverIp, Integer port, String sni, String remark) {
        return "hysteria2://" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "?sni=" + encodeUriComponent(sni) + "&insecure=1#" + urlEncode(remark);
    }

    /** TUIC 客户端链接 */
    public static String buildTuicLink(String uuid, String password, String serverIp, Integer port, String sni, String remark) {
        return "tuic://" + encodeUriComponent(uuid) + ":" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "?congestion_control=bbr&alpn=h3&sni=" + encodeUriComponent(sni)
                + "&allow_insecure=1#" + urlEncode(remark);
    }

    /** AnyTLS 客户端链接 */
    public static String buildAnyTlsLink(String password, String serverIp, Integer port, String sni, String remark) {
        return "anytls://" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "?insecure=1&sni=" + encodeUriComponent(sni) + "#" + urlEncode(remark);
    }

    /**
     * SOCKS5 用户名派生规则：由 InboundUser.uuid 去掉横杠取前 16 位。
     * sing-box 入站配置、socks5:// 分享链接、Clash/Mihomo 订阅三处共用，确保凭据严格一致。
     */
    public static String socksUsername(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return "";
        }
        String clean = uuid.replace("-", "");
        return clean.length() > 16 ? clean.substring(0, 16) : clean;
    }

    /**
     * SOCKS5 入站（无 TLS，强制账号密码认证，listen 一律 127.0.0.1，公网口由 gost 转发并限速）。
     * 安全约束：sing-box 的 socks 入站在 users 为空时会退化为无认证开放代理，
     * 因此当没有已启用用户时返回 null 不下发该入站，等分配用户后再随配置推送启用。
     */
    private static JSONObject buildSocks(Inbound in, List<InboundUser> users) {
        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                String username = socksUsername(u.getUuid());
                if (username.isEmpty() || u.getPassword() == null || u.getPassword().isEmpty()) continue;
                JSONObject uj = new JSONObject();
                uj.put("username", username);
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        if (userArr.isEmpty()) {
            return null;
        }
        JSONObject inbound = new JSONObject();
        inbound.put("type", "socks");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        inbound.put("users", userArr);
        return inbound;
    }

    /** 生成 SOCKS5 客户端分享链接（socks5://username:password@ip:port#remark） */
    public static String buildSocksLink(String uuid, String password, String serverIp, Integer port, String remark) {
        String user = socksUsername(uuid);
        return "socks5://" + encodeUriComponent(user) + ":" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "#" + urlEncode(remark);
    }

    /**
     * HTTP / HTTPS 代理入站（强制账号密码认证，listen 一律 127.0.0.1，公网口由 gost 转发并限速）。
     * 与 SOCKS5 相同：无已启用用户时返回 null 不下发，防止开放代理；HTTPS 复用节点自签 TLS 证书。
     */
    private static JSONObject buildHttp(Inbound in, List<InboundUser> users, boolean tls) {
        JSONArray userArr = new JSONArray();
        if (users != null) {
            for (InboundUser u : users) {
                if (u.getStatus() != null && u.getStatus() == 0) continue;
                String username = socksUsername(u.getUuid());
                if (username.isEmpty() || u.getPassword() == null || u.getPassword().isEmpty()) continue;
                JSONObject uj = new JSONObject();
                uj.put("username", username);
                uj.put("password", u.getPassword());
                userArr.add(uj);
            }
        }
        if (userArr.isEmpty()) {
            return null;
        }
        JSONObject inbound = new JSONObject();
        inbound.put("type", "http");
        inbound.put("tag", in.getTag());
        inbound.put("listen", "127.0.0.1");
        inbound.put("listen_port", in.getListenPort());
        inbound.put("users", userArr);
        if (tls) {
            inbound.put("tls", buildSelfTls(in));
        }
        return inbound;
    }

    /** 生成 HTTP / HTTPS 代理分享链接（http:// 或 https://） */
    public static String buildHttpLink(String scheme, String uuid, String password, String serverIp, Integer port, String remark) {
        String s = "https".equalsIgnoreCase(scheme) ? "https" : "http";
        String user = socksUsername(uuid);
        return s + "://" + encodeUriComponent(user) + ":" + encodeUriComponent(password) + "@" + uriHost(serverIp) + ":" + port
                + "#" + urlEncode(remark);
    }
}
