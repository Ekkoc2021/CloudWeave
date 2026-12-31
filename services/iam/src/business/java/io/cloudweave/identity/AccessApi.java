package io.cloudweave.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
class AccessApi {
    record Change(@Min(0) @NotNull Long expectedVersion, @NotNull @Valid MemberProfile profile) {}

    record Rotate(@Min(1) long expectedVersion, @Min(1) @Max(365) int days) {}

    record Version(@Min(1) long expectedVersion) {}

    record Delegate(
            @NotNull @Valid Rights rights, @Min(1) @Max(900) int seconds, boolean singleRun) {}

    private final Memberships members;
    private final Delegations grants;

    AccessApi(Memberships members, Delegations grants) {
        this.members = members;
        this.grants = grants;
    }

    @GetMapping("/admin/access/members")
    List<MemberDirectory.Member> members(@Caller Actor a) {
        return members.list(a);
    }

    @PutMapping("/admin/access/members/{key}")
    MemberDirectory.Member save(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Change request) {
        return members.save(a, key, request.expectedVersion(), request.profile());
    }

    @PostMapping("/admin/access/members/{key}/rotate")
    Memberships.Issued rotate(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Rotate request) {
        return members.rotate(a, key, request.expectedVersion(), request.days());
    }

    @PostMapping("/admin/access/members/{key}/revoke")
    MemberDirectory.Member revoke(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Version request) {
        return members.revoke(a, key, request.expectedVersion());
    }

    @GetMapping("/admin/access/audit")
    List<Memberships.Entry> audit(@Caller Actor a) {
        return members.audit(a);
    }

    @GetMapping("/v1/access")
    Rights resources(@Caller Actor a) {
        return a.rights();
    }

    @PostMapping("/v1/delegations")
    Delegations.Ticket delegate(@Caller Actor a, @Valid @RequestBody Delegate request) {
        return grants.issue(a, request.rights(), request.seconds(), request.singleRun());
    }

    @GetMapping("/v1/delegations")
    List<Delegations.Grant> grants(@Caller Actor a) {
        return grants.list(a);
    }

    @PostMapping("/v1/delegations/{id}/revoke")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void revoke(@Caller Actor a, @PathVariable UUID id) {
        grants.revoke(a, id);
    }
}
