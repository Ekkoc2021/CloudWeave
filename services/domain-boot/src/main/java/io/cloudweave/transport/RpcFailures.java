package io.cloudweave.transport;

import io.cloudweave.common.Fault;
import org.apache.dubbo.rpc.RpcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** A transport timeout gives no assurance about committed writes at the provider. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
final class RpcFailures {
    private static final Logger log = LoggerFactory.getLogger(RpcFailures.class);

    @ExceptionHandler(RpcException.class)
    ResponseEntity<Fault.Problem> unavailable(RpcException failure) {
        var problem = new Fault(503, "DOMAIN_UNAVAILABLE", "依赖服务未能确认结果，请先查证操作状态").problem();
        log.warn("trace={} rpcCode={}", problem.traceId(), failure.getCode());
        return ResponseEntity.status(503).body(
                new Fault.Problem(problem.code(), problem.message(), problem.traceId(), false));
    }
}
