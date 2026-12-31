package io.cloudweave.compat.data;

import static org.junit.jupiter.api.Assertions.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.junit.jupiter.api.Test;

import java.io.IOException;

class MapperContractTest {
    @Test
    void returningMutationIsMarkedDirtyEvenWithoutDatabase() throws IOException {
        var config = new MybatisConfiguration();
        config.getTypeHandlerRegistry().register(PostgresUuidHandler.class);
        String resource = "mapper/OutboxMapper.xml";
        try (var stream = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(stream, config, resource, config.getSqlFragments()).parse();
        }
        var claim = config.getMappedStatement(OutboxMapper.class.getName() + ".claim");
        assertTrue(claim.isDirtySelect());
        assertTrue(claim.isFlushCacheRequired());
        assertFalse(claim.isUseCache());
    }
}
