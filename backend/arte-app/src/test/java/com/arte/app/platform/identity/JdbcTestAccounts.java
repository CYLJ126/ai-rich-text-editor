package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.UserDto;
import com.arte.core.enums.StatusEnum;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

public final class JdbcTestAccounts implements RbacAccountReader.AccountQueries {
    private static final String BY_ID = "SELECT id, user_name, status, create_time FROM arte_rbac_user WHERE id = ?";
    private static final RowMapper<UserDto> IDENTITY = (row, index) -> {
        var user = new UserDto();
        user.setId(row.getLong("id"));
        user.setUserName(row.getString("user_name"));
        Integer status = row.getObject("status", Integer.class);
        user.setStatus(Arrays.stream(StatusEnum.values()).filter(value -> value.getValue().equals(status)).findFirst().orElse(null));
        user.setCreateTime(row.getObject("create_time", LocalDateTime.class));
        return user;
    };

    private final JdbcTemplate sql;

    public JdbcTestAccounts(DataSource source) {
        sql = new JdbcTemplate(source);
        sql.setQueryTimeout(30);
    }

    @Override
    public List<UserDto> selectIdentityByName(String name) {
        return sql.query("SELECT id, user_name, status, create_time FROM arte_rbac_user WHERE user_name = ?", IDENTITY, name);
    }

    @Override
    public List<UserDto> selectIdentityById(long id) {
        return sql.query(BY_ID, IDENTITY, id);
    }

    @Override
    public List<UserDto> selectCurrentIdentityById(long id) {
        return sql.query(BY_ID + " FOR UPDATE", IDENTITY, id);
    }

    UserDto find(long id) {
        return DataAccessUtils.singleResult(selectIdentityById(id));
    }

    int delete(long id) {
        return sql.update("DELETE FROM arte_rbac_user WHERE id = ?", id);
    }
}
