package com.arte.app.platform.identity;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureSql;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.article.infrastructure.ArticleSql.RowMapper;
import com.arte.core.enums.StatusEnum;
import org.springframework.dao.support.DataAccessUtils;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

public final class R2dbcTestAccounts implements RbacAccountReader.AccountQueries {
    private static final String BY_ID = "SELECT id, user_name, status, create_time FROM arte_rbac_user WHERE id = ?";
    private static final RowMapper<UserDto> IDENTITY = (row, index) -> {
        var user = new UserDto();
        user.setId(row.getLong("id"));
        user.setUserName(row.getString("user_name"));
        String status = row.getString("status");
        user.setStatus(Arrays.stream(StatusEnum.values()).filter(value -> value.getValue().toString().equals(status)).findFirst().orElse(null));
        user.setCreateTime(row.getObject("create_time", LocalDateTime.class));
        return user;
    };

    private final FixtureSql sql;

    public R2dbcTestAccounts(FixtureDatabase source) {
        sql = new FixtureSql(source);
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
