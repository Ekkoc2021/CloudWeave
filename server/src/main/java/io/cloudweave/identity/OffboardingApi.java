package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.LoginSessions.User;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/identity/admin/offboarding")
final class OffboardingApi {
    record Selection(String username) {}

    private final LoginActions actions;
    private final Offboarding service;

    OffboardingApi(LoginActions actions, Offboarding service) {
        this.actions = actions;
        this.service = service;
    }

    @PostMapping("/preview")
    Offboarding.Impact preview(@SignedIn User user, @RequestBody Selection selection) {
        if (!user.superAdmin() || !user.ready() || user.username().equals(selection.username()))
            throw Fault.forbidden();
        return actions.change(
                user,
                "OFFBOARD_PREVIEW",
                selection.username(),
                () -> service.preview(selection.username()));
    }

    @PostMapping("/execute")
    Object execute(@SignedIn User user, @RequestBody Offboarding.Confirm request) {
        return actions.admin(
                user,
                "OFFBOARD",
                request.username(),
                () -> service.execute(user.username(), request));
    }
}
