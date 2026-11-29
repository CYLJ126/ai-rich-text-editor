package com.arte.app.service.home.website;

import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.core.enums.HttpRequestTypeEnum;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class NewsListFetcherTest {

    @Test
    void configuredWebsiteRejectsMissingProxyAddressBeforeSending() {
        var failure = assertThrows(IllegalArgumentException.class, () -> NewsListFetcher.buildHttpRequest(
                HttpRequestTypeEnum.GET, "http://127.0.0.1", "", "", true, "", 0, 1000));
        assertTrue(failure.getMessage().contains("http.proxy.host 和 http.proxy.port"));
    }

    @Test
    public void fetchNews() throws Exception {
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/news", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getRawQuery());
                byte[] body = "fixture".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var websiteInfo = new WebsiteInfoDto();
            websiteInfo.setProxy(false);
            websiteInfo.setInformationUrl("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/news?time=${unix-milli}");
            websiteInfo.setRequestType(HttpRequestTypeEnum.GET);

            assertEquals("fixture", NewsListFetcher.fetchNews(websiteInfo, "", 0, 1000));
            assertTrue(query.get().matches("time=\\d+"));
        } finally {
            server.stop(0);
        }
    }
}
