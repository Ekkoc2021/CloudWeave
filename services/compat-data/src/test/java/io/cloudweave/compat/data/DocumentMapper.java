package io.cloudweave.compat.data;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.UUID;

@Mapper
interface DocumentMapper extends BaseMapper<DocumentMapper.Document> {
    @TableName("probe_document")
    record Document(
            @TableId(type = IdType.INPUT) UUID id,
            String tenant,
            String project,
            String kb,
            String documentKey,
            boolean active,
            String title) {}

    /** In production the service derives this scope from its verified principal. */
    record Scope(String tenant, String project, String basesJson, String documentsJson) {}

    List<UUID> lexical(@Param("scope") Scope scope, @Param("terms") String terms, @Param("k") int k);

    List<UUID> vector(@Param("scope") Scope scope, @Param("needle") String needle, @Param("k") int k);
}
