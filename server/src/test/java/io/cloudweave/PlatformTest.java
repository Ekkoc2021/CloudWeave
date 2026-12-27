package io.cloudweave;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"cw.clients[0].project=testa","cw.clients[0].client=test","cw.clients[0].user=user",
        "cw.clients[0].token=test-placeholder-for-integration-00001","cw.clients[0].admin=true",
        "cw.clients[1].project=testb","cw.clients[1].client=test","cw.clients[1].user=user",
        "cw.clients[1].token=test-placeholder-for-integration-00002","cw.clients[1].admin=true"})
@EnabledIfEnvironmentVariable(named="CW_DB_TEST", matches="true")
@AutoConfigureMockMvc
class PlatformTest {
    @Autowired MockMvc mvc;
    @Autowired Access access;
    @Autowired Catalog catalog;
    private final String key="app-"+UUID.randomUUID();

    @Test void security() throws Exception {
        mvc.perform(get("/v1/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/me").header("Authorization","Bearer wrong")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/me").header("Authorization","Bearer test-placeholder-for-integration-00001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.project").value("testa"));
    }

    @Test void revisionsAreIsolated() {
        var a=access.resolve("testa","test","user");
        var b=access.resolve("testb","test","user");
        var first=new AgentSpec("v1","test","prompt",AgentSpec.Mode.CHAT,null,3,2,45,List.of(),"");
        catalog.save(a,key,0,first);
        assertThatThrownBy(()->catalog.version(a,key,null)).isInstanceOf(Fault.class);
        var published=catalog.publish(a,key,1);
        assertThat(catalog.publish(a,key,1)).isEqualTo(published);
        assertThatThrownBy(()->catalog.save(a,key,0,first)).isInstanceOf(Fault.class);
        assertThatThrownBy(()->catalog.draft(b,key)).isInstanceOf(Fault.class);
        var second=new AgentSpec("v2","test","prompt",AgentSpec.Mode.CHAT,null,3,2,45,List.of(),"");
        catalog.save(a,key,1,second);
        assertThat(catalog.version(a,key,null).spec().name()).isEqualTo("v1");
        catalog.publish(a,key,2);
        assertThat(catalog.version(a,key,null).spec().name()).isEqualTo("v2");
        catalog.rollback(a,key,published.id());
        assertThat(catalog.version(a,key,null).spec()).isEqualTo(first);
        assertThat(catalog.history(a,key)).hasSize(2);
    }
}
