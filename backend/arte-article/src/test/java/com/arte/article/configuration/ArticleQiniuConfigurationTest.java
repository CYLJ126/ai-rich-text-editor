package com.arte.article.configuration;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertThrows;

class ArticleQiniuConfigurationTest {
    @Test
    void acceptsBoundDomainIgnoringCase() {
        ArticleQiniuConfiguration.verifyBoundDomain(new String[]{"IMAGES.example.com"}, URI.create("https://images.example.com"));

    }

    @Test
    void rejectsDomainNotBoundToBucket() {
        assertThrows(IllegalStateException.class, () -> ArticleQiniuConfiguration.verifyBoundDomain(
                new String[]{"other.example.com"}, URI.create("https://images.example.com")));
    }
}
