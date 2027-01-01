package io.cloudweave.knowledge;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class LibraryEndpoint {
    @Bean
    ServiceBean<Library> knowledgeRpc(ApplicationContext context, Channel channel, Knowledge knowledge, RetrievalEngine engine, io.cloudweave.identity.Identities identities,
            io.cloudweave.identity.GrantDocuments documents) {
        return DomainApplication.expose(context, Library.class, new DubboLibraryTriple.LibraryImplBase() {
            @Override
            public Reply documents(Call request) {
                return channel.serve(request, "knowledge.documents", Set.of("iam"),
                        io.cloudweave.identity.GrantCatalog.Request.class, documents::available);
            }

            @Override
            public Reply source(Call request) {
                return channel.serve(request, "knowledge.source", Set.of("runtime", "evaluation"),
                        Messages.Source.class, v -> knowledge.source(v.subject().resolve(identities), v.id()));
            }

            @Override
            public Reply search(Call request) {
                return channel.serve(request, "knowledge.search", Set.of("runtime"), Messages.Search.class, q -> {
                    var notices = new java.util.ArrayList<String>();
                    var page = engine.prepare(q.subject().resolve(identities), q.base(), q.ref(), q.query(),
                            q.topK(), q.fallback(), notices::add, q.run(), q.limits(), q.assessment());
                    return new SearchResult(page, notices);
                });
            }
        });
    }
}
