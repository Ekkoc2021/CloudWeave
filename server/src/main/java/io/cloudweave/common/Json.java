package io.cloudweave.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;

@Component
public record Json(ObjectMapper mapper) {
    public String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Serialization failed", ex);
        }
    }

    public <T> T read(String value, Class<T> type) {
        try {
            return mapper.readValue(value, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Invalid stored document", ex);
        }
    }

    public static String key(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9._-]{0,63}")) {
            throw Fault.invalid("标识以小写字母开头，仅支持小写英文、数字、点、横线或下划线，最多 64 位");
        }
        return value;
    }
}
