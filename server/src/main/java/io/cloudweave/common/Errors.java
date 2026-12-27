package io.cloudweave.common;

import jakarta.validation.ConstraintViolationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class Errors {
    private static final Logger log = LoggerFactory.getLogger(Errors.class);

    @ExceptionHandler(Fault.class)
    ResponseEntity<Fault.Problem> respond(Fault fault) {
        var response = ResponseEntity.status(fault.status);
        if (fault.status == 429) response.header("Retry-After", "5");
        return response.contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(fault.problem());
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        org.springframework.web.multipart.MultipartException.class,
        MethodArgumentNotValidException.class,
        MethodArgumentTypeMismatchException.class,
        ServletRequestBindingException.class,
        ConstraintViolationException.class
    })
    ResponseEntity<Fault.Problem> invalid() {
        return respond(Fault.invalid("请核对字段、类型和长度"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Fault.Problem> missing() {
        return respond(Fault.missing());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Fault.Problem> internal(Exception cause) {
        boolean db = cause instanceof DataAccessException;
        var problem =
                new Fault(db ? 503 : 500, db ? "UNAVAILABLE" : "INTERNAL_ERROR", "请求未完成，请联系维护者")
                        .problem();
        log.error("trace={} error={}", problem.traceId(), cause.getClass().getSimpleName());
        return ResponseEntity.status(db ? 503 : 500).body(problem);
    }
}
