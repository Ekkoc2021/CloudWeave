package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.annotation.*;
import java.util.Map;
import java.util.function.Supplier;

@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@AuthenticationPrincipal(expression = "attributes['user']", errorOnInvalidType = true)
@interface SignedIn {}

@Service
class LoginActions {
    private final LoginEvents events;
    private final LoginSessions sessions;
    private final TransactionTemplate tx;

    LoginActions(LoginEvents events, LoginSessions sessions, TransactionTemplate tx) {
        this.events = events;
        this.sessions = sessions;
        this.tx = tx;
    }

    static final Map<String, Boolean> OK = Map.of("ok", true);

    <T> T signIn(String remote, String bucket, String who, String action, Supplier<T> work) {
        try {
            events.reserve(remote, bucket);
            T result = work.get();
            events.clear(bucket);
            return result;
        } catch (RuntimeException e) {
            if (!(e instanceof Fault f && f.status == 429))
                events.add(who, action, "session", false);
            throw e;
        }
    }

    <T> T transaction(Supplier<T> work) {
        try {
            return tx.execute(s -> work.get());
        } catch (org.springframework.dao.PessimisticLockingFailureException concurrent) {
            throw Fault.conflict("身份变更冲突，请刷新后重新确认");
        } catch (DataIntegrityViolationException conflict) {
            throw Fault.conflict("标识、绑定或修订冲突，请刷新后核对");
        }
    }

    <T> T change(LoginSessions.User user, String action, String target, Supplier<T> work) {
        try {
            return transaction(
                    () -> {
                        if (user.superAdmin()
                                && java.util.Set.of("ACCOUNT", "RESET", "OFFBOARD")
                                        .contains(action)) sessions.guardLeadership();
                        sessions.guard(user);
                        T result = work.get();
                        events.add(user.username(), action, target, true);
                        return result;
                    });
        } catch (RuntimeException error) {
            events.add(user.username(), action, target, false);
            throw error;
        }
    }

    Object admin(LoginSessions.User user, String action, String target, Runnable work) {
        if (!user.superAdmin() || !user.ready()) throw Fault.forbidden();
        return change(
                user,
                action,
                target,
                () -> {
                    work.run();
                    return OK;
                });
    }
}
