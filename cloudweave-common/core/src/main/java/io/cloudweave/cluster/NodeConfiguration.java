package io.cloudweave.cluster;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.TaskManagementConfigUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.lang.reflect.Method;

@Configuration(proxyBeanMethods = false)
class NodeConfiguration {
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static NodeRoles nodeRoles(Environment env) { return new NodeRoles(env); }

    // Same Spring scheduler and lifecycle as @EnableScheduling. Filter before registration:
    // no idle timer, transaction or database polling on a node that does not own the job.
    @Bean(name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static ScheduledAnnotationBeanPostProcessor scheduling(
            NodeRoles nodes, org.springframework.beans.factory.ObjectProvider<BusinessScope> scopes) {
        return new ScheduledAnnotationBeanPostProcessor() {
            @Override
            protected void processScheduled(Scheduled scheduled, Method method, Object bean) {
                BusinessScope scope = scopes.getIfAvailable();
                if (scope != null) {
                    if (scope.schedules(method)) super.processScheduled(scheduled, method, bean);
                    return;
                }
                RunsOn owner = method.getDeclaringClass().getAnnotation(RunsOn.class);
                if (owner == null || nodes.has(owner.value())) super.processScheduled(scheduled, method, bean);
            }
        };
    }

    @Bean
    WebMvcConfigurer surface(NodeRoles nodes) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                        String path = mapping == null ? request.getServletPath() : mapping.toString();
                        if (nodes.permits(path)) return true;
                        response.setStatus(404);
                        return false;
                    }
                });
            }
        };
    }
}
