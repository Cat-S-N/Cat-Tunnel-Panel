package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import com.admin.service.RelayTrafficStore;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import java.math.BigDecimal;

@RestController
@RequestMapping("/api/v1/inbound/relay-traffic-ratio")
public class RelayTrafficController {
    private final RelayTrafficStore traffic;

    public RelayTrafficController(RelayTrafficStore traffic) {
        this.traffic = traffic;
    }

    @RequireRole
    @PostMapping("/list")
    public R list() {
        return R.ok(traffic.overrides());
    }

    public record Change(@NotNull @Positive Long nodeId, @NotNull @Positive Long landingId,
                         BigDecimal trafficRatio) {}

    @RequireRole
    @LogAnnotation
    @PostMapping("/update")
    public R update(@Valid @RequestBody Change change) {
        BigDecimal ratio = change.trafficRatio();
        if (ratio != null && (ratio.signum() < 0 || ratio.compareTo(BigDecimal.valueOf(100)) > 0
                || ratio.stripTrailingZeros().scale() > 1)) {
            return R.err("流量倍率须在 0–100 之间，最多一位小数");
        }
        return traffic.change(change.nodeId(), change.landingId(), ratio) ? R.ok() : R.err("中转线路不存在");
    }
}
