package com.arte.app.service.home.website;

import com.arte.core.enums.HttpRequestTypeEnum;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class WebsiteInfoServiceImplTest {

    @Test
    void sendsLogoRequestHeadersAndReadsBinaryResponse() throws Exception {
        byte[] image = {0, 1, 2, 3};
        var receivedReferer = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/logo", exchange -> {
            try (exchange) {
                receivedReferer.set(exchange.getRequestHeaders().getFirst("Referer"));
                exchange.sendResponseHeaders(200, image.length);
                exchange.getResponseBody().write(image);
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/logo";
            var request = NewsListFetcher.buildHttpRequest(HttpRequestTypeEnum.GET, url,
                    "referer||https://example.com/", "", false, "", 0, 1000);
            try (var response = request.execute()) {
                assertEquals(200, response.getStatus());
                assertArrayEquals(image, response.bodyBytes());
                assertEquals("https://example.com/", receivedReferer.get());
            }
        } finally {
            server.stop(0);
        }
    }
}
