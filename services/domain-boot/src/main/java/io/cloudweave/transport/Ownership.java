package io.cloudweave.transport;

import io.cloudweave.cluster.BusinessScope;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcRegistrations;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The same reviewed manifest drives Nginx, MVC registration and the scheduler. */
@Configuration(proxyBeanMethods = false)
public class Ownership {
    record Boundary(String domain, Map<String, Set<String>> owners) implements BusinessScope {
        static Boundary load(String domain) throws IOException {
            var rows = new ClassPathResource("ownership.tsv").getContentAsString(StandardCharsets.UTF_8);
            var entries = new HashMap<String, Set<String>>();
            for (var line : rows.lines().skip(1).toList()) {
                var row = line.split("\\t", 3);
                String key = normalize(row[0].replaceFirst("^PAGE ", ""));
                if (entries.put(key, Set.of(row[1].split("\\+"))) != null)
                    throw new IllegalStateException("Duplicate boundary " + key);
            }
            return new Boundary(domain, Map.copyOf(entries));
        }

        // MVC may name a variable {key} where OpenAPI calls the same segment {agentKey}.
        private static String normalize(String path) {
            return path.replaceAll("[{][^/}]+[}]", "{}");
        }

        boolean owns(String raw) {
            String key = normalize(raw);
            if (!owners.containsKey(key)) throw new IllegalStateException("Unassigned surface " + key);
            return owners.get(key).contains(domain);
        }

        @Override
        public boolean schedules(Method method) {
            var name = method.getDeclaringClass().getName();
            if (!name.startsWith("io.cloudweave.")) return true;
            if (name.equals("io.cloudweave.reservation.ReservationRecovery") && method.getName().equals("recover"))
                return "runtime".equals(domain);
            return owns("JOB " + name.substring("io.cloudweave.".length()) + "#" + method.getName());
        }
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Boundary boundary(Environment environment) throws IOException {
        return Boundary.load(environment.getRequiredProperty("cw.domain"));
    }

    @Bean
    WebMvcRegistrations domainRoutes(Boundary boundary) {
        return new WebMvcRegistrations() {
            @Override
            public RequestMappingHandlerMapping getRequestMappingHandlerMapping() {
                return new RequestMappingHandlerMapping() {
                    @Override
                    protected void registerHandlerMethod(Object handler, Method method, RequestMappingInfo info) {
                        if (method.getDeclaringClass().getName().startsWith("io.cloudweave.")) {
                            var methods = info.getMethodsCondition().getMethods();
                            if (methods.isEmpty()) throw new IllegalStateException("HTTP verb missing " + method);
                            for (var path : info.getPatternValues())
                                for (var verb : methods)
                                    if (!boundary.owns(verb + " " + path)) return;
                        }
                        super.registerHandlerMethod(handler, method, info);
                    }
                };
            }
        };
    }
}
