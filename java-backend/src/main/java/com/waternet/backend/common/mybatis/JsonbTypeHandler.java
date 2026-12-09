package com.waternet.backend.common.mybatis;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/**
 * PostgreSQL {@code jsonb} 字段的 TypeHandler。
 *
 * <p>为什么必须要有它：JDBC 的 {@code setString} 会把参数当成 {@code varchar} 发给 PG，
 * 而 {@code jsonb} 列不接受隐式转换，直接报
 * 「字段 "content_json" 的类型为 jsonb, 但表达式的类型为 character varying」。</p>
 *
 * <p>这里用 {@link Types#OTHER} 而不是 {@code org.postgresql.util.PGobject}：
 * PG 驱动是 {@code runtime} 作用域，编译期拿不到它的类。
 * 以 OTHER 类型发送时驱动会把参数标记为「未指定类型」，
 * PostgreSQL 再按目标列类型（jsonb）自动强制转换 —— 效果与 PGobject 一致，
 * 且不必为一个类型转换去放宽驱动依赖的作用域。</p>
 *
 * <p>读取时 {@code getString} 拿到的就是 JSON 文本，无需额外转换。</p>
 */
@MappedTypes(String.class)
@MappedJdbcTypes(JdbcType.OTHER)
public class JsonbTypeHandler extends BaseTypeHandler<String> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, String parameter,
                                    JdbcType jdbcType) throws SQLException {
        ps.setObject(i, parameter, Types.OTHER);
    }

    @Override
    public String getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return rs.getString(columnName);
    }

    @Override
    public String getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return rs.getString(columnIndex);
    }

    @Override
    public String getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return cs.getString(columnIndex);
    }
}
