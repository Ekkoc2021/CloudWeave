package io.cloudweave.compat.rpc;

import io.cloudweave.probe.v1.RuntimeProbe;

import java.io.IOException;
import java.net.InetAddress;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ServiceBean;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

final class ProbeApplications {
    // Dubbo treats "localhost" and 127.* as automatic network selection.
    static final String HOST = "localhost.";

    private ProbeApplications() {}

    static ConfigurableApplicationContext start(boolean provider, int port) throws IOException {
        for (var address : InetAddress.getAllByName(HOST)) {
            if (!address.isLoopbackAddress()) throw new IOException("Probe requires a loopback address");
        }
        String nacosPort = System.getenv("CW_PROBE_NACOS_PORT");
        String registry = nacosPort == null ? "N/A" : "nacos://127.0.0.1:" + Integer.parseInt(nacosPort);
        String direct = nacosPort == null ? "tri://" + HOST + ":" + port : "";
        String name = provider ? "cw-probe-provider" : "cw-probe-consumer";
        return new SpringApplicationBuilder(provider ? Provider.class : Consumer.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.application.name=" + name,
                        "--spring.main.banner-mode=off",
                        "--logging.level.root=ERROR",
                        "--dubbo.application.name=" + name,
                        "--dubbo.application.qos-enable=false",
                        "--dubbo.application.register-mode=instance",
                        "--dubbo.registry.address=" + registry,
                        "--dubbo.protocol.name=tri",
                        // One worker deliberately reuses the same thread across XID and control calls.
                        "--dubbo.protocol.threads=1",
                        "--dubbo.protocol.threadpool=fixed",
                        "--dubbo.protocol.host=" + HOST,
                        "--dubbo.protocol.port=" + port,
                        "--probe.url=" + direct);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableDubbo
    static class Provider {
        @Bean
        ServiceBean<RuntimeProbe> runtimeProbe(ApplicationContext context) {
            var service = new ServiceBean<RuntimeProbe>(context);
            service.setInterface(RuntimeProbe.class);
            service.setRef(new ProbeProvider());
            return service;
        }

        public static void main(String[] args) throws IOException {
            try (var application = start(true, Integer.parseInt(args[0]))) {
                System.out.println("CW_PROBE_READY");
                System.in.read(); // Parent closes the pipe on normal exit and on JVM termination.
            }
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableDubbo
    static class Consumer {
        @DubboReference(
                protocol = "tri",
                url = "${probe.url}",
                scope = "remote",
                cluster = "failfast",
                retries = 0,
                timeout = 5000)
        RuntimeProbe client;
    }
}
