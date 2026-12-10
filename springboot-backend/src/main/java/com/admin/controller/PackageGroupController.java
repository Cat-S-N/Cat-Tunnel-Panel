package com.admin.controller;

import com.admin.common.aop.LogAnnotation;
import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.service.packagegroup.PackageGroupRequests;
import com.admin.service.packagegroup.PackageGroupService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/package-group")
@RequiredArgsConstructor
public class PackageGroupController {

    private final PackageGroupService service;

    @RequireRole
    @PostMapping("/list")
    public R list(@RequestBody(required = false) PackageGroupRequests.Filter request) {
        return R.ok(service.list(request));
    }

    @RequireRole
    @PostMapping("/detail")
    public R detail(@RequestBody PackageGroupRequests.Id request) {
        return R.ok(service.detail(request.id()));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/create")
    public R create(@RequestBody PackageGroupRequests.Group request) {
        return R.ok(service.create(request));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/update")
    public R update(@RequestBody PackageGroupRequests.Group request) {
        return R.ok(service.update(request));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/delete")
    public R delete(@RequestBody PackageGroupRequests.Delete request) {
        return R.ok(service.delete(request));
    }

    @RequireRole
    @PostMapping("/available-lines")
    public R availableLines() {
        return R.ok(service.availableLines());
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/items/save")
    public R saveItems(@RequestBody PackageGroupRequests.Items request) {
        return R.ok(service.saveItems(request));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/assign-users")
    public R assignUsers(@RequestBody PackageGroupRequests.Assign request) {
        return R.ok(service.assign(request));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/unassign-user")
    public R unassignUser(@RequestBody PackageGroupRequests.Unassign request) {
        return R.ok(service.unassign(request));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/user-binding/update")
    public R updateBinding(@RequestBody PackageGroupRequests.Binding request) {
        return R.ok(service.updateBinding(request));
    }

    @RequireRole
    @PostMapping("/user-groups")
    public R userGroups(@RequestBody PackageGroupRequests.UserId request) {
        return R.ok(service.userGroups(request.userId()));
    }

    @RequireRole
    @PostMapping("/user-badges")
    public R userBadges(@RequestBody(required = false) PackageGroupRequests.Badges request) {
        return R.ok(service.userBadges(request == null ? null : request.userIds()));
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/sync")
    public R sync(@RequestBody(required = false) PackageGroupRequests.Sync request) {
        return R.ok(service.sync(request));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public R invalidRequest(IllegalArgumentException exception) {
        return R.err(exception.getMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public R duplicate() {
        return R.err("套餐名称、线路或用户绑定已存在");
    }
}
