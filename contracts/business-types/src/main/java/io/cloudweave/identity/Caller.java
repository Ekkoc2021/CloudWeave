package io.cloudweave.identity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.lang.annotation.*;

@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@AuthenticationPrincipal(expression = "attributes['actor']", errorOnInvalidType = true)
public @interface Caller {}
