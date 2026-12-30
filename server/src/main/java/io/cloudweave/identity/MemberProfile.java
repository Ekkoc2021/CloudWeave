package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public record MemberProfile(
        @NotNull Role role,
        @NotNull Channel channel,
        @NotNull Boolean enabled,
        @NotNull Boolean delegable,
        @Min(1) @Max(1000) int maxInFlight,
        @Size(max = 128) String clientId,
        @Size(max = 160) String subject,
        @NotNull @Valid Rights rights) {
    public enum Role {
        OWNER,
        ADMIN,
        DEVELOPER,
        REVIEWER,
        VIEWER
    }

    public enum Channel {
        BOOTSTRAP,
        KEY,
        ENTERPRISE,
        DELEGATED,
        CONSOLE
    }

    public void check() {
        if (role == Role.REVIEWER
                || role == Role.OWNER
                || channel == Channel.BOOTSTRAP
                || channel == Channel.DELEGATED
                || channel == Channel.CONSOLE) throw Fault.invalid("此身份仅允许由平台建立");
        if (channel == Channel.ENTERPRISE) {
            if (clientId == null
                    || clientId.isBlank()
                    || subject == null
                    || subject.isBlank()
                    || !clientId.equals(clientId.strip())
                    || !subject.equals(subject.strip())) throw Fault.invalid("请精确填写签发方的客户端标识和主体标识");
        } else if (clientId != null || subject != null) throw Fault.invalid("API 密钥身份不能映射企业主体");
        if (role == Role.ADMIN && delegable) throw Fault.invalid("管理身份不能转授");
        rights.check();
    }
}
