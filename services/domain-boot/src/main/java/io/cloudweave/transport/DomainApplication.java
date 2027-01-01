package io.cloudweave.transport;

import org.apache.dubbo.config.spring.ServiceBean;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

import java.util.Map;

@SpringBootConfiguration
@EnableAutoConfiguration
@ConfigurationPropertiesScan("io.cloudweave")
@ComponentScan(basePackages = "io.cloudweave", excludeFilters = {
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = "io\\.cloudweave\\.reservation\\..*")
})
@EnableDubbo
public class DomainApplication {
    public static void start(String domain, String... args) {
        String name = "cw-" + domain;
        String roles = switch (domain) {
            case "runtime" -> "API,CONSOLE,RUN,WORKFLOW,OPERATIONS";
            case "knowledge" -> "API,CONSOLE,INGEST,OPERATIONS";
            case "evaluation" -> "API,CONSOLE,EVAL,OPERATIONS";
            case "iam", "tool", "model" -> "API,CONSOLE,OPERATIONS";
            case "studio" -> "API,CONSOLE";
            default -> throw new IllegalArgumentException("Unknown service");
        };
        var settings = Map.<String, Object>of(
                "cw.domain", domain, "cw.node.roles", roles,
                "spring.application.name", name, "spring.flyway.enabled", false,
                "dubbo.application.name", name, "dubbo.application.qos-enable", false,
                "dubbo.protocol.name", "tri",
                "dubbo.consumer.filter", "-authenticationPrepare,-contextHolderParametersSelectedTransfer",
                "dubbo.provider.filter", "-authenticationResolver,-authenticationExceptionTranslator");
        new SpringApplicationBuilder(DomainApplication.class)
                .properties("dubbo.application.register-mode=interface", "dubbo.application.protocol=tri")
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("domainBoundary", settings)))
                .run(args);
    }

    public static <T> ServiceBean<T> expose(ApplicationContext context, Class<T> type, T provider) {
        var service = new ServiceBean<T>(context);
        service.setInterface(type);
        service.setRef(provider);
        return service;
    }
}
