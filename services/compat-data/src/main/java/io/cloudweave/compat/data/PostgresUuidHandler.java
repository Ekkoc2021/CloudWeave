package io.cloudweave.compat.data;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** Keep UUID values native so id comparisons can use a PostgreSQL UUID index. */
@MappedTypes(UUID.class)
public final class PostgresUuidHandler extends BaseTypeHandler<UUID> {
    @Override
    public void setNonNullParameter(PreparedStatement ps, int index, UUID value, JdbcType type)
            throws SQLException {
        ps.setObject(index, value);
    }

    @Override
    public UUID getNullableResult(ResultSet rs, String name) throws SQLException {
        return rs.getObject(name, UUID.class);
    }

    @Override
    public UUID getNullableResult(ResultSet rs, int index) throws SQLException {
        return rs.getObject(index, UUID.class);
    }

    @Override
    public UUID getNullableResult(CallableStatement statement, int index) throws SQLException {
        return statement.getObject(index, UUID.class);
    }
}
