package com.arte.app.service.home.website;

import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.core.enums.HttpRequestTypeEnum;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class NewsListStringParserTest {

    @Test
    public void extractsAnArrayEmbeddedInThePage() throws Exception {
        verify("<script>window.__INITIAL_STATE__=[{\"post_id\":\"42\",\"post_title\":\"新闻\",\"post_content\":\"摘要\"}];</script>",
                "<script>window.__INITIAL_STATE__=;</script>", "post_id||id,post_title||title,post_content||summary", "摘要");
    }

    @Test
    public void resolvesNestedInformationItems() throws Exception {
        verify("window.initialState={\"information\":{\"informationList\":{\"itemList\":["
                        + "{\"templateMaterial\":{\"itemId\":\"42\",\"widgetTitle\":\"新闻\",\"summary\":\"摘要\"}}]}}};</script>",
                "window.initialState=;</script>||information.informationList.itemList",
                "templateMaterial.itemId||id,templateMaterial.widgetTitle||title,templateMaterial.summary||summary", "摘要");
    }

    @Test
    public void usesTheTitleWhenANestedItemHasNoSummary() throws Exception {
        verify("window.initialState={\"localStation\":{\"data\":{\"flow\":{\"itemList\":["
                        + "{\"templateMaterial\":{\"itemId\":\"42\",\"widgetTitle\":\"新闻\"}}]}}}};</script>",
                "window.initialState=;</script>||localStation.data.flow.itemList",
                "templateMaterial.itemId||id,templateMaterial.widgetTitle||title,templateMaterial.summary||summary", "新闻");
    }

    private static void verify(String page, String path, String fields, String summary) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/news", exchange -> {
            try (exchange) {
                byte[] response = page.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            WebsiteInfoDto config = new WebsiteInfoDto();
            config.setInformationUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/news");
            config.setRequestType(HttpRequestTypeEnum.GET);
            config.setDataPath(path);
            config.setFieldMapping(fields);
            config.setFormatter("https://example.test/${id}");
            config.setProxy(false);
            var items = new NewsListStringParser().parseNews(config);
            assertEquals(1, items.size());
            var item = items.getFirst();
            assertEquals("新闻", item.getTitle());
            assertEquals(summary, item.getSummary());
            assertEquals("https://example.test/42", item.getUrl());
        } finally {
            server.stop(0);
        }
    }
}
