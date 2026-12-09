package com.admin.common.utils;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ClashGoogleChatGptPresetTest {
    @Test
    void onlyGoogleAndChatGptRulesSelectProxyAndEverythingElseIsDirect() {
        Map<String, Object> proxy = ClashUtil.toProxy("vmess", "synthetic-node", "192.0.2.10", 443,
                "synthetic-uuid", null, null, null, null, null);
        String yaml = ClashUtil.buildGoogleChatGptConfig(List.of(proxy));
        Map<String, Object> parsed = new Yaml().load(yaml);
        @SuppressWarnings("unchecked")
        List<String> rules = (List<String>) parsed.get("rules");
        assertEquals("DOMAIN-SUFFIX,google.com,🚀 节点选择", rules.get(0));
        assertTrue(rules.contains("DOMAIN-SUFFIX,chatgpt.com,🚀 节点选择"));
        assertTrue(rules.contains("DOMAIN-SUFFIX,openai.com,🚀 节点选择"));
        assertTrue(rules.contains("DOMAIN-SUFFIX,oaistatsig.com,🚀 节点选择"));
        assertTrue(rules.contains("DOMAIN-SUFFIX,cdn.openaimerge.com,🚀 节点选择"));
        assertTrue(rules.contains("DOMAIN-SUFFIX,cdn.platform.openai.com,🚀 节点选择"));
        assertTrue(rules.contains("DOMAIN-SUFFIX,challenges.cloudflare.com,🚀 节点选择"));
        assertFalse(rules.stream().anyMatch(rule -> rule.contains("googlevideo.com") || rule.contains("youtube.com")));
        assertEquals("MATCH,DIRECT", rules.get(rules.size() - 1));
        assertTrue(rules.stream().allMatch(rule -> rule.endsWith(",🚀 节点选择") || rule.equals("MATCH,DIRECT")));
        assertTrue(yaml.contains("synthetic-node"));
        assertFalse(ClashUtil.buildConfig(List.of(proxy)).contains("DOMAIN-SUFFIX,chatgpt.com"));
    }
}
