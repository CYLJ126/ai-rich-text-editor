package com.arte.app.service.home.website;

import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.core.enums.HttpRequestTypeEnum;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class NewsListEscapeStrParserTest {

    @Test
    public void parsesUnicodeEscapedMarkupAndHtmlEntities() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/news", exchange -> {
            try (exchange) {
                byte[] body = "document.write('\\u003ca href=\"/newsinfo/42\"\\u003e研究 &amp; 技术\\u003c/a\\u003e');"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/javascript; charset=UTF-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            WebsiteInfoDto config = new WebsiteInfoDto();
            config.setInformationUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/news");
            config.setFormatter("https://example.test${url}");
            config.setRequestType(HttpRequestTypeEnum.GET);
            config.setDataPath("a[href~=/(newsinfo|filedownload)/]");
            config.setFieldMapping("a#href||url,a(text)||title");
            config.setProxy(false);
            var items = new NewsListEscapeStrParser().parseNews(config);
            assertEquals(1, items.size());
            assertEquals("研究 & 技术", items.getFirst().getTitle());
            assertEquals("https://example.test/newsinfo/42", items.getFirst().getUrl());
        } finally {
            server.stop(0);
        }
    }
}
