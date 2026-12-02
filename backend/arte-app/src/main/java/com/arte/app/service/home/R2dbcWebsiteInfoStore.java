package com.arte.app.service.home;

import com.arte.app.common.enums.WebsiteResolveTypeEnum;
import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.core.enums.HttpRequestTypeEnum;
import com.arte.core.enums.StatusEnum;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Arrays;

/**
 * 读取资讯站点配置，供刷新任务和标识图片回源使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:51 ✾
 */
final class R2dbcWebsiteInfoStore {
    private static final String WEBSITE_QUERY = """
            SELECT id, name, module, type, website_order, website_status, logo_url, request_type, resolve_type,
                   information_url, module_url, formatter, field_mapping, data_path, condition_path, condition_value,
                   request_headers, logo_request_headers, request_body, proxy
            FROM arte_home_website_info
            """;

    private final DatabaseClient database;

    R2dbcWebsiteInfoStore(DatabaseClient database) {
        this.database = database;
    }

    /** 读取已启用的站点配置。 */
    Flux<WebsiteInfoDto> listActive() {
        return database.sql(WEBSITE_QUERY + " WHERE website_status = :status")
                .bind("status", StatusEnum.DOING.getValue()).map((row, metadata) -> mapWebsite(row)).all();
    }

    /** 按 ID 读取标识图片回源使用的当前站点配置。 */
    Mono<WebsiteInfoDto> findById(int id) {
        return database.sql(WEBSITE_QUERY + " WHERE id = :id")
                .bind("id", id).map((row, metadata) -> mapWebsite(row)).one();
    }

    private static WebsiteInfoDto mapWebsite(Row row) {
        WebsiteInfoDto website = new WebsiteInfoDto();
        website.setId(row.get("id", Integer.class));
        website.setName(row.get("name", String.class));
        website.setModule(row.get("module", String.class));
        website.setType(row.get("type", String.class));
        website.setWebsiteOrder(row.get("website_order", Integer.class));
        Integer status = row.get("website_status", Integer.class);
        if (status != null) {
            website.setWebsiteStatus(StatusEnum.fromValue(status));
        }
        website.setLogoUrl(row.get("logo_url", String.class));
        String requestType = row.get("request_type", String.class);
        website.setRequestType(Arrays.stream(HttpRequestTypeEnum.values())
                .filter(type -> type.getValue().equals(requestType)).findFirst().orElse(null));
        String resolveType = row.get("resolve_type", String.class);
        website.setResolveType(Arrays.stream(WebsiteResolveTypeEnum.values())
                .filter(type -> type.getValue().equals(resolveType)).findFirst().orElse(null));
        website.setInformationUrl(row.get("information_url", String.class));
        website.setModuleUrl(row.get("module_url", String.class));
        website.setFormatter(row.get("formatter", String.class));
        website.setFieldMapping(row.get("field_mapping", String.class));
        website.setDataPath(row.get("data_path", String.class));
        website.setConditionPath(row.get("condition_path", String.class));
        website.setConditionValue(row.get("condition_value", String.class));
        website.setRequestHeaders(row.get("request_headers", String.class));
        website.setLogoRequestHeaders(row.get("logo_request_headers", String.class));
        website.setRequestBody(row.get("request_body", String.class));
        website.setProxy(row.get("proxy", Boolean.class));
        return website;
    }
}
