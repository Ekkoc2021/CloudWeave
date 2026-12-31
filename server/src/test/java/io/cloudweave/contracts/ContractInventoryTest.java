package io.cloudweave.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.json.JsonMapper;

import jakarta.validation.constraints.*;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

/** Export Spring's mappings and Jackson wire properties without a running app or a database. */
class ContractInventoryTest {
    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private final Map<String, Object> components = new TreeMap<>();
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, Object> routes = new TreeMap<>();

    private final class Inspector extends RequestMappingHandlerMapping {
        void inspect(Class<?> type) {
            for (var method : type.getDeclaredMethods()) {
                var mapping = getMappingForMethod(method, type);
                if (mapping == null) continue;
                for (var path : mapping.getPatternValues()) {
                    for (var verb : mapping.getMethodsCondition().getMethods()) {
                        String key = verb + " " + path.replaceAll("\\{([^}:]+):[^}]+}", "{$1}");
                        assertNull(routes.put(key, describe(method)), key);
                    }
                }
            }
        }
    }

    @Test
    void indexControllersAndWireTypes() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        var inspector = new Inspector();
        for (var bean : scanner.findCandidateComponents("io.cloudweave")) {
            var type = Class.forName(bean.getBeanClassName());
            if (type.getName().contains(".test.")
                    || type.getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .getPath()
                            .contains("/test-classes/")) continue;
            inspector.inspect(type);
        }
        for (String name :
                List.of(
                        "LoginAccounts$Account",
                        "LoginAccounts$Sync",
                        "LoginManager$Enrollment",
                        "LoginManager$Unbound",
                        "LoginSessions$Session",
                        "LoginSessions$Login",
                        "LoginSessions$Ticket",
                        "WorkspaceDirectory$Snapshot",
                        "LoginEvents$Event")) {
            schema(mapper.constructType(Class.forName("io.cloudweave.identity." + name)), false);
        }
        schema(mapper.constructType(io.cloudweave.common.Fault.Problem.class), false);
        var output = Path.of("target/contract-inventory.json");
        Files.createDirectories(output.getParent());
        mapper.writerWithDefaultPrettyPrinter()
                .writeValue(output.toFile(), Map.of("routes", routes, "schemas", components));
        assertTrue(routes.containsKey("POST /v1/console/logout"));
        assertFalse(routes.containsKey("POST /identity/v1/console/logout"));
        assertTrue(routes.containsKey("GET /learn/{file}"));
        assertTrue(components.containsKey("Out_ScimApi_Page"));
    }

    private Map<String, Object> describe(Method m) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handler", m.getDeclaringClass().getSimpleName() + "." + m.getName());
        var params = new ArrayList<Map<String, Object>>();
        result.put("parameters", params);
        for (Parameter p : m.getParameters()) {
            var body = p.getAnnotation(RequestBody.class);
            var type = mapper.constructType(p.getParameterizedType());
            if (body != null) {
                result.put("body", schema(type, true));
                result.put("bodyRequired", body.required());
                continue;
            }
            var path = p.getAnnotation(PathVariable.class);
            var query = p.getAnnotation(RequestParam.class);
            var header = p.getAnnotation(RequestHeader.class);
            if (query == null && path == null && header == null) continue;
            String name =
                    path != null
                            ? pick(path.name(), path.value(), p.getName())
                            : query != null
                                    ? pick(query.name(), query.value(), p.getName())
                                    : pick(header.name(), header.value(), p.getName());
            String value =
                    query != null
                            ? query.defaultValue()
                            : header != null ? header.defaultValue() : ValueConstants.DEFAULT_NONE;
            boolean hasDefault = !ValueConstants.DEFAULT_NONE.equals(value);
            boolean required =
                    path != null
                            || !hasDefault
                                    && (query != null ? query.required() : header.required());
            var param = new LinkedHashMap<String, Object>();
            param.put("name", name);
            param.put("in", path != null ? "path" : query != null ? "query" : "header");
            param.put("required", required);
            var spec = new LinkedHashMap<>(schema(type, true));
            if (hasDefault) spec.put("default", mapper.convertValue(value, type));
            param.put("schema", spec);
            params.add(param);
        }
        JavaType type = mapper.constructType(m.getGenericReturnType());
        if (type.hasRawClass(ResponseEntity.class)) type = type.containedType(0);
        result.put("result", schema(type, false));
        var status = AnnotatedElementUtils.findMergedAnnotation(m, ResponseStatus.class);
        result.put("status", status == null ? 200 : status.code().value());
        return result;
    }

    private String pick(String... values) {
        return Arrays.stream(values).filter(v -> !v.isEmpty()).findFirst().orElseThrow();
    }

    private String label(JavaType t) {
        Class<?> raw = t.getRawClass();
        String name = raw.getName().substring(raw.getPackageName().length() + 1).replace('$', '_');
        for (int i = 0; i < t.containedTypeCount(); i++) name += "_" + label(t.containedType(i));
        return name;
    }

    private Map<String, Object> schema(JavaType t, boolean input) {
        if (t == null || t.isJavaLangObject() || t.hasRawClass(void.class)) return Map.of();
        Class<?> raw = t.getRawClass();
        if (raw == String.class || raw == char.class || raw == Character.class)
            return Map.of("type", "string");
        if (raw == UUID.class) return Map.of("type", "string", "format", "uuid");
        if (raw == LocalDate.class) return Map.of("type", "string", "format", "date");
        if (raw == Instant.class || raw == OffsetDateTime.class)
            return Map.of("type", "string", "format", "date-time");
        if (raw == Boolean.class || raw == boolean.class) return Map.of("type", "boolean");
        if (raw == int.class || raw == Integer.class || raw == short.class || raw == Short.class)
            return Map.of("type", "integer", "format", "int32");
        if (raw == Long.class || raw == long.class)
            return Map.of("type", "integer", "format", "int64");
        if (raw == Double.class || raw == double.class || Number.class.isAssignableFrom(raw))
            return Map.of("type", "number");
        if (raw
                == org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
                        .class) return Map.of("type", "string");
        if (raw == MultipartFile.class) return Map.of("type", "string", "format", "binary");
        if (raw.isEnum()) return Map.of("type", "string", "enum", raw.getEnumConstants());
        if (JsonNode.class.isAssignableFrom(raw)) return Map.of();
        if (t.isMapLikeType())
            return Map.of(
                    "type", "object", "additionalProperties", schema(t.getContentType(), input));
        if (t.isCollectionLikeType() || t.isArrayType()) {
            var shape = new TreeMap<String, Object>();
            shape.put("type", "array");
            shape.put("items", schema(t.getContentType(), input));
            if (Set.class.isAssignableFrom(raw)) shape.put("uniqueItems", true);
            return shape;
        }
        if (raw == java.time.Duration.class) return Map.of("type", "string", "format", "duration");
        if (!raw.getName().startsWith("io.cloudweave."))
            throw new IllegalArgumentException("Unmapped type " + t);
        String key = (input ? "In_" : "Out_") + label(t);
        var ref = Map.<String, Object>of("$ref", "#/components/schemas/" + key);
        String previous = owners.putIfAbsent(key, t.toCanonical());
        if (previous != null) {
            assertEquals(previous, t.toCanonical(), key);
            return ref;
        }
        Map<String, Object> properties = new TreeMap<>();
        var required = new TreeSet<String>();
        var desc =
                input
                        ? mapper.getDeserializationConfig().introspect(t)
                        : mapper.getSerializationConfig().introspect(t);
        for (var prop : desc.findProperties()) {
            if (input ? !prop.couldDeserialize() : !prop.couldSerialize()) continue;
            var member = prop.getPrimaryMember();
            var pt = prop.getPrimaryType();
            var shape = new TreeMap<>(schema(pt, input));
            if (input) {
                constraints(shape, member);
                if (raw.isRecord() && pt.isCollectionLikeType()) {
                    for (var component : raw.getRecordComponents()) {
                        if (component.getName().equals(prop.getInternalName())
                                && component.getAnnotatedType()
                                        instanceof AnnotatedParameterizedType collection
                                && collection.getAnnotatedActualTypeArguments()[0]
                                        .isAnnotationPresent(NotBlank.class)) {
                            shape.put(
                                    "items",
                                    Map.of("type", "string", "minLength", 1, "pattern", "\\S"));
                        }
                    }
                }
                if (member.hasAnnotation(NotNull.class)
                        || member.hasAnnotation(NotBlank.class)
                        || member.hasAnnotation(NotEmpty.class)
                        || prop.isRequired()
                        || (pt.isPrimitive()
                                && (member.hasAnnotation(Positive.class)
                                        || member.hasAnnotation(Min.class)
                                                && member.getAnnotation(Min.class).value() > 0)))
                    required.add(prop.getName());
            } else if (pt.isPrimitive()) required.add(prop.getName());
            else if (!shape.isEmpty()) {
                var actual = Map.copyOf(shape);
                shape.clear();
                shape.put("anyOf", List.of(actual, Map.of("type", "null")));
            }
            properties.put(prop.getName(), shape);
        }
        Map<String, Object> spec = new TreeMap<>();
        spec.put("type", "object");
        spec.put("properties", properties);
        spec.put("additionalProperties", false);
        if (!required.isEmpty()) spec.put("required", required);
        components.put(key, spec);
        return ref;
    }

    private static void constraints(Map<String, Object> shape, AnnotatedMember member) {
        if (member.hasAnnotation(Min.class))
            shape.put("minimum", member.getAnnotation(Min.class).value());
        if (member.hasAnnotation(Max.class))
            shape.put("maximum", member.getAnnotation(Max.class).value());
        if (member.hasAnnotation(Positive.class)) shape.put("exclusiveMinimum", 0);
        if (member.hasAnnotation(PositiveOrZero.class)) shape.put("minimum", 0);
        if (member.hasAnnotation(DecimalMin.class)) {
            var min = member.getAnnotation(DecimalMin.class);
            shape.put(
                    min.inclusive() ? "minimum" : "exclusiveMinimum",
                    new java.math.BigDecimal(min.value()));
        }
        if (member.hasAnnotation(DecimalMax.class)) {
            var max = member.getAnnotation(DecimalMax.class);
            shape.put(
                    max.inclusive() ? "maximum" : "exclusiveMaximum",
                    new java.math.BigDecimal(max.value()));
        }
        if (member.hasAnnotation(Pattern.class))
            // Jakarta matches the entire string. JSON Schema otherwise matches a substring.
            shape.put("pattern", "^(?:" + member.getAnnotation(Pattern.class).regexp() + ")$");
        if (member.hasAnnotation(NotBlank.class)) shape.putIfAbsent("pattern", "\\S");
        var size = member.getAnnotation(Size.class);
        String suffix =
                "array".equals(shape.get("type"))
                        ? "Items"
                        : "object".equals(shape.get("type")) ? "Properties" : "Length";
        if (size != null) {
            if (size.min() > 0) shape.put("min" + suffix, size.min());
            if (size.max() != Integer.MAX_VALUE) shape.put("max" + suffix, size.max());
        }
        if (member.hasAnnotation(NotBlank.class) || member.hasAnnotation(NotEmpty.class))
            shape.putIfAbsent("min" + suffix, 1);
    }
}
